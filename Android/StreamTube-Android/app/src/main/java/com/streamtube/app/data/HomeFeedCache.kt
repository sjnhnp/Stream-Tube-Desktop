package com.streamtube.app.data

import com.streamtube.app.data.model.ContentItem
import com.streamtube.app.data.model.VideoItem
import com.streamtube.app.data.prefs.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Lightweight disk cache for Android Home's "All" tab so cold start renders the previous
 * session's cards immediately while fresh recommendations load in the background.
 */
object HomeFeedCache {
    private const val FILE_NAME = "home_feed_cache_v1.json"
    private const val CACHE_VERSION = 1
    private const val MAX_ITEMS = 40
    internal const val MAX_AGE_MS = 3L * 24 * 3600 * 1000

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    @Serializable
    private data class CachedVideo(
        val id: String,
        val title: String,
        val channelName: String,
        val channelUrl: String,
        val channelAvatar: String? = null,
        val thumbnail: String = "",
        val durationSec: Long = 0,
        val viewCount: Long = -1,
        val uploadedText: String? = null,
        val uploadedAt: Long? = null,
        val isLive: Boolean = false,
        val isShort: Boolean = false,
        val verified: Boolean = false,
    )

    @Serializable
    private data class Payload(
        val version: Int = CACHE_VERSION,
        val source: String,
        val savedAtMs: Long,
        val items: List<CachedVideo>,
    )

    fun sourceKey(settings: AppSettings, signedIn: Boolean): String =
        "${settings.homeFeed}:${if (signedIn) "acct" else "local"}:${settings.region}:${settings.contentLanguage}"

    suspend fun load(
        cacheDir: File,
        expectedSource: String,
        nowMs: Long = System.currentTimeMillis(),
    ): List<VideoItem> = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(cacheDir, FILE_NAME)
            if (!file.isFile) return@runCatching emptyList()
            val payload = json.decodeFromString<Payload>(file.readText(Charsets.UTF_8))
            if (payload.version != CACHE_VERSION || payload.source != expectedSource) return@runCatching emptyList()
            val age = nowMs - payload.savedAtMs
            if (age < 0L || age > MAX_AGE_MS) return@runCatching emptyList()
            payload.items.map {
                VideoItem(
                    id = it.id,
                    title = it.title,
                    channelName = it.channelName,
                    channelUrl = it.channelUrl,
                    channelAvatar = it.channelAvatar,
                    thumbnail = it.thumbnail,
                    durationSec = it.durationSec,
                    viewCount = it.viewCount,
                    uploadedText = it.uploadedText,
                    uploadedAt = it.uploadedAt,
                    isLive = it.isLive,
                    isShort = it.isShort,
                    verified = it.verified,
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun save(
        cacheDir: File,
        source: String,
        items: List<ContentItem>,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        runCatching {
            val videos = items.filterIsInstance<VideoItem>()
                .take(MAX_ITEMS)
                .map {
                    CachedVideo(
                        id = it.id,
                        title = it.title,
                        channelName = it.channelName,
                        channelUrl = it.channelUrl,
                        channelAvatar = it.channelAvatar,
                        thumbnail = it.thumbnail,
                        durationSec = it.durationSec,
                        viewCount = it.viewCount,
                        uploadedText = it.uploadedText,
                        uploadedAt = it.uploadedAt,
                        isLive = it.isLive,
                        isShort = it.isShort,
                        verified = it.verified,
                    )
                }
            if (videos.isEmpty()) return@runCatching
            cacheDir.mkdirs()
            val text = json.encodeToString(Payload(CACHE_VERSION, source, nowMs, videos))
            val target = File(cacheDir, FILE_NAME)
            val tmp = File(cacheDir, "$FILE_NAME.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    suspend fun clear(cacheDir: File) {
        withContext(Dispatchers.IO) {
            runCatching { File(cacheDir, FILE_NAME).delete() }
        }
    }
}
