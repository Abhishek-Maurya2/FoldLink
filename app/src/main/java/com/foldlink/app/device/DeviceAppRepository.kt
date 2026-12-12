package com.foldlink.app.device

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import android.util.LruCache
import com.foldlink.app.adb.AdbClient
import com.foldlink.app.scrcpy.ScrcpyServerDeployer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

data class RemoteAppInfo(
    val name: String,
    val packageName: String,
    val isSystem: Boolean,
    val isPinned: Boolean = false,
    val iconPath: String? = null
)

/**
 * Loads launchable applications and their REAL launcher icons from any connected Android phone
 * using the transient 3.5 KB ADB AppCatalogAgent (with scrcpy-server list_apps & pm fallbacks),
 * and caches both catalog + PNG icons on Googlebook OS for instant App Cast reopening.
 */
class DeviceAppRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences("foldlink_app_drawer", Context.MODE_PRIVATE)
    private val iconsRootDir = File(context.cacheDir, "app_icons").apply { mkdirs() }
    private val iconCache = object : LruCache<String, Bitmap>(8 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    @Volatile
    var lastCatalogDiagnostic: String = "Sin cargar"
        private set

    fun loadPinnedPackages(deviceSerial: String): Set<String> {
        return prefs.getStringSet("pinned_$deviceSerial", DEFAULT_PINNED) ?: DEFAULT_PINNED
    }

    fun togglePinned(deviceSerial: String, packageName: String): Set<String> {
        val next = loadPinnedPackages(deviceSerial).toMutableSet()
        if (!next.add(packageName)) {
            next.remove(packageName)
        }
        prefs.edit().putStringSet("pinned_$deviceSerial", next).apply()
        return next
    }

    fun loadCachedApps(deviceSerial: String): List<RemoteAppInfo> {
        val raw = prefs.getString("catalog_v4_$deviceSerial", null) ?: return emptyList()
        val pinned = loadPinnedPackages(deviceSerial)
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val pkg = o.getString("pkg")
                    val iconFile = iconFileFor(deviceSerial, pkg)
                    add(
                        RemoteAppInfo(
                            name = o.getString("name"),
                            packageName = pkg,
                            isSystem = o.optBoolean("sys", false),
                            isPinned = pkg in pinned,
                            iconPath = if (iconFile.exists() && iconFile.length() > 0) iconFile.absolutePath else null
                        )
                    )
                }
            }.sortedWith(appComparator())
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun loadRecentPackages(deviceSerial: String): List<String> {
        val raw = prefs.getString("recents_$deviceSerial", null) ?: return emptyList()
        return raw.split(',').map { it.trim() }.filter { it.isNotBlank() }
    }

    fun recordRecentApp(deviceSerial: String, packageName: String): List<String> {
        val next = (listOf(packageName) + loadRecentPackages(deviceSerial).filterNot { it == packageName }).take(8)
        prefs.edit().putString("recents_$deviceSerial", next.joinToString(",")).apply()
        return next
    }

    fun saveCompanionApps(
        deviceSerial: String,
        entries: List<com.foldlink.app.companion.CompanionAppEntry>
    ): List<RemoteAppInfo> {
        val pinned = loadPinnedPackages(deviceSerial)
        val result = entries.map { entry ->
            val iconFile = iconFileFor(deviceSerial, entry.packageName)
            if (entry.iconBase64.isNotBlank()) {
                try {
                    val bytes = decodeBase64(entry.iconBase64)
                    if (bytes.isNotEmpty()) {
                        iconFile.writeBytes(bytes)
                        iconCache.remove(iconFile.absolutePath)
                    }
                } catch (_: Exception) {
                }
            }
            RemoteAppInfo(
                name = entry.name,
                packageName = entry.packageName,
                isSystem = entry.isSystem,
                isPinned = entry.packageName in pinned,
                iconPath = if (iconFile.exists() && iconFile.length() > 0) iconFile.absolutePath else null
            )
        }.distinctBy { it.packageName }.sortedWith(appComparator())

        if (result.isNotEmpty()) {
            val withIcons = result.count { it.iconPath != null }
            lastCatalogDiagnostic = "Companion oficial: $withIcons / ${result.size} iconos"
            saveCatalogCache(deviceSerial, result)
        }
        return result
    }

    fun loadIconBitmap(iconPath: String?): Bitmap? {
        if (iconPath.isNullOrBlank()) return null
        iconCache.get(iconPath)?.takeIf { !it.isRecycled }?.let { return it }
        return try {
            val file = File(iconPath)
            if (file.exists() && file.length() > 0) {
                BitmapFactory.decodeFile(file.absolutePath)?.also { bmp ->
                    iconCache.put(iconPath, bmp)
                }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun fetchInstalledApps(
        client: AdbClient,
        deviceSerial: String,
        forceRefreshIcons: Boolean = false
    ): List<RemoteAppInfo> {
        val pinned = loadPinnedPackages(deviceSerial)

        // 1. Primary ADB path: transient ADB AppCatalogAgent (fallback when Companion isn't installed)
        val agentApps = tryFetchViaCatalogAgent(client, deviceSerial, pinned, forceRefreshIcons)
        if (agentApps.isNotEmpty()) {
            val sorted = agentApps.sortedWith(appComparator())
            val withIcons = sorted.count { it.iconPath != null }
            lastCatalogDiagnostic = "ADB Agent: $withIcons / ${sorted.size} iconos"
            saveCatalogCache(deviceSerial, sorted)
            return sorted
        }

        // 2. Fallback: scrcpy-server list_apps=true
        val scrcpyApps = tryFetchViaScrcpyServer(client, deviceSerial, pinned)
        if (scrcpyApps.isNotEmpty()) {
            val sorted = scrcpyApps.sortedWith(appComparator())
            saveCatalogCache(deviceSerial, sorted)
            return sorted
        }

        // 3. Last-resort fallback: cmd package query-activities LAUNCHER
        return fetchViaPackageManagerFallback(client, deviceSerial, pinned)
    }

    private fun tryFetchViaCatalogAgent(
        client: AdbClient,
        deviceSerial: String,
        pinned: Set<String>,
        forceRefreshIcons: Boolean
    ): List<RemoteAppInfo> {
        return try {
            ScrcpyServerDeployer.ensureAgentDeployed(context, client)
            val deviceIconDir = deviceIconDir(deviceSerial)
            val cachedIconCount = deviceIconDir.listFiles()?.count { it.length() > 0 } ?: 0
            val skipIcons = !forceRefreshIcons && cachedIconCount >= 12
            val args = if (skipIcons) "--no-icons" else ""
            val cmd = "CLASSPATH=${ScrcpyServerDeployer.REMOTE_AGENT_PATH} " +
                "app_process / com.foldlink.agent.AppCatalogAgent $args 2>&1"
            val output = client.shell(cmd)
            if (output.contains("FLIC_ERR:") || !output.contains("FLIC1|")) {
                val snippet = output.lines()
                    .firstOrNull { it.isNotBlank() && !it.startsWith("FLIC1|") }
                    ?.take(140)
                    ?: "salida vacía"
                lastCatalogDiagnostic = "Fallback sin iconos ($snippet)"
                Log.w(TAG, "AppCatalogAgent issue: ${output.take(500)}")
            }
            val parsed = parseAgentCatalog(output, pinned) { pkg, pngBytes ->
                val target = iconFileFor(deviceSerial, pkg)
                if (pngBytes != null && pngBytes.isNotEmpty()) {
                    try {
                        target.writeBytes(pngBytes)
                        iconCache.remove(target.absolutePath)
                    } catch (_: Exception) {
                    }
                }
                if (target.exists() && target.length() > 0) target.absolutePath else null
            }

            if (skipIcons && parsed.any { it.iconPath == null }) {
                val fullOutput = client.shell(
                    "CLASSPATH=${ScrcpyServerDeployer.REMOTE_AGENT_PATH} " +
                        "app_process / com.foldlink.agent.AppCatalogAgent 2>&1"
                )
                val fullParsed = parseAgentCatalog(fullOutput, pinned) { pkg, pngBytes ->
                    val target = iconFileFor(deviceSerial, pkg)
                    if (pngBytes != null && pngBytes.isNotEmpty()) {
                        try {
                            target.writeBytes(pngBytes)
                        } catch (_: Exception) {
                        }
                    }
                    if (target.exists() && target.length() > 0) target.absolutePath else null
                }
                if (fullParsed.isNotEmpty()) return fullParsed
            }

            parsed
        } catch (e: Exception) {
            lastCatalogDiagnostic = "Error agente: ${e.message?.take(120)}"
            Log.w(TAG, "AppCatalogAgent fallback triggered: ${e.message}")
            emptyList()
        }
    }

    private fun tryFetchViaScrcpyServer(
        client: AdbClient,
        deviceSerial: String,
        pinned: Set<String>
    ): List<RemoteAppInfo> {
        return try {
            ScrcpyServerDeployer.ensureDeployed(context, client)
            // IMPORTANT: scrcpy v5.0.1 logs app list via Ln.i(...), so log_level MUST be info!
            val cmd = "CLASSPATH=${ScrcpyServerDeployer.REMOTE_SERVER_PATH} " +
                "app_process / com.genymobile.scrcpy.Server ${ScrcpyServerDeployer.SERVER_VERSION} " +
                "list_apps=true cleanup=false log_level=info"
            val output = client.shell(cmd)
            parseScrcpyAppList(output, pinned).map { app ->
                val f = iconFileFor(deviceSerial, app.packageName)
                app.copy(iconPath = if (f.exists() && f.length() > 0) f.absolutePath else null)
            }
        } catch (e: Exception) {
            Log.w(TAG, "scrcpy list_apps fallback failed: ${e.message}")
            emptyList()
        }
    }

    private fun fetchViaPackageManagerFallback(
        client: AdbClient,
        deviceSerial: String,
        pinned: Set<String>
    ): List<RemoteAppInfo> {
        // Query ONLY real launcher activities (never background/split hash packages)
        val raw = try {
            client.shell(
                "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER 2>/dev/null"
            )
        } catch (_: Exception) {
            ""
        }
        val pkgs = raw.lineSequence()
            .map { it.trim() }
            .filter { it.contains('/') && !it.startsWith("priority=") }
            .map { it.substringBefore('/').trim() }
            .filter { it.contains('.') && !it.contains(' ') }
            .distinct()
            .toList()

        return pkgs.map { pkg ->
            val segments = pkg.split('.')
            val candidate = segments.lastOrNull { seg ->
                seg.lowercase() !in setOf("android", "app", "apps", "mobile", "client", "main", "release")
            } ?: segments.last()
            val pretty = candidate.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            val f = iconFileFor(deviceSerial, pkg)
            RemoteAppInfo(
                name = pretty,
                packageName = pkg,
                isSystem = false,
                isPinned = pkg in pinned,
                iconPath = if (f.exists() && f.length() > 0) f.absolutePath else null
            )
        }.sortedWith(appComparator())
    }

    private fun deviceIconDir(deviceSerial: String): File {
        val safe = deviceSerial.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(iconsRootDir, safe).apply { mkdirs() }
    }

    private fun iconFileFor(deviceSerial: String, packageName: String): File {
        val safePkg = packageName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(deviceIconDir(deviceSerial), "$safePkg.png")
    }

    fun findCachedIconFile(deviceSerial: String, packageName: String): File? {
        val f = iconFileFor(deviceSerial, packageName)
        return if (f.exists() && f.length() > 0L) f else null
    }

    private fun saveCatalogCache(deviceSerial: String, apps: List<RemoteAppInfo>) {
        val arr = JSONArray()
        apps.forEach { app ->
            arr.put(
                JSONObject().apply {
                    put("name", app.name)
                    put("pkg", app.packageName)
                    put("sys", app.isSystem)
                }
            )
        }
        prefs.edit().putString("catalog_v4_$deviceSerial", arr.toString()).apply()
        pruneStaleIcons(deviceSerial, apps.map { it.packageName.replace(Regex("[^a-zA-Z0-9._-]"), "_") }.toSet())
    }

    private fun pruneStaleIcons(deviceSerial: String, activeSafePackages: Set<String>) {
        if (activeSafePackages.isEmpty()) return
        val dir = deviceIconDir(deviceSerial)
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.extension.equals("png", ignoreCase = true)) {
                if (file.nameWithoutExtension !in activeSafePackages) {
                    iconCache.remove(file.absolutePath)
                    file.delete()
                }
            }
        }
    }

    private fun appComparator(): Comparator<RemoteAppInfo> {
        // Alphabetical just like Googlebook OS App Cast (user/common apps cleanly sorted A-Z)
        return compareBy<RemoteAppInfo> { it.name.lowercase() }
            .thenBy { it.packageName }
    }

    companion object {
        private const val TAG = "DeviceAppRepository"

        private val DEFAULT_PINNED = setOf(
            "com.whatsapp",
            "org.telegram.messenger",
            "com.google.android.gm",
            "com.android.chrome",
            "com.google.android.youtube",
            "com.sec.android.app.myfiles",
            "com.samsung.android.app.notes",
            "com.sec.android.gallery3d",
            "com.spotify.music"
        )

        fun parseAgentCatalog(
            output: String,
            pinned: Set<String>,
            storeIcon: (packageName: String, pngBytes: ByteArray?) -> String?
        ): List<RemoteAppInfo> {
            val result = mutableListOf<RemoteAppInfo>()
            output.lineSequence().forEach { rawLine ->
                val line = rawLine.trim()
                if (!line.startsWith("FLIC1|")) return@forEach
                val parts = line.split('|', limit = 5)
                if (parts.size < 5) return@forEach
                val isSystem = parts[1] == "1"
                val pkg = parts[2].trim()
                if (pkg.isBlank()) return@forEach

                val label = try {
                    String(decodeBase64(parts[3]), StandardCharsets.UTF_8).trim().ifBlank { pkg }
                } catch (_: Exception) {
                    pkg
                }
                val pngBytes = if (parts[4].isNotBlank()) {
                    try {
                        decodeBase64(parts[4])
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
                val iconPath = storeIcon(pkg, pngBytes)
                result.add(
                    RemoteAppInfo(
                        name = label,
                        packageName = pkg,
                        isSystem = isSystem,
                        isPinned = pkg in pinned,
                        iconPath = iconPath
                    )
                )
            }
            return result.distinctBy { it.packageName }
        }

        private fun decodeBase64(input: String): ByteArray {
            return try {
                java.util.Base64.getDecoder().decode(input)
            } catch (_: Throwable) {
                Base64.decode(input, Base64.DEFAULT)
            }
        }

        fun parseScrcpyAppList(output: String, pinned: Set<String>): List<RemoteAppInfo> {
            val result = mutableListOf<RemoteAppInfo>()
            val lines = output.lines()
            var i = 0
            while (i < lines.size) {
                val line = lines[i]
                val trimmed = line.trimStart()
                if (trimmed.startsWith("* ") || trimmed.startsWith("- ")) {
                    val isSystem = trimmed.startsWith("* ")
                    val content = trimmed.substring(2)
                    val splitRegex = Regex("^(.*?)\\s{2,}([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)\\s*$")
                    val match = splitRegex.matchEntire(content)
                    if (match != null) {
                        val name = match.groupValues[1].trim()
                        val pkg = match.groupValues[2].trim()
                        if (pkg.isNotBlank()) {
                            result.add(
                                RemoteAppInfo(
                                    name = name.ifBlank { pkg.substringAfterLast('.') },
                                    packageName = pkg,
                                    isSystem = isSystem,
                                    isPinned = pkg in pinned
                                )
                            )
                        }
                    } else if (i + 1 < lines.size) {
                        val nextTrimmed = lines[i + 1].trim()
                        if (nextTrimmed.contains('.') && !nextTrimmed.contains(' ')) {
                            result.add(
                                RemoteAppInfo(
                                    name = content.trim().ifBlank { nextTrimmed.substringAfterLast('.') },
                                    packageName = nextTrimmed,
                                    isSystem = isSystem,
                                    isPinned = nextTrimmed in pinned
                                )
                            )
                            i++
                        }
                    }
                }
                i++
            }
            return result.distinctBy { it.packageName }
        }
    }
}
