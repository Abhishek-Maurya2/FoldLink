package com.foldlink.app.update

import org.json.JSONObject

data class GitHubReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val apiAssetUrl: String,
    val sizeBytes: Long,
    val contentType: String
)

data class GitHubRelease(
    val tagName: String,
    val name: String,
    val body: String,
    val htmlUrl: String,
    val publishedAt: String,
    val prerelease: Boolean,
    val draft: Boolean,
    val assets: List<GitHubReleaseAsset>
)

object GitHubReleaseParser {

    private const val PREFERRED_APK_NAME = "app-release.apk"

    fun parseLatestRelease(jsonText: String): GitHubRelease {
        val obj = JSONObject(jsonText)
        val tagName = obj.optString("tag_name", "").trim()
        require(tagName.isNotEmpty()) { "Release JSON missing tag_name" }

        val assetsArray = obj.optJSONArray("assets")
        val assets = buildList {
            if (assetsArray != null) {
                for (i in 0 until assetsArray.length()) {
                    val assetObj = assetsArray.optJSONObject(i) ?: continue
                    val name = assetObj.optString("name", "").trim()
                    val downloadUrl = assetObj.optString("browser_download_url", "").trim()
                    val apiAssetUrl = assetObj.optString("url", "").trim()
                    if (name.isNotEmpty() && (downloadUrl.isNotEmpty() || apiAssetUrl.isNotEmpty())) {
                        add(
                            GitHubReleaseAsset(
                                name = name,
                                downloadUrl = downloadUrl,
                                apiAssetUrl = apiAssetUrl,
                                sizeBytes = assetObj.optLong("size", 0L),
                                contentType = assetObj.optString("content_type", "")
                            )
                        )
                    }
                }
            }
        }

        return GitHubRelease(
            tagName = tagName,
            name = obj.optString("name", "").ifBlank { tagName },
            body = obj.optString("body", ""),
            htmlUrl = obj.optString("html_url", ""),
            publishedAt = obj.optString("published_at", ""),
            prerelease = obj.optBoolean("prerelease", false),
            draft = obj.optBoolean("draft", false),
            assets = assets
        )
    }

    fun selectApkAsset(release: GitHubRelease): GitHubReleaseAsset? {
        return release.assets.firstOrNull { it.name.equals(PREFERRED_APK_NAME, ignoreCase = true) }
            ?: release.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
    }
}
