package com.streamtube.app.data.innertube

import com.streamtube.app.data.account.AccountRepository
import com.streamtube.app.data.account.Tracking
import com.streamtube.app.data.innertube.J.get
import com.streamtube.app.data.model.CaptionTrack
import com.streamtube.app.data.model.Chapter
import com.streamtube.app.data.model.ContentItem
import com.streamtube.app.data.model.MediaStream
import com.streamtube.app.data.model.StoryboardSet
import com.streamtube.app.data.model.VideoDetails
import com.streamtube.app.data.model.VideoItem
import com.streamtube.app.data.net.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Authenticated stream extraction mirroring the desktop app (`src/api/streams.rs`):
 *
 * When anonymous NewPipeExtractor hits YouTube's datacenter/proxy bot check
 * ("Sign in to confirm you're not a bot" / `LOGIN_REQUIRED`) or age restriction,
 * this extractor fetches `youtubei/v1/player` using the user's signed-in TV OAuth
 * token (`TVHTML5` client, priority 1) or Google browser session cookies (`WEB`
 * client, fallback), decrypts `signatureCipher` and `n` throttling parameters via
 * NewPipeExtractor's bundled [YoutubeJavaScriptPlayerManager], and enriches watch-page
 * metadata (related videos, channel avatar, chapters, likes) via `youtubei/v1/next`.
 */
internal object AuthenticatedStreamExtractor {
    private const val ORIGIN = "https://www.youtube.com"
    private val JSON_TYPE = "application/json".toMediaType()
    private val CODEC_RE = Regex("""codecs="([^"]+)"""")

    /** True when [e] (or any of its causes) looks like YouTube's proxy/IP bot verification. */
    fun isBotCheckError(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            val name = cur::class.java.simpleName
            val msg = cur.message.orEmpty()
            if (name.contains("ReCaptcha", ignoreCase = true) ||
                msg.contains("not a bot", ignoreCase = true) ||
                msg.contains("confirm you're not a bot", ignoreCase = true) ||
                msg.contains("confirm you\u2019re not a bot", ignoreCase = true) ||
                msg.contains("login_required", ignoreCase = true) ||
                msg.contains("sign in to confirm", ignoreCase = true)
            ) return true
            cur = cur.cause
        }
        return false
    }

    /** True when retrying with the user's signed-in account can resolve [e]. */
    fun shouldFallback(e: Throwable): Boolean {
        if (isBotCheckError(e)) return true
        var cur: Throwable? = e
        while (cur != null) {
            val name = cur::class.java.simpleName
            val msg = cur.message.orEmpty()
            if (name.contains("AgeRestricted", ignoreCase = true) ||
                name.contains("PrivateContent", ignoreCase = true) ||
                name.contains("SignIn", ignoreCase = true) ||
                msg.contains("sign in", ignoreCase = true) ||
                msg.contains("verify your age", ignoreCase = true) ||
                msg.contains("age-restricted", ignoreCase = true)
            ) return true
            cur = cur.cause
        }
        return false
    }

    /**
     * Extracts playable [VideoDetails] using the signed-in TV OAuth token first,
     * falling back to Google browser session cookies if available.
     */
    suspend fun extract(videoId: String, account: AccountRepository): VideoDetails = coroutineScope {
        val tvAuth = account.tvAuth()
        val webAuth = account.webAuth()
        if (tvAuth == null && webAuth == null) {
            throw IOException("Not signed in")
        }

        // Launch watch-page metadata enrichment (`next`) in parallel so it adds zero latency.
        val nextDeferred = async(Dispatchers.IO) {
            withTimeoutOrNull(4_000L) {
                runCatching {
                    val (client, auth) = when {
                        webAuth != null -> InnerTube.Client.WEB to webAuth
                        tvAuth != null -> InnerTube.Client.TV to tvAuth
                        else -> InnerTube.Client.WEB to null
                    }
                    InnerTube.call("next", client, auth) { put("videoId", videoId) }
                }.getOrNull()
            }
        }

        val sts = withContext(Dispatchers.IO) {
            runCatching { YoutubeJavaScriptPlayerManager.getSignatureTimestamp(videoId)?.toLong() }.getOrNull()
        }

        var lastError: Exception? = null
        var playerResponse: JsonElement? = null

        if (tvAuth != null) {
            try {
                val r = fetchTvPlayer(videoId, tvAuth.token, sts)
                ensurePlayable(r, "TV")
                playerResponse = r
            } catch (e: CancellationException) {
                nextDeferred.cancel()
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }

        if (playerResponse == null && webAuth != null) {
            try {
                val r = fetchWebPlayer(videoId, webAuth, sts)
                if (J.bool(J.at(r, "/responseContext/mainAppWebResponseContext/loggedOut")) == true) {
                    throw IOException("Google browser session expired")
                }
                ensurePlayable(r, "WEB")
                playerResponse = r
            } catch (e: CancellationException) {
                nextDeferred.cancel()
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }

        val r = playerResponse ?: run {
            nextDeferred.cancel()
            throw lastError ?: IOException("Signed-in playback failed")
        }

        val details = withContext(Dispatchers.IO) {
            buildVideoDetails(
                videoId = videoId,
                player = r,
                next = nextDeferred.await(),
                unlockUrl = { f -> unlockFormatUrl(videoId, f) },
            )
        }
        val hasPlayable = details.hlsUrl != null ||
            details.dashUrl != null ||
            (details.audioStreams.any { it.hasIndex } && details.videoStreams.any { it.hasIndex }) ||
            details.muxedStreams.isNotEmpty()
        if (!hasPlayable) {
            throw IOException("Signed-in player returned no playable formats")
        }
        details
    }

    private fun ensurePlayable(r: JsonElement, label: String) {
        val status = J.s(r, "/playabilityStatus/status").orEmpty()
        if (status == "OK") return
        val reason = J.s(r, "/playabilityStatus/reason")
            ?: J.optText(J.at(r, "/playabilityStatus/errorScreen/playerErrorMessageRenderer/reason"))
            ?: status.ifBlank { "UNPLAYABLE" }
        throw IOException("$label: $reason ($status)")
    }

    private suspend fun fetchTvPlayer(videoId: String, token: String, sts: Long?): JsonElement =
        withContext(Dispatchers.IO) {
            val gl = InnerTube.resolveRegion(InnerTube.region, "")
            val body = buildJsonObject {
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                putJsonObject("context") {
                    putJsonObject("client") {
                        put("clientName", "TVHTML5")
                        put("clientVersion", Tracking.TV5_VERSION)
                        put("deviceMake", "Samsung")
                        put("deviceModel", "UKS9800")
                        put("osName", "Tizen")
                        put("osVersion", "2.4.0")
                        put("userAgent", Tracking.TV5_UA)
                        put("hl", InnerTube.language)
                        put("gl", gl)
                    }
                }
                if (sts != null) {
                    putJsonObject("playbackContext") {
                        putJsonObject("contentPlaybackContext") {
                            put("signatureTimestamp", sts)
                        }
                    }
                }
            }
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                .post(body.toString().toRequestBody(JSON_TYPE))
                .header("User-Agent", Tracking.TV5_UA)
                .header("Authorization", "Bearer $token")
                .header("X-YouTube-Client-Name", "7")
                .header("X-YouTube-Client-Version", Tracking.TV5_VERSION)
                .header("Origin", ORIGIN)
                .build()
            Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("TV player answered HTTP ${resp.code}")
                InnerTube.parse(resp.body.string())
            }
        }

    private suspend fun fetchWebPlayer(videoId: String, auth: InnerTubeAuth.Cookies, sts: Long?): JsonElement =
        InnerTube.call("player", InnerTube.Client.WEB, auth) {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            if (sts != null) {
                putJsonObject("playbackContext") {
                    putJsonObject("contentPlaybackContext") {
                        put("signatureTimestamp", sts)
                        put("html5Preference", "HTML5_PREF_WANTS")
                    }
                }
            }
        }

    private fun unlockFormatUrl(videoId: String, format: JsonElement): String? {
        val rawUrl = J.str(format["url"])?.takeIf { it.isNotBlank() }
        val signedUrl = if (rawUrl != null) {
            rawUrl
        } else {
            val cipher = J.str(format["signatureCipher"]) ?: J.str(format["cipher"]) ?: return null
            val parts = parseQueryParams(cipher)
            val baseUrl = parts["url"]?.takeIf { it.isNotBlank() } ?: return null
            val s = parts["s"]?.takeIf { it.isNotBlank() } ?: return null
            val sp = parts["sp"]?.takeIf { it.isNotBlank() } ?: "signature"
            val deciphered = runCatching {
                YoutubeJavaScriptPlayerManager.deobfuscateSignature(videoId, s)
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
            val sep = if ('?' in baseUrl) '&' else '?'
            "$baseUrl$sep${URLEncoder.encode(sp, "UTF-8")}=${URLEncoder.encode(deciphered, "UTF-8")}"
        }
        return runCatching {
            YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated(videoId, signedUrl)
        }.getOrDefault(signedUrl)
    }

    internal fun parseQueryParams(query: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault(pair.substring(0, idx))
            val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault(pair.substring(idx + 1))
            out[k] = v
        }
        return out
    }

    internal fun parseMimeAndCodec(rawMime: String): Pair<String, String> {
        val mime = rawMime.substringBefore(';').trim().lowercase()
        val codec = CODEC_RE.find(rawMime)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        return mime to codec
    }

    internal fun parseFormat(format: JsonElement, resolvedUrl: String): Pair<Boolean, MediaStream>? {
        if (resolvedUrl.isBlank()) return null
        if (format["drmFamilies"] != null) return null
        val itag = J.long(format["itag"])?.toInt() ?: return null
        val rawMime = J.str(format["mimeType"]) ?: return null
        val (mimeType, codec) = parseMimeAndCodec(rawMime)
        val isAudio = mimeType.startsWith("audio/")
        val isVideo = mimeType.startsWith("video/")
        if (!isAudio && !isVideo) return null

        val width = J.long(format["width"])?.toInt() ?: 0
        val height = J.long(format["height"])?.toInt() ?: 0
        val fps = J.long(format["fps"])?.toInt() ?: 0
        val bitrate = J.long(format["bitrate"])?.toInt() ?: J.long(format["averageBitrate"])?.toInt() ?: 0
        val qualityLabel = J.str(format["qualityLabel"]).orEmpty().ifBlank { if (height > 0) "${height}p" else "" }
        val contentLength = J.long(format["contentLength"]) ?: -1L
        val initStart = J.long(J.at(format, "/initRange/start"))?.toInt() ?: -1
        val initEnd = J.long(J.at(format, "/initRange/end"))?.toInt() ?: -1
        val indexStart = J.long(J.at(format, "/indexRange/start"))?.toInt() ?: -1
        val indexEnd = J.long(J.at(format, "/indexRange/end"))?.toInt() ?: -1

        val audioTrack = format["audioTrack"]
        val audioTrackId = J.str(audioTrack["id"])
        val audioTrackName = J.str(audioTrack["displayName"])
        val audioIsDefault = J.bool(audioTrack["audioIsDefault"]) == true
        val isDescriptive = audioTrackId?.endsWith(".2") == true ||
            audioTrackName?.contains("descriptive", ignoreCase = true) == true
        val isOriginal = when {
            isDescriptive -> false
            audioTrackId == null -> true
            audioTrackId.endsWith(".4") -> true
            audioTrackName?.contains("original", ignoreCase = true) == true -> true
            audioTrackName?.contains("dubbed", ignoreCase = true) == true -> false
            else -> audioIsDefault
        }
        val language = audioTrackId?.substringBefore('.')?.takeIf { it.isNotBlank() }

        val stream = MediaStream(
            url = resolvedUrl,
            itag = itag,
            mimeType = mimeType,
            codec = codec,
            bitrate = bitrate,
            width = width,
            height = height,
            fps = fps,
            qualityLabel = qualityLabel,
            contentLength = contentLength,
            initStart = initStart,
            initEnd = initEnd,
            indexStart = indexStart,
            indexEnd = indexEnd,
            audioSampleRate = J.long(format["audioSampleRate"])?.toInt() ?: 48000,
            audioChannels = J.long(format["audioChannels"])?.toInt()?.takeIf { it > 0 } ?: 2,
            audioTrackId = audioTrackId,
            audioTrackName = audioTrackName,
            isOriginalAudio = isOriginal,
            isDescriptiveAudio = isDescriptive,
            language = language,
        )
        return isAudio to stream
    }

    internal fun parseStoryboards(spec: String?, durationSec: Long): List<StoryboardSet> {
        if (spec.isNullOrBlank()) return emptyList()
        val parts = spec.split('|')
        if (parts.size < 2) return emptyList()
        val baseUrl = parts[0]
        val out = ArrayList<StoryboardSet>()
        for (level in 1 until parts.size) {
            val fields = parts[level].split('#')
            if (fields.size < 8) continue
            val width = fields[0].toIntOrNull() ?: continue
            val height = fields[1].toIntOrNull() ?: continue
            val totalCount = fields[2].toIntOrNull() ?: continue
            val cols = fields[3].toIntOrNull()?.takeIf { it > 0 } ?: continue
            val rows = fields[4].toIntOrNull()?.takeIf { it > 0 } ?: continue
            val rawInterval = fields[5].toIntOrNull() ?: 0
            val durationPerFrameMs = when {
                rawInterval > 0 -> rawInterval
                durationSec > 0 && totalCount > 0 -> ((durationSec * 1000L) / totalCount).toInt().coerceAtLeast(1000)
                else -> 2000
            }
            val nameTemplate = fields[6]
            val sigh = fields[7]
            val perPage = cols * rows
            val pageCount = ((totalCount + perPage - 1) / perPage).coerceIn(1, 200)
            val levelIdx = level - 1
            val urls = (0 until pageCount).map { page ->
                val sheetName = nameTemplate.replace("\$M", page.toString())
                val replaced = baseUrl
                    .replace("\$L", levelIdx.toString())
                    .replace("\$N", sheetName)
                val sep = if ('?' in replaced) '&' else '?'
                "${replaced}${sep}sigh=$sigh"
            }
            out.add(
                StoryboardSet(
                    urls = urls,
                    frameWidth = width,
                    frameHeight = height,
                    totalCount = totalCount,
                    durationPerFrameMs = durationPerFrameMs,
                    framesPerPageX = cols,
                    framesPerPageY = rows,
                )
            )
        }
        return out
    }

    internal fun buildVideoDetails(
        videoId: String,
        player: JsonElement,
        next: JsonObject?,
        unlockUrl: (JsonElement) -> String?,
    ): VideoDetails {
        val vd = player["videoDetails"]
        val sd = player["streamingData"]
        val mf = J.at(player, "/microformat/playerMicroformatRenderer")

        val videoStreams = ArrayList<MediaStream>()
        val audioStreams = ArrayList<MediaStream>()
        for (f in J.arr(sd["adaptiveFormats"])) {
            val u = unlockUrl(f) ?: continue
            val (isAudio, stream) = parseFormat(f, u) ?: continue
            if (isAudio) audioStreams.add(stream) else videoStreams.add(stream)
        }
        val muxedStreams = ArrayList<MediaStream>()
        for (f in J.arr(sd["formats"])) {
            val u = unlockUrl(f) ?: continue
            val (_, stream) = parseFormat(f, u) ?: continue
            muxedStreams.add(stream)
        }

        val captions = J.arr(J.at(player, "/captions/playerCaptionsTracklistRenderer/captionTracks"))
            .mapNotNull { t ->
                val raw = J.str(t["baseUrl"])?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val clean = raw.replace("&fmt=srv3", "").replace("&fmt=json3", "")
                val sep = if ('?' in clean) '&' else '?'
                val vttUrl = if ("fmt=" in clean) clean else "$clean${sep}fmt=vtt"
                val lang = J.str(t["languageCode"]) ?: "und"
                val label = J.optText(t["name"]) ?: lang
                val auto = J.str(t["kind"]) == "asr"
                CaptionTrack(vttUrl, lang, label, auto, "text/vtt")
            }
            .distinctBy { it.language + it.autoGenerated }

        val durationSec = J.long(vd["lengthSeconds"]) ?: 0L
        val storyboards = parseStoryboards(J.s(player, "/storyboards/playerStoryboardSpecRenderer/spec"), durationSec)

        val channelId = J.str(vd["channelId"]).orEmpty()
        val channelUrl = if (channelId.isNotEmpty()) Items.channelUrl(channelId) else ""
        val isLive = J.bool(vd["isLive"]) == true || (J.bool(vd["isLiveContent"]) == true && durationSec == 0L)
        val tags = J.arr(vd["keywords"]).mapNotNull { J.str(it) }
        val category = J.str(mf["category"])?.takeIf { it.isNotBlank() }
        val publishDate = J.str(mf["publishDate"]) ?: J.str(mf["uploadDate"])

        val owner = J.find(next, "videoOwnerRenderer")
        val primary = J.find(next, "videoPrimaryInfoRenderer")
        val channelAvatar = J.bestThumb(owner["thumbnail"])
        val subscribers = J.parseCount(J.optText(owner["subscriberCountText"]))
        val verified = owner["badges"]?.toString().orEmpty().contains("VERIFIED")
        val uploadedText = J.optText(primary["dateText"]) ?: J.optText(primary["relativeDateText"]) ?: publishDate
        val uploadedAt = J.parseRelativeTime(J.optText(primary["relativeDateText"]) ?: uploadedText)
        val likeText = J.s(next, "/contents/twoColumnWatchNextResults/results/results/contents/0/videoPrimaryInfoRenderer/videoActions/menuRenderer/topLevelButtons/0/segmentedLikeDislikeButtonViewModel/likeButtonViewModel/likeButtonViewModel/toggleButtonViewModel/toggleButtonViewModel/defaultButtonViewModel/buttonViewModel/title")
            ?: J.find(primary, "likeButtonViewModel")?.let { J.optText(it["title"]) }
            ?: J.find(primary, "segmentedLikeDislikeButtonRenderer")?.let { J.optText(J.find(it, "defaultText")) }
        val likeCount = J.parseCount(likeText)

        val chapters = J.findAll(next, "macroMarkersListItemRenderer").mapNotNull { m ->
            val title = J.optText(m["title"]) ?: return@mapNotNull null
            val startSec = J.parseDuration(J.optText(m["timeDescription"])) ?: return@mapNotNull null
            Chapter(title, startSec, J.bestThumb(m["thumbnail"]))
        }.distinctBy { it.startSec }

        val related: List<ContentItem> = if (next != null) {
            Items.collect(next).items.filterNot { it is VideoItem && it.id == videoId }
        } else {
            emptyList()
        }

        val hlsUrl = J.str(sd["hlsManifestUrl"])?.takeIf { it.isNotBlank() }
        val dashUrl = J.str(sd["dashManifestUrl"])?.takeIf { it.isNotBlank() }

        return VideoDetails(
            id = videoId,
            title = J.str(vd["title"]).orEmpty().ifBlank { videoId },
            description = J.str(vd["shortDescription"]).orEmpty(),
            descriptionIsHtml = false,
            channelName = J.str(vd["author"]).orEmpty(),
            channelUrl = channelUrl,
            channelAvatar = channelAvatar,
            channelSubscribers = subscribers,
            channelVerified = verified,
            viewCount = J.long(vd["viewCount"]) ?: -1L,
            likeCount = likeCount,
            uploadedText = uploadedText,
            uploadedAt = uploadedAt,
            durationSec = durationSec,
            thumbnail = J.bestThumb(vd["thumbnail"]) ?: VideoItem.thumbnailFor(videoId),
            isLive = isLive,
            isShort = false,
            hlsUrl = hlsUrl,
            dashUrl = dashUrl,
            videoStreams = videoStreams,
            audioStreams = audioStreams,
            muxedStreams = muxedStreams,
            chapters = chapters,
            captions = captions,
            storyboards = storyboards,
            related = related,
            tags = tags,
            category = category,
            license = null,
            ageLimit = 0,
        )
    }
}
