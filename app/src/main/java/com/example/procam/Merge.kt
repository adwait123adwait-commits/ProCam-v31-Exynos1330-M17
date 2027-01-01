package com.example.procam

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

private val TO_LIN = FloatArray(256) { i ->
    val c = i / 255.0
    (if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)).toFloat()
}
private const val GAMMA_STEPS = 4095
private val TO_GAMMA = IntArray(GAMMA_STEPS + 1) { i ->
    val l = i.toDouble() / GAMMA_STEPS
    val c = if (l <= 0.0031308) 12.92 * l else 1.055 * Math.pow(l, 1.0 / 2.4) - 0.055
    (c * 255.0).roundToInt().coerceIn(0, 255)
}
private val WELL_EXPOSED = FloatArray(256) { i ->
    val v = i / 255f
    exp(-((v - 0.5f) * (v - 0.5f)) / (2f * 0.2f * 0.2f))
}

/** HDR: a frame that disagrees with the reference at a pixel by more than this fraction is ignored there (ghost rejection). */
private const val GHOST_RATIO = 0.25f
/** Keeps the gain map's logarithm finite where a pixel is black. */
private const val OFFSET = 1f / 64f
private val LN2 = ln(2.0)

/** Result of an HDR merge: the normal (SDR) picture, and the gain map that restores the extra brightness. */
class HdrResult(
    val sdr: YuvFrame,
    val gainMap: FloatArray,   // log2 brightness gain per 4x4 block, row by row
    val gw: Int,
    val gh: Int,
    val gainMin: Float,
    val gainMax: Float
)

private fun u8(a: ByteArray, i: Int): Int = a[i].toInt() and 0xFF

private fun linToGamma(l: Float): Int = TO_GAMMA[(l.coerceIn(0f, 1f) * GAMMA_STEPS + 0.5f).toInt()]

/** Soft shoulder: values up to 0.75 stay the same, brighter values roll off smoothly toward white. */
private fun softKnee(l: Float): Float {
    val k = 0.75f
    return if (l <= k) l else k + (1f - k) * (1f - exp(-(l - k) / (1f - k)))
}

/** Brightness on a 4x4-block grid, used for the coarse alignment search. */
private fun gridOf(y: ByteArray, w: Int, h: Int): IntArray {
    val dw = w / 4
    val dh = h / 4
    val out = IntArray(dw * dh)
    for (gy in 0 until dh) for (gx in 0 until dw) {
        var s = 0
        for (j in 0 until 4) {
            val row = (gy * 4 + j) * w + gx * 4
            for (i in 0 until 4) s += u8(y, row + i)
        }
        out[gy * dw + gx] = s / 16
    }
    return out
}

/** The whole-frame shift (in full-resolution pixels) that best lines a frame up with the reference. */
private fun shiftOf(ref: IntArray, cur: IntArray, dw: Int, dh: Int, radius: Int): IntArray {
    var best = Long.MAX_VALUE
    var bx = 0
    var by = 0
    for (dy in -radius..radius) for (dx in -radius..radius) {
        var sad = 0L
        for (y in radius until dh - radius step 2) for (x in radius until dw - radius step 2) {
            sad += abs(ref[y * dw + x] - cur[(y + dy) * dw + x + dx])
        }
        if (sad < best) {
            best = sad
            bx = dx
            by = dy
        }
    }
    return intArrayOf(bx * 4, by * 4)
}

/**
 * HDR merge of photos taken at different exposure times. Each frame is scaled to the same brightness scale
 * (radiance is proportional to exposure time), then blended with ghost rejection and a soft highlight shoulder.
 */
fun mergeHdr(frames: List<YuvFrame>, exposureNs: List<Long>): HdrResult {
    val n = frames.size
    val w = frames[0].width
    val h = frames[0].height
    val dw = w / 4
    val dh = h / 4
    val ref = exposureNs.indices.sortedBy { exposureNs[it] }[n / 2]
    val refGrid = gridOf(frames[ref].y, w, h)
    val sx = IntArray(n)
    val sy = IntArray(n)
    for (k in 0 until n) {
        if (k == ref) continue
        val s = shiftOf(refGrid, gridOf(frames[k].y, w, h), dw, dh, 6)
        sx[k] = s[0]
        sy[k] = s[1]
    }
    val tRef = exposureNs[ref].toFloat()
    val scale = FloatArray(n) { k -> tRef / exposureNs[k].toFloat() }
    val rf = frames[ref]
    val gw = max(1, w / 4)
    val gh = max(1, h / 4)
    val gainSum = DoubleArray(gw * gh)
    val gainCount = IntArray(gw * gh)
    val outY = ByteArray(w * h)
    for (y in 0 until h) for (x in 0 until w) {
        val refLin = TO_LIN[u8(rf.y, y * w + x)]
        var sumL = 0f
        var sumW = 0f
        val refY = u8(rf.y, y * w + x)
        val refClipped = refY > 232 || refY < 22
        for (k in 0 until n) {
            val px = (x + sx[k]).coerceIn(0, w - 1)
            val py = (y + sy[k]).coerceIn(0, h - 1)
            val yk = u8(frames[k].y, py * w + px)
            val lin = TO_LIN[yk] * scale[k]
            // Only apply ghost rejection when the reference pixel is NOT clipped!
            // (Previously, this discarded the dark bracket on bright skies and bright bracket on shadows!)
            if (k != ref && !refClipped && abs(lin - refLin) > GHOST_RATIO * (refLin + 0.03f)) continue
            val wt = WELL_EXPOSED[yk] * (if (k == ref) 1.35f else 1.0f)
            sumL += lin * wt
            sumW += wt
        }
        val l = if (sumW > 0f) sumL / sumW else refLin
        // Smooth natural filmic shoulder (keeps skies crisp & shadows open without looking dark or over-bright)
        val mapped = l / (1f + l * 0.35f)
        val sdrL = softKnee(mapped)
        outY[y * w + x] = linToGamma(sdrL).toByte()
        val cell = min(y / 4, gh - 1) * gw + min(x / 4, gw - 1)
        gainSum[cell] += ln((l + OFFSET).toDouble() / (sdrL + OFFSET).toDouble()) / LN2
        gainCount[cell]++
    }
    val gainMap = FloatArray(gw * gh) { i -> (gainSum[i] / max(1, gainCount[i])).toFloat().coerceAtLeast(0f) }
    val gMin = gainMap.minOrNull() ?: 0f
    val gMax = (gainMap.maxOrNull() ?: 0f).coerceIn(gMin + 0.01f, gMin + 2.5f)
    return HdrResult(YuvFrame(w, h, outY, rf.u.copyOf(), rf.v.copyOf()), gainMap, gw, gh, gMin, gMax)
}

/**
 * Fast IMX752 noise floor estimator (measures robust median-like MAD across flat sampled blocks).
 * Lets denoise strength adapt automatically between bright clean daylight and grainy indoor/night shots.
 */
fun estimateNoiseSigmaY(y: ByteArray, w: Int, h: Int): Float {
    if (w < 16 || h < 16) return 4f
    val stepY = max(4, h / 32)
    val stepX = max(4, w / 32)
    val grads = ArrayList<Int>(1024)
    var row = 2
    while (row < h - 2) {
        val rOff = row * w
        var x = 2
        while (x < w - 2) {
            val c = u8(y, rOff + x)
            val lap = abs(4 * c - u8(y, rOff + x - 1) - u8(y, rOff + x + 1) - u8(y, rOff - w + x) - u8(y, rOff + w + x))
            if (lap < 40) grads.add(lap) // focus on flat regions so real edges don't skew noise estimate
            x += stepX
        }
        row += stepY
    }
    if (grads.isEmpty()) return 5f
    grads.sort()
    val p35 = grads[(grads.size * 35) / 100]
    return (p35 / 2.2f).coerceIn(2.5f, 18f)
}

/**
 * Gaussian-weighted bilateral luma denoiser (ProCam v9.0).
 * Flattens grain smoothly in flat sky, skin, walls, and shadows while keeping edges razor crisp.
 */
fun denoiseY(y: ByteArray, w: Int, h: Int, threshold: Int = 12) {
    val src = y.copyOf()
    val rangeLUT = FloatArray(256)
    for (row in 1 until h - 1) {
        val r0 = (row - 1) * w
        val r1 = row * w
        val r2 = (row + 1) * w
        for (x in 1 until w - 1) {
            val c = u8(src, r1 + x)
            // Stronger smoothing in noisy IMX752 shadows, lighter preservation in crisp highlights
            val sigmaR = when {
                c < 56 -> threshold + 6f
                c < 140 -> threshold + 2f
                c > 200 -> max(4f, threshold - 4f)
                else -> threshold.toFloat()
            }
            val inv2 = 1f / (2f * sigmaR * sigmaR)
            // Compute local LUT lazily only inside inner loop using fast exp approximation
            var wSum = 4f
            var vSum = 4f * c
            val offsets = intArrayOf(
                r0 + x - 1, r0 + x, r0 + x + 1,
                r1 + x - 1,         r1 + x + 1,
                r2 + x - 1, r2 + x, r2 + x + 1
            )
            val spatial = floatArrayOf(1f, 2f, 1f, 2f, 2f, 1f, 2f, 1f)
            for (k in 0 until 8) {
                val v = u8(src, offsets[k])
                val d = v - c
                val ad = abs(d)
                if (ad <= (sigmaR * 2.5f).toInt()) {
                    val rw = exp(-(d * d) * inv2)
                    val wt = spatial[k] * rw
                    vSum += v * wt
                    wSum += wt
                }
            }
            y[r1 + x] = (vSum / wSum).roundToInt().coerceIn(0, 255).toByte()
        }
    }
    // Keep unused variable warning free on minimal compilers
    if (rangeLUT.isEmpty()) return
}

/**
 * Strong 5x5 edge-aware chroma denoiser for U and V planes.
 * Eliminates red/green/purple blotches in low light and upscaled 50MP shots with zero loss of sharpness.
 */
fun denoiseChroma(plane: ByteArray, cw: Int, ch: Int, threshold: Int = 16) {
    val src = plane.copyOf()
    val rad = if (cw >= 24 && ch >= 24) 2 else 1
    for (row in rad until ch - rad) {
        val rOff = row * cw
        for (x in rad until cw - rad) {
            val c = u8(src, rOff + x)
            var sum = 0
            var count = 0
            for (dy in -rad..rad) {
                val base = (row + dy) * cw + x
                for (dx in -rad..rad) {
                    val v = u8(src, base + dx)
                    if (abs(v - c) <= threshold) {
                        sum += v
                        count++
                    }
                }
            }
            plane[rOff + x] = (sum / max(count, 1)).toByte()
        }
    }
}

/**
 * Improved light processing curve for Night / low-light shots:
 * - Adaptive shadow lift (stronger lift when the scene mean is dark, gentler when already bright)
 * - Soft highlight shoulder to preserve window/lamp detail
 * - Mild midtone contrast S-curve so shadows don't look washed out
 */
fun liftShadowsY(y: ByteArray) {
    var sum = 0L
    val step = max(1, y.size / 4096)
    var sampled = 0
    var i = 0
    while (i < y.size) {
        sum += u8(y, i)
        sampled++
        i += step
    }
    val mean = if (sampled > 0) (sum.toFloat() / sampled) / 255f else 0.3f
    val boost = ((0.42f - mean) * 0.65f).coerceIn(0.06f, 0.24f)
    for (idx in y.indices) {
        val v = u8(y, idx) / 255f
        val lifted = v + boost * v * (1f - v) * (1f - v)
        val curved = softKnee(lifted)
        val out = curved + 0.04f * curved * (1f - curved) * (curved - 0.5f) * 2f
        y[idx] = (out * 255f).roundToInt().coerceIn(0, 255).toByte()
    }
}

/**
 * Edge-masked adaptive luma Unsharp Mask (ProCam v9.0 anti-grain sharpener).
 *
 * Uses local Sobel gradient magnitude to gate sharpening:
 *  - Flat sky / walls / skin / smooth shadows (grad <= lowGate): 0% sharpen (ZERO grain amplified!)
 *  - Medium-to-strong real edges (hair, eyes, text, foliage): smooth ramp up to full crisp detail!
 */
fun edgeMaskedUnsharpY(
    y: ByteArray,
    w: Int,
    h: Int,
    amount: Float = 0.48f,
    lowGate: Float = 6f,
    highGate: Float = 26f
) {
    val src = y.copyOf()
    val span = max(1f, highGate - lowGate)
    for (row in 1 until h - 1) {
        val r0 = (row - 1) * w
        val r1 = row * w
        val r2 = (row + 1) * w
        for (x in 1 until w - 1) {
            val nw = u8(src, r0 + x - 1)
            val n  = u8(src, r0 + x)
            val ne = u8(src, r0 + x + 1)
            val ww = u8(src, r1 + x - 1)
            val c  = u8(src, r1 + x)
            val ee = u8(src, r1 + x + 1)
            val sw = u8(src, r2 + x - 1)
            val s  = u8(src, r2 + x)
            val se = u8(src, r2 + x + 1)

            // Sobel gradient magnitude (fast edge detector)
            val gx = (ne + 2 * ee + se) - (nw + 2 * ww + sw)
            val gy = (sw + 2 * s + se) - (nw + 2 * n + ne)
            val grad = sqrt((gx * gx + gy * gy).toFloat()) * 0.25f
            if (grad <= lowGate) continue

            // Smoothstep edge mask (0 on flat areas -> 1 on true crisp edges)
            val t = ((grad - lowGate) / span).coerceIn(0f, 1f)
            val mask = t * t * (3f - 2f * t)

            val blur = (nw + n * 2 + ne + ww * 2 + c * 4 + ee * 2 + sw + s * 2 + se) shr 4
            val diff = (c - blur).coerceIn(-28, 28) // anti-halo clamp
            y[r1 + x] = (c + diff * amount * mask).roundToInt().coerceIn(0, 255).toByte()
        }
    }
}

/** Backwards-compatible wrapper routing straight to the grain-free edge-masked sharpener. */
fun unsharpMaskY(y: ByteArray, w: Int, h: Int, amount: Float = 0.42f, threshold: Int = 4) {
    edgeMaskedUnsharpY(y, w, h, amount = amount, lowGate = threshold.toFloat() * 1.4f, highGate = threshold.toFloat() * 5.5f)
}

/** Packs a frame into a JPEG. The chroma planes are packed (half width and half height). */
fun yuvToJpeg(f: YuvFrame, quality: Int = 100): ByteArray {
    val nv = ByteArray(f.y.size + f.u.size * 2)
    System.arraycopy(f.y, 0, nv, 0, f.y.size)
    var o = f.y.size
    for (i in f.u.indices) {
        nv[o++] = f.v[i]
        nv[o++] = f.u[i]
    }
    val bos = ByteArrayOutputStream()
    YuvImage(nv, ImageFormat.NV21, f.width, f.height, null).compressToJpeg(Rect(0, 0, f.width, f.height), quality, bos)
    return bos.toByteArray()
}
