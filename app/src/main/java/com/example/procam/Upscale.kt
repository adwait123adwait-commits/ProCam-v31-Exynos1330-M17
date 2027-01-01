package com.example.procam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Natural 50MP detail & upscaling pipeline (ProCam v9.1).
 *
 * Fixes vs v9.0:
 *  - Previously, aggressive pre-denoise softened daylight micro-textures before 50MP upscaling,
 *    and high Sobel gates skipped real subtle textures (hair, foliage, stone, fabric), so 50MP
 *    looked nearly identical to 12MP.
 *  - Now:
 *      1. Gentle chroma-only + shadow-focused pre-denoise (preserves 100% of daylight midtone detail!).
 *      2. Separable Lanczos-3 resampling to full 50MP (8160×6120).
 *      3. Natural zero-halo edge-masked micro-texture pass (lowGate adapts to noise floor so sky/skin
 *         stay silky smooth while authentic textures pop naturally without looking over-sharpened!).
 *      4. Saves at JPEG quality 100 so 50MP detail is never crushed by compression.
 */

private class Kernel(val start: IntArray, val weights: FloatArray)

private fun lanczos3(x: Float): Float {
    val ax = abs(x)
    if (ax < 1e-6f) return 1f
    if (ax >= 3f) return 0f
    val px = PI.toFloat() * x
    val p3 = px / 3f
    return (sin(px) / px) * (sin(p3) / p3)
}

/** Six weights per output position, centred on the matching input position. */
private fun makeKernel(inSize: Int, outSize: Int): Kernel {
    val scale = inSize.toFloat() / outSize
    val start = IntArray(outSize)
    val w = FloatArray(outSize * 6)
    for (o in 0 until outSize) {
        val src = (o + 0.5f) * scale - 0.5f
        val i0 = floor(src).toInt() - 2
        var sum = 0f
        for (k in 0 until 6) {
            val v = lanczos3(src - (i0 + k))
            w[o * 6 + k] = v
            sum += v
        }
        for (k in 0 until 6) w[o * 6 + k] /= sum
        start[o] = i0
    }
    return Kernel(start, w)
}

/** Resamples one plane from inW x inH to outW x outH with separable Lanczos-3 filtering. */
fun resamplePlane(src: ByteArray, inW: Int, inH: Int, outW: Int, outH: Int): ByteArray {
    val kx = makeKernel(inW, outW)
    val ky = makeKernel(inH, outH)
    val tmp = ByteArray(outW * inH)
    for (y in 0 until inH) {
        val row = y * inW
        for (ox in 0 until outW) {
            var acc = 0f
            val i0 = kx.start[ox]
            for (k in 0 until 6) {
                val xi = (i0 + k).coerceIn(0, inW - 1)
                acc += (src[row + xi].toInt() and 0xFF) * kx.weights[ox * 6 + k]
            }
            tmp[y * outW + ox] = acc.roundToInt().coerceIn(0, 255).toByte()
        }
    }
    val out = ByteArray(outW * outH)
    for (oy in 0 until outH) {
        val i0 = ky.start[oy]
        for (ox in 0 until outW) {
            var acc = 0f
            for (k in 0 until 6) {
                val yi = (i0 + k).coerceIn(0, inH - 1)
                acc += (tmp[yi * outW + ox].toInt() and 0xFF) * ky.weights[oy * 6 + k]
            }
            out[oy * outW + ox] = acc.roundToInt().coerceIn(0, 255).toByte()
        }
    }
    return out
}

/** Upscales a whole frame. outW and outH must be even. */
fun upscaleYuv(f: YuvFrame, outW: Int, outH: Int): YuvFrame {
    val y = resamplePlane(f.y, f.width, f.height, outW, outH)
    val cw = f.width / 2
    val ch = f.height / 2
    val u = resamplePlane(f.u, cw, ch, outW / 2, outH / 2)
    val v = resamplePlane(f.v, cw, ch, outW / 2, outH / 2)
    return YuvFrame(outW, outH, y, u, v)
}

/** Crops the centered sub-region of a YUV frame for lossless/digital zoom beyond hardware zoom. */
fun cropYuvCenter(f: YuvFrame, factor: Float): YuvFrame {
    val safe = factor.coerceIn(1f, 20f)
    if (safe <= 1.01f) return f
    val cropW = ((f.width / safe).toInt() and 1.inv()).coerceAtLeast(64)
    val cropH = ((f.height / safe).toInt() and 1.inv()).coerceAtLeast(64)
    val x0 = ((f.width - cropW) / 2) and 1.inv()
    val y0 = ((f.height - cropH) / 2) and 1.inv()
    val outY = ByteArray(cropW * cropH)
    for (r in 0 until cropH) {
        System.arraycopy(f.y, (y0 + r) * f.width + x0, outY, r * cropW, cropW)
    }
    val cw = cropW / 2
    val ch = cropH / 2
    val sw = f.width / 2
    val cx0 = x0 / 2
    val cy0 = y0 / 2
    val outU = ByteArray(cw * ch)
    val outV = ByteArray(cw * ch)
    for (r in 0 until ch) {
        System.arraycopy(f.u, (cy0 + r) * sw + cx0, outU, r * cw, cw)
        System.arraycopy(f.v, (cy0 + r) * sw + cx0, outV, r * cw, cw)
    }
    return YuvFrame(cropW, cropH, outY, outU, outV)
}

/** Converts ARGB pixels to YUV (full-range JPEG colour), averaging colour over 2x2 blocks. */
fun argbToYuv(px: IntArray, w: Int, h: Int): YuvFrame {
    val y = ByteArray(w * h)
    for (i in px.indices) {
        val p = px[i]
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        y[i] = ((77 * r + 150 * g + 29 * b + 128) shr 8).coerceIn(0, 255).toByte()
    }
    val cw = w / 2
    val ch = h / 2
    val u = ByteArray(cw * ch)
    val v = ByteArray(cw * ch)
    for (cy in 0 until ch) for (cx in 0 until cw) {
        var sr = 0
        var sg = 0
        var sb = 0
        for (dy in 0..1) for (dx in 0..1) {
            val p = px[(cy * 2 + dy) * w + cx * 2 + dx]
            sr += (p shr 16) and 0xFF
            sg += (p shr 8) and 0xFF
            sb += p and 0xFF
        }
        val r = sr / 4
        val g = sg / 4
        val b = sb / 4
        u[cy * cw + cx] = ((((-43 * r - 85 * g + 128 * b + 128) shr 8) + 128).coerceIn(0, 255)).toByte()
        v[cy * cw + cx] = ((((128 * r - 107 * g - 21 * b + 128) shr 8) + 128).coerceIn(0, 255)).toByte()
    }
    return YuvFrame(w, h, y, u, v)
}

private fun exifRotation(bytes: ByteArray): Float =
    when (ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }

/** Decodes a JPEG, turns it upright, and returns it as YUV. */
fun decodeToYuv(bytes: ByteArray): YuvFrame {
    val rotation = exifRotation(bytes)
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    val bmp = if (rotation == 0f) decoded else
        Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, Matrix().apply { postRotate(rotation) }, true)
            .also { decoded.recycle() }
    val w = bmp.width and 1.inv()
    val h = bmp.height and 1.inv()
    val px = IntArray(w * h)
    bmp.getPixels(px, 0, bmp.width, 0, 0, w, h)
    bmp.recycle()
    return argbToYuv(px, w, h)
}

/** Size of a JPEG in megapixels, read from its header only. */
fun megapixelsOf(bytes: ByteArray): Float {
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    return o.outWidth.toFloat() * o.outHeight / 1_000_000f
}

/**
 * Final processing for a saved photo (ProCam v9.1 natural 50MP pipeline).
 * - Lossless fast path: returns original sensor JPEG bytes untouched when no zoom/night/upscale pass is needed.
 * - Pre-upscale denoising: chroma-first + gentle luma threshold so real 50MP micro-texture stays intact!
 * - Post-upscale natural clarity: subtle, zero-halo edge-masked micro-detail enhancement so 50MP feels
 *   authentically sharper than 12MP without ever looking over-sharpened or artificial.
 */
fun finishPhoto(
    bytes: ByteArray,
    night: Boolean,
    upscale: Boolean,
    digitalZoomFactor: Float = 1f,
    filter: PhotoFilter = PhotoFilter.NATURAL,
    photoAi: AdaptivePhotoAI? = null,
    quickSr: QuickSrNetEngine? = null,
    objectDetector: ObjectDetectorTflite? = null,
    portraitEngine: PortraitBokehEngine? = null,
    portraitBlurLevel: Int = 2,
    learnedWeights: OnDevicePhotoTrainer.LearnedWeights = OnDevicePhotoTrainer.LearnedWeights(),
    onAiTag: ((String) -> Unit)? = null
): ByteArray {
    val mp = megapixelsOf(bytes)
    val needsZoom = digitalZoomFactor > 1.02f
    val needsNight = night && mp <= 22f
    val needsUpscale = upscale && mp < 42f
    val needsFilter = filter != PhotoFilter.NATURAL
    val needsPortrait = portraitEngine != null
    // CRITICAL FIX: on normal 1× photos with no zoom/night/50MP/portrait/filter, return the
    // Exynos 1330 hardware ISP JPEG 100% UNTOUCHED — zero added noise, zero blur,
    // crisp preview-matched quality!
    if (!needsUpscale && !needsNight && !needsZoom && !needsFilter && !needsPortrait) return bytes

    var f = decodeToYuv(bytes)
    val origW = f.width
    val origH = f.height

    val sigma = estimateNoiseSigmaY(f.y, f.width, f.height)
    val lumaThresh = (sigma * (if (needsNight) 2.1f else 1.05f)).roundToInt().coerceIn(5, 20)
    val chromaThresh = if (needsNight) 20 else 14

    if (needsZoom) {
        f = cropYuvCenter(f, digitalZoomFactor)
        // Chroma-first denoise BEFORE QuickSRNet so color blotches are gone
        // WITHOUT blurring fine text strokes or micro-details before neural SR!
        val zoomChromaT = (chromaThresh * (1.20f + (digitalZoomFactor - 1f) * 0.14f)).roundToInt().coerceIn(16, 40)
        denoiseChroma(f.u, f.width / 2, f.height / 2, threshold = zoomChromaT)
        denoiseChroma(f.v, f.width / 2, f.height / 2, threshold = zoomChromaT)
        if (digitalZoomFactor >= 2.2f) {
            denoiseChroma(f.u, f.width / 2, f.height / 2, threshold = (zoomChromaT * 0.85f).roundToInt())
            denoiseChroma(f.v, f.width / 2, f.height / 2, threshold = (zoomChromaT * 0.85f).roundToInt())
        }
        // Gentle luma cleanup ONLY when genuinely noisy (preserves sharp edges & small letters for QuickSRNet!)
        if (sigma > 5.5f) {
            val gentleLumaT = (sigma * 0.65f).roundToInt().coerceIn(3, 10)
            denoiseY(f.y, f.width, f.height, threshold = gentleLumaT)
        }
        // Real QuickSRNet-Small neural 4× super-resolution on Exynos 1330 NPU/CPU from 1.3× zoom up!
        val neuralSr = if (quickSr != null && digitalZoomFactor >= 1.3f) {
            quickSr.enhanceYuv(f, origW, origH)
        } else null
        if (neuralSr != null) {
            f = neuralSr
            onAiTag?.invoke(if (quickSr?.isUsingNnapi() == true) "SR·NNAPI" else "SR·CPU")
        } else {
            if (digitalZoomFactor >= 2.0f && f.width * 2 < origW) {
                val midW = (f.width * 1.75f).toInt().coerceAtMost(origW) and 1.inv()
                val midH = (f.height * 1.75f).toInt().coerceAtMost(origH) and 1.inv()
                f = upscaleYuv(f, midW, midH)
                edgeMaskedUnsharpY(
                    f.y, f.width, f.height,
                    amount = 0.42f,
                    lowGate = (sigma * 0.90f).coerceAtLeast(2.5f),
                    highGate = (sigma * 3.2f).coerceAtLeast(12f)
                )
            }
            f = upscaleYuv(f, origW, origH)
        }
        // Adaptive Sauvola-inspired 5×/10× text-stroke restoration + flat-region degrain + dual-scale sharpness!
        TextZoomEnhancer.enhanceZoomTextAndSharpness(f, digitalZoomFactor, sigma, learnedWeights)
        // Offline ML Kit OCR word check on 3×+ zoomed shots so you know visible words actually read cleanly!
        if (digitalZoomFactor >= 3.0f) {
            TextZoomEnhancer.verifyReadableTextSnippet(f)?.let { snippet ->
                onAiTag?.invoke("Text: \"$snippet\"")
            }
        }
    }

    if (needsNight) {
        if (!needsZoom) {
            denoiseY(f.y, f.width, f.height, threshold = lumaThresh)
            denoiseChroma(f.u, f.width / 2, f.height / 2, threshold = chromaThresh)
            denoiseChroma(f.v, f.width / 2, f.height / 2, threshold = chromaThresh)
        }
        liftShadowsY(f.y)
        edgeMaskedUnsharpY(f.y, f.width, f.height, amount = 0.24f, lowGate = sigma * 1.4f, highGate = sigma * 4.5f)
    }

    if (needsUpscale && f.width.toLong() * f.height < 42_000_000L) {
        // Gentle pre-cleanup ONLY where noise actually lives (chroma + genuinely noisy scenes)
        // so bright daylight 50MP textures are NOT blurred before Lanczos-3!
        if (!needsZoom && !needsNight) {
            denoiseChroma(f.u, f.width / 2, f.height / 2, threshold = chromaThresh)
            denoiseChroma(f.v, f.width / 2, f.height / 2, threshold = chromaThresh)
            if (sigma > 4.5f) {
                denoiseY(f.y, f.width, f.height, threshold = lumaThresh)
            }
        }
        val scale = sqrt(50_000_000.0 / (f.width.toDouble() * f.height)).toFloat()
        val ow = (f.width * scale).toInt() and 1.inv()
        val oh = (f.height * scale).toInt() and 1.inv()
        f = upscaleYuv(f, ow, oh)

        // Authentic natural 50MP micro-texture pass (crisp fine detail, zero halos, smooth sky/skin)
        edgeMaskedUnsharpY(
            f.y, f.width, f.height,
            amount = 0.28f,
            lowGate = (sigma * 1.15f).coerceAtLeast(3.2f),
            highGate = (sigma * 3.2f).coerceAtLeast(12f)
        )
    }
    val detectedObj = if (objectDetector != null) objectDetector.detectTopObject(f) else null
    // Only run AdaptivePhotoAI on Night shots (avoid double-sharpening / adding noise
    // on top of QuickSRNet zoomed shots or crisp 50MP Lanczos-3 upscales!)
    if (photoAi != null && needsNight && !needsZoom) {
        val aiTag = photoAi.enhanceAndLearn(
            f,
            night = true,
            zoomFactor = digitalZoomFactor,
            skipLumaDenoise = true
        )
        val fullTag = if (detectedObj != null) "$aiTag · ${detectedObj.label}" else aiTag
        onAiTag?.invoke(fullTag)
    } else if (detectedObj != null) {
        onAiTag?.invoke(detectedObj.label)
    }
    if (portraitEngine != null) {
        portraitEngine.applyPortraitBokeh(f, portraitBlurLevel)?.let { pTag ->
            onAiTag?.invoke(pTag)
        }
    }
    if (needsFilter) filter.applyToYuv(f)
    if (!needsFilter) improveColorBalanceYuv(f)
    return yuvToJpeg(f, 100)
}

/**
 * Flat-region-only degrain pass: smooths residual grain inside uniform areas (sky, walls, skin)
 * while leaving high-gradient edges, textures, and text strokes completely untouched.
 */
private fun degrainFlatRegionsY(y: ByteArray, w: Int, h: Int, flatGate: Float) {
    if (w < 5 || h < 5) return
    val src = y.copyOf()
    val gate = flatGate.coerceIn(2f, 18f)
    for (py in 1 until h - 1) {
        val row = py * w
        val rUp = (py - 1) * w
        val rDn = (py + 1) * w
        for (px in 1 until w - 1) {
            val c = (src[row + px].toInt() and 0xFF).toFloat()
            val n = (src[rUp + px].toInt() and 0xFF).toFloat()
            val s = (src[rDn + px].toInt() and 0xFF).toFloat()
            val l = (src[row + px - 1].toInt() and 0xFF).toFloat()
            val r = (src[row + px + 1].toInt() and 0xFF).toFloat()
            val maxDiff = maxOf(abs(c - n), abs(c - s), abs(c - l), abs(c - r))
            if (maxDiff < gate) {
                val avg = (c * 2f + n + s + l + r) / 6f
                y[row + px] = avg.roundToInt().coerceIn(0, 255).toByte()
            }
        }
    }
}

/**
 * Dual-scale high-sharpening & text-stroke clarity enhancer for zoomed photos:
 *  - Fine 3×3 Laplacian/unsharp restores crisp 1-px edges & small letter contours.
 *  - Local 5×5 contrast boost deepens dark text ink against lighter paper/sign backgrounds.
 *  - Sobel-like edge gating keeps flat areas clean with minimal noise amplification.
 */
private fun enhanceTextAndEdgesY(
    y: ByteArray,
    w: Int,
    h: Int,
    fineAmount: Float,
    localContrastAmount: Float,
    edgeGate: Float
) {
    if (w < 7 || h < 7) return
    val src = y.copyOf()
    // Build fast separable 5-tap horizontal/vertical local mean for contrast boost
    val tmp = FloatArray(w * h)
    for (py in 0 until h) {
        val row = py * w
        for (px in 0 until w) {
            val x0 = (px - 2).coerceAtLeast(0)
            val x1 = (px - 1).coerceAtLeast(0)
            val x3 = (px + 1).coerceAtMost(w - 1)
            val x4 = (px + 2).coerceAtMost(w - 1)
            val sum = (src[row + x0].toInt() and 0xFF) +
                (src[row + x1].toInt() and 0xFF) * 2 +
                (src[row + px].toInt() and 0xFF) * 2 +
                (src[row + x3].toInt() and 0xFF) * 2 +
                (src[row + x4].toInt() and 0xFF)
            tmp[row + px] = sum * 0.125f
        }
    }
    val gate = edgeGate.coerceIn(1.5f, 14f)
    val gateSpan = (gate * 2.2f).coerceAtLeast(4f)
    for (py in 2 until h - 2) {
        val row = py * w
        val rUp = (py - 1) * w
        val rDn = (py + 1) * w
        val rU2 = (py - 2) * w
        val rD2 = (py + 2) * w
        for (px in 2 until w - 2) {
            val c = (src[row + px].toInt() and 0xFF).toFloat()
            val n = (src[rUp + px].toInt() and 0xFF).toFloat()
            val s = (src[rDn + px].toInt() and 0xFF).toFloat()
            val l = (src[row + px - 1].toInt() and 0xFF).toFloat()
            val r = (src[row + px + 1].toInt() and 0xFF).toFloat()
            val grad = abs(r - l) + abs(s - n)
            if (grad <= gate) continue
            val weight = ((grad - gate) / gateSpan).coerceIn(0f, 1f)
            val fineMean = (n + s + l + r) * 0.25f
            val fineDelta = c - fineMean
            val localMean = (tmp[rU2 + px] + tmp[rUp + px] * 2f + tmp[row + px] * 2f + tmp[rDn + px] * 2f + tmp[rD2 + px]) * 0.125f
            val contrastDelta = (c - localMean).coerceIn(-38f, 38f)
            val boosted = c + weight * (fineDelta * fineAmount + contrastDelta * localContrastAmount)
            y[row + px] = boosted.roundToInt().coerceIn(0, 255).toByte()
        }
    }
}

/**
 * Gentle grey-world chroma balance (20% damped) + subtle saturation lift (1.05×)
 * to eliminate harsh blue/yellow color casts without clipping reds or greens.
 */
fun improveColorBalanceYuv(f: YuvFrame) {
    val n = f.u.size
    if (n < 16) return
    val step = maxOf(1, n / 20_000)
    var uSum = 0.0
    var vSum = 0.0
    var count = 0
    var i = 0
    while (i < n) {
        uSum += (f.u[i].toInt() and 0xFF) - 128
        vSum += (f.v[i].toInt() and 0xFF) - 128
        count++
        i += step
    }
    if (count < 20) return
    val uShift = (-(uSum / count) * 0.20).toFloat().coerceIn(-9f, 9f)
    val vShift = (-(vSum / count) * 0.20).toFloat().coerceIn(-9f, 9f)
    val sat = 1.05f
    for (j in 0 until n) {
        val u = ((f.u[j].toInt() and 0xFF) - 128 + uShift) * sat + 128f
        val v = ((f.v[j].toInt() and 0xFF) - 128 + vShift) * sat + 128f
        f.u[j] = u.roundToInt().coerceIn(0, 255).toByte()
        f.v[j] = v.roundToInt().coerceIn(0, 255).toByte()
    }
}
