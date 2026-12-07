package com.streamtube.app

import android.app.Application
import android.content.ComponentCallbacks2
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowRgb565
import coil3.request.crossfade
import com.streamtube.app.data.net.Http
import com.streamtube.app.data.net.NewPipeDownloader
import com.streamtube.app.util.DeviceProfile
import org.schabi.newpipe.extractor.NewPipe

class StreamTubeApp : Application(), SingletonImageLoader.Factory {
    lateinit var container: AppContainer
        private set

    private var lowRam: Boolean = false

    override fun onCreate() {
        super.onCreate()
        lowRam = DeviceProfile.isLowRam(this)
        Http.init(cacheDir, lowRam)
        NewPipe.init(NewPipeDownloader())
        container = AppContainer(this)
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .components {
            add(OkHttpNetworkFetcherFactory(callFactory = { Http.client }))
            // Animated WebP / GIF in comments (skipped on <=3 GiB low-RAM devices to prevent OOM).
            if (!lowRam) {
                if (android.os.Build.VERSION.SDK_INT >= 28) add(coil3.gif.AnimatedImageDecoder.Factory()) else add(coil3.gif.GifDecoder.Factory())
            }
        }
        .memoryCache { MemoryCache.Builder().maxSizePercent(context, if (lowRam) 0.10 else 0.20).build() }
        .diskCache { DiskCache.Builder().directory(cacheDir.resolve("images")).maxSizeBytes(if (lowRam) 50L * 1024 * 1024 else 200L * 1024 * 1024).build() }
        .allowRgb565(lowRam)
        .apply { if (lowRam) crossfade(false) else crossfade(180) }
        .build()

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW || level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            runCatching { SingletonImageLoader.get(this).memoryCache?.clear() }
            if (::container.isInitialized) container.clearMemoryCaches()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        runCatching { SingletonImageLoader.get(this).memoryCache?.clear() }
        if (::container.isInitialized) container.clearMemoryCaches()
    }
}
