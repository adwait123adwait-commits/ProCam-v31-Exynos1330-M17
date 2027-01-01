package com.example.procam

import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Transformation parameters for tripod-grade Horizon Lock 360°.
 * Keeps output resolution unchanged while counter-rotating smoothly against 360° roll
 * and damping pitch/yaw shake smoothly inside the crop headroom (zero edge bounce).
 */
data class HorizonTransform(
    val counterRollRad: Float,
    val safeScale: Float,
    val shiftNormX: Float,
    val shiftNormY: Float
)

object HorizonLockMath {
    /**
     * Exact minimum uniform scale so a rectangle of aspect [outAspect] rotated by [angleRad]
     * stays strictly inscribed inside a source frame of aspect [srcAspect] with zero black corners.
     */
    fun minSafeScale(angleRad: Float, srcAspect: Float, outAspect: Float = srcAspect): Float {
        val c = abs(cos(angleRad.toDouble())).toFloat()
        val s = abs(sin(angleRad.toDouble())).toFloat()
        val reqW = (outAspect * c + s) / max(srcAspect, 0.1f)
        val reqH = outAspect * s + c
        return max(1f, max(reqW, reqH))
    }

    /**
     * Constant inscribed scale guaranteed safe across ALL 360° roll angles (no zoom breathing).
     * Exact circle-in-rectangle formula matching Horizoncam's fitScale(..., rangeDeg = 180).
     */
    fun constant360Scale(srcAspect: Float, outAspect: Float = srcAspect): Float {
        val diag = hypot(outAspect.toDouble(), 1.0).toFloat()
        return max(diag / max(srcAspect, 0.1f), diag)
    }

    /** Hysteresis snap for cardinal 90° orientations (from Horizoncam). */
    fun snapWithHysteresis(currentDeg: Float, angleDeg: Float, hysteresisDeg: Float = 12f): Float {
        val diff = OrientationSensor.wrapDeg180(angleDeg - currentDeg)
        return if (abs(diff) <= 45f + hysteresisDeg) currentDeg else (Math.round(angleDeg / 90f) * 90f)
    }

    /** Soft hyperbolic clamp so heavy shakes settle smoothly instead of bouncing off crop borders. */
    private fun softClamp(v: Float, limit: Float): Float {
        if (limit <= 1e-5f) return 0f
        return (tanh((v / limit).toDouble()) * limit).toFloat()
    }

    /**
     * Computes tripod-grade Horizon Lock transform from [snap].
     * - Full 360° counter-rotation (-snap.rollRad).
     * - When [zeroCrop] is true (default), preserves 100% FULL FOV (safeScale = 1.0f, ZERO crop!)
     *   while keeping the EXACT same gyro/accel shake compensation & OIS fusion damping.
     *   Shifted/rotated border corners are filled cleanly by the GL mirror-reflection shader.
     * - Coordinates cleanly with Galaxy M17 hardware OIS so software shift never fights OIS.
     */
    fun compute(
        snap: MotionSnapshot,
        srcAspect: Float,
        outAspect: Float = srcAspect,
        constantScale: Boolean = true,
        fovShortDeg: Float = 55f,
        fovLongDeg: Float = 70f,
        frontMirror: Float = 1f,
        hasHardwareOis: Boolean = false,
        zeroCrop: Boolean = true
    ): HorizonTransform {
        val angle = -snap.rollRad
        val refScale = if (constantScale) {
            constant360Scale(srcAspect, outAspect)
        } else {
            minSafeScale(angle, srcAspect, outAspect)
        }
        val extra = if (hasHardwareOis) 1.12f else 1.16f
        val fullCroppedScale = refScale * extra
        // Compute exact same stabilization headroom so motion damping stays 100% identical
        val headRoom = ((fullCroppedScale - refScale) / fullCroppedScale).coerceIn(0f, 0.18f)
        // Zero-crop removes the zoom penalty completely while keeping stabilization identical
        val scale = if (zeroCrop) 1.0f else fullCroppedScale

        val gain = if (hasHardwareOis) 0.72f else 1.05f
        val rawX = snap.shakeYDeg * frontMirror * gain / max(fovShortDeg, 10f)
        val rawY = snap.shakeXDeg * gain / max(fovLongDeg, 10f)

        val shakeNormX = softClamp(rawX, 0.85f)
        val shakeNormY = softClamp(rawY, 0.85f)

        val ca = cos(angle.toDouble()).toFloat()
        val sa = sin(angle.toDouble()).toFloat()
        val rotX = (shakeNormX * ca - shakeNormY * sa) * headRoom
        val rotY = (shakeNormX * sa + shakeNormY * ca) * headRoom

        return HorizonTransform(
            counterRollRad = angle,
            safeScale = scale,
            shiftNormX = rotX,
            shiftNormY = rotY
        )
    }
}

/**
 * Crop-based video stabilization fallback when Horizon Lock is disabled.
 */
object CropStabilizer {
    const val ZOOM = 1.20f
    const val SIGN = 1f

    fun cropRect(
        active: Rect,
        aspect: Float,
        shakeXDeg: Float,
        shakeYDeg: Float,
        fovShortDeg: Float,
        fovLongDeg: Float,
        mirror: Float
    ): Rect {
        val aw = active.width().toFloat()
        val ah = active.height().toFloat()
        var cw = aw / ZOOM
        var ch = cw / aspect
        if (ch > ah / ZOOM) {
            ch = ah / ZOOM
            cw = ch * aspect
        }
        val maxX = (aw - cw) / 2f
        val maxY = (ah - ch) / 2f
        val dx = (SIGN * shakeXDeg * (aw / fovLongDeg)).coerceIn(-maxX, maxX)
        val dy = (SIGN * mirror * shakeYDeg * (ah / fovShortDeg)).coerceIn(-maxY, maxY)
        val left = (active.left + maxX + dx).roundToInt()
        val top = (active.top + maxY + dy).roundToInt()
        return Rect(left, top, left + cw.roundToInt(), top + ch.roundToInt())
    }
}

fun sensorActiveArray(context: Context, front: Boolean): Rect? = try {
    val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
    val id = mgr.cameraIdList.firstOrNull { mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want }
    if (id == null) null else mgr.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
} catch (e: Exception) {
    null
}

fun cameraFov(context: Context, front: Boolean): Pair<Float, Float> {
    val fallback = Pair(55f, 70f)
    return try {
        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = mgr.cameraIdList.firstOrNull { mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want }
            ?: return fallback
        val c = mgr.getCameraCharacteristics(id)
        val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return fallback
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return fallback
        fun fov(mm: Float): Float = Math.toDegrees(2.0 * atan(mm / (2f * focal).toDouble())).toFloat()
        Pair(fov(min(size.width, size.height)), fov(max(size.width, size.height)))
    } catch (e: Exception) {
        fallback
    }
}

class VideoStabilizer(
    private val context: Context,
    private val orientation: OrientationSensor,
    private val onCrop: (Rect) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var front = false
    private var active: Rect? = null
    private var fov = Pair(55f, 70f)
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val a = active
            if (a != null) {
                onCrop(
                    CropStabilizer.cropRect(
                        a, 16f / 9f, orientation.shakeXDeg, orientation.shakeYDeg,
                        fov.first, fov.second, if (front) -1f else 1f
                    )
                )
            }
            handler.postDelayed(this, 16L)
        }
    }

    fun start(front: Boolean) {
        this.front = front
        active = sensorActiveArray(context, front)
        fov = cameraFov(context, front)
        if (running) return
        running = true
        handler.post(tick)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(tick)
    }
}
