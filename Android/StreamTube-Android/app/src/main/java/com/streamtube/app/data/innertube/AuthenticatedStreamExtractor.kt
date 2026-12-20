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
import kotlinx.coroutines.delay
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
import java.io.IOException
import java.net.URLDecoder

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
    private const val VISION_VERSION = "1.02"
    private const val VISION_UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"
    private const val ANDROID_VR_VERSION = "1.65.10"
    private const val ANDROID_VR_UA =
        "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
    private const val IOS_VERSION = "20.10.4"
    private const val IOS_UA = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
    private const val ANDROID_VERSION = "20.10.38"
    private const val ANDROID_UA = "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip"

    private const val VISITOR_TTL_MS = 6 * 3600_000L
    @Volatile private var cachedVisitor: Pair<String, Long>? = null

    /** Thrown when an authenticated client answers OK for a live stream without an HLS/DASH manifest. */
    class LiveManifestMissingException(message: String) : IOException(message)

    private val JSON_TYPE = "application/json".toMediaType()
    private val CODEC_RE = Regex("""codecs="([^"]+)"""")
    private val PATH_N_RE = Regex("""/n/([^/]+)""")
    // Only match encrypted `/s/<cipher>` segments; `/sig/` and `/signature/` are already valid signatures.
    private val PATH_SIG_RE = Regex("""/s/([^/]+)""")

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

    /** True when [e] (or any of its causes) looks like an age-restriction error. */
    fun isAgeRestrictedError(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            val name = cur::class.java.simpleName
            val msg = cur.message.orEmpty()
            if (name.contains("AgeRestricted", ignoreCase = true) ||
                msg.contains("verify your age", ignoreCase = true) ||
                msg.contains("age-restricted", ignoreCase = true)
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
     * Fallback stream extraction:
     * - Always fetches watch-page metadata + recommendations via `WEB /next` (never `TV /next`,
     *   which omits `videoPrimaryInfoRenderer`, `videoOwnerRenderer`, and `twoColumnWatchNextResults`).
     * - Probes playable URLs in parallel with `WEB /next` so metadata fetching never stalls playback.
     * - When [preferAuthenticated] is true and a TV sign-in is active, races `ANDROID_VR` (instant
     *   0ms HTTP 206 if not bot-checked on this proxy) concurrently against signed-in `TVHTML5`
     *   (V8 EJS solver + HTTP 206 warmup probe), then falls through to `IOS` / `ANDROID` / `WEB`.
     * - Every candidate is verified with a `Range: bytes=0-0` HTTP 200/206 probe so broken/throttled
     *   URLs never reach ExoPlayer.
     */
    suspend fun extract(
        videoId: String,
        account: AccountRepository?,
        preferAuthenticated: Boolean = false,
    ): VideoDetails = coroutineScope {
        val tvAuth = account?.tvAuth()
        val webAuth = account?.webAuth()

        // Always use WEB client for `/next` (with web cookies if signed in via browser, else
        // anonymous WEB). `TV /next` uses TV-only renderers that lack title/owner/related lockups.
        val nextDeferred = async(Dispatchers.IO) {
            withTimeoutOrNull(8_000L) {
                runCatching {
                    InnerTube.call("next", InnerTube.Client.WEB, webAuth) { put("videoId", videoId) }
                }.getOrNull()
            }
        }

        // Cached TV player script shared if both TV and WEB are attempted.
        var cachedTvScript: WebViewJsChallengeSolver.TvPlayerScript? = null
        suspend fun playerScript(): WebViewJsChallengeSolver.TvPlayerScript =
            cachedTvScript ?: WebViewJsChallengeSolver.fetchTvPlayerScript().also { cachedTvScript = it }

        data class VerifiedCandidate(
            val player: JsonElement,
            val solvedUrls: Map<JsonElement, String>?,
            val hlsUrlOverride: String?,
            val dashUrlOverride: String?,
        )

        suspend fun tryCandidate(
            label: String,
            fetch: suspend () -> Triple<JsonElement, WebViewJsChallengeSolver.TvPlayerScript?, Boolean>,
        ): VerifiedCandidate {
            val (r, script, warmupProbe) = fetch()
            ensurePlayable(r, label)
            val solvedBundle = if (script != null) {
                solvePlayerWithEjs(r, script)
            } else {
                null
            }
            val unlock: (JsonElement) -> String? = { f ->
                if (solvedBundle != null) solvedBundle.formats[f]
                else J.str(f["url"])?.takeIf { it.isNotBlank() && !hasNParam(it) }
            }
            // Pick probe URL directly from player response so HTTP probing runs IN PARALLEL with `next`.
            val provisional = buildVideoDetails(
                videoId = videoId,
                player = r,
                next = null,
                hlsUrlOverride = solvedBundle?.hlsUrl,
                dashUrlOverride = solvedBundle?.dashUrl,
                unlockUrl = unlock,
            )
            val probeUrl = pickProbeUrl(provisional)
                ?: if (provisional.isLive) {
                    throw LiveManifestMissingException("$label returned live stream without HLS/DASH manifest")
                } else {
                    throw IOException("$label returned no playable formats")
                }
            if (!probePlayableUrl(probeUrl, warmupRetries = warmupProbe)) {
                throw IOException("$label stream URL failed HTTP probe")
            }
            return VerifiedCandidate(
                player = r,
                solvedUrls = solvedBundle?.formats,
                hlsUrlOverride = solvedBundle?.hlsUrl,
                dashUrlOverride = solvedBundle?.dashUrl,
            )
        }

        suspend fun finalize(winner: VerifiedCandidate): VideoDetails {
            val hasPlayerTitle = !J.str(winner.player["videoDetails"]["title"]).isNullOrBlank()
            val next = withTimeoutOrNull(if (hasPlayerTitle) 1_500L else 5_000L) {
                nextDeferred.await()
            }
            return withContext(Dispatchers.IO) {
                buildVideoDetails(
                    videoId = videoId,
                    player = winner.player,
                    next = next,
                    hlsUrlOverride = winner.hlsUrlOverride,
                    dashUrlOverride = winner.dashUrlOverride,
                    unlockUrl = { f ->
                        if (winner.solvedUrls != null) {
                            winner.solvedUrls[f]
                        } else {
                            J.str(f["url"])?.takeIf { it.isNotBlank() && !hasNParam(it) }
                        }
                    },
                )
            }
        }

        val tvCandidate: Pair<String, suspend () -> Triple<JsonElement, WebViewJsChallengeSolver.TvPlayerScript?, Boolean>>? =
            tvAuth?.let { auth ->
                "TV" to suspend {
                    val script = playerScript()
                    Triple(fetchTvPlayer(videoId, auth.token, script.sts), script, true)
                }
            }
        val webCandidate: Pair<String, suspend () -> Triple<JsonElement, WebViewJsChallengeSolver.TvPlayerScript?, Boolean>>? =
            webAuth?.let { auth ->
                "WEB" to suspend {
                    val script = playerScript()
                    val r = fetchWebPlayer(videoId, auth, script.sts)
                    if (J.bool(J.at(r, "/responseContext/mainAppWebResponseContext/loggedOut")) == true) {
                        throw IOException("Google browser session expired")
                    }
                    Triple(r, script, true)
                }
            }
        val androidVrCandidate: Pair<String, suspend () -> Triple<JsonElement, WebViewJsChallengeSolver.TvPlayerScript?, Boolean>> =
            "ANDROID_VR" to { Triple(fetchAndroidVrPlayer(videoId), null, false) }
        val otherDirectCandidates: List<Pair<String, suspend () -> Triple<JsonElement, WebViewJsChallengeSolver.TvPlayerScript?, Boolean>>> = listOf(
            "VISIONOS" to { Triple(fetchVisionOsPlayer(videoId), null, false) },
            "IOS" to { Triple(fetchIosPlayer(videoId), null, false) },
            "ANDROID" to { Triple(fetchAndroidPlayer(videoId), null, false) },
        )

        var lastError: Exception? = null
        var liveManifestMissingError: LiveManifestMissingException? = null

        // When bot-checked/age-restricted and TV-signed-in, race ANDROID_VR (instant 0ms warmup
        // when unblocked) in parallel with signed-in TVHTML5 (bypasses IP bot-checks).
        if (preferAuthenticated && tvCandidate != null) {
            val raced = coroutineScope {
                val winner = kotlinx.coroutines.CompletableDeferred<VerifiedCandidate>()
                val errors = java.util.Collections.synchronizedList(ArrayList<Exception>(2))
                val remaining = java.util.concurrent.atomic.AtomicInteger(2)

                fun launchRace(label: String, fetch: suspend () -> Triple<JsonElement, WebViewJsChallengeSolver.TvPlayerScript?, Boolean>) =
                    async {
                        try {
                            val ok = tryCandidate(label, fetch)
                            winner.complete(ok)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (e is LiveManifestMissingException) liveManifestMissingError = e
                            errors.add(e)
                            if (remaining.decrementAndGet() == 0 && !winner.isCompleted) {
                                winner.completeExceptionally(errors.lastOrNull() ?: e)
                            }
                        }
                    }

                val vrJob = launchRace(androidVrCandidate.first, androidVrCandidate.second)
                val tvJob = launchRace(tvCandidate.first, tvCandidate.second)
                try {
                    winner.await().also {
                        vrJob.cancel()
                        tvJob.cancel()
                    }
                } catch (e: CancellationException) {
                    vrJob.cancel()
                    tvJob.cancel()
                    throw e
                } catch (e: Exception) {
                    vrJob.cancel()
                    tvJob.cancel()
                    lastError = e
                    null
                }
            }
            if (raced != null) return@coroutineScope finalize(raced)
        }

        val candidates = buildList {
            if (preferAuthenticated) {
                if (tvCandidate == null) add(androidVrCandidate)
                addAll(otherDirectCandidates)
                webCandidate?.let { add(it) }
            } else {
                add(androidVrCandidate)
                addAll(otherDirectCandidates)
                tvCandidate?.let { add(it) }
                webCandidate?.let { add(it) }
            }
        }

        for ((label, fetch) in candidates) {
            try {
                val winner = tryCandidate(label, fetch)
                return@coroutineScope finalize(winner)
            } catch (e: CancellationException) {
                nextDeferred.cancel()
                throw e
            } catch (e: Exception) {
                if (e is LiveManifestMissingException) liveManifestMissingError = e
                lastError = e
            }
        }

        nextDeferred.cancel()
        // Only surface TV's LiveManifestMissingException when no browser cookie session was available
        // (otherwise prefer lastError so a real WEB failure like HTTP 403/solver error is not hidden).
        val errorToThrow = if (webAuth == null) {
            liveManifestMissingError ?: lastError
        } else {
            lastError ?: liveManifestMissingError
        }
        throw errorToThrow ?: IOException("All fallback stream clients failed")
    }

    private fun pickProbeUrl(d: VideoDetails): String? {
        if (d.isLive) return d.hlsUrl ?: d.dashUrl
        val hasDash = d.audioStreams.any { it.hasIndex } && d.videoStreams.any { it.hasIndex }
        if (hasDash) return d.videoStreams.first { it.hasIndex }.url
        return d.muxedStreams.firstOrNull()?.url ?: d.hlsUrl ?: d.dashUrl
    }

    internal fun isManifestUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("manifest.googlevideo.com") ||
            lower.contains("/api/manifest/") ||
            lower.contains(".m3u8") ||
            lower.contains(".mpd")
    }

    /**
     * Probes [url] to verify HTTP 200/206 before handing to ExoPlayer.
     * Manifest URLs (HLS/DASH) omit `Range: bytes=0-0` because some CDN edges answer 416/403
     * to single-byte ranges on `.m3u8`/`.mpd` endpoints.
     * When [warmupRetries] is true (TVHTML5/WEB), polls tightly across YouTube's ~1.5-3s initial
     * CDN activation delay (where newly minted TV URLs answer 403 before flipping to 200/206).
     */
    private suspend fun probePlayableUrl(url: String, warmupRetries: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            val isManifest = isManifestUrl(url)
            val delaysMs = if (warmupRetries) longArrayOf(0L, 350L, 450L, 550L, 650L, 750L, 850L) else longArrayOf(0L)
            for (waitMs in delaysMs) {
                if (waitMs > 0L) delay(waitMs)
                val code = runCatching {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", Http.BROWSER_UA)
                        .apply { if (!isManifest) header("Range", "bytes=0-0") }
                        .build()
                    Http.mediaClient.newCall(req).execute().use { it.code }
                }.getOrDefault(-1)
                if (code == 200 || code == 206) return@withContext true
                if (!warmupRetries || (code != 403 && code != 503)) return@withContext false
            }
            false
        }

    internal data class RawFormatChallenge(
        val format: JsonElement,
        val baseUrl: String,
        val nChallenge: String?,
        val sigChallenge: String?,
        val sigParam: String,
    )

    internal fun extractFormatChallenge(format: JsonElement): RawFormatChallenge? {
        val rawUrl = J.str(format["url"])?.takeIf { it.isNotBlank() }
        val baseUrl: String
        val sig: String?
        val sp: String
        if (rawUrl != null) {
            baseUrl = rawUrl
            sig = null
            sp = "signature"
        } else {
            val cipher = J.str(format["signatureCipher"]) ?: J.str(format["cipher"]) ?: return null
            val parts = parseQueryParams(cipher)
            baseUrl = parts["url"]?.takeIf { it.isNotBlank() } ?: return null
            sig = parts["s"]?.takeIf { it.isNotBlank() } ?: return null
            sp = parts["sp"]?.takeIf { it.isNotBlank() } ?: "signature"
        }
        val n = WebViewJsChallengeSolver.extractQueryParam(baseUrl, "n")?.takeIf { it.isNotBlank() }
        return RawFormatChallenge(format, baseUrl, n, sig, sp)
    }

    internal fun applySolvedChallenges(
        challenges: List<RawFormatChallenge>,
        solved: WebViewJsChallengeSolver.SolvedChallenges,
    ): Map<JsonElement, String> {
        val out = java.util.IdentityHashMap<JsonElement, String>(challenges.size)
        for (c in challenges) {
            var url = c.baseUrl
            if (c.nChallenge != null) {
                val solvedN = solved.n[c.nChallenge] ?: continue
                url = WebViewJsChallengeSolver.setQueryParam(url, "n", solvedN) ?: continue
            }
            if (c.sigChallenge != null) {
                val solvedSig = solved.sig[c.sigChallenge] ?: continue
                url = WebViewJsChallengeSolver.setQueryParam(url, c.sigParam, solvedSig) ?: continue
            }
            out[c.format] = url
        }
        return out
    }

    internal data class ManifestChallenge(
        val url: String,
        val queryN: String?,
        val pathN: String?,
        val pathSigKey: String?,
        val pathSig: String?,
    )

    internal fun extractManifestChallenge(url: String): ManifestChallenge {
        val queryN = WebViewJsChallengeSolver.extractQueryParam(url, "n")?.takeIf { it.isNotBlank() }
        val pathN = PATH_N_RE.find(url)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
        val sigMatch = PATH_SIG_RE.find(url)
        val pathSigKey = if (sigMatch != null) "s" else null
        val pathSig = sigMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
        return ManifestChallenge(url, queryN, pathN, pathSigKey, pathSig)
    }

    internal fun applyManifestChallenge(
        mc: ManifestChallenge,
        solved: WebViewJsChallengeSolver.SolvedChallenges,
    ): String? {
        var out = mc.url
        if (mc.queryN != null) {
            val s = solved.n[mc.queryN] ?: return null
            out = WebViewJsChallengeSolver.setQueryParam(out, "n", s) ?: return null
        }
        if (mc.pathN != null) {
            val s = solved.n[mc.pathN] ?: return null
            out = out.replaceFirst("/n/${mc.pathN}", "/n/$s")
        }
        if (mc.pathSigKey != null && mc.pathSig != null) {
            val s = solved.sig[mc.pathSig] ?: return null
            out = out.replaceFirst("/${mc.pathSigKey}/${mc.pathSig}", "/signature/$s")
        }
        return out
    }

    private data class SolvedPlayerBundle(
        val formats: Map<JsonElement, String>,
        val hlsUrl: String?,
        val dashUrl: String?,
    )

    private suspend fun solvePlayerWithEjs(
        playerResponse: JsonElement,
        script: WebViewJsChallengeSolver.TvPlayerScript,
    ): SolvedPlayerBundle {
        val sd = playerResponse["streamingData"]
        val allFormats = J.arr(sd["adaptiveFormats"]) + J.arr(sd["formats"])
        val challenges = allFormats.mapNotNull(::extractFormatChallenge)
        val rawHls = J.str(sd["hlsManifestUrl"])?.takeIf { it.isNotBlank() }
        val rawDash = J.str(sd["dashManifestUrl"])?.takeIf { it.isNotBlank() }
        val hlsMc = rawHls?.let(::extractManifestChallenge)
        val dashMc = rawDash?.let(::extractManifestChallenge)

        val nList = buildList {
            challenges.mapNotNullTo(this) { it.nChallenge }
            hlsMc?.queryN?.let(this::add)
            hlsMc?.pathN?.let(this::add)
            dashMc?.queryN?.let(this::add)
            dashMc?.pathN?.let(this::add)
        }
        val sigList = buildList {
            challenges.mapNotNullTo(this) { it.sigChallenge }
            hlsMc?.pathSig?.let(this::add)
            dashMc?.pathSig?.let(this::add)
        }
        val solved = if (nList.isEmpty() && sigList.isEmpty()) {
            WebViewJsChallengeSolver.SolvedChallenges()
        } else {
            WebViewJsChallengeSolver.solve(script, nList, sigList)
        }
        return SolvedPlayerBundle(
            formats = applySolvedChallenges(challenges, solved),
            hlsUrl = hlsMc?.let { applyManifestChallenge(it, solved) },
            dashUrl = dashMc?.let { applyManifestChallenge(it, solved) },
        )
    }

    private fun ensurePlayable(r: JsonElement, label: String) {
        val status = J.s(r, "/playabilityStatus/status").orEmpty()
        if (status == "OK") return
        val reason = J.s(r, "/playabilityStatus/reason")
            ?: J.optText(J.at(r, "/playabilityStatus/errorScreen/playerErrorMessageRenderer/reason"))
            ?: status.ifBlank { "UNPLAYABLE" }
        throw IOException("$label: $reason ($status)")
    }

    private fun visitorData(): String? {
        val now = System.currentTimeMillis()
        cachedVisitor?.takeIf { now - it.second < VISITOR_TTL_MS }?.let { return it.first }
        return runCatching {
            val body = buildJsonObject {
                putJsonObject("context") {
                    putJsonObject("client") {
                        put("clientName", "WEB")
                        put("clientVersion", InnerTube.WEB_VERSION)
                        put("hl", "en")
                        put("gl", "US")
                    }
                }
            }
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false")
                .post(body.toString().toRequestBody(JSON_TYPE))
                .header("Origin", ORIGIN)
                .build()
            Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val r = InnerTube.parse(resp.body.string())
                J.s(r, "/responseContext/visitorData")?.takeIf { it.isNotBlank() }?.also {
                    cachedVisitor = it to now
                }
            }
        }.getOrNull()
    }

    private suspend fun fetchVisionOsPlayer(videoId: String): JsonElement = withContext(Dispatchers.IO) {
        val gl = InnerTube.resolveRegion(InnerTube.region, "")
        val vd = visitorData()
        val body = buildJsonObject {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "VISIONOS")
                    put("clientVersion", VISION_VERSION)
                    put("deviceMake", "Apple")
                    put("deviceModel", "RealityDevice17,1")
                    put("osName", "visionOS")
                    put("osVersion", "26.5.23O471")
                    put("userAgent", VISION_UA)
                    put("hl", InnerTube.language)
                    put("gl", gl)
                    if (!vd.isNullOrBlank()) put("visitorData", vd)
                }
            }
        }
        postPlayer(body, VISION_UA, "101", VISION_VERSION, visitorData = vd)
    }

    private suspend fun fetchAndroidVrPlayer(videoId: String): JsonElement = withContext(Dispatchers.IO) {
        val gl = InnerTube.resolveRegion(InnerTube.region, "")
        val vd = visitorData()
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
                    if (!vd.isNullOrBlank()) put("visitorData", vd)
                }
            }
        }
        postPlayer(body, ANDROID_VR_UA, "28", ANDROID_VR_VERSION, visitorData = vd)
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
        val vd = visitorData()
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
                    if (!vd.isNullOrBlank()) put("visitorData", vd)
                }
            }
        }
        postPlayer(body, ANDROID_UA, "3", ANDROID_VERSION, visitorData = vd)
    }

    private suspend fun postPlayer(
        body: JsonObject,
        userAgent: String,
        clientId: String,
        clientVersion: String,
        bearerToken: String? = null,
        visitorData: String? = null,
    ): JsonElement = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .post(body.toString().toRequestBody(JSON_TYPE))
            .header("User-Agent", userAgent)
            .header("X-YouTube-Client-Name", clientId)
            .header("X-YouTube-Client-Version", clientVersion)
            .header("Origin", ORIGIN)
            .apply {
                if (bearerToken != null) header("Authorization", "Bearer $bearerToken")
                if (!visitorData.isNullOrBlank()) header("X-Goog-Visitor-Id", visitorData)
            }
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
        hlsUrlOverride: String? = null,
        dashUrlOverride: String? = null,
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

        val owner = J.find(next, "videoOwnerRenderer")
        val primary = J.find(next, "videoPrimaryInfoRenderer")
        val secondary = J.find(next, "videoSecondaryInfoRenderer")
        val channelId = J.str(vd["channelId"])?.takeIf { it.isNotBlank() }
            ?: J.s(owner, "/navigationEndpoint/browseEndpoint/browseId")?.takeIf { it.isNotBlank() }
            ?: ""
        val channelUrl = if (channelId.isNotEmpty()) Items.channelUrl(channelId) else ""
        val isLive = J.bool(vd["isLive"]) == true || (J.bool(vd["isLiveContent"]) == true && durationSec == 0L)
        val tags = J.arr(vd["keywords"]).mapNotNull { J.str(it) }
        val category = J.str(mf["category"])?.takeIf { it.isNotBlank() }
        val publishDate = J.str(mf["publishDate"]) ?: J.str(mf["uploadDate"])

        val resolvedTitle = J.str(vd["title"])?.takeIf { it.isNotBlank() }
            ?: J.optText(primary["title"])
            ?: J.optText(mf["title"])
            ?: videoId
        val resolvedAuthor = J.str(vd["author"])?.takeIf { it.isNotBlank() }
            ?: J.optText(owner["title"])
            ?: J.str(mf["ownerChannelName"]).orEmpty()
        val resolvedDescription = J.str(vd["shortDescription"])?.takeIf { it.isNotBlank() }
            ?: J.s(secondary, "/attributedDescription/content")?.takeIf { it.isNotBlank() }
            ?: J.optText(secondary["description"]).orEmpty()
        val resolvedViewCount = J.long(vd["viewCount"])
            ?: J.parseCount(J.optText(J.at(primary, "/viewCount/videoViewCountRenderer/viewCount")))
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

        val relatedRoot = J.at(next, "/contents/twoColumnWatchNextResults/secondaryResults") ?: next
        val related: List<ContentItem> = if (relatedRoot != null) {
            Items.collect(relatedRoot).items.filterNot { it is VideoItem && it.id == videoId }
        } else {
            emptyList()
        }

        val hlsUrl = hlsUrlOverride ?: J.str(sd["hlsManifestUrl"])?.takeIf { it.isNotBlank() }
        val dashUrl = dashUrlOverride ?: J.str(sd["dashManifestUrl"])?.takeIf { it.isNotBlank() }

        return VideoDetails(
            id = videoId,
            title = resolvedTitle,
            description = resolvedDescription,
            descriptionIsHtml = false,
            channelName = resolvedAuthor,
            channelUrl = channelUrl,
            channelAvatar = channelAvatar,
            channelSubscribers = subscribers,
            channelVerified = verified,
            viewCount = resolvedViewCount,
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
