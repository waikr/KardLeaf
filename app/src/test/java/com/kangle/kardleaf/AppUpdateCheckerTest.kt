package com.kangle.kardleaf

import org.junit.Assert.assertEquals
import org.junit.Test

class AppUpdateCheckerTest {
    @Test
    fun keepsFormalRelease() {
        val releases = AppUpdateChecker.parseReleases("[${releaseJson("v1.9.0")} ]", "1.8.0")

        assertEquals(listOf("v1.9.0"), releases.map { it.tagName })
    }

    @Test
    fun filtersPrereleaseAndDraft() {
        val response =
            "[${releaseJson("v1.10.0", prerelease = true)},${releaseJson("v1.9.0", draft = true)},${releaseJson("v1.8.5")}]"

        assertEquals(listOf("v1.8.5"), AppUpdateChecker.parseReleases(response, "1.8.0").map { it.tagName })
    }

    @Test
    fun oldVersionReceivesAllNewerReleasesNewestFirst() {
        val response =
            "[${releaseJson("v1.9.0")},${releaseJson("v1.10.0")},${releaseJson("v1.8.5")},${releaseJson("v1.8.0")}]"

        assertEquals(
            listOf("v1.10.0", "v1.9.0", "v1.8.5"),
            AppUpdateChecker.parseReleases(response, "1.8.0").map { it.tagName },
        )
    }

    private fun releaseJson(
        tag: String,
        prerelease: Boolean = false,
        draft: Boolean = false,
    ): String =
        """{"tag_name":"$tag","prerelease":$prerelease,"draft":$draft,"published_at":"2026-09-18T00:00:00Z","body":"## $tag","html_url":"https://github.com/waikr/KardLeaf/releases/tag/$tag","assets":[{"name":"KardLeaf-release.apk","browser_download_url":"https://example.com/$tag.apk"}]}"""
}
