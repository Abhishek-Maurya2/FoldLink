package com.foldlink.app.update

enum class UpdateStatus {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    DOWNLOADING,
    READY_TO_INSTALL,
    NEEDS_INSTALL_PERMISSION,
    ERROR
}

data class AppUpdateState(
    val status: UpdateStatus = UpdateStatus.IDLE,
    val currentVersion: String = "",
    val latestVersion: String? = null,
    val releaseNotes: String = "",
    val releaseUrl: String = "",
    val apkAssetName: String? = null,
    val apkSizeBytes: Long = 0L,
    val downloadProgressPercent: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val downloadedApkPath: String? = null,
    val errorMessage: String? = null,
    val hasSavedToken: Boolean = false
)
