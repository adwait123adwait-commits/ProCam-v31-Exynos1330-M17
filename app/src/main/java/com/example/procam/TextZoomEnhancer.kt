package com.example.procam

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * ProCam v17.0 — Zoomed Text Clarity & Overall Sharpness Engine + Offline Word Verification.
 *
 * Combines:
 *  1. Adaptive Sauvola-inspired local mean/variance analysis (7×7) to detect high-contrast
 *     text strokes & fine edges while keeping flat sky/wall noise untouched.
 *  2. Dual-scale ink-contrast restoration + fine-edge peaking, parameterized by zoom factor
 *     (tuned strongly for 5× and 10× zoom!) and live weights from OnDevicePhotoTrainer.
 *  3. Offline ML Kit Text Recognition (Latin) to read and verify actual visible words in
 *     zoomed shots so you can confirm they make sense immediately (never invents fake words!).
 */
object TextZoomEnhancer {
    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    /**
     * Enhances text legibility and overall edge sharpness on a zoomed YUV frame in place.
     */
    fun enhanceZoomTextAndSharpness(
        f: YuvFrame,
        zoomFactor: Float,
        sigma: Float,
        weights: OnDevicePhotoTrainer.LearnedWeights
    ) {
        val w = f.width
        val h = f.height
        val y = f.y
        if (w < 9 || h < 9 || zoomFactor < 1.3f) return

        val src = y.copyOf()
        val n = w * h
        val meanH = FloatArray(n)
        val sqH = FloatArray(n)

        // Separable 7-tap box sum for fast local mean & variance (Sauvola text detector!)
        for (py in 0 until h) {
            val row = py * w
            var s = 0f
            var sq = 0f
            for (k in -3..3) {
                val px = k.coerceIn(0, w - 1)
                val v = (src[row + px].toInt() and 0xFF).toFloat()
                s += v
                sq += v * v
            }
            meanH[row] = s
            sqH[row] = sq
            for (px in 1 until w) {
                val oldX = (px - 4).coerceIn(0, w - 1)
                val newX = (px + 3).coerceIn(0, w - 1)
                val vo = (src[row + oldX].toInt() and 0xFF).toFloat()
                val vn = (src[row + newX].toInt() and 0xFF).toFloat()
                s += vn - vo
                sq += vn * vn - vo * vo
                meanH[row + px] = s
                sqH[row + px] = sq
            }
        }

        val inv49 = 1f / 49f
        val zoomBoost = when {
            zoomFactor >= 8f -> 1.05f
            zoomFactor >= 4.5f -> 0.90f
            else -> 0.68f
        }
        val fineGain = (weights.fineSharpGain * zoomBoost).coerceIn(0.35f, 1.55f)
        val contrastGain = (weights.localContrastGain * zoomBoost).coerceIn(0.18f, 0.85f)
        val flatAlpha = weights.flatDegrainAlpha.coerceIn(0.15f, 0.65f)
        val edgeGate = (sigma * weights.edgeGateScale * 1.25f).coerceIn(3.5f, 18.0f)
        val textStdGate = (sigma * 1.65f).coerceIn(7.0f, 26.0f)

        for (py in 3 until h - 3) {
            val row = py * w
            val rUp = (py - 1) * w
            val rDn = (py + 1) * w
            for (px in 3 until w - 3) {
                var sum = 0f
                var sqSum = 0f
                for (ky in -3..3) {
                    val idx = (py + ky) * w + px
                    sum += meanH[idx]
                    sqSum += sqH[idx]
                }
                val localMean = sum * inv49
                val variance = (sqSum * inv49 - localMean * localMean).coerceAtLeast(0f)
                val localStd = sqrt(variance)

                val c = (src[row + px].toInt() and 0xFF).toFloat()
                val nVal = (src[rUp + px].toInt() and 0xFF).toFloat()
                val sVal = (src[rDn + px].toInt() and 0xFF).toFloat()
                val lVal = (src[row + px - 1].toInt() and 0xFF).toFloat()
                val rVal = (src[row + px + 1].toInt() and 0xFF).toFloat()
                val grad = abs(rVal - lVal) + abs(sVal - nVal)

                if (grad <= edgeGate && localStd < textStdGate * 0.7f) {
                    // Uniform background / sky / paper grain -> gentle degrain
                    val avg = (nVal + sVal + lVal + rVal) * 0.25f
                    y[row + px] = (c * (1f - flatAlpha) + avg * flatAlpha).roundToInt().coerceIn(0, 255).toByte()
                    continue
                }

                // Fine 3×3 stroke peaking
                val fineDelta = c - (nVal + sVal + lVal + rVal) * 0.25f
                // 7×7 local clarity / Sauvola-like ink contrast
                val contrastDelta = (c - localMean).coerceIn(-46f, 46f)
                var inkPush = 0f
                if (localStd >= textStdGate && localMean > 55f) {
                    // High local variance on light/mid surface = strong text candidate!
                    // Deepen dark letter ink slightly and clean bright surrounding background.
                    val rel = contrastDelta / (localStd + 1f)
                    inkPush = (rel * 5.5f * zoomBoost).coerceIn(-11f, 10f)
                }

                val edgeWeight = ((grad - edgeGate) / (edgeGate * 2.2f)).coerceIn(0f, 1f)
                val boosted = c + edgeWeight * (fineDelta * fineGain + contrastDelta * contrastGain) + inkPush
                y[row + px] = boosted.roundToInt().coerceIn(0, 255).toByte()
            }
        }
    }

    /**
     * Runs offline ML Kit Text Recognition on the center region of a zoomed frame to verify
     * visible words actually read cleanly. Returns a short snippet (up to 28 chars) or null.
     */
    fun verifyReadableTextSnippet(f: YuvFrame): String? {
        return try {
            // Downscale to ~960px long edge for fast, low-memory offline OCR
            val maxSide = 960
            val scale = (maxOf(f.width, f.height).toFloat() / maxSide).coerceAtLeast(1f)
            val sw = (f.width / scale).toInt().coerceAtLeast(64)
            val sh = (f.height / scale).toInt().coerceAtLeast(64)
            val bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
            val px = IntArray(sw * sh)
            for (py in 0 until sh) {
                val sy = (py * scale).toInt().coerceIn(0, f.height - 1)
                val row = sy * f.width
                for (pxi in 0 until sw) {
                    val sx = (pxi * scale).toInt().coerceIn(0, f.width - 1)
                    val v = f.y[row + sx].toInt() and 0xFF
                    px[py * sw + pxi] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                }
            }
            bmp.setPixels(px, 0, sw, 0, 0, sw, sh)
            val image = InputImage.fromBitmap(bmp, 0)
            val result = Tasks.await(recognizer.process(image), 1200, TimeUnit.MILLISECONDS)
            bmp.recycle()
            val cleaned = result.text
                .replace('\n', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.length < 2) null
            else if (cleaned.length > 28) cleaned.take(28).trimEnd() + "…"
            else cleaned
        } catch (_: Throwable) {
            null
        }
    }
}
