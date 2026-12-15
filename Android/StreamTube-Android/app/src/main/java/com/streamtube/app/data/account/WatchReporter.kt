package com.streamtube.app.data.account

import android.util.Log
import com.streamtube.app.data.innertube.InnerTube
import com.streamtube.app.data.innertube.InnerTubeAuth
import com.streamtube.app.data.innertube.J
import com.streamtube.app.data.net.Http
import com.streamtube.app.data.prefs.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.SecureRandom
import java.util.Locale

/**
 * Reports what the signed-in account watches to its YouTube watch history, matching the desktop
 * app (`src/api/history.rs` + `src/api/web/reporting.rs`):
 * - Uses the Google / browser session (`account.web`) first whenever connected — the same pipeline
 *   youtube.com itself uses — and falls back to the TV sign-in (`account.tv`) when only TV is
 *   connected (or if browser cookies expired).
 * - Sends a playback ping at the start, then watchtime pings at 10, 20 and 30 seconds and every
 *   40 seconds after, and on pause and when the video is left.
 *
 * Active whenever signed in (Google or TV) and Settings › History & privacy › Save watch history
 * is enabled. Pings go out one after another, in order.
 */
class WatchReporter(
    private val account: AccountRepository,
    private val settings: SettingsRepository,
    scope: CoroutineScope,
) {
    private val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    private var videoId: String? = null
    private var tracker: Tracking.Tracker? = null
    private var startedAt = 0.0
    private var lastPing = 0.0
    /** Where the stretch since the last report began. */
    private var from = 0.0
    private var pings = 0
    private var playing = true

    init {
        scope.launch {
            for (work in queue) {
                try {
                    work()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    // Never log the exception itself: it can carry details of a signed-in request.
                    Log.w(TAG, "watch history report failed (${e::class.java.simpleName})")
                }
            }
        }
    }

    private val enabled: Boolean
        get() = settings.current.saveWatchHistory && (account.web.value != null || account.tv.value != null)

    /** A video started playing at [position] seconds. */
    fun begin(id: String, position: Double, length: Double) {
        if (videoId == id) return
        finish(null)
        videoId = id
        if (!enabled) return
        startedAt = now()
        lastPing = startedAt
        from = position
        pings = 0
        playing = true
        enqueue {
            val t = startWithBestAuth(id, position, length) ?: return@enqueue
            if (videoId == id) tracker = t
        }
    }

    /** Where playback is: reports when one is due, or when it paused or went on again. */
    fun progress(position: Double, playing: Boolean) {
        val t = tracker ?: return
        if (!position.isFinite() || position < 0 || !enabled) return
        val every = if (pings < 3) 10 else 40
        if (playing != this.playing || (playing && now() - lastPing >= every)) report(t, position, playing, last = false)
    }

    /** A seek: the next stretch starts at the new spot. */
    fun seeked(position: Double) {
        if (position.isFinite() && position >= 0) from = position
    }

    /** The video is left (another one, the end, or the player closed): the last report. */
    fun finish(position: Double?) {
        val t = tracker
        if (position != null && t != null && position.isFinite() && position >= 0 && enabled) report(t, position, playing = false, last = true)
        tracker = null
        videoId = null
    }

    private suspend fun startWithBestAuth(id: String, position: Double, length: Double): Tracking.Tracker? {
        account.webAuth()?.let { web ->
            try {
                return Tracking.start(web, id, position, length)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "web watch history start failed (${e::class.java.simpleName}), trying TV fallback")
            }
        }
        val tv = account.tvAuth() ?: return null
        return Tracking.start(tv, id, position, length)
    }

    private fun report(t: Tracking.Tracker, cmt: Double, playing: Boolean, last: Boolean) {
        val r = Tracking.Report(cmt = cmt, st = from, playing = playing, rt = now() - startedAt, last = last)
        from = cmt
        lastPing = now()
        pings++
        this.playing = playing
        enqueue {
            val auth: InnerTubeAuth = when (t.mode) {
                Tracking.Mode.WEB -> account.webAuth() ?: return@enqueue
                Tracking.Mode.TV -> account.tvAuth() ?: return@enqueue
            }
            Tracking.report(auth, t, r)
        }
    }

    /** No more reports: the ones already queued still go out. */
    fun close() {
        queue.close()
    }

    private fun enqueue(work: suspend () -> Unit) {
        queue.trySend(work)
    }

    private fun now() = System.nanoTime() / 1e9

    private companion object {
        const val TAG = "WatchReporter"
    }
}

/** The requests behind [WatchReporter] (port of the desktop app's `history.rs` + `web/reporting.rs`). */
internal object Tracking {
    const val TV5_VERSION = "5.20251120"
    const val TV5_UA = "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1"
    private const val ORIGIN = "https://www.youtube.com"
    private const val STS_TTL_MS = 6L * 3600L * 1000L
    private const val WEB_VER_TTL_MS = 3600L * 1000L

    enum class Mode { WEB, TV }

    /** One playback being reported. [cpn] is the same for every ping of it. */
    data class Tracker(
        val videoId: String,
        val playback: String,
        val watchtime: String,
        val cpn: String,
        val len: Double,
        val mode: Mode = Mode.TV,
        val clientVersion: String = TV5_VERSION,
    )

    /** The stretch watched since the last report: from [st] to [cmt], [rt] seconds after the start. */
    data class Report(val cmt: Double, val st: Double, val playing: Boolean, val rt: Double, val last: Boolean = false)

    private val random = SecureRandom()
    private const val CPN_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    @Volatile private var cachedSts: Pair<Long, Long>? = null
    @Volatile private var cachedWebVersion: Pair<String, Long>? = null

    /** Shares Http.client's connection pool & proxy, but disables redirects so cookies/tokens never leave YouTube. */
    private val trackingClient: OkHttpClient by lazy {
        Http.client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /** A fresh client playback nonce: 16 of YouTube's URL-safe base64 characters. */
    fun cpn(): String = buildString { repeat(16) { append(CPN_CHARS[random.nextInt(64)]) } }

    /** Tracking URLs come back on `s.youtube.com`; the pings go to `www`, which answers the same without redirects. */
    fun www(url: String): String =
        if (url.startsWith("https://s.youtube.com/")) "https://www.youtube.com/" + url.removePrefix("https://s.youtube.com/") else url

    /** `https://youtube.com/…` or `https://<anything>.youtube.com/…` only: a ping carries the account's auth. */
    fun isYouTube(url: String): Boolean {
        if (!url.startsWith("https://")) return false
        val host = url.removePrefix("https://").split('/', '?').first()
        return host == "youtube.com" || host.endsWith(".youtube.com")
    }

    /** [base] with [fields] added; a field already in it is replaced, never repeated. */
    fun statsUrl(base: String, fields: List<Pair<String, String>>): String {
        val path = base.substringBefore('?')
        val pairs = base.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
            .map { it.substringBefore('=') to it.substringAfter('=', "") }.toMutableList()
        for ((k, v) in fields) {
            val i = pairs.indexOfFirst { it.first == k }
            if (i >= 0) pairs[i] = k to v else pairs += k to v
        }
        return path + "?" + pairs.joinToString("&") { "${it.first}=${it.second}" }
    }

    /** Parses `INNERTUBE_CLIENT_VERSION` from any YouTube embed/watch HTML page. */
    internal fun extractWebClientVersion(html: String): String? {
        val marker = "\"INNERTUBE_CLIENT_VERSION\":\""
        val start = html.indexOf(marker).takeIf { it >= 0 } ?: return null
        val rest = html.substring(start + marker.length)
        val version = rest.substringBefore('"', "")
        return version.takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() || c == '.' } }
    }

    /** Parses `signatureTimestamp` / `sts` from YouTube's player `base.js`. */
    internal fun extractSts(js: String): Long? {
        for (key in listOf("signatureTimestamp:", "sts:")) {
            val idx = js.indexOf(key)
            if (idx < 0) continue
            val digits = js.substring(idx + key.length).takeWhile { it.isDigit() }
            digits.toLongOrNull()?.let { return it }
        }
        return null
    }

    /** Base client params sent on `/api/stats/playback` and `/api/stats/watchtime`, matching desktop `reporting.rs`. */
    internal fun clientParams(mode: Mode, clientVersion: String): List<Pair<String, String>> = buildList {
        if (mode == Mode.WEB) {
            add("c" to "WEB")
            add("cver" to clientVersion)
            add("cplayer" to "UNIPLAYER")
            add("cplatform" to "DESKTOP")
            add("cbr" to "Chrome")
            add("cbrver" to "140.0.0.0")
            add("cos" to "Windows")
            add("cosver" to "10.0")
        } else {
            add("c" to "TVHTML5")
            add("cver" to clientVersion)
            add("cplayer" to "UNIPLAYER")
            add("cplatform" to "TV")
            add("cos" to "Tizen")
            add("cosver" to "2.4.0")
        }
    }

    /** Current live WEB client version (cached 1h), falling back to [InnerTube.WEB_VERSION]. */
    private suspend fun webClientVersion(): String = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        cachedWebVersion?.takeIf { now - it.second < WEB_VER_TTL_MS }?.let { return@withContext it.first }
        val scraped = runCatching {
            val req = Request.Builder()
                .url("https://www.youtube.com/embed/aqz-KE-bpKQ")
                .header("User-Agent", Http.BROWSER_UA)
                .build()
            Http.client.newCall(req).execute().use { r ->
                if (r.isSuccessful) extractWebClientVersion(r.body.string()) else null
            }
        }.getOrNull()
        val version = scraped ?: InnerTube.WEB_VERSION
        cachedWebVersion = version to now
        version
    }

    /** Current player `signatureTimestamp` (cached 6h), or null if unavailable. */
    private suspend fun signatureTimestamp(): Long? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        cachedSts?.takeIf { now - it.second < STS_TTL_MS }?.let { return@withContext it.first }
        val found = runCatching {
            val apiReq = Request.Builder()
                .url("https://www.youtube.com/iframe_api")
                .header("User-Agent", Http.BROWSER_UA)
                .build()
            val api = Http.client.newCall(apiReq).execute().use { r ->
                if (r.isSuccessful) r.body.string() else return@runCatching null
            }
            val playerId = api.substringAfter("/s/player/", "")
                .ifEmpty { api.substringAfter("player\\/", "") }
                .takeWhile { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
                .takeIf { it.isNotEmpty() } ?: return@runCatching null
            val jsReq = Request.Builder()
                .url("https://www.youtube.com/s/player/$playerId/player_ias.vflset/en_US/base.js")
                .header("User-Agent", Http.BROWSER_UA)
                .build()
            val js = Http.client.newCall(jsReq).execute().use { r ->
                if (r.isSuccessful) r.body.string() else return@runCatching null
            }
            extractSts(js)
        }.getOrNull()
        if (found != null) cachedSts = found to now
        found
    }

    /** Gets the tracking URLs as the account and sends the initial playback ping. */
    suspend fun start(auth: InnerTubeAuth, videoId: String, position: Double, len: Double): Tracker {
        val sts = signatureTimestamp()
        val mode: Mode
        val clientVer: String
        val r: JsonElement
        when (auth) {
            is InnerTubeAuth.Cookies -> {
                mode = Mode.WEB
                clientVer = webClientVersion()
                r = webPlayer(auth, videoId, clientVer, sts)
                if (J.bool(J.at(r, "/responseContext/mainAppWebResponseContext/loggedOut")) == true) {
                    throw IOException("YouTube refused the browser session")
                }
            }
            is InnerTubeAuth.Bearer -> {
                mode = Mode.TV
                clientVer = TV5_VERSION
                r = tvPlayer(auth.token, videoId, sts)
            }
        }
        fun url(k: String) = J.s(r, "/playbackTracking/$k/baseUrl")?.let(::www)
        val status = J.s(r, "/playabilityStatus/status").orEmpty()
        val t = Tracker(
            videoId = videoId,
            playback = url("videostatsPlaybackUrl") ?: throw IOException("no playback tracking ($status)"),
            watchtime = url("videostatsWatchtimeUrl") ?: throw IOException("no watchtime tracking ($status)"),
            cpn = cpn(),
            len = J.s(r, "/videoDetails/lengthSeconds")?.toDoubleOrNull()?.takeIf { it > 0 } ?: len,
            mode = mode,
            clientVersion = clientVer,
        )
        ping(auth, t, t.playback, 0.0, listOf("cmt" to f3(position), "rtn" to "0", "state" to "playing"))
        return t
    }

    /** Reports the stretch watched since the last report. */
    suspend fun report(auth: InnerTubeAuth, t: Tracker, r: Report) {
        ping(auth, t, t.watchtime, r.rt, watchtimeFields(r))
    }

    fun watchtimeFields(r: Report): List<Pair<String, String>> {
        // A jump (seek) starts a new stretch at the new spot.
        val st = if (r.cmt >= r.st && r.cmt - r.st < 120) r.st else r.cmt
        val rtn = String.format(Locale.US, "%.0f", maxOf(r.rt, 1.0))
        return buildList {
            add("cmt" to f3(r.cmt)); add("st" to f3(st)); add("et" to f3(r.cmt))
            add("state" to if (r.playing) "playing" else "paused")
            add("rtn" to rtn); add("rti" to rtn); add("idpj" to "-1"); add("ldpj" to "-1")
            if (r.last) add("final" to "1")
        }
    }

    private fun f3(x: Double) = String.format(Locale.US, "%.3f", x)

    /** The WEB client's player response, as the Google browser session. */
    private suspend fun webPlayer(auth: InnerTubeAuth.Cookies, videoId: String, clientVersion: String, sts: Long?) =
        withContext(Dispatchers.IO) {
            val gl = InnerTube.resolveRegion(InnerTube.region, "")
            val body = buildJsonObject {
                put("videoId", videoId); put("contentCheckOk", true); put("racyCheckOk", true)
                putJsonObject("context") {
                    putJsonObject("client") {
                        put("clientName", "WEB"); put("clientVersion", clientVersion)
                        put("hl", InnerTube.language); put("gl", gl)
                    }
                }
                if (sts != null) {
                    putJsonObject("playbackContext") {
                        putJsonObject("contentPlaybackContext") {
                            put("signatureTimestamp", sts)
                            put("html5Preference", "HTML5_PREF_WANTS")
                        }
                    }
                }
            }
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .header("User-Agent", Http.BROWSER_UA)
                .header("X-YouTube-Client-Name", "1")
                .header("X-YouTube-Client-Version", clientVersion)
                .header("Origin", ORIGIN)
                .header("X-Origin", ORIGIN)
                .header("Referer", "$ORIGIN/watch?v=$videoId")
                .header("Cookie", auth.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
                .header("X-Goog-AuthUser", "0")
                .header("X-Youtube-Bootstrap-Logged-In", "true")
                .apply {
                    InnerTube.sapisidHash(auth.cookies)?.let { header("Authorization", it) }
                    auth.pageId?.takeIf { id -> id.isNotEmpty() && id.length <= 32 && id.all(Char::isDigit) }
                        ?.let { header("X-Goog-PageId", it) }
                }
                .build()
            Http.client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw IOException("web player answered HTTP ${r.code}")
                InnerTube.parse(r.body.string())
            }
        }

    /** The TV client's player response, as the TV sign-in account. */
    private suspend fun tvPlayer(token: String, videoId: String, sts: Long?) = withContext(Dispatchers.IO) {
        val gl = InnerTube.resolveRegion(InnerTube.region, "")
        val body = buildJsonObject {
            put("videoId", videoId); put("contentCheckOk", true); put("racyCheckOk", true)
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "TVHTML5"); put("clientVersion", TV5_VERSION)
                    put("deviceMake", "Samsung"); put("deviceModel", "UKS9800"); put("osName", "Tizen"); put("osVersion", "2.4.0")
                    put("userAgent", TV5_UA); put("hl", InnerTube.language); put("gl", gl)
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
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .header("User-Agent", TV5_UA)
            .header("Authorization", "Bearer $token")
            .header("X-YouTube-Client-Name", "7")
            .header("X-YouTube-Client-Version", TV5_VERSION)
            .header("Origin", ORIGIN)
            .build()
        Http.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("tv player answered HTTP ${r.code}")
            InnerTube.parse(r.body.string())
        }
    }

    private suspend fun ping(
        auth: InnerTubeAuth,
        t: Tracker,
        base: String,
        rt: Double,
        fields: List<Pair<String, String>>,
    ) = withContext(Dispatchers.IO) {
        if (!isYouTube(base)) throw IOException("unexpected stats host")
        val all = buildList {
            add("ver" to "2")
            add("cpn" to t.cpn)
            addAll(clientParams(t.mode, t.clientVersion))
            add("fs" to "0")
            add("volume" to "100")
            add("muted" to "0")
            add("lact" to "1200")
            add("len" to f3(t.len))
            add("rt" to f3(rt))
            addAll(fields)
        }
        val req = Request.Builder()
            .url(statsUrl(base, all))
            .header("User-Agent", if (t.mode == Mode.WEB) Http.BROWSER_UA else TV5_UA)
            .header("Referer", "$ORIGIN/watch?v=${t.videoId}")
            .header("Origin", ORIGIN)
            .apply {
                when (auth) {
                    is InnerTubeAuth.Cookies -> {
                        header("Cookie", auth.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
                    }
                    is InnerTubeAuth.Bearer -> {
                        header("Authorization", "Bearer ${auth.token}")
                    }
                }
            }
            .build()
        fun send(): Int = trackingClient.newCall(req).execute().use { it.code }
        // One retry on a server error, matching the desktop app.
        val status = runCatching { send() }.getOrNull()?.takeIf { it < 500 } ?: send()
        if (status !in 200..299) throw IOException("stats answered HTTP $status")
    }
}
