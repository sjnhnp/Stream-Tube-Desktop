package com.streamtube.app.ui.screens.account

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.streamtube.app.data.account.AccountRepository
import com.streamtube.app.ui.LocalContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI

/** Pages the sign-in may show. Everything else opens in the user's browser instead. */
internal fun isSignInHost(url: Uri?): Boolean {
    if (url == null || url.scheme != "https") return false
    val host = url.host?.lowercase() ?: return false
    return host == "google.com" || host.endsWith(".google.com") ||
        Regex("""([a-z0-9-]+\.)?google\.[a-z]{2,3}(\.[a-z]{2})?""").matches(host) ||
        host == "youtube.com" || host.endsWith(".youtube.com") ||
        host == "gstatic.com" || host.endsWith(".gstatic.com")
}

/** True only once the WebView has actually landed on YouTube (not mid-redirect on accounts.youtube.com or /signin). */
internal fun isYouTubeLandingUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
    val host = uri.host?.lowercase().orEmpty()
    if (host != "youtube.com" && host != "www.youtube.com" && host != "m.youtube.com") return false
    val path = uri.path.orEmpty().lowercase()
    return !path.startsWith("/signin") && !path.startsWith("/accounts/") && !path.startsWith("/oops")
}

/** True when the WebView landed on YouTube's red `/oops` sign-in error page. */
internal fun isYouTubeOopsUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    val host = uri.host?.lowercase().orEmpty()
    if (host != "youtube.com" && host != "www.youtube.com" && host != "m.youtube.com") return false
    return uri.path.orEmpty().lowercase().startsWith("/oops")
}

/** Strips Android WebView markers (`; wv` and `Version/4.0`) so Google/YouTube treat it as Chrome Mobile. */
internal fun cleanWebViewUserAgent(ua: String): String =
    ua.replace("; wv", "")
        .replace(Regex("""\s+Version/\d+(?:\.\d+)*"""), "")
        .trim()

// Start on m.youtube.com/signin rather than jumping straight to accounts.google.com/ServiceLogin?app=desktop:
// YouTube sets its required pre-login cookies (__Secure-YNID, YSC, VISITOR_INFO1_LIVE) and redirects with
// ltmpl=mobile&app=m&noapp=1, avoiding the red "There was an issue signing you into YouTube" (/oops) page.
private const val SIGN_IN_URL = "https://m.youtube.com/signin"
// Official YouTube recovery URL when /signin?action_handle_signin=true hits /oops (e.g. Brand Account channel conflict).
private const val OOPS_RECOVERY_URL =
    "https://www.youtube.com/signin?action_handle_signin=true&skip_identity_prompt=False&next=/channel_switcher"

private const val MAX_COOKIES_TXT_BYTES = 2 * 1024 * 1024

internal suspend fun readCookiesFileText(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    context.contentResolver.openInputStream(uri)?.use { stream ->
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(chunk)
            if (n <= 0) break
            total += n
            if (total > MAX_COOKIES_TXT_BYTES) throw IOException("cookies.txt file is too large (max 2 MB)")
            buf.write(chunk, 0, n)
        }
        buf.toString(Charsets.UTF_8.name())
    } ?: throw IOException("Couldn't read that file")
}

private fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

/** Removes everything the sign-in page left in the app's WebView storage. */
internal fun wipeWebViewData(webView: WebView?) {
    CookieManager.getInstance().apply { removeAllCookies(null); flush() }
    WebStorage.getInstance().deleteAllData()
    webView?.apply { clearCache(true); clearHistory(); clearFormData() }
}

internal fun parseCookies(header: String?): Map<String, String> =
    header.orEmpty().split(';').mapNotNull { part ->
        val i = part.indexOf('=')
        if (i <= 0) null else part.substring(0, i).trim() to part.substring(i + 1).trim()
    }.toMap()

/** Merges cookie headers from YouTube subdomains; later entries win on duplicate keys. */
internal fun mergeCookieHeaders(vararg headers: String?): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for (h in headers) out.putAll(parseCookies(h))
    return out
}

internal fun readYouTubeCookies(): Map<String, String> {
    val cm = CookieManager.getInstance()
    runCatching { cm.flush() }
    return mergeCookieHeaders(
        cm.getCookie("https://youtube.com"),
        cm.getCookie("https://m.youtube.com"),
        cm.getCookie("https://www.youtube.com"),
    )
}

/**
 * Google's sign-in page in a WebView, for the browser session (comments). Once YouTube shows the
 * signed-in page, its cookies are handed to [AccountRepository.connectWeb] and the WebView's own
 * copy is deleted.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebSignInScreen(onDone: (String?) -> Unit) {
    val c = LocalContainer.current
    val context = LocalContext.current
    var progress by remember { mutableFloatStateOf(0f) }
    var host by remember { mutableStateOf("m.youtube.com") }
    var currentUrl by remember { mutableStateOf(SIGN_IN_URL) }
    var finishing by remember { mutableStateOf(false) }
    var connectError by remember { mutableStateOf<String?>(null) }
    var hitOops by remember { mutableStateOf(false) }
    var triedOopsRecovery by remember { mutableStateOf(false) }
    var webView by remember { mutableStateOf<WebView?>(null) }

    val importCookiesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || finishing) return@rememberLauncherForActivityResult
        finishing = true
        connectError = null
        c.scope.launch {
            val result = runCatching {
                val text = readCookiesFileText(context, uri)
                c.account.importCookiesTxt(text)
            }
            result.fold(
                onSuccess = { acc ->
                    wipeWebViewData(webView)
                    onDone("Connected as ${acc.name}")
                },
                onFailure = { err ->
                    finishing = false
                    connectError = err.message ?: "Couldn't import cookies.txt"
                },
            )
        }
    }

    // Keep the password page out of screenshots and the recent-apps preview.
    DisposableEffect(Unit) {
        val window = context.activity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            wipeWebViewData(webView)
            webView?.destroy()
        }
    }

    fun capture(view: WebView, manual: Boolean = false) {
        if (finishing) return
        val cookies = readYouTubeCookies()
        val ready = if (manual) {
            AccountRepository.hasLogin(cookies)
        } else {
            AccountRepository.hasLogin(cookies) && cookies.containsKey("LOGIN_INFO")
        }
        if (!ready) {
            if (manual) {
                connectError = "Couldn't find signed-in YouTube cookies yet (found ${cookies.size} cookies). Wait for YouTube to finish loading and tap ✓ again."
            }
            return
        }
        finishing = true
        connectError = null
        // The page's own session id, for brand accounts (as the desktop app reads it).
        view.evaluateJavascript(
            "(function(){try{return (window.ytcfg&&ytcfg.get('LOGGED_IN')===true)?(ytcfg.get('DELEGATED_SESSION_ID')||''):''}catch(e){return ''}})()",
        ) { raw ->
            val pageId = raw?.trim('"')?.takeIf { it.isNotEmpty() && it.length <= 32 && it.all(Char::isDigit) }
            c.scope.launch {
                val result = runCatching { c.account.connectWeb(cookies, pageId) }
                result.fold(
                    onSuccess = { acc ->
                        wipeWebViewData(view)
                        onDone("Connected as ${acc.name}")
                    },
                    onFailure = { err ->
                        // Keep the WebView & cookies alive so redirects can finish or user can retry with ✓.
                        finishing = false
                        connectError = err.message ?: "Couldn't connect Google session"
                    },
                )
            }
        }
    }

    BackHandler {
        val w = webView
        when {
            finishing -> Unit
            w != null && w.canGoBack() -> w.goBack()
            w != null && AccountRepository.hasLogin(readYouTubeCookies()) -> capture(w, manual = true)
            else -> onDone(null)
        }
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = {
                val w = webView
                if (w != null && !finishing && AccountRepository.hasLogin(readYouTubeCookies())) {
                    capture(w, manual = true)
                } else {
                    onDone(null)
                }
            }) { Icon(Icons.Filled.Close, "Cancel") }
            Column(Modifier.weight(1f)) {
                Text("Sign in to YouTube", style = MaterialTheme.typography.titleMedium, maxLines = 1)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(Icons.Filled.Lock, null, Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(host, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (!finishing && isYouTubeLandingUrl(currentUrl)) {
                IconButton(onClick = { webView?.let { capture(it, manual = true) } }) {
                    Icon(Icons.Filled.Check, "Finish sign-in")
                }
            } else {
                Spacer(Modifier.width(12.dp))
            }
        }
        connectError?.let { msg ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                if (hitOops && !finishing) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            hitOops = false
                            triedOopsRecovery = false
                            connectError = null
                            webView?.let { w ->
                                CookieManager.getInstance().removeAllCookies {
                                    w.post { w.loadUrl(SIGN_IN_URL) }
                                }
                            }
                        }) { Text("Retry") }
                        TextButton(onClick = {
                            importCookiesLauncher.launch(arrayOf("text/*", "application/octet-stream", "*/*"))
                        }) { Text("Import cookies.txt") }
                    }
                }
            }
        }
        AnimatedVisibility(progress in 0.01f..0.99f, enter = fadeIn(), exit = fadeOut()) {
            LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth())
        }
        Box(Modifier.fillMaxSize()) {
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            @Suppress("DEPRECATION")
                            databaseEnabled = true
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            allowFileAccess = false
                            allowContentAccess = false
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            setSupportMultipleWindows(false)
                            javaScriptCanOpenWindowsAutomatically = false
                            setGeolocationEnabled(false)
                            // Google turns embedded browsers away by their "; wv" and "Version/4.0" markers;
                            // the engine itself is Chrome.
                            userAgentString = cleanWebViewUserAgent(userAgentString)
                        }
                        CookieManager.getInstance().setAcceptCookie(true)
                        // Google sets youtube.com auth cookies across domains during ServiceLogin;
                        // all WebView storage is wiped immediately on exit.
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                val url = request.url
                                if (isSignInHost(url)) return false
                                // Never hand off YouTube/intent deep links to the external YouTube app during sign-in.
                                val scheme = url.scheme?.lowercase().orEmpty()
                                if (scheme != "https" && scheme != "http") return true
                                // Help links and non-Google pages open in the user's browser instead.
                                runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                return true
                            }

                            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                                if (url != null) currentUrl = url
                                host = Uri.parse(url).host.orEmpty()
                            }

                            override fun onPageFinished(view: WebView, url: String?) {
                                if (url != null) currentUrl = url
                                host = Uri.parse(url).host.orEmpty()
                                if (isYouTubeOopsUrl(url)) {
                                    if (!triedOopsRecovery) {
                                        triedOopsRecovery = true
                                        view.post { view.loadUrl(OOPS_RECOVERY_URL) }
                                        return
                                    }
                                    hitOops = true
                                    val googleCookies = parseCookies(CookieManager.getInstance().getCookie("https://accounts.google.com"))
                                    connectError = if (AccountRepository.hasLogin(googleCookies)) {
                                        "Google sign-in succeeded, but YouTube returned /oops. Ensure google.com and youtube.com use the same clean proxy node (or Global mode), or import cookies.txt."
                                    } else {
                                        "YouTube returned /oops. Switch to a clean proxy node (same node for Google & YouTube) and retry, or import cookies.txt."
                                    }
                                    return
                                }
                                if (isYouTubeLandingUrl(url)) {
                                    hitOops = false
                                    capture(view, manual = false)
                                    // Retry shortly in case CookieManager finishes persisting or SPA JS sets cookies late.
                                    view.postDelayed({
                                        if (!finishing && view.isAttachedToWindow && isYouTubeLandingUrl(view.url)) {
                                            capture(view, manual = false)
                                        }
                                    }, 1_500L)
                                }
                            }

                            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                                if (url != null) currentUrl = url
                                host = Uri.parse(url).host.orEmpty()
                                if (isYouTubeLandingUrl(url)) capture(view, manual = false)
                            }
                        }
                        webChromeClient = object : android.webkit.WebChromeClient() {
                            override fun onProgressChanged(view: WebView, newProgress: Int) { progress = newProgress / 100f }
                        }
                        webView = this
                        // Wait for old cookies to finish clearing before starting ServiceLogin so
                        // asynchronous deletion cannot race with newly written sign-in cookies.
                        WebStorage.getInstance().deleteAllData()
                        clearCache(true)
                        clearHistory()
                        clearFormData()
                        CookieManager.getInstance().removeAllCookies {
                            post { if (isAttachedToWindow || webView === this) loadUrl(SIGN_IN_URL) }
                        }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (finishing) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(16.dp))
                        Text("Connecting your account…", style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }
}
