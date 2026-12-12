package com.foldlink.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GitHubReleaseParserTest {

    @Test
    fun `parses latest release json and prefers app-release apk`() {
        val json = """
            {
              "tag_name": "v5.4.0",
              "name": "FoldLink v5.4.0",
              "body": "Bug fixes and in-app updater.",
              "html_url": "https://github.com/Abhishek-Maurya2/FoldLink/releases/tag/v5.4.0",
              "published_at": "2026-12-12T10:00:00Z",
              "prerelease": false,
              "draft": false,
              "assets": [
                {
                  "name": "FoldLink-companion-debug.apk",
                  "url": "https://api.github.com/repos/Abhishek-Maurya2/FoldLink/releases/assets/101",
                  "browser_download_url": "https://github.com/Abhishek-Maurya2/FoldLink/releases/download/v5.4.0/FoldLink-companion-debug.apk",
                  "size": 123456,
                  "content_type": "application/vnd.android.package-archive"
                },
                {
                  "name": "app-release.apk",
                  "url": "https://api.github.com/repos/Abhishek-Maurya2/FoldLink/releases/assets/102",
                  "browser_download_url": "https://github.com/Abhishek-Maurya2/FoldLink/releases/download/v5.4.0/app-release.apk",
                  "size": 9876543,
                  "content_type": "application/vnd.android.package-archive"
                }
              ]
            }
        """.trimIndent()

        val release = GitHubReleaseParser.parseLatestRelease(json)
        assertEquals("v5.4.0", release.tagName)
        assertEquals("FoldLink v5.4.0", release.name)
        assertEquals(2, release.assets.size)

        val selected = GitHubReleaseParser.selectApkAsset(release)
        assertNotNull(selected)
        assertEquals("app-release.apk", selected!!.name)
        assertEquals(9876543L, selected.sizeBytes)
        assertEquals(
            "https://api.github.com/repos/Abhishek-Maurya2/FoldLink/releases/assets/102",
            selected.apiAssetUrl
        )
    }

    @Test
    fun `falls back to first apk asset when app-release apk is absent`() {
        val json = """
            {
              "tag_name": "v5.4.1",
              "assets": [
                {
                  "name": "checksums.txt",
                  "browser_download_url": "https://example.com/checksums.txt",
                  "size": 128
                },
                {
                  "name": "foldlink-v5.4.1.apk",
                  "browser_download_url": "https://example.com/foldlink-v5.4.1.apk",
                  "size": 5550000
                }
              ]
            }
        """.trimIndent()

        val release = GitHubReleaseParser.parseLatestRelease(json)
        val selected = GitHubReleaseParser.selectApkAsset(release)
        assertNotNull(selected)
        assertEquals("foldlink-v5.4.1.apk", selected!!.name)
    }

    @Test
    fun `returns null when no apk asset is attached`() {
        val json = """
            {
              "tag_name": "v5.4.2",
              "assets": [
                {
                  "name": "source.tar.gz",
                  "browser_download_url": "https://example.com/source.tar.gz",
                  "size": 1000
                }
              ]
            }
        """.trimIndent()

        val release = GitHubReleaseParser.parseLatestRelease(json)
        assertNull(GitHubReleaseParser.selectApkAsset(release))
    }
}
