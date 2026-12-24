package com.streamtube.app

import com.streamtube.app.data.update.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {
    @Test
    fun extractsVersionFromApkName() {
        assertEquals("1.0", AppUpdater.extractApkVersion("StreamTube-Android-1.0.apk"))
        assertEquals("1.10", AppUpdater.extractApkVersion("StreamTube-Android-1.10.apk"))
        assertEquals("1.0.0", AppUpdater.extractApkVersion("StreamTube-Android-1.0.0.apk"))
        assertEquals("1.2.3-beta.1", AppUpdater.extractApkVersion("StreamTube-Android-1.2.3-beta.1.apk"))
        assertEquals(null, AppUpdater.extractApkVersion("StreamTube-Android.apk"))
    }

    @Test
    fun releaseNotesReadAsPlainText() {
        val notes = "## Stream Tube for Android 1.2.4\n\nDownload **StreamTube-Android-1.2.4.apk** below.\n\n### Fixed\n- **Captions** work (`vtt`, [#659](https://example.com)).\n"
        assertEquals("Fixed\n• Captions work (vtt, #659).", AppUpdater.plainNotes(notes))
    }

    @Test
    fun comparesVersionsProperly() {
        assertTrue(AppUpdater.isNewer("1.1", "1.0"))
        assertTrue(AppUpdater.isNewer("1.10", "1.9"))
        assertTrue(AppUpdater.isNewer("2.0", "1.9"))
        assertTrue(AppUpdater.isNewer("1.0.1", "1.0.0"))
        assertTrue(AppUpdater.isNewer("v1.1.0", "1.0.0"))
        assertTrue(AppUpdater.isNewer("1.0.0", "1.0.0-beta.1"))
        assertFalse(AppUpdater.isNewer("1.0", "1.0"))
        assertFalse(AppUpdater.isNewer("1.0.0", "1.0.0"))
        assertFalse(AppUpdater.isNewer("1.0.0-alpha", "1.0.0"))
    }

    @Test
    fun formatsUnifiedReleaseNotesForDialog() {
        val raw = """
            # Stream Tube 1.0.11

            ## Download

            - **Windows x64**: **`StreamTube-1.0.11-windows-x64-setup.exe`**
            - **Android**: **`StreamTube-Android-1.11.apk`**

            <details>
            <summary>更新内容（自 win-v1.0.10 以来，共 2 条提交，点击展开）</summary>

            - **feat: unified release** (`abc1234`)

            </details>
        """.trimIndent()
        val formatted = AppUpdater.formatNotesForDialog(raw)
        assertFalse(formatted.contains("## Download"))
        assertFalse(formatted.contains("<details>"))
        assertFalse(formatted.contains("<summary>"))
        assertFalse(formatted.contains("windows-x64-setup.exe"))
        assertTrue(formatted.contains("更新内容（自 win-v1.0.10 以来"))
        assertTrue(formatted.contains("feat: unified release"))
    }

    @Test
    fun parsesGitHubWebFallbackAtomAssetsAndChecksums() {
        val atom = """
            <feed><entry><link href="https://github.com/sjnhnp/Stream-Tube-Desktop/releases/tag/v1.0.11"/></entry>
            <entry><link href="https://github.com/sjnhnp/Stream-Tube-Desktop/releases/tag/win-v1.0.10"/></entry>
            <entry><link href="https://github.com/sjnhnp/Stream-Tube-Desktop/releases/tag/v1.0.11"/></entry></feed>
        """.trimIndent()
        assertEquals(listOf("v1.0.11", "win-v1.0.10"), AppUpdater.parseAtomTags(atom))

        val html = """
            <a href="/sjnhnp/Stream-Tube-Desktop/releases/download/v1.0.11/SHA256SUMS.txt">SHA256SUMS.txt</a>
            <a href="/sjnhnp/Stream-Tube-Desktop/releases/download/v1.0.11/StreamTube-1.0.11-windows-x64-setup.exe">win</a>
            <a href="/sjnhnp/Stream-Tube-Desktop/releases/download/v1.0.11/StreamTube-Android-1.11.apk">apk</a>
            <a href="/other/repo/releases/download/v1.0.11/evil.apk">evil</a>
        """.trimIndent()
        assertEquals(
            listOf("SHA256SUMS.txt", "StreamTube-1.0.11-windows-x64-setup.exe", "StreamTube-Android-1.11.apk"),
            AppUpdater.parseExpandedAssetNames(html, "sjnhnp/Stream-Tube-Desktop", "v1.0.11"),
        )

        val hash = "a".repeat(64)
        val sums = "$hash  StreamTube-Android-1.11.apk\n${"b".repeat(64)} *StreamTube-1.0.11-windows-x64-setup.exe\n"
        assertEquals(hash, AppUpdater.parseSha256FromSums(sums, "StreamTube-Android-1.11.apk"))
        assertEquals("b".repeat(64), AppUpdater.parseSha256FromSums(sums, "StreamTube-1.0.11-windows-x64-setup.exe"))
        assertEquals(null, AppUpdater.parseSha256FromSums(sums, "missing.apk"))
    }
}
