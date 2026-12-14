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
}
