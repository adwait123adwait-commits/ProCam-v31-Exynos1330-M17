package com.example.procam

import android.content.Context
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * On-device EfficientDet-Lite0 Object Detector (ProCam v15.0).
 *
 * Uses your bundled quantized `efficientdet_lite0.tflite` (4.6 MB) accelerated for
 * Samsung Exynos 1330 (NNAPI + 2× Cortex-A78 threads).
 * Identifies what is inside the photo (person, potted plant, cat, dog, flower/vase, car, etc.)
 * so AdaptivePhotoAI can tailor scene enhancement automatically!
 */
class ObjectDetectorTflite(private val context: Context) {
    data class Detection(val label: String, val score: Float)

    private var interpreter: Interpreter? = null
    private var initAttempted = false
    private val initLock = Any()

    companion object {
        private const val TAG = "EfficientDet-E1330"
        private const val MODEL_ASSET = "efficientdet_lite0.tflite"
        private const val INPUT_SIZE = 320

        // Standard COCO labels for EfficientDet-Lite0 class IDs
        private val COCO_LABELS = arrayOf(
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
            "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat",
            "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack",
            "umbrella", "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball",
            "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket",
            "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
            "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair",
            "couch", "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse",
            "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink", "refrigerator",
            "book", "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush"
        )
    }

    private fun ensureInitialized(): Boolean {
        synchronized(initLock) {
            if (interpreter != null) return true
            if (initAttempted) return false
            initAttempted = true
            return try {
                val modelBuf = loadMappedModel(MODEL_ASSET)
                val opts = Interpreter.Options().apply {
                    setNumThreads(2) // 2× Cortex-A78 cores on Exynos 1330
                    setUseNNAPI(true)
                }
                interpreter = Interpreter(modelBuf, opts)
                true
            } catch (e: Throwable) {
                Log.w(TAG, "EfficientDet init fallback (CPU): ${e.message}")
                runCatching {
                    val modelBuf = loadMappedModel(MODEL_ASSET)
                    interpreter = Interpreter(modelBuf, Interpreter.Options().apply { setNumThreads(2) })
                    true
                }.getOrDefault(false)
            }
        }
    }

    private fun loadMappedModel(assetName: String): MappedByteBuffer {
        val afd = context.assets.openFd(assetName)
        FileInputStream(afd.fileDescriptor).use { fis ->
            val ch = fis.channel
            return ch.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
        }
    }

    /** Detects the highest-confidence object in [frame], or null if none exceeds [minScore]. */
    fun detectTopObject(frame: YuvFrame, minScore: Float = 0.35f): Detection? {
        if (!ensureInitialized()) return null
        val tfl = interpreter ?: return null
        return try {
            val w = frame.width
            val h = frame.height
            val cw = w / 2
            val inBuf = ByteBuffer.allocateDirect(1 * INPUT_SIZE * INPUT_SIZE * 3).order(ByteOrder.nativeOrder())
            for (y in 0 until INPUT_SIZE) {
                val sy = ((y + 0.5f) * h / INPUT_SIZE).toInt().coerceIn(0, h - 1)
                val yRow = sy * w
                val cRow = (sy / 2) * cw
                for (x in 0 until INPUT_SIZE) {
                    val sx = ((x + 0.5f) * w / INPUT_SIZE).toInt().coerceIn(0, w - 1)
                    val yy = (frame.y[yRow + sx].toInt() and 0xFF).toFloat()
                    val uu = (frame.u[cRow + (sx / 2)].toInt() and 0xFF) - 128f
                    val vv = (frame.v[cRow + (sx / 2)].toInt() and 0xFF) - 128f
                    val r = (yy + 1.402f * vv).toInt().coerceIn(0, 255)
                    val g = (yy - 0.344136f * uu - 0.714136f * vv).toInt().coerceIn(0, 255)
                    val b = (yy + 1.772f * uu).toInt().coerceIn(0, 255)
                    inBuf.put(r.toByte())
                    inBuf.put(g.toByte())
                    inBuf.put(b.toByte())
                }
            }
            inBuf.rewind()

            val locations = Array(1) { Array(25) { FloatArray(4) } }
            val classes = Array(1) { FloatArray(25) }
            val scores = Array(1) { FloatArray(25) }
            val count = FloatArray(1)
            val outputs = mapOf(
                0 to locations,
                1 to classes,
                2 to scores,
                3 to count
            )
            tfl.runForMultipleInputsOutputs(arrayOf(inBuf), outputs)

            var bestScore = minScore
            var bestLabel: String? = null
            val n = count[0].toInt().coerceIn(0, 25)
            for (i in 0 until n) {
                val s = scores[0][i]
                if (s > bestScore) {
                    val cid = classes[0][i].toInt()
                    if (cid in COCO_LABELS.indices) {
                        bestScore = s
                        bestLabel = COCO_LABELS[cid]
                    }
                }
            }
            bestLabel?.let { Detection(it, bestScore) }
        } catch (e: Throwable) {
            Log.w(TAG, "EfficientDet inference skipped: ${e.message}")
            null
        }
    }

    fun close() {
        runCatching { interpreter?.close() }
        interpreter = null
    }
}
