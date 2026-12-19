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
 * Fallback stream extraction mirroring the desktop app (`src/api/streams.rs`):
 *
 * When NewPipeExtractor's default `visionOS` client fails (bot check, YouTube Kids,
 * age restriction, or transient client refusal), tries proven direct-URL InnerTube
 * clients (`ANDROID_VR` -> `IOS` -> `ANDROID`, none of which require `signatureCipher`
 * or `n` JS solving), and then authenticated `TVHTML5` / `WEB` only when JS challenge
 * solving succeeds AND a `Range: bytes=0-0` probe confirms HTTP 200/206.
 *
 * Never returns undecoded `n=` URLs or unverified broken streams to ExoPlayer.
 */
internal object AuthenticatedStreamExtractor {
    private const val ORIGIN = "https://www.youtube.com"
    private const val ANDROID_VR_VERSION = "1.65.10"
    private const val ANDROID_VR_UA =
        "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
    private const val IOS_VERSION = "20.10.4"
    private const val IOS_UA = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
    private const val ANDROID_VERSION = "20.10.38"
    private const val ANDROID_UA = "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip"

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

    /** True when trying alternate InnerTube clients / signed-in session can resolve [e]. */
    fun shouldFallback(e: Throwable, signedIn: Boolean = false): Boolean {
        if (isNonRecoverableError(e, signedIn)) return false
        if (isBotCheckError(e)) return true
        var cur: Throwable? = e
        while (cur != null) {
            val name = cur::class.java.simpleName
            val msg = cur.message.orEmpty()
            if (name.contains("AgeRestricted", ignoreCase = true) ||
                name.contains("SignIn", ignoreCase = true) ||
                name.contains("ContentNotAvailable", ignoreCase = true) ||
                (signedIn && name.contains("PrivateContent", ignoreCase = true)) ||
                msg.contains("sign in", ignoreCase = true) ||
                msg.contains("verify your age", ignoreCase = true) ||
                msg.contains("age-restricted", ignoreCase = true) ||
                msg.contains("UNPLAYABLE", ignoreCase = true)
            ) return true
            cur = cur.cause
        }
        return false
    }

    private fun isNonRecoverableError(e: Throwable, signedIn: Boolean): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            val name = cur::class.java.simpleName
            val msg = cur.message.orEmpty()
            if (name.contains("Geographic", ignoreCase = true) ||
                name.contains("AccountTerminated", ignoreCase = true) ||
                name.contains("PaidContent", ignoreCase = true) ||
                (!signedIn && name.contains("PrivateContent", ignoreCase = true)) ||
                msg.contains("LIVE_STREAM_OFFLINE", ignoreCase = true) ||
                msg.contains("will begin in", ignoreCase = true) ||
                msg.contains("Premieres in", ignoreCase = true) ||
                msg.contains("available in your country", ignoreCase = true) ||
                msg.contains("members-only", ignoreCase = true)
            ) return true
            cur = cur.cause
        }
        return false
    }

    /**
     * Tries direct-URL mobile/VR clients first (`ANDROID_VR` -> `IOS` -> `ANDROID`), then
     * authenticated `TVHTML5` / `WEB` if signed in. Every candidate is verified with a fast
     * `Range: bytes=0-0` HTTP 200/206 probe so broken/throttled URLs never reach ExoPlayer.
     */
    suspend fun extract(videoId: String, account: AccountRepository?): VideoDetails = coroutineScope {
        val tvAuth = account?.tvAuth()
        val webAuth = account?.webAuth()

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

        val candidates: List<Pair<String, suspend () -> Pair<JsonElement, Boolean>>> = buildList {
            add("ANDROID_VR" to { fetchAndroidVrPlayer(videoId) to false })
            add("IOS" to { fetchIosPlayer(videoId) to false })
            add("ANDROID" to { fetchAndroidPlayer(videoId) to false })
            if (tvAuth != null) {
                add("TV" to {
                    val sts = withContext(Dispatchers.IO) {
                        runCatching { YoutubeJavaScriptPlayerManager.getSignatureTimestamp(videoId)?.toLong() }.getOrNull()
                    }
                    fetchTvPlayer(videoId, tvAuth.token, sts) to true
                })
            }
            if (webAuth != null) {
                add("WEB" to {
                    val sts = withContext(Dispatchers.IO) {
                        runCatching { YoutubeJavaScriptPlayerManager.getSignatureTimestamp(videoId)?.toLong() }.getOrNull()
                    }
                    val r = fetchWebPlayer(videoId, webAuth, sts)
                    if (J.bool(J.at(r, "/responseContext/mainAppWebResponseContext/loggedOut")) == true) {
                        throw IOException("Google browser session expired")
                    }
                    r to true
                })
            }
        }

        var lastError: Exception? = null
        for ((label, fetch) in candidates) {
            try {
                val (r, needsJsUnlock) = fetch()
                ensurePlayable(r, label)
                val details = withContext(Dispatchers.IO) {
                    buildVideoDetails(
                        videoId = videoId,
                        player = r,
                        next = nextDeferred.await(),
                        unlockUrl = { f ->
                            if (needsJsUnlock) unlockFormatUrlStrict(videoId, f)
                            else J.str(f["url"])?.takeIf { it.isNotBlank() && !hasNParam(it) }
                        },
                    )
                }
                val probeUrl = pickProbeUrl(details) ?: throw IOException("$label returned no playable formats")
                if (!probePlayableUrl(probeUrl)) {
                    throw IOException("$label stream URL failed HTTP probe")
                }
                return@coroutineScope details
            } catch (e: CancellationException) {
                nextDeferred.cancel()
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }

        nextDeferred.cancel()
        throw lastError ?: IOException("All fallback stream clients failed")
    }

    private fun pickProbeUrl(d: VideoDetails): String? {
        if (d.isLive) return d.hlsUrl ?: d.dashUrl
        val hasDash = d.audioStreams.any { it.hasIndex } && d.videoStreams.any { it.hasIndex }
        if (hasDash) return d.videoStreams.first { it.hasIndex }.url
        return d.muxedStreams.firstOrNull()?.url ?: d.hlsUrl ?: d.dashUrl
    }

    private suspend fun probePlayableUrl(url: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", Http.BROWSER_UA)
                .header("Range", "bytes=0-0")
                .build()
            Http.mediaClient.newCall(req).execute().use { resp ->
                resp.code == 200 || resp.code == 206
            }
        }.getOrDefault(false)
    }

    private fun ensurePlayable(r: JsonElement, label: String) {
        val status = J.s(r, "/playabilityStatus/status").orEmpty()
        if (status == "OK") return
        val reason = J.s(r, "/playabilityStatus/reason")
            ?: J.optText(J.at(r, "/playabilityStatus/errorScreen/playerErrorMessageRenderer/reason"))
            ?: status.ifBlank { "UNPLAYABLE" }
        throw IOException("$label: $reason ($status)")
    }

    private suspend fun fetchAndroidVrPlayer(videoId: String): JsonElement = withContext(Dispatchers.IO) {
        val gl = InnerTube.resolveRegion(InnerTube.region, "")
        val body = buildJsonObject {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "ANDROID_VR")
                    put("clientVersion", ANDROID_VR_VERSION)
                    put("deviceMake", "Oculus")
                    put("deviceModel", "Quest 3")
                    put("osName", "Android")
                    put("osVersion", "12L")
                    put("androidSdkVersion", 32)
                    put("hl", InnerTube.language)
                    put("gl", gl)
                }
            }
        }
        postPlayer(body, ANDROID_VR_UA, "28", ANDROID_VR_VERSION)
    }

    private suspend fun fetchIosPlayer(videoId: String): JsonElement = withContext(Dispatchers.IO) {
        val gl = InnerTube.resolveRegion(InnerTube.region, "")
        val body = buildJsonObject {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "IOS")
                    put("clientVersion", IOS_VERSION)
                    put("deviceMake", "Apple")
                    put("deviceModel", "iPhone16,2")
                    put("osName", "iOS")
                    put("osVersion", "18.3.2.22D82")
                    put("hl", InnerTube.language)
                    put("gl", gl)
                }
            }
        }
        postPlayer(body, IOS_UA, "5", IOS_VERSION)
    }

    private suspend fun fetchAndroidPlayer(videoId: String): JsonElement = withContext(Dispatchers.IO) {
        val gl = InnerTube.resolveRegion(InnerTube.region, "")
        val body = buildJsonObject {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "ANDROID")
                    put("clientVersion", ANDROID_VERSION)
                    put("osName", "Android")
                    put("osVersion", "14")
                    put("androidSdkVersion", 34)
                    put("hl", InnerTube.language)
                    put("gl", gl)
                }
            }
        }
        postPlayer(body, ANDROID_UA, "3", ANDROID_VERSION)
    }

    private suspend fun postPlayer(
        body: JsonObject,
        userAgent: String,
        clientId: String,
        clientVersion: String,
        bearerToken: String? = null,
    ): JsonElement = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .post(body.toString().toRequestBody(JSON_TYPE))
            .header("User-Agent", userAgent)
            .header("X-YouTube-Client-Name", clientId)
            .header("X-YouTube-Client-Version", clientVersion)
            .header("Origin", ORIGIN)
            .apply { if (bearerToken != null) header("Authorization", "Bearer $bearerToken") }
            .build()
        Http.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("player($clientId) answered HTTP ${resp.code}")
            InnerTube.parse(resp.body.string())
        }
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
            postPlayer(body, Tracking.TV5_UA, "7", Tracking.TV5_VERSION, bearerToken = token)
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

    internal fun hasNParam(url: String): Boolean = url.contains("&n=") || url.contains("?n=")

    /**
     * Strictly unlocks `signatureCipher` and `n` throttling parameters.
     * Unlike a lenient fallback, if a URL contains an `n=` parameter and JS deobfuscation
     * fails, this returns `null` rather than handing a 403/throttled URL to ExoPlayer.
     */
    private fun unlockFormatUrlStrict(videoId: String, format: JsonElement): String? {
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
        if (!hasNParam(signedUrl)) return signedUrl
        return runCatching {
            YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated(videoId, signedUrl)
        }.getOrNull()?.takeIf { it.isNotBlank() && it != signedUrl }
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
        val resolvedTitle = J.str(vd["title"])?.takeIf { it.isNotBlank() }
            ?: J.optText(primary["title"])
            ?: J.optText(mf["title"])
            ?: videoId
        val resolvedAuthor = J.str(vd["author"])?.takeIf { it.isNotBlank() }
            ?: J.optText(owner["title"])
            ?: J.str(mf["ownerChannelName"]).orEmpty()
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
            title = resolvedTitle,
            description = J.str(vd["shortDescription"]).orEmpty(),
            descriptionIsHtml = false,
            channelName = resolvedAuthor,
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
