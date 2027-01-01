package com.example.procam

import android.util.Log
import androidx.camera.core.CameraInfo
import androidx.camera.core.ImageCapture

/*
 * Full 50MP sensor mode. The two calls below only exist in some CameraX releases, so they are looked up by name
 * at run time instead of being compiled in. If this CameraX build doesn't have them, the app keeps the 12MP
 * binned mode and says so in the status line. Nothing here can stop the app from building.
 */

/** True if this phone can take photos with its full sensor (50MP on the Samsung Galaxy M17 / Exynos 1330 class of sensor). */
fun ultraHighResSupported(info: CameraInfo): Boolean = try {
    val caps = ImageCapture.getImageCaptureCapabilities(info)
    caps.javaClass.getMethod("isUltraHighResolutionSensorSupported").invoke(caps) as Boolean
} catch (e: Exception) {
    Log.i("ProCam", "50MP support check unavailable: ${e.message}")
    false
}

/** Asks CameraX for the full sensor when [enabled] and this CameraX build supports it. */
fun ImageCapture.Builder.setUltraHighRes(enabled: Boolean): ImageCapture.Builder {
    if (!enabled) return this
    return try {
        this.javaClass.getMethod("setUltraHighResolutionSensorEnabled", java.lang.Boolean.TYPE)
            .invoke(this, true) as ImageCapture.Builder
    } catch (e: Exception) {
        Log.i("ProCam", "50MP capture unavailable: ${e.message}")
        this
    }
}

/** Photos above this many pixels are saved without the colour and sharpening pass. */
const val MAX_PROCESSED_PIXELS = 20_000_000
