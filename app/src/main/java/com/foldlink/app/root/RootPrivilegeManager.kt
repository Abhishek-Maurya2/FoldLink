package com.foldlink.app.root

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.foldlink.app.util.DiagnosticLogBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

data class RootPrivilegeStatus(
    val checked: Boolean = false,
    val hasRoot: Boolean = false,
    val ksuVersion: String? = null,
    val isPrivApp: Boolean = false,
    val hasSubstNotifName: Boolean = false,
    val privAppModuleInstalled: Boolean = false,
    val optimizationsApplied: Boolean = false,
    val lastError: String? = null
)

/**
 * Optional KernelSU / root privilege helper on the host Android device:
 * - Probes root (`su`) and `/system/priv-app` status
 * - Auto-whitelists Doze & background AppOps and grants runtime permissions
 * - Installs a KernelSU systemless `/system/priv-app` module so Android grants
 *   `SUBSTITUTE_NOTIFICATION_APP_NAME` for native per-app notification headers
 */
object RootPrivilegeManager {
    private const val TAG = "RootPrivilege"
    private const val PERM_SUBSTITUTE_NOTIF_NAME = "android.permission.SUBSTITUTE_NOTIFICATION_APP_NAME"
    private const val KSU_MODULE_DIR = "/data/adb/modules/foldlink_privapp"

    fun hasSubstituteNotifNamePermission(context: Context): Boolean {
        return try {
            context.checkSelfPermission(PERM_SUBSTITUTE_NOTIF_NAME) == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
    }

    fun isPrivilegedSystemApp(context: Context): Boolean {
        return try {
            val info = context.applicationInfo
            val sysFlag = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val src = info.sourceDir.orEmpty()
            src.contains("/priv-app/") || (sysFlag && hasSubstituteNotifNamePermission(context))
        } catch (_: Exception) {
            false
        }
    }

    suspend fun probeRootStatus(context: Context): RootPrivilegeStatus = withContext(Dispatchers.IO) {
        val isPriv = isPrivilegedSystemApp(context)
        val substNotif = hasSubstituteNotifNamePermission(context)

        val idRes = runSuCommand("id", timeoutSeconds = 4)
        val hasRoot = idRes.exitCode == 0 && idRes.stdout.contains("uid=0")
        val ksuVer = if (hasRoot) {
            runPlainCommand(listOf("su", "-v"), timeoutSeconds = 2).stdout.trim().takeIf { it.isNotBlank() }
        } else {
            null
        }
        val moduleInstalled = if (hasRoot) {
            runSuCommand("[ -f $KSU_MODULE_DIR/module.prop ] && echo yes", timeoutSeconds = 3).stdout.contains("yes")
        } else {
            false
        }
        RootPrivilegeStatus(
            checked = true,
            hasRoot = hasRoot,
            ksuVersion = ksuVer,
            isPrivApp = isPriv,
            hasSubstNotifName = substNotif,
            privAppModuleInstalled = moduleInstalled,
            optimizationsApplied = false,
            lastError = if (hasRoot) null else idRes.stderr.trim().takeIf { it.isNotBlank() }
        )
    }

    suspend fun applyRootOptimizations(context: Context): RootPrivilegeStatus = withContext(Dispatchers.IO) {
        val base = probeRootStatus(context)
        if (!base.hasRoot) return@withContext base

        val pkg = context.packageName
        val cmds = buildList {
            add("dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1 || true")
            add("cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true")
            add("cmd appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true")
            add("cmd appops set $pkg SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1 || true")
            if (Build.VERSION.SDK_INT >= 33) {
                add("pm grant $pkg android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true")
            }
        }.joinToString("; ")

        val res = runSuCommand(cmds, timeoutSeconds = 8)
        val ok = res.exitCode == 0
        if (ok) {
            DiagnosticLogBuffer.i(TAG, "KernelSU root keep-alive & permissions applied for $pkg")
        } else {
            DiagnosticLogBuffer.w(TAG, "Root optimization exited ${res.exitCode}: ${res.stderr.trim()}")
        }
        base.copy(
            optimizationsApplied = ok,
            lastError = if (ok) null else res.stderr.trim().takeIf { it.isNotBlank() }
        )
    }

    /**
     * Installs a KernelSU systemless module that mounts FoldLink into `/system/priv-app/FoldLink`
     * with `privapp-permissions-com.foldlink.app.xml` so Android grants
     * `SUBSTITUTE_NOTIFICATION_APP_NAME` after one reboot.
     */
    suspend fun installPrivAppKsuModule(context: Context): RootPrivilegeStatus = withContext(Dispatchers.IO) {
        val base = applyRootOptimizations(context)
        if (!base.hasRoot) return@withContext base

        val srcApk = context.applicationInfo.sourceDir
        if (srcApk.isNullOrBlank() || !File(srcApk).exists()) {
            return@withContext base.copy(lastError = "APK sourceDir not found")
        }

        val tmpDir = File(context.cacheDir, "ksu_privapp_tmp").apply { mkdirs() }
        val modulePropFile = File(tmpDir, "module.prop").apply {
            writeText(
                """
                id=foldlink_privapp
                name=FoldLink Priv-App Helper
                version=v1.0
                versionCode=1
                author=FoldLink
                description=Systemlessly mounts FoldLink into /system/priv-app for native notification app names.
                """.trimIndent() + "\n"
            )
        }
        val privPermXmlFile = File(tmpDir, "privapp-permissions-com.foldlink.app.xml").apply {
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <permissions>
                    <privapp-permissions package="com.foldlink.app">
                        <permission name="android.permission.SUBSTITUTE_NOTIFICATION_APP_NAME" />
                    </privapp-permissions>
                </permissions>
                """.trimIndent() + "\n"
            )
        }

        val privAppDir = "$KSU_MODULE_DIR/system/priv-app/FoldLink"
        val permDir = "$KSU_MODULE_DIR/system/etc/permissions"
        val script = listOf(
            "mkdir -p $privAppDir $permDir",
            "cp '${modulePropFile.absolutePath}' $KSU_MODULE_DIR/module.prop",
            "cp '${privPermXmlFile.absolutePath}' $permDir/privapp-permissions-com.foldlink.app.xml",
            "cp '$srcApk' $privAppDir/FoldLink.apk",
            "chmod 0755 $KSU_MODULE_DIR $KSU_MODULE_DIR/system $KSU_MODULE_DIR/system/priv-app $privAppDir $KSU_MODULE_DIR/system/etc $permDir",
            "chmod 0644 $KSU_MODULE_DIR/module.prop $permDir/privapp-permissions-com.foldlink.app.xml $privAppDir/FoldLink.apk",
            "rm -f $KSU_MODULE_DIR/disable $KSU_MODULE_DIR/remove"
        ).joinToString(" && ")

        val res = runSuCommand(script, timeoutSeconds = 12)
        tmpDir.deleteRecursively()

        if (res.exitCode == 0) {
            DiagnosticLogBuffer.i(TAG, "Installed KernelSU priv-app module at $KSU_MODULE_DIR (reboot required)")
        } else {
            DiagnosticLogBuffer.w(TAG, "KernelSU priv-app install failed (${res.exitCode}): ${res.stderr.trim()}")
        }

        base.copy(
            privAppModuleInstalled = res.exitCode == 0 || base.privAppModuleInstalled,
            lastError = if (res.exitCode == 0) null else res.stderr.trim().takeIf { it.isNotBlank() }
        )
    }

    private data class ExecResult(val exitCode: Int, val stdout: String, val stderr: String)

    private fun runSuCommand(shellCommand: String, timeoutSeconds: Long): ExecResult {
        return runPlainCommand(listOf("su", "-c", shellCommand), timeoutSeconds)
    }

    private fun runPlainCommand(cmd: List<String>, timeoutSeconds: Long): ExecResult {
        return try {
            val proc = ProcessBuilder(cmd).start()
            val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return ExecResult(-1, "", "Timeout")
            }
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            val err = proc.errorStream.bufferedReader().use { it.readText() }
            ExecResult(proc.exitValue(), out, err)
        } catch (e: Exception) {
            ExecResult(-1, "", e.message ?: "su not available")
        }
    }
}
