package com.foldlink.companion

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

enum class CompanionUpdateStatus {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    DOWNLOADING,
    READY_TO_INSTALL,
    NEEDS_INSTALL_PERMISSION,
    ERROR
}

data class CompanionUpdateState(
    val status: CompanionUpdateStatus = CompanionUpdateStatus.IDLE,
    val currentVersion: String = "",
    val latestVersion: String? = null,
    val releaseNotes: String? = null,
    val downloadProgressPercent: Int = 0,
    val downloadedApkPath: String? = null,
    val errorMessage: String? = null,
    val hasSavedToken: Boolean = false
)

private data class CompanionReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val apiAssetUrl: String,
    val sizeBytes: Long
)

class CompanionUpdateManager(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var pendingAsset: CompanionReleaseAsset? = null

    fun initialState(): CompanionUpdateState = CompanionUpdateState(
        status = CompanionUpdateStatus.IDLE,
        currentVersion = getCurrentVersionName(),
        hasSavedToken = getSavedToken().isNotBlank()
    )

    fun getCurrentVersionName(): String {
        val buildVer = BuildConfig.VERSION_NAME.trim()
        if (buildVer.isNotEmpty()) return buildVer
        return try {
            @Suppress("DEPRECATION")
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName ?: "0.0.0"
        } catch (_: Throwable) {
            "0.0.0"
        }
    }

    fun getSavedToken(): String = prefs.getString(PREF_GITHUB_PAT, "")?.trim().orEmpty()

    fun saveToken(token: String) {
        val cleaned = token.trim()
        prefs.edit().apply {
            if (cleaned.isEmpty()) remove(PREF_GITHUB_PAT) else putString(PREF_GITHUB_PAT, cleaned)
        }.commit()
    }

    suspend fun checkForUpdates(): CompanionUpdateState = withContext(Dispatchers.IO) {
        val currentVersion = getCurrentVersionName()
        val token = getSavedToken()
        val hasToken = token.isNotBlank()

        try {
            val conn = openConnectionFollowingRedirects(
                urlString = GITHUB_LATEST_RELEASE_URL,
                acceptHeader = "application/vnd.github+json",
                token = token
            )
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    val detail = when (code) {
                        401, 403 -> "GitHub API auth/rate limit ($code). Add a GitHub PAT if the repo is private."
                        404 -> "Release not found (404). Add a GitHub PAT if the repo is private."
                        else -> "GitHub API error ($code)"
                    }
                    return@withContext CompanionUpdateState(
                        status = CompanionUpdateStatus.ERROR,
                        currentVersion = currentVersion,
                        errorMessage = detail,
                        hasSavedToken = hasToken
                    )
                }

                val jsonText = conn.inputStream.bufferedReader().use { it.readText() }
                val obj = JSONObject(jsonText)
                val tagName = obj.optString("tag_name", "").trim()
                require(tagName.isNotEmpty()) { "Release JSON missing tag_name" }
                val body = obj.optString("body", "")
                val assetsArray = obj.optJSONArray("assets")
                val assets = buildList {
                    if (assetsArray != null) {
                        for (i in 0 until assetsArray.length()) {
                            val a = assetsArray.optJSONObject(i) ?: continue
                            val name = a.optString("name", "").trim()
                            val browserUrl = a.optString("browser_download_url", "").trim()
                            val apiUrl = a.optString("url", "").trim()
                            if (name.isNotEmpty() && (browserUrl.isNotEmpty() || apiUrl.isNotEmpty())) {
                                add(
                                    CompanionReleaseAsset(
                                        name = name,
                                        downloadUrl = browserUrl,
                                        apiAssetUrl = apiUrl,
                                        sizeBytes = a.optLong("size", 0L)
                                    )
                                )
                            }
                        }
                    }
                }

                val isNewer = isNewerSemver(tagName, currentVersion)
                val apkAsset = assets.firstOrNull { it.name.equals(PREFERRED_APK_NAME, ignoreCase = true) }
                    ?: assets.firstOrNull { it.name.contains("companion", ignoreCase = true) && it.name.endsWith(".apk", ignoreCase = true) }
                    ?: assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }

                if (!isNewer) {
                    pendingAsset = null
                    return@withContext CompanionUpdateState(
                        status = CompanionUpdateStatus.UP_TO_DATE,
                        currentVersion = currentVersion,
                        latestVersion = tagName,
                        releaseNotes = body,
                        hasSavedToken = hasToken
                    )
                }

                if (apkAsset == null) {
                    pendingAsset = null
                    return@withContext CompanionUpdateState(
                        status = CompanionUpdateStatus.ERROR,
                        currentVersion = currentVersion,
                        latestVersion = tagName,
                        errorMessage = "Release $tagName has no companion APK asset.",
                        hasSavedToken = hasToken
                    )
                }

                pendingAsset = apkAsset
                CompanionUpdateState(
                    status = CompanionUpdateStatus.UPDATE_AVAILABLE,
                    currentVersion = currentVersion,
                    latestVersion = tagName,
                    releaseNotes = body,
                    hasSavedToken = hasToken
                )
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            CompanionUpdateState(
                status = CompanionUpdateStatus.ERROR,
                currentVersion = currentVersion,
                errorMessage = t.message ?: "Failed to check for updates",
                hasSavedToken = hasToken
            )
        }
    }

    suspend fun downloadPendingApk(
        currentState: CompanionUpdateState,
        onProgress: (CompanionUpdateState) -> Unit
    ): CompanionUpdateState = withContext(Dispatchers.IO) {
        val asset = pendingAsset ?: return@withContext currentState.copy(
            status = CompanionUpdateStatus.ERROR,
            errorMessage = "No pending update asset; check for updates again."
        )
        val token = getSavedToken()
        val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
        val finalFile = File(updatesDir, asset.name.ifBlank { PREFERRED_APK_NAME })
        val partFile = File(updatesDir, "${finalFile.name}.part")

        try {
            val useApiAsset = token.isNotBlank() && asset.apiAssetUrl.isNotBlank()
            val url = if (useApiAsset) asset.apiAssetUrl else asset.downloadUrl
            val accept = if (useApiAsset) "application/octet-stream" else "*/*"
            val conn = openConnectionFollowingRedirects(url, accept, token)
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IOException("Download failed (HTTP $code)")
                }
                val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: asset.sizeBytes
                var downloaded = 0L
                var lastPct = -1
                onProgress(currentState.copy(status = CompanionUpdateStatus.DOWNLOADING, downloadProgressPercent = 0, errorMessage = null))

                conn.inputStream.use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (isActive) {
                            val read = input.read(buf)
                            if (read < 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            val pct = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(currentState.copy(status = CompanionUpdateStatus.DOWNLOADING, downloadProgressPercent = pct))
                            }
                        }
                    }
                }
                if (!isActive) {
                    partFile.delete()
                    return@withContext currentState.copy(status = CompanionUpdateStatus.UPDATE_AVAILABLE, downloadProgressPercent = 0)
                }
                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    throw IOException("Failed to finalize downloaded APK")
                }
                currentState.copy(
                    status = CompanionUpdateStatus.READY_TO_INSTALL,
                    downloadProgressPercent = 100,
                    downloadedApkPath = finalFile.absolutePath,
                    errorMessage = null
                )
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            partFile.delete()
            currentState.copy(
                status = CompanionUpdateStatus.ERROR,
                errorMessage = t.message ?: "APK download failed"
            )
        }
    }

    fun launchInstaller(apkPath: String): CompanionUpdateStatus {
        val apkFile = File(apkPath)
        if (!apkFile.exists()) return CompanionUpdateStatus.ERROR

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !appContext.packageManager.canRequestPackageInstalls()
        ) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appContext.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(permIntent)
            return CompanionUpdateStatus.NEEDS_INSTALL_PERMISSION
        }

        val apkUri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(installIntent)
        return CompanionUpdateStatus.READY_TO_INSTALL
    }

    private fun openConnectionFollowingRedirects(
        urlString: String,
        acceptHeader: String,
        token: String,
        maxRedirects: Int = 5
    ): HttpURLConnection {
        var currentUrl = URL(urlString)
        var sendAuth = token.isNotBlank()
        repeat(maxRedirects) {
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 20_000
                requestMethod = "GET"
                setRequestProperty("Accept", acceptHeader)
                setRequestProperty("User-Agent", "FoldLinkCompanion/${getCurrentVersionName()}")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                if (sendAuth) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("Redirect ($code) missing Location")
                val nextUrl = URL(currentUrl, location)
                if (!nextUrl.host.equals(currentUrl.host, ignoreCase = true) &&
                    !nextUrl.host.endsWith(".github.com", ignoreCase = true)
                ) {
                    sendAuth = false
                }
                currentUrl = nextUrl
            } else {
                return conn
            }
        }
        throw IOException("Too many redirects")
    }

    private fun isNewerSemver(candidate: String, current: String): Boolean {
        val a = parseVersion(candidate) ?: return false
        val b = parseVersion(current) ?: return false
        for (i in 0 until 3) {
            if (a[i] != b[i]) return a[i] > b[i]
        }
        return false
    }

    private fun parseVersion(raw: String): IntArray? {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V").substringBefore('-').substringBefore('+')
        if (cleaned.isEmpty()) return null
        val parts = cleaned.split('.')
        if (parts.isEmpty() || parts.size > 3) return null
        val nums = IntArray(3)
        for (i in parts.indices) {
            nums[i] = parts[i].toIntOrNull() ?: return null
        }
        return nums
    }

    companion object {
        private const val PREFS_NAME = "foldlink_companion_prefs"
        private const val PREF_GITHUB_PAT = "github_update_pat"
        private const val PREFERRED_APK_NAME = "companion-release.apk"
        private const val GITHUB_LATEST_RELEASE_URL =
            "https://api.github.com/repos/Abhishek-Maurya2/FoldLink/releases/latest"
    }
}
