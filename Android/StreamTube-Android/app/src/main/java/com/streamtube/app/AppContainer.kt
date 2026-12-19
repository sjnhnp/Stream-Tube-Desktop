package com.streamtube.app

import android.content.ComponentName
import android.content.Context
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.streamtube.app.data.FeedRepository
import com.streamtube.app.data.LibraryRepository
import com.streamtube.app.data.YouTubeRepository
import com.streamtube.app.data.db.AppDatabase
import com.streamtube.app.data.net.NetworkOptions
import com.streamtube.app.data.prefs.K
import com.streamtube.app.data.prefs.SettingsRepository
import com.streamtube.app.data.services.DeArrow
import com.streamtube.app.data.services.ReturnYouTubeDislike
import com.streamtube.app.data.services.SponsorBlock
import com.streamtube.app.download.DownloadRepository
import com.streamtube.app.player.PlaybackService
import com.streamtube.app.player.PlayerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Hand-wired dependencies shared by the whole app. */
class AppContainer(val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val settings = SettingsRepository(context, scope)
    val db = AppDatabase.build(context)
    val account = com.streamtube.app.data.account.AccountRepository(secureStore(context))
    val youtube = YouTubeRepository(account)
    val library = LibraryRepository(db, settings)
    val feed = FeedRepository(db, youtube)
    val sponsorBlock = SponsorBlock()
    val dislikes = ReturnYouTubeDislike()
    val deArrow = DeArrow()
    val watchReporter = com.streamtube.app.data.account.WatchReporter(account, settings, scope)
    private val playerLazy = lazy { PlayerManager(context, scope, youtube, library, settings, sponsorBlock, watchReporter) }
    val player: PlayerManager get() = playerLazy.value
    fun isPlayerInitialized(): Boolean = playerLazy.isInitialized()

    /**
     * Application-scoped MediaController binding to [PlaybackService].
     * Kept on [AppContainer] rather than [MainActivity] so closing a PiP window
     * (which destroys the Activity) does not unbind and tear down the media session
     * or dismiss the notification playback controls.
     */
    private var controllerFuture: ListenableFuture<MediaController>? = null

    fun ensureMediaSession() {
        val existing = controllerFuture
        if (existing != null) {
            if (!existing.isDone) return
            val connected = runCatching { existing.get().isConnected }.getOrDefault(false)
            if (connected) return
            MediaController.releaseFuture(existing)
            controllerFuture = null
        }
        val appContext = context.applicationContext
        val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
        lateinit var future: ListenableFuture<MediaController>
        future = MediaController.Builder(appContext, token)
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
                    if (controllerFuture === future) {
                        controllerFuture = null
                    }
                }
            })
            .buildAsync()
        controllerFuture = future
    }

    fun releaseMediaSession() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
    }

    fun clearMemoryCaches() {
        youtube.clearCaches()
        sponsorBlock.clearCache()
        dislikes.clearCache()
        deArrow.clearCache()
        com.streamtube.app.data.innertube.EndScreen.clearCache()
        com.streamtube.app.ui.screens.watch.clearStoryboardCache()
        scope.launch { com.streamtube.app.data.innertube.WebViewJsChallengeSolver.releaseWebView() }
    }
    val downloads = DownloadRepository(context, db, settings)
    val engagement = com.streamtube.app.data.Engagement(this)
    val accountSync = com.streamtube.app.data.account.AccountSync(account, library)
    val updater = com.streamtube.app.data.update.AppUpdater(context, scope, settings)

    init {
        com.streamtube.app.data.innertube.WebViewJsChallengeSolver.init(context)
        scope.launch {
            var initialized = false
            settings.settings.map { listOf(it.ipv4Only, it.proxyType, it.proxyHost, it.proxyPort) }
                .distinctUntilChanged().collect {
                    val s = settings.current
                    val changed = initialized && (
                        NetworkOptions.ipv4Only != s.ipv4Only ||
                            NetworkOptions.proxyType != s.proxyType ||
                            NetworkOptions.proxyHost != s.proxyHost ||
                            NetworkOptions.proxyPort != s.proxyPort
                        )
                    NetworkOptions.ipv4Only = s.ipv4Only
                    NetworkOptions.proxyType = s.proxyType
                    NetworkOptions.proxyHost = s.proxyHost
                    NetworkOptions.proxyPort = s.proxyPort
                    initialized = true
                    if (changed) {
                        youtube.resetBotCheckFastPath()
                        scope.launch(Dispatchers.IO) { com.streamtube.app.data.net.Http.evictConnections() }
                    }
                }
        }
        scope.launch {
            settings.settings.map { it.contentLanguage to it.region }.distinctUntilChanged().collect { (lang, region) ->
                youtube.setLocale(lang, region)
                com.streamtube.app.data.innertube.InnerTube.language = com.streamtube.app.data.innertube.InnerTube.resolveLanguage(lang)
                com.streamtube.app.data.innertube.InnerTube.region = com.streamtube.app.data.innertube.InnerTube.resolveRegion(region)
            }
        }
        scope.launch {
            settings.settings.map { listOf(it.preferredCodec, it.forceOriginalAudio, it.captionsByDefault, it.captionLanguage) }
                .distinctUntilChanged().collect { if (playerLazy.isInitialized()) player.applyTrackPreferences() }
        }
        // Signing in (either way) brings the account's subscriptions and history in; so does each start.
        scope.launch {
            var wasSignedIn: Boolean? = null
            account.account.map { it != null }.distinctUntilChanged().collect { signedIn ->
                if (signedIn && wasSignedIn != null && wasSignedIn == false) accountSync.sync()
                else if (signedIn && wasSignedIn == null) accountSync.syncIfStale()
                if (signedIn && !com.streamtube.app.util.DeviceProfile.isLowRam(context)) {
                    // Warm the TV player script + sts on IO (no WebView created) so the first
                    // bot-check fallback skips the 2.7 MB download.
                    scope.launch(Dispatchers.IO) {
                        runCatching { com.streamtube.app.data.innertube.WebViewJsChallengeSolver.fetchTvPlayerScript() }
                    }
                }
                if (!signedIn) youtube.resetBotCheckFastPath()
                wasSignedIn = signedIn
            }
        }
        scope.launch {
            if (settings.current.sbUserId.isBlank()) {
                settings.edit { prefs ->
                    if (prefs[K.sbUserId].isNullOrBlank()) prefs[K.sbUserId] = SponsorBlock.newUserId()
                }
            }
        }
    }
}

/** The Keystore-backed store, or memory where there is no Keystore (unit tests). */
private fun secureStore(context: Context): com.streamtube.app.data.account.SecureStore =
    runCatching { java.security.KeyStore.getInstance("AndroidKeyStore").also { it.load(null) }; com.streamtube.app.data.account.KeystoreSecureStore(context) }
        .getOrElse { com.streamtube.app.data.account.MemorySecureStore() }
