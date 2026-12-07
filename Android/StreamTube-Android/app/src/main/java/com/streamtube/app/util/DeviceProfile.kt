package com.streamtube.app.util

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorManager

/** Hardware capability checks used to tune buffers, caches and defaults on constrained devices. */
object DeviceProfile {
    private const val LOW_RAM_BYTES = 3L * 1024 * 1024 * 1024 // <= 3 GiB (e.g. 2 GiB Android 9 car head units)

    /** True on Android Go / low-RAM devices or devices with <= 3 GiB physical RAM. */
    fun isLowRam(context: Context): Boolean = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return@runCatching false
        if (am.isLowRamDevice) return@runCatching true
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        info.totalMem in 1L..LOW_RAM_BYTES
    }.getOrDefault(false)

    /** True when running on an Android Automotive / car UI mode head unit. */
    fun isCarDevice(context: Context): Boolean = runCatching {
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)) return@runCatching true
        val ui = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        ui?.currentModeType == Configuration.UI_MODE_TYPE_CAR
    }.getOrDefault(false)

    /** False on fixed displays (many car head units / TV boxes) that lack an accelerometer. */
    fun hasAccelerometer(context: Context): Boolean = runCatching {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return@runCatching true
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
    }.getOrDefault(true)

    /** Devices where forcing 90-degree landscape rotation on fullscreen is undesirable by default. */
    fun prefersFixedOrientation(context: Context): Boolean =
        isCarDevice(context) || !hasAccelerometer(context) || context.resources.configuration.smallestScreenWidthDp >= 600
}
