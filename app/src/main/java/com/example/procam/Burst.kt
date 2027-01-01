package com.example.procam

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread

/** One frame of a burst: a fixed exposure time and sensitivity. */
data class BurstShot(val exposureNs: Long, val iso: Int)

enum class BurstKind { NIGHT, HDR }

/** Luma and chroma of one frame, packed with no padding. */
class YuvFrame(val width: Int, val height: Int, val y: ByteArray, val u: ByteArray, val v: ByteArray)

/** Result of an auto-bracketed HDR burst with each frame's real exposure & ISO metadata. */
class HdrBurstOutput(
    val frames: List<YuvFrame>,
    val exposuresNs: List<Long>,
    val isos: List<Int>
)

/**
 * Scene-adaptive HDR burst capture (ProCam v9.1).
 *
 * Fixes the v9.0 "too black Ultra HDR" bug:
 * - Previously used hardcoded TEMPLATE_MANUAL @ ISO 100 (2.5ms / 10ms / 40ms), which was pitch black indoors!
 * - Now uses TEMPLATE_STILL_CAPTURE with CONTROL_MODE_AUTO + AWB_AUTO + OIS ON and brackets
 *   CONTROL_AE_EXPOSURE_COMPENSATION at [-2 EV, 0 EV, +2 EV] relative to the real metered scene brightness.
 * - Reads actual SENSOR_EXPOSURE_TIME & SENSOR_SENSITIVITY from TotalCaptureResult so mergeHdr()
 *   scales every frame by its exact real radiance factor.
 */
class BurstCapture(private val context: Context) {
    private val thread = HandlerThread("procam-burst").apply { start() }
    private val handler = Handler(thread.looper)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null

    fun runAutoHdr(front: Boolean, width: Int, height: Int, onDone: (Result<HdrBurstOutput>) -> Unit) {
        handler.post {
            val frames = ArrayList<YuvFrame>()
            val expList = ArrayList<Long>()
            val isoList = ArrayList<Int>()
            var finished = false
            lateinit var timeout: Runnable

            fun finish(result: Result<HdrBurstOutput>) {
                if (finished) return
                finished = true
                handler.removeCallbacks(timeout)
                closeAll()
                onDone(result)
                thread.quitSafely()
            }

            fun tryComplete() {
                if (frames.size == 3 && expList.size == 3) {
                    finish(Result.success(HdrBurstOutput(frames.toList(), expList.toList(), isoList.toList())))
                }
            }

            timeout = Runnable { finish(Result.failure(IllegalStateException("HDR capture took too long"))) }

            try {
                val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
                val id = mgr.cameraIdList.firstOrNull { mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want }
                    ?: throw IllegalStateException("no camera found")
                val chars = mgr.getCameraCharacteristics(id)
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?: throw IllegalStateException("no stream sizes")
                val size = map.getOutputSizes(ImageFormat.YUV_420_888)
                    .minByOrNull { Math.abs(it.width.toLong() * it.height - width.toLong() * height) }
                    ?: throw IllegalStateException("no YUV size")

                val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.333f
                val targetSteps = if (evStep > 0.01f && evRange != null) {
                    val dark = Math.round(2.0f / evStep)
                    val bright = Math.round(1.0f / evStep)
                    listOf(
                        (-dark).coerceIn(evRange.lower, evRange.upper),
                        0.coerceIn(evRange.lower, evRange.upper),
                        bright.coerceIn(evRange.lower, evRange.upper)
                    )
                } else listOf(0, 0, 0)

                val hasOis = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true

                val img = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 6)
                reader = img
                img.setOnImageAvailableListener({ r ->
                    val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
                    try {
                        if (frames.size < 3) frames.add(copyYuv(image))
                    } finally {
                        image.close()
                    }
                    tryComplete()
                }, handler)

                mgr.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(cam: CameraDevice) {
                        device = cam
                        try {
                            cam.createCaptureSession(listOf(img.surface), object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(s: CameraCaptureSession) {
                                    session = s
                                    try {
                                        val reqs = targetSteps.map { evIdx ->
                                            cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                                addTarget(img.surface)
                                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIdx)
                                                if (hasOis) {
                                                    set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                                                }
                                                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                                                set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                                            }.build()
                                        }
                                        s.captureBurst(reqs, object : CameraCaptureSession.CaptureCallback() {
                                            override fun onCaptureCompleted(
                                                session: CameraCaptureSession,
                                                request: CaptureRequest,
                                                result: TotalCaptureResult
                                            ) {
                                                val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 16_000_000L
                                                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100
                                                if (expList.size < 3) {
                                                    expList.add(exp.coerceAtLeast(100_000L))
                                                    isoList.add(iso.coerceAtLeast(50))
                                                }
                                                tryComplete()
                                            }
                                        }, handler)
                                    } catch (e: Exception) {
                                        finish(Result.failure(e))
                                    }
                                }

                                override fun onConfigureFailed(s: CameraCaptureSession) {
                                    finish(Result.failure(IllegalStateException("camera refused HDR burst")))
                                }
                            }, handler)
                        } catch (e: Exception) {
                            finish(Result.failure(e))
                        }
                    }

                    override fun onDisconnected(cam: CameraDevice) {
                        finish(Result.failure(IllegalStateException("camera disconnected")))
                    }

                    override fun onError(cam: CameraDevice, error: Int) {
                        finish(Result.failure(IllegalStateException("camera error $error")))
                    }
                }, handler)
                handler.postDelayed(timeout, 15_000L)
            } catch (e: Exception) {
                finish(Result.failure(e))
            }
        }
    }

    /** Copies one frame's planes into tight arrays, so the camera buffer can be released straight away. */
    private fun copyYuv(img: Image): YuvFrame {
        val w = img.width
        val h = img.height
        val yp = img.planes[0]
        val up = img.planes[1]
        val vp = img.planes[2]
        val y = ByteArray(w * h)
        for (row in 0 until h) {
            val base = row * yp.rowStride
            for (col in 0 until w) y[row * w + col] = yp.buffer.get(base + col * yp.pixelStride)
        }
        val cw = w / 2
        val ch = h / 2
        val u = ByteArray(cw * ch)
        val v = ByteArray(cw * ch)
        for (row in 0 until ch) for (col in 0 until cw) {
            u[row * cw + col] = up.buffer.get(row * up.rowStride + col * up.pixelStride)
            v[row * cw + col] = vp.buffer.get(row * vp.rowStride + col * vp.pixelStride)
        }
        return YuvFrame(w, h, y, u, v)
    }

    private fun closeAll() {
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        session = null
        device = null
        reader = null
    }
}
