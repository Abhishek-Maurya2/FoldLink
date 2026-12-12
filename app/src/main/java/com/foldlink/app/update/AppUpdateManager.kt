package com.foldlink.app.update

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.foldlink.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class AppUpdateManager(
    private val appContext: Context,
    private val settingsPrefs: SharedPreferences
) {
    @Volatile
    private var pendingAsset: GitHubReleaseAsset? = null

    fun initialState(): AppUpdateState = AppUpdateState(
        status = UpdateStatus.IDLE,
        currentVersion = getCurrentVersionName(),
        hasSavedToken = getSavedToken().isNotBlank()
    )

    fun getCurrentVersionName(): String {
        val buildVersion = BuildConfig.VERSION_NAME.trim()
        if (buildVersion.isNotEmpty()) return buildVersion
        return try {
            @Suppress("DEPRECATION")
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName ?: "0.0.0"
        } catch (_: Throwable) {
            "0.0.0"
        }
    }

    fun getSavedToken(): String =
        settingsPrefs.getString(PREF_GITHUB_PAT, "")?.trim().orEmpty()

    fun saveToken(token: String) {
        val cleaned = token.trim()
        settingsPrefs.edit().apply {
            if (cleaned.isEmpty()) remove(PREF_GITHUB_PAT) else putString(PREF_GITHUB_PAT, cleaned)
        }.apply()
    }

    suspend fun checkForUpdates(): AppUpdateState = withContext(Dispatchers.IO) {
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
                    val errBody = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    val detail = when (code) {
                        401, 403 -> "GitHub API auth/rate limit ($code). Configure a GitHub PAT if the repo is private."
                        404 -> "Release not found (404). If the repo is private, add a GitHub PAT in Update settings."
                        else -> "GitHub API error ($code)"
                    }
                    return@withContext AppUpdateState(
                        status = UpdateStatus.ERROR,
                        currentVersion = currentVersion,
                        errorMessage = if (errBody.isNotBlank() && code !in listOf(401, 403, 404)) {
                            "$detail: ${errBody.take(140)}"
                        } else {
                            detail
                        },
                        hasSavedToken = hasToken
                    )
                }

                val jsonText = conn.inputStream.bufferedReader().use { it.readText() }
                val release = GitHubReleaseParser.parseLatestRelease(jsonText)
                val isNewer = Semver.isNewerVersion(release.tagName, currentVersion)
                val apkAsset = GitHubReleaseParser.selectApkAsset(release)

                if (!isNewer) {
                    pendingAsset = null
                    return@withContext AppUpdateState(
                        status = UpdateStatus.UP_TO_DATE,
                        currentVersion = currentVersion,
                        latestVersion = release.tagName,
                        releaseNotes = release.body,
                        releaseUrl = release.htmlUrl,
                        hasSavedToken = hasToken
                    )
                }

                if (apkAsset == null) {
                    pendingAsset = null
                    return@withContext AppUpdateState(
                        status = UpdateStatus.ERROR,
                        currentVersion = currentVersion,
                        latestVersion = release.tagName,
                        releaseNotes = release.body,
                        releaseUrl = release.htmlUrl,
                        errorMessage = "Release ${release.tagName} has no .apk asset attached.",
                        hasSavedToken = hasToken
                    )
                }

                pendingAsset = apkAsset
                AppUpdateState(
                    status = UpdateStatus.UPDATE_AVAILABLE,
                    currentVersion = currentVersion,
                    latestVersion = release.tagName,
                    releaseNotes = release.body,
                    releaseUrl = release.htmlUrl,
                    apkAssetName = apkAsset.name,
                    apkSizeBytes = apkAsset.sizeBytes,
                    hasSavedToken = hasToken
                )
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            AppUpdateState(
                status = UpdateStatus.ERROR,
                currentVersion = currentVersion,
                errorMessage = t.message ?: "Failed to check for updates",
                hasSavedToken = hasToken
            )
        }
    }

    suspend fun downloadPendingApk(
        currentState: AppUpdateState,
        onProgress: (AppUpdateState) -> Unit
    ): AppUpdateState = withContext(Dispatchers.IO) {
        val asset = pendingAsset
            ?: return@withContext currentState.copy(
                status = UpdateStatus.ERROR,
                errorMessage = "No update asset selected. Check for updates again."
            )

        val token = getSavedToken()
        val useApiAsset = token.isNotBlank() && asset.apiAssetUrl.isNotBlank()
        val targetUrl = if (useApiAsset) asset.apiAssetUrl else asset.downloadUrl
        val acceptHeader = if (useApiAsset) "application/octet-stream" else "*/*"

        val updatesDir = File(appContext.cacheDir, UPDATES_DIR_NAME).apply { mkdirs() }
        // Remove previous cached APKs/partials to avoid filling cacheDir
        updatesDir.listFiles()?.forEach { file ->
            if (file.isFile) file.delete()
        }

        val safeName = asset.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val partFile = File(updatesDir, "$safeName.part")
        val finalFile = File(updatesDir, safeName)

        try {
            val conn = openConnectionFollowingRedirects(
                urlString = targetUrl,
                acceptHeader = acceptHeader,
                token = token
            )
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    return@withContext currentState.copy(
                        status = UpdateStatus.ERROR,
                        errorMessage = "Download failed (HTTP $code)"
                    )
                }

                val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: asset.sizeBytes
                var downloaded = 0L
                var lastReportedPercent = -1

                onProgress(
                    currentState.copy(
                        status = UpdateStatus.DOWNLOADING,
                        downloadProgressPercent = 0,
                        downloadedBytes = 0L,
                        totalBytes = totalBytes,
                        errorMessage = null
                    )
                )

                conn.inputStream.use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (isActive) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val percent = if (totalBytes > 0L) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                0
                            }
                            if (percent != lastReportedPercent) {
                                lastReportedPercent = percent
                                onProgress(
                                    currentState.copy(
                                        status = UpdateStatus.DOWNLOADING,
                                        downloadProgressPercent = percent,
                                        downloadedBytes = downloaded,
                                        totalBytes = totalBytes
                                    )
                                )
                            }
                        }
                    }
                }

                if (!isActive) {
                    partFile.delete()
                    return@withContext currentState.copy(
                        status = UpdateStatus.UPDATE_AVAILABLE,
                        downloadProgressPercent = 0
                    )
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    throw IOException("Failed to finalize downloaded APK")
                }

                currentState.copy(
                    status = UpdateStatus.READY_TO_INSTALL,
                    downloadProgressPercent = 100,
                    downloadedBytes = finalFile.length(),
                    totalBytes = finalFile.length(),
                    downloadedApkPath = finalFile.absolutePath,
                    errorMessage = null
                )
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            partFile.delete()
            currentState.copy(
                status = UpdateStatus.ERROR,
                errorMessage = t.message ?: "APK download failed"
            )
        }
    }

    fun launchInstaller(apkPath: String): UpdateStatus {
        val apkFile = File(apkPath)
        if (!apkFile.exists()) {
            return UpdateStatus.ERROR
        }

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
            return UpdateStatus.NEEDS_INSTALL_PERMISSION
        }

        val apkUri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, APK_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(installIntent)
        return UpdateStatus.READY_TO_INSTALL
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
                setRequestProperty("User-Agent", "FoldLink/${getCurrentVersionName()}")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                if (sendAuth) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }

            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect ($code) missing Location header")
                }
                val nextUrl = URL(currentUrl, location)
                // Do not forward GitHub Bearer token to external hosts (e.g. S3 presigned URLs)
                if (!nextUrl.host.equals(currentUrl.host, ignoreCase = true)) {
                    sendAuth = false
                }
                currentUrl = nextUrl
            } else {
                return conn
            }
        }
        throw IOException("Too many redirects while fetching update")
    }

    companion object {
        const val GITHUB_LATEST_RELEASE_URL =
            "https://api.github.com/repos/Abhishek-Maurya2/FoldLink/releases/latest"
        private const val UPDATES_DIR_NAME = "updates"
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
        private const val PREF_GITHUB_PAT = "github_update_pat"
    }
}
