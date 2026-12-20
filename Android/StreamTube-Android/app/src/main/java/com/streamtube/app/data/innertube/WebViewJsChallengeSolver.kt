package com.streamtube.app.data.innertube

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.streamtube.app.data.innertube.J.get
import com.streamtube.app.data.net.Http
import com.streamtube.app.util.DeviceProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Port of Desktop's `src/api/jsc.rs` for Android:
 *
 * Solves YouTube's `n` throttling and `signatureCipher` challenges for authenticated
 * `TVHTML5` / `WEB` stream extraction by running yt-dlp's bundled EJS solver
 * (`assets/ejs/yt.solver.lib.min.js` + `yt.solver.core.min.js`) inside a sandboxed,
 * network-blocked offscreen Android [WebView] (Chromium V8 engine).
 *
 * - Zero native `.so` bloat; works on 32-bit and 64-bit Android 8–17 devices.
 * - Keeps the preprocessed player inside V8 on non-low-RAM devices (~90 ms per subsequent solve).
 * - Destroys the idle WebView on [releaseWebView] (`onTrimMemory`) to keep 2 GB car RAM lean.
 */
internal object WebViewJsChallengeSolver {
    private const val PLAYER_TTL_MS = 3600_000L
    private const val SOLVE_TIMEOUT_MS = 25_000L
    private const val MAX_CACHE_SIZE = 4096

    data class TvPlayerScript(
        val id: String,
        val js: String,
        val sts: Long?,
    )

    data class SolvedChallenges(
        val n: Map<String, String> = emptyMap(),
        val sig: Map<String, String> = emptyMap(),
    )

    @Volatile private var appContext: Context? = null
    @Volatile private var lowRam: Boolean = false
    @Volatile private var cachedPlayer: Pair<TvPlayerScript, Long>? = null
    @Volatile private var cachedScripts: Pair<String, String>? = null

    private val solvedCache = ConcurrentHashMap<Triple<String, Boolean, String>, String>()
    private val playerLock = Mutex()
    private val solveLock = Mutex()

    private var webView: WebView? = null
    private var webViewReady: CompletableDeferred<Unit>? = null

    @Volatile private var pendingLibJs: String = ""
    @Volatile private var pendingCoreJs: String = ""
    @Volatile private var pendingPlayerId: String = ""
    @Volatile private var pendingPlayerJs: String = ""
    @Volatile private var pendingRequestsJson: String = "[]"
    @Volatile private var pendingResult: CompletableDeferred<String>? = null

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        lowRam = DeviceProfile.isLowRam(app)
    }

    /** Releases the offscreen WebView (called on memory pressure) while keeping solved results cached. */
    suspend fun releaseWebView() {
        solveLock.withLock {
            withContext(Dispatchers.Main.immediate) {
                destroyWebViewOnMain()
            }
        }
    }

    /** Fetches and caches YouTube's current TV player script (`tv-player-ias.js`) + `signatureTimestamp`. */
    suspend fun fetchTvPlayerScript(): TvPlayerScript = playerLock.withLock {
        val now = System.currentTimeMillis()
        cachedPlayer?.takeIf { now - it.second < PLAYER_TTL_MS }?.let { return@withLock it.first }

        val script = withContext(Dispatchers.IO) {
            val apiText = httpGetText("https://www.youtube.com/iframe_api")
            val id = extractPlayerId(apiText) ?: throw IOException("No player ID in iframe_api")
            cachedPlayer?.first?.takeIf { it.id == id }?.let { return@withContext it }
            val js = httpGetText("https://www.youtube.com/s/player/$id/tv-player-ias.vflset/tv-player-ias.js")
            TvPlayerScript(id = id, js = js, sts = extractSignatureTimestamp(js))
        }
        cachedPlayer = script to now
        script
    }

    /** Solves all unique `n` and `sig` challenges against [player] in a single V8 batch call. */
    suspend fun solve(
        player: TvPlayerScript,
        nChallenges: List<String>,
        sigChallenges: List<String>,
    ): SolvedChallenges {
        val nOut = LinkedHashMap<String, String>()
        val sigOut = LinkedHashMap<String, String>()

        fun collectMissing(): Pair<List<String>, List<String>> {
            val todoN = LinkedHashSet<String>()
            val todoSig = LinkedHashSet<String>()
            for (c in nChallenges) {
                val cached = solvedCache[Triple(player.id, false, c)]
                if (cached != null) nOut[c] = cached else todoN.add(c)
            }
            for (c in sigChallenges) {
                val cached = solvedCache[Triple(player.id, true, c)]
                if (cached != null) sigOut[c] = cached else todoSig.add(c)
            }
            return todoN.toList() to todoSig.toList()
        }

        val (initialN, initialSig) = collectMissing()
        if (initialN.isEmpty() && initialSig.isEmpty()) {
            return SolvedChallenges(nOut, sigOut)
        }

        return solveLock.withLock {
            val (todoN, todoSig) = collectMissing()
            if (todoN.isEmpty() && todoSig.isEmpty()) {
                return@withLock SolvedChallenges(nOut, sigOut)
            }

            val ctx = appContext ?: throw IOException("WebViewJsChallengeSolver not initialized")
            val (libJs, coreJs) = loadBundledScripts(ctx)
            val requestsJson = buildRequestsJson(todoN, todoSig)

            val rawJson = runInWebView(
                ctx = ctx,
                libJs = libJs,
                coreJs = coreJs,
                playerId = player.id,
                playerJs = player.js,
                requestsJson = requestsJson,
            )

            val freshlySolved = parseSolverResponse(rawJson, todoN, todoSig)
            if (solvedCache.size > MAX_CACHE_SIZE) {
                solvedCache.keys.removeIf { it.first != player.id }
                if (solvedCache.size > MAX_CACHE_SIZE) solvedCache.clear()
            }
            for ((k, v) in freshlySolved.n) {
                solvedCache[Triple(player.id, false, k)] = v
                nOut[k] = v
            }
            for ((k, v) in freshlySolved.sig) {
                solvedCache[Triple(player.id, true, k)] = v
                sigOut[k] = v
            }
            SolvedChallenges(nOut, sigOut)
        }
    }

    private suspend fun loadBundledScripts(ctx: Context): Pair<String, String> {
        cachedScripts?.let { return it }
        return withContext(Dispatchers.IO) {
            val lib = ctx.assets.open("ejs/yt.solver.lib.min.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
            val core = ctx.assets.open("ejs/yt.solver.core.min.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
            (lib to core).also { cachedScripts = it }
        }
    }

    private suspend fun runInWebView(
        ctx: Context,
        libJs: String,
        coreJs: String,
        playerId: String,
        playerJs: String,
        requestsJson: String,
    ): String {
        val resultDeferred = CompletableDeferred<String>()
        pendingLibJs = libJs
        pendingCoreJs = coreJs
        pendingPlayerId = playerId
        pendingPlayerJs = playerJs
        pendingRequestsJson = requestsJson
        pendingResult = resultDeferred

        try {
            val ready = withContext(Dispatchers.Main.immediate) {
                ensureWebViewOnMain(ctx)
            }
            return withTimeout(SOLVE_TIMEOUT_MS) {
                ready.await()
                withContext(Dispatchers.Main.immediate) {
                    webView?.evaluateJavascript(RUN_SOLVER_JS, null)
                        ?: resultDeferred.completeExceptionally(IOException("WebView unavailable"))
                }
                resultDeferred.await()
            }
        } catch (e: Exception) {
            if (e !is kotlinx.coroutines.CancellationException || e is kotlinx.coroutines.TimeoutCancellationException) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) {
                    destroyWebViewOnMain()
                }
            }
            throw e
        } finally {
            if (pendingResult === resultDeferred) pendingResult = null
            pendingPlayerJs = ""
            pendingRequestsJson = "[]"
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebViewOnMain(ctx: Context): CompletableDeferred<Unit> {
        val existing = webView
        val existingReady = webViewReady
        if (existing != null && existingReady != null) return existingReady

        val ready = CompletableDeferred<Unit>()
        val wv = WebView(ctx).apply {
            settings.javaScriptEnabled = true
            settings.blockNetworkLoads = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.domStorageEnabled = false
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            addJavascriptInterface(EjsBridge(), "AndroidEjs")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    ready.complete(Unit)
                }
            }
            loadDataWithBaseURL("https://localhost/", "<!doctype html><html><body></body></html>", "text/html", "UTF-8", null)
        }
        webView = wv
        webViewReady = ready
        return ready
    }

    private fun destroyWebViewOnMain() {
        runCatching {
            webView?.apply {
                stopLoading()
                removeJavascriptInterface("AndroidEjs")
                destroy()
            }
        }
        webView = null
        webViewReady = null
    }

    internal class EjsBridge {
        @JavascriptInterface fun getLibJs(): String = pendingLibJs
        @JavascriptInterface fun getCoreJs(): String = pendingCoreJs
        @JavascriptInterface fun getPlayerId(): String = pendingPlayerId
        @JavascriptInterface fun getPlayerJs(): String = pendingPlayerJs
        @JavascriptInterface fun getRequestsJson(): String = pendingRequestsJson
        @JavascriptInterface fun shouldKeepPreprocessed(): Boolean = !lowRam
        @JavascriptInterface fun onResult(json: String) {
            pendingResult?.complete(json)
        }
        @JavascriptInterface fun onError(message: String) {
            pendingResult?.completeExceptionally(IOException("EJS solver error: $message"))
        }
    }

    private fun httpGetText(url: String): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", Http.BROWSER_UA)
            .build()
        return Http.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} fetching $url")
            resp.body.string()
        }
    }

    // ───────────────────────── Pure JVM helpers (unit-tested) ─────────────────────────

    internal fun extractPlayerId(iframeApi: String): String? {
        val idx = iframeApi.indexOf("player\\/").takeIf { it >= 0 }?.plus(8)
            ?: iframeApi.indexOf("player/").takeIf { it >= 0 }?.plus(7)
            ?: return null
        val id = iframeApi.substring(idx).takeWhile { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        return id.takeIf { it.length == 8 }
    }

    internal fun extractSignatureTimestamp(js: String): Long? {
        val idx = js.indexOf("signatureTimestamp").takeIf { it >= 0 } ?: return null
        val rest = js.substring(idx + "signatureTimestamp".length).trimStart(':', '=')
        val digits = rest.takeWhile { it.isDigit() }
        return digits.toLongOrNull()
    }

    internal fun buildRequestsJson(todoN: List<String>, todoSig: List<String>): String =
        buildJsonArray {
            if (todoN.isNotEmpty()) {
                add(
                    buildJsonObject {
                        put("type", "n")
                        putJsonArray("challenges") { todoN.forEach { add(it) } }
                    }
                )
            }
            if (todoSig.isNotEmpty()) {
                add(
                    buildJsonObject {
                        put("type", "sig")
                        putJsonArray("challenges") { todoSig.forEach { add(it) } }
                    }
                )
            }
        }.toString()

    internal fun parseSolverResponse(
        jsonText: String,
        todoN: List<String>,
        todoSig: List<String>,
    ): SolvedChallenges {
        val root = InnerTube.parse(jsonText)
        if (J.str(root["type"]) == "error") {
            throw IOException("EJS solver failed: ${J.str(root["error"]) ?: "unknown error"}")
        }
        val responses = root["responses"] as? JsonArray ?: throw IOException("EJS solver returned no responses")
        val order = buildList {
            if (todoN.isNotEmpty()) add(false)
            if (todoSig.isNotEmpty()) add(true)
        }
        val nMap = LinkedHashMap<String, String>()
        val sigMap = LinkedHashMap<String, String>()
        for (i in order.indices) {
            val resp = responses.getOrNull(i) ?: continue
            if (J.str(resp["type"]) != "result") continue
            val data = resp["data"] as? JsonObject ?: continue
            val target = if (order[i]) sigMap else nMap
            for ((k, v) in data) {
                val solved = (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                if (solved.isNotEmpty()) target[k] = solved
            }
        }
        return SolvedChallenges(n = nMap, sig = sigMap)
    }

    internal fun extractQueryParam(url: String, key: String): String? =
        url.toHttpUrlOrNull()?.queryParameter(key)

    internal fun setQueryParam(url: String, key: String, value: String): String? =
        url.toHttpUrlOrNull()?.newBuilder()?.setQueryParameter(key, value)?.build()?.toString()

    private val RUN_SOLVER_JS = """
        (function() {
          try {
            if (!window.__stJsc) {
              var libCode = AndroidEjs.getLibJs();
              var coreCode = AndroidEjs.getCoreJs();
              window.__stJsc = (new Function(
                libCode +
                "\nObject.assign(globalThis, lib);\n" +
                "if (lib && !lib.meriyah && lib.lib) { Object.assign(globalThis, lib.lib); }\n" +
                "var __st_req = typeof require === 'function' ? require : undefined;\n" +
                "var require = function(m) { if (lib && typeof lib === 'object' && Object.prototype.hasOwnProperty.call(lib, m)) return lib[m]; if (Object.prototype.hasOwnProperty.call(globalThis, m)) return globalThis[m]; if (__st_req) return __st_req(m); throw new Error('Cannot find module ' + m); };\n" +
                coreCode +
                "\nreturn typeof jsc === 'function' ? jsc : jsc.default;"
              ))();
            }
            var pid = AndroidEjs.getPlayerId();
            var reqs = JSON.parse(AndroidEjs.getRequestsJson());
            var keepPre = AndroidEjs.shouldKeepPreprocessed();
            var input;
            if (window.__stPre && window.__stPre.id === pid && window.__stPre.code) {
              input = { type: "preprocessed", preprocessed_player: window.__stPre.code, requests: reqs };
            } else {
              input = { type: "player", player: AndroidEjs.getPlayerJs(), requests: reqs, output_preprocessed: keepPre };
            }
            var out = window.__stJsc(input);
            if (keepPre && out && out.preprocessed_player) {
              window.__stPre = { id: pid, code: out.preprocessed_player };
              delete out.preprocessed_player;
            }
            AndroidEjs.onResult(JSON.stringify(out));
          } catch (e) {
            AndroidEjs.onError(String(e && e.stack ? e.stack : e));
          }
        })();
    """.trimIndent()
}
