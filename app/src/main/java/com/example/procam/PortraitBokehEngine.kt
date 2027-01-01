package com.example.procam

import android.content.Context
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * ProCam v21.0 — Upgraded Portrait Bokeh Engine (Exynos 1330 NNAPI + 2-core Cortex-A78 CPU fallback).
 *
 * Uses the two real MediaPipe TFLite segmentation models:
 *  - Primary:  `selfie_multiclass_256x256.tflite` (6 classes: hair/face/body/clothes vs bg)
 *  - Fallback: `selfie_segmenter.tflite` (ultra-fast binary person mask)
 *
 * v21.0 upgrades modeled on Vivo X500 Pro Max portrait frames:
 *  1. Dual-pass 5×5 weighted feather mask for cleaner hair strands & shoulder edges (no hard halos).
 *  2. 3-pass separable box blur approximating a smooth optical Gaussian bokeh kernel.
 *  3. Highlight disc lift in the blurred background so bright tree gaps/sunlight form creamy bokeh balls.
 *  4. Progressive edge falloff so subjects blend naturally instead of looking like flat cutouts.
 *  5. Subtle foreground micro-clarity pop (+0.12) strictly on high-confidence subject pixels (alpha > 0.78).
 *  6. 4 aperture stops: 1 = Soft (f/5.6), 2 = f/4.0, 3 = Med (f/2.8), 4 = Max (f/1.4).
 */
class PortraitBokehEngine(private val context: Context) {
    private var multiInterp: Interpreter? = null
    private var fastInterp: Interpreter? = null
    private var initAttempted = false
    private val initLock = Any()

    companion object {
        private const val TAG = "ProCam-Portrait"
        private const val MODEL_MULTI = "selfie_multiclass_256x256.tflite"
        private const val MODEL_FAST = "selfie_segmenter.tflite"
    }

    private fun ensureInitialized(): Boolean {
        synchronized(initLock) {
            if (multiInterp != null || fastInterp != null) return true
            if (initAttempted) return false
            initAttempted = true
            multiInterp = tryLoad(MODEL_MULTI)
            fastInterp = tryLoad(MODEL_FAST)
            Log.i(TAG, "Portrait ready (multi=${multiInterp != null}, fast=${fastInterp != null})")
            return multiInterp != null || fastInterp != null
        }
    }

    private fun tryLoad(assetName: String): Interpreter? {
        return try {
            val buf = mapAsset(assetName)
            try {
                val opts = Interpreter.Options().apply {
                    setNumThreads(2)
                    setUseNNAPI(true)
                }
                Interpreter(buf, opts)
            } catch (e: Throwable) {
                Log.w(TAG, "$assetName NNAPI unavailable, using 2-core Cortex-A78 CPU: ${e.message}")
                val cpuOpts = Interpreter.Options().apply { setNumThreads(2) }
                Interpreter(buf, cpuOpts)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed loading $assetName: ${e.message}")
            null
        }
    }

    private fun mapAsset(assetName: String): MappedByteBuffer {
        context.assets.openFd(assetName).use { fd ->
            FileInputStream(fd.fileDescriptor).use { fis ->
                return fis.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            }
        }
    }

    /**
     * Applies Portrait background blur to [f] in place.
     * @param blurLevel 1 = Soft (f/5.6), 2 = f/4.0, 3 = Med (f/2.8), 4 = Max (f/1.4)
     * @return tag string describing which model ran (or null if unavailable)
     */
    fun applyPortraitBokeh(f: YuvFrame, blurLevel: Int = 2): String? {
        if (!ensureInitialized()) return null
        val (interp, isMulti) = when {
            multiInterp != null -> multiInterp!! to true
            fastInterp != null -> fastInterp!! to false
            else -> return null
        }

        return try {
            val inShape = interp.getInputTensor(0).shape()
            val outShape = interp.getOutputTensor(0).shape()
            val inH = if (inShape.size >= 3) inShape[1] else 256
            val inW = if (inShape.size >= 3) inShape[2] else 256
            val outH = if (outShape.size >= 3) outShape[1] else 256
            val outW = if (outShape.size >= 3) outShape[2] else 256
            val outC = if (outShape.size >= 4) outShape[3] else 1

            val inputBuf = ByteBuffer.allocateDirect(4 * inH * inW * 3).order(ByteOrder.nativeOrder())
            val sw = f.width
            val sh = f.height
            val cw = sw / 2
            for (py in 0 until inH) {
                val sy = (py.toFloat() / inH * sh).toInt().coerceIn(0, sh - 1)
                val yRow = sy * sw
                val cRow = (sy / 2) * cw
                for (px in 0 until inW) {
                    val sx = (px.toFloat() / inW * sw).toInt().coerceIn(0, sw - 1)
                    val yy = (f.y[yRow + sx].toInt() and 0xFF).toFloat()
                    val uu = (f.u[cRow + (sx / 2)].toInt() and 0xFF) - 128f
                    val vv = (f.v[cRow + (sx / 2)].toInt() and 0xFF) - 128f
                    val r = ((yy + 1.402f * vv) / 255f).coerceIn(0f, 1f)
                    val g = ((yy - 0.344136f * uu - 0.714136f * vv) / 255f).coerceIn(0f, 1f)
                    val b = ((yy + 1.772f * uu) / 255f).coerceIn(0f, 1f)
                    inputBuf.putFloat(r)
                    inputBuf.putFloat(g)
                    inputBuf.putFloat(b)
                }
            }
            inputBuf.rewind()

            val outputBuf = ByteBuffer.allocateDirect(4 * outH * outW * outC).order(ByteOrder.nativeOrder())
            interp.run(inputBuf, outputBuf)
            outputBuf.rewind()

            val rawMask = FloatArray(outW * outH)
            if (isMulti && outC >= 2) {
                val logits = FloatArray(outC)
                for (i in 0 until outW * outH) {
                    var maxL = -Float.MAX_VALUE
                    for (c in 0 until outC) {
                        val v = outputBuf.float
                        logits[c] = v
                        if (v > maxL) maxL = v
                    }
                    var sumExp = 0f
                    for (c in 0 until outC) {
                        sumExp += exp((logits[c] - maxL).toDouble()).toFloat()
                    }
                    val bgProb = exp((logits[0] - maxL).toDouble()).toFloat() / sumExp.coerceAtLeast(1e-6f)
                    val p = (1f - bgProb).coerceIn(0f, 1f)
                    rawMask[i] = smoothStep(0.24f, 0.76f, p)
                }
            } else {
                for (i in 0 until outW * outH) {
                    val v = outputBuf.float
                    val fg = if (outC > 1) {
                        for (c in 1 until outC - 1) outputBuf.float
                        outputBuf.float
                    } else v
                    rawMask[i] = smoothStep(0.26f, 0.78f, fg.coerceIn(0f, 1f))
                }
            }

            // Dual-pass 5×5 weighted feather for natural hair strands & smooth shoulder edges
            val mask = featherWeighted5x5(featherWeighted5x5(rawMask, outW, outH), outW, outH)

            val level = blurLevel.coerceIn(1, 4)
            val downsample = when (level) {
                1 -> 4
                2 -> 6
                3 -> 8
                else -> 11
            }
            val radius = when (level) {
                1 -> 3
                2 -> 5
                3 -> 6
                else -> 8
            }
            val highlightBoost = when (level) {
                1 -> 0.08f
                2 -> 0.14f
                3 -> 0.20f
                else -> 0.26f
            }

            val bw = (sw / downsample).coerceAtLeast(64) and 1.inv()
            val bh = (sh / downsample).coerceAtLeast(64) and 1.inv()
            val bgSmall = upscaleYuv(f, bw, bh)

            // Lift bright highlights slightly before blurring to mimic optical bokeh discs
            for (i in bgSmall.y.indices) {
                val v = (bgSmall.y[i].toInt() and 0xFF).toFloat()
                if (v > 185f) {
                    val lift = (v - 185f) * highlightBoost
                    bgSmall.y[i] = (v + lift).roundToInt().coerceIn(0, 255).toByte()
                }
            }

            // 3-pass separable box blur approximates a smooth optical Gaussian kernel
            boxBlurPlane(bgSmall.y, bw, bh, radius)
            boxBlurPlane(bgSmall.y, bw, bh, radius)
            boxBlurPlane(bgSmall.y, bw, bh, (radius - 1).coerceAtLeast(2))
            val cRadius = (radius / 2).coerceAtLeast(2)
            boxBlurPlane(bgSmall.u, bw / 2, bh / 2, cRadius)
            boxBlurPlane(bgSmall.u, bw / 2, bh / 2, cRadius)
            boxBlurPlane(bgSmall.v, bw / 2, bh / 2, cRadius)
            boxBlurPlane(bgSmall.v, bw / 2, bh / 2, cRadius)
            val bgFull = upscaleYuv(bgSmall, sw, sh)

            // Keep a sharp copy for subtle subject micro-clarity pop
            val srcY = f.y.copyOf()

            // Progressive composite of sharp subject + creamy optical bokeh background
            for (py in 0 until sh) {
                val my = (py.toFloat() / sh * (outH - 1)).coerceIn(0f, (outH - 1).toFloat())
                val my0 = my.toInt()
                val my1 = (my0 + 1).coerceAtMost(outH - 1)
                val fy = my - my0
                val row = py * sw
                val rUp = (py - 1).coerceAtLeast(0) * sw
                val rDn = (py + 1).coerceAtMost(sh - 1) * sw
                for (px in 0 until sw) {
                    val mx = (px.toFloat() / sw * (outW - 1)).coerceIn(0f, (outW - 1).toFloat())
                    val mx0 = mx.toInt()
                    val mx1 = (mx0 + 1).coerceAtMost(outW - 1)
                    val fx = mx - mx0
                    val a00 = mask[my0 * outW + mx0]
                    val a10 = mask[my0 * outW + mx1]
                    val a01 = mask[my1 * outW + mx0]
                    val a11 = mask[my1 * outW + mx1]
                    val alpha = (a00 * (1f - fx) + a10 * fx) * (1f - fy) +
                        (a01 * (1f - fx) + a11 * fx) * fy

                    val idx = row + px
                    var fgY = (srcY[idx].toInt() and 0xFF).toFloat()

                    // Subtle subject micro-clarity strictly inside high-confidence foreground
                    if (alpha > 0.78f && px in 1 until sw - 1 && py in 1 until sh - 1) {
                        val avg = (
                            (srcY[rUp + px].toInt() and 0xFF) +
                                (srcY[rDn + px].toInt() and 0xFF) +
                                (srcY[row + px - 1].toInt() and 0xFF) +
                                (srcY[row + px + 1].toInt() and 0xFF)
                            ) * 0.25f
                        fgY = (fgY + (fgY - avg) * 0.14f).coerceIn(0f, 255f)
                    }

                    val bgY = (bgFull.y[idx].toInt() and 0xFF).toFloat()
                    // Smooth falloff curve avoids harsh sticker edges
                    val blendAlpha = smoothStep(0.05f, 0.95f, alpha)
                    f.y[idx] = (fgY * blendAlpha + bgY * (1f - blendAlpha))
                        .roundToInt().coerceIn(0, 255).toByte()
                }
            }

            val ch = sh / 2
            for (py in 0 until ch) {
                val my = (py.toFloat() / ch * (outH - 1)).coerceIn(0f, (outH - 1).toFloat()).toInt()
                val row = py * cw
                for (px in 0 until cw) {
                    val mx = (px.toFloat() / cw * (outW - 1)).coerceIn(0f, (outW - 1).toFloat()).toInt()
                    val alpha = smoothStep(0.05f, 0.95f, mask[my * outW + mx])
                    val idx = row + px
                    val fgU = (f.u[idx].toInt() and 0xFF).toFloat()
                    val bgU = (bgFull.u[idx].toInt() and 0xFF).toFloat()
                    val fgV = (f.v[idx].toInt() and 0xFF).toFloat()
                    val bgV = (bgFull.v[idx].toInt() and 0xFF).toFloat()
                    f.u[idx] = (fgU * alpha + bgU * (1f - alpha)).roundToInt().coerceIn(0, 255).toByte()
                    f.v[idx] = (fgV * alpha + bgV * (1f - alpha)).roundToInt().coerceIn(0, 255).toByte()
                }
            }
            val fStop = when (level) { 1 -> "f/5.6"; 2 -> "f/4.0"; 3 -> "f/2.8"; else -> "f/1.4" }
            if (isMulti) "Portrait·MC·$fStop" else "Portrait·$fStop"
        } catch (e: Throwable) {
            Log.w(TAG, "Portrait bokeh failed: ${e.message}")
            null
        }
    }

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun featherWeighted5x5(src: FloatArray, w: Int, h: Int): FloatArray {
        val kernel = floatArrayOf(1f, 4f, 6f, 4f, 1f)
        val tmp = FloatArray(w * h)
        for (py in 0 until h) {
            val row = py * w
            for (px in 0 until w) {
                var sum = 0f
                var wSum = 0f
                for (k in -2..2) {
                    val nx = (px + k).coerceIn(0, w - 1)
                    val kw = kernel[k + 2]
                    sum += src[row + nx] * kw
                    wSum += kw
                }
                tmp[row + px] = sum / wSum
            }
        }
        val out = FloatArray(w * h)
        for (py in 0 until h) {
            for (px in 0 until w) {
                var sum = 0f
                var wSum = 0f
                for (k in -2..2) {
                    val ny = (py + k).coerceIn(0, h - 1)
                    val kw = kernel[k + 2]
                    sum += tmp[ny * w + px] * kw
                    wSum += kw
                }
                out[py * w + px] = sum / wSum
            }
        }
        return out
    }

    private fun boxBlurPlane(data: ByteArray, w: Int, h: Int, r: Int) {
        if (w < 4 || h < 4 || r < 1) return
        val tmp = FloatArray(w * h)
        val diam = (r * 2 + 1).toFloat()
        for (py in 0 until h) {
            val row = py * w
            var sum = 0f
            for (k in -r..r) sum += (data[row + k.coerceIn(0, w - 1)].toInt() and 0xFF)
            tmp[row] = sum / diam
            for (px in 1 until w) {
                val oldV = (data[row + (px - r - 1).coerceIn(0, w - 1)].toInt() and 0xFF)
                val newV = (data[row + (px + r).coerceIn(0, w - 1)].toInt() and 0xFF)
                sum += newV - oldV
                tmp[row + px] = sum / diam
            }
        }
        for (px in 0 until w) {
            var sum = 0f
            for (k in -r..r) sum += tmp[k.coerceIn(0, h - 1) * w + px]
            data[px] = (sum / diam).roundToInt().coerceIn(0, 255).toByte()
            for (py in 1 until h) {
                val oldV = tmp[(py - r - 1).coerceIn(0, h - 1) * w + px]
                val newV = tmp[(py + r).coerceIn(0, h - 1) * w + px]
                sum += newV - oldV
                data[py * w + px] = (sum / diam).roundToInt().coerceIn(0, 255).toByte()
            }
        }
    }

    fun close() {
        synchronized(initLock) {
            runCatching { multiInterp?.close() }
            runCatching { fastInterp?.close() }
            multiInterp = null
            fastInterp = null
        }
    }
}
