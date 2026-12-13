package com.foldlink.app.root

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.foldlink.app.util.DiagnosticLogBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

data class RootPrivilegeStatus(
    val checked: Boolean = false,
    val hasRoot: Boolean = false,
    val ksuVersion: String? = null,
    val isPrivApp: Boolean = false,
    val hasSubstNotifName: Boolean = false,
    val optimizationsApplied: Boolean = false,
    val lastError: String? = null
)

/**
 * Optional KernelSU / root privilege helper on the host Android device:
 * - Probes root (`su`) and `/system/priv-app` status
 * - Auto-whitelists Doze & background AppOps and grants runtime permissions
 * - Checks `SUBSTITUTE_NOTIFICATION_APP_NAME` for native per-app notification headers
 */
object RootPrivilegeManager {
    private const val TAG = "RootPrivilege"
    private const val PERM_SUBSTITUTE_NOTIF_NAME = "android.permission.SUBSTITUTE_NOTIFICATION_APP_NAME"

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
        RootPrivilegeStatus(
            checked = true,
            hasRoot = hasRoot,
            ksuVersion = ksuVer,
            isPrivApp = isPriv,
            hasSubstNotifName = substNotif,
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
