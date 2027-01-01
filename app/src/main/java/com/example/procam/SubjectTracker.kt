package com.example.procam

import android.content.Context
import androidx.camera.core.ImageProxy
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * High-speed vigorous-shake Subject Tracker (ProCam v13.0).
 *
 * Upgrades vs v12.x for violent handheld shaking:
 *  - Velocity prediction seeds the search window ahead of fast whip-pans.
 *  - 3-stage coarse-to-fine pyramid search (step 4 -> step 2 -> 1 px refinement)
 *    with dynamic shake-adaptive search radius (24 px calm -> 44 px vigorous shake!).
 *  - Wider re-acquisition sweep if confidence dips during extreme motion blur, so the
 *    lock padlock stays glued onto the person, flower pot, curtain, or object.
 */
class SubjectTracker(context: Context? = null) {
    data class TrackState(
        val locked: Boolean = false,
        val normX: Float = 0.5f,
        val normY: Float = 0.5f,
        val shiftX: Float = 0f,
        val shiftY: Float = 0f,
        val confidence: Float = 0f,
        val nnTracking: Boolean = false
    )

    private val lock = Any()

    private var bufW = 0
    private var bufH = 0
    private var lastLuma = ByteArray(0)

    private val patchHalf = 10          // 21×21 template patch
    private val patchSize = patchHalf * 2 + 1
    private var template = FloatArray(patchSize * patchSize)
    private var templateMean = 0f
    private var hasTemplate = false

    @Volatile private var state = TrackState()
    private var pendingLockNormX = -1f
    private var pendingLockNormY = -1f
    private var anchorX = 0.5f
    private var anchorY = 0.5f
    private var curNormX = 0.5f
    private var curNormY = 0.5f
    private var velX = 0f
    private var velY = 0f
    private var smoothShiftX = 0f
    private var smoothShiftY = 0f
    private var lostFrames = 0

    // NanoTrack Siamese Backbone deep feature tracker (Exynos 1330 NNAPI FP16)
    private val nanoTrack: NanoTrackBackboneEngine? = context?.let { NanoTrackBackboneEngine(it) }
    private var nnTemplate: FloatArray? = null
    private var frameCounter = 0
    private var nnActive = false

    fun currentState(): TrackState = state
    fun isLocked(): Boolean = state.locked

    fun lockAt(nx: Float, ny: Float) {
        val cx = nx.coerceIn(0.08f, 0.92f)
        val cy = ny.coerceIn(0.08f, 0.92f)
        synchronized(lock) {
            pendingLockNormX = cx
            pendingLockNormY = cy
            anchorX = cx
            anchorY = cy
            curNormX = cx
            curNormY = cy
            velX = 0f
            velY = 0f
            smoothShiftX = 0f
            smoothShiftY = 0f
            lostFrames = 0
            hasTemplate = false
            nnTemplate = null
            nnActive = false
            frameCounter = 0
            state = TrackState(locked = true, normX = cx, normY = cy, shiftX = 0f, shiftY = 0f, confidence = 1f)
            if (bufW >= patchSize + 4 && bufH >= patchSize + 4 && lastLuma.size == bufW * bufH) {
                captureTemplateLocked(cx, cy)
            }
        }
    }

    fun unlock() {
        synchronized(lock) {
            pendingLockNormX = -1f
            pendingLockNormY = -1f
            hasTemplate = false
            velX = 0f
            velY = 0f
            smoothShiftX = 0f
            smoothShiftY = 0f
            lostFrames = 0
            nnTemplate = null
            nnActive = false
            state = TrackState(locked = false)
        }
    }

    fun processFrame(image: ImageProxy) {
        try {
            val yPlane = image.planes[0]
            val srcW = image.width
            val srcH = image.height
            val rowStride = yPlane.rowStride
            val pixelStride = yPlane.pixelStride
            val buf = yPlane.buffer

            val rot = image.imageInfo.rotationDegrees
            val targetLong = 160
            val scale = (maxOf(srcW, srcH).toFloat() / targetLong).coerceAtLeast(1f)
            val dsW = (srcW / scale).roundToInt().coerceAtLeast(40)
            val dsH = (srcH / scale).roundToInt().coerceAtLeast(40)

            val portrait = rot == 90 || rot == 270
            val outW = if (portrait) dsH else dsW
            val outH = if (portrait) dsW else dsH
            val luma = ByteArray(outW * outH)

            for (dy in 0 until dsH) {
                val sy = (dy * scale).toInt().coerceIn(0, srcH - 1)
                val rowOff = sy * rowStride
                for (dx in 0 until dsW) {
                    val sx = (dx * scale).toInt().coerceIn(0, srcW - 1)
                    val idx = rowOff + sx * pixelStride
                    val v = if (idx < buf.limit()) buf.get(idx) else 0
                    val ox: Int
                    val oy: Int
                    when (rot) {
                        90 -> {
                            ox = dsH - 1 - dy
                            oy = dx
                        }
                        270 -> {
                            ox = dy
                            oy = dsW - 1 - dx
                        }
                        180 -> {
                            ox = dsW - 1 - dx
                            oy = dsH - 1 - dy
                        }
                        else -> {
                            ox = dx
                            oy = dy
                        }
                    }
                    luma[oy * outW + ox] = v
                }
            }

            synchronized(lock) {
                bufW = outW
                bufH = outH
                lastLuma = luma

                if (!state.locked) return
                if (pendingLockNormX >= 0f && !hasTemplate) {
                    captureTemplateLocked(pendingLockNormX, pendingLockNormY)
                    return
                }
                if (!hasTemplate) return

                // Velocity-predicted seed position catches vigorous shakes instantly!
                val predX = (curNormX + velX * 0.78f).coerceIn(0.06f, 0.94f)
                val predY = (curNormY + velY * 0.78f).coerceIn(0.06f, 0.94f)
                val cx = (predX * outW).roundToInt().coerceIn(patchHalf + 1, outW - patchHalf - 2)
                val cy = (predY * outH).roundToInt().coerceIn(patchHalf + 1, outH - patchHalf - 2)

                // Dynamic search radius expands automatically during vigorous shake or recovery
                val speedPx = hypot((velX * outW).toDouble(), (velY * outH).toDouble()).toFloat()
                val radius = when {
                    lostFrames > 0 -> 46
                    speedPx > 6f -> 40
                    speedPx > 2.5f -> 30
                    else -> 24
                }

                // Stage 1: Fast coarse pyramid pass (step = 4) over full shake radius
                var bestX = cx
                var bestY = cy
                var bestScore = Float.MAX_VALUE
                val minX = (cx - radius).coerceAtLeast(patchHalf)
                val maxX = (cx + radius).coerceAtMost(outW - patchHalf - 1)
                val minY = (cy - radius).coerceAtLeast(patchHalf)
                val maxY = (cy + radius).coerceAtMost(outH - patchHalf - 1)
                for (sy in minY..maxY step 4) {
                    for (sx in minX..maxX step 4) {
                        val score = patchSadZeroMean(sx, sy, outW, luma, stride = 2)
                        if (score < bestScore) {
                            bestScore = score
                            bestX = sx
                            bestY = sy
                        }
                    }
                }

                // Stage 2: Medium refine (step = 2) around coarse peak
                val mMinX = (bestX - 4).coerceAtLeast(patchHalf)
                val mMaxX = (bestX + 4).coerceAtMost(outW - patchHalf - 1)
                val mMinY = (bestY - 4).coerceAtLeast(patchHalf)
                val mMaxY = (bestY + 4).coerceAtMost(outH - patchHalf - 1)
                bestScore = Float.MAX_VALUE
                for (sy in mMinY..mMaxY step 2) {
                    for (sx in mMinX..mMaxX step 2) {
                        val score = patchSadZeroMean(sx, sy, outW, luma, stride = 1)
                        if (score < bestScore) {
                            bestScore = score
                            bestX = sx
                            bestY = sy
                        }
                    }
                }

                // Stage 3: Exact 1-pixel refine
                val rMinX = (bestX - 1).coerceAtLeast(patchHalf)
                val rMaxX = (bestX + 1).coerceAtMost(outW - patchHalf - 1)
                val rMinY = (bestY - 1).coerceAtLeast(patchHalf)
                val rMaxY = (bestY + 1).coerceAtMost(outH - patchHalf - 1)
                for (sy in rMinY..rMaxY) {
                    for (sx in rMinX..rMaxX) {
                        val score = patchSadZeroMean(sx, sy, outW, luma, stride = 1)
                        if (score < bestScore) {
                            bestScore = score
                            bestX = sx
                            bestY = sy
                        }
                    }
                }

                val meanAbsErr = bestScore / (patchSize * patchSize)
                val conf = (1f - meanAbsErr / 62f).coerceIn(0f, 1f)

                if (conf > 0.22f) {
                    lostFrames = 0
                    val nx = bestX.toFloat() / outW
                    val ny = bestY.toFloat() / outH
                    val instVx = (nx - curNormX).coerceIn(-0.22f, 0.22f)
                    val instVy = (ny - curNormY).coerceIn(-0.22f, 0.22f)
                    velX = velX * 0.40f + instVx * 0.60f
                    velY = velY * 0.40f + instVy * 0.60f

                    // Adaptive follow speed: fast response when shaking vigorously, silky when calm
                    val followAlpha = if (conf > 0.55f && speedPx > 4f) 0.85f else 0.58f
                    curNormX += (nx - curNormX) * followAlpha
                    curNormY += (ny - curNormY) * followAlpha

                    // Update template only when confidence is strong (prevents drifting onto background!)
                    if (conf > 0.72f && speedPx < 4.5f) {
                        var sum = 0f
                        for (py in -patchHalf..patchHalf) {
                            val row = (bestY + py) * outW
                            for (px in -patchHalf..patchHalf) {
                                sum += (luma[row + bestX + px].toInt() and 0xFF).toFloat()
                            }
                        }
                        val curMean = sum / (patchSize * patchSize)
                        var tIdx = 0
                        for (py in -patchHalf..patchHalf) {
                            val row = (bestY + py) * outW
                            for (px in -patchHalf..patchHalf) {
                                val v = (luma[row + bestX + px].toInt() and 0xFF).toFloat() - curMean
                                template[tIdx] = template[tIdx] * 0.94f + v * 0.06f
                                tIdx++
                            }
                        }
                        templateMean = templateMean * 0.94f + curMean * 0.06f
                    }
                } else {
                    lostFrames++
                    velX *= 0.65f
                    velY *= 0.65f
                }

                // Hybrid NanoTrack deep-feature verification & re-acquisition (every 3 frames or on shake/loss)
                frameCounter++
                val nt = nanoTrack
                val tpl = nnTemplate
                if (nt != null && tpl != null && (frameCounter % (if (speedPx > 3.5f) 2 else 3) == 0 || conf < 0.52f || lostFrames > 0)) {
                    val feat = nt.extractFeaturesFromLuma(luma, outW, outH, predX, predY)
                    if (feat != null) {
                        val m = nt.matchTemplate(feat, tpl, outW, outH)
                        val nnNx = (predX + m.normDx).coerceIn(0.06f, 0.94f)
                        val nnNy = (predY + m.normDy).coerceIn(0.06f, 0.94f)
                        if ((lostFrames > 0 || conf < 0.45f) && m.similarity > 0.62f) {
                            // Deep re-acquisition beats motion blur and violent shake!
                            curNormX = nnNx
                            curNormY = nnNy
                            velX = 0f
                            velY = 0f
                            lostFrames = 0
                            nnActive = true
                            captureTemplateLocked(curNormX, curNormY)
                        } else if (m.similarity > 0.68f) {
                            // Gentle deep-feature anchor prevents slow pixel-tracker drift
                            curNormX += (nnNx - curNormX) * 0.35f
                            curNormY += (nnNy - curNormY) * 0.35f
                            nnActive = true
                        } else {
                            nnActive = false
                        }
                    }
                }

                // Counter-shift pulls locked subject back toward anchor smoothly
                val rawDx = (anchorX - curNormX).coerceIn(-0.32f, 0.32f)
                val rawDy = (anchorY - curNormY).coerceIn(-0.32f, 0.32f)
                val shiftAlpha = if (speedPx > 5f) 0.68f else 0.44f
                smoothShiftX += (rawDx - smoothShiftX) * shiftAlpha
                smoothShiftY += (rawDy - smoothShiftY) * shiftAlpha

                state = TrackState(
                    locked = true,
                    normX = curNormX,
                    normY = curNormY,
                    shiftX = smoothShiftX,
                    shiftY = smoothShiftY,
                    confidence = conf,
                    nnTracking = nnActive
                )
            }
        } catch (_: Throwable) {
            // Keep tracking smoothly across transient frames
        } finally {
            image.close()
        }
    }

    private fun captureTemplateLocked(nx: Float, ny: Float) {
        val cx = (nx * bufW).roundToInt().coerceIn(patchHalf, bufW - patchHalf - 1)
        val cy = (ny * bufH).roundToInt().coerceIn(patchHalf, bufH - patchHalf - 1)
        var sum = 0f
        for (py in -patchHalf..patchHalf) {
            val row = (cy + py) * bufW
            for (px in -patchHalf..patchHalf) {
                sum += (lastLuma[row + cx + px].toInt() and 0xFF).toFloat()
            }
        }
        val mean = sum / (patchSize * patchSize)
        var tIdx = 0
        for (py in -patchHalf..patchHalf) {
            val row = (cy + py) * bufW
            for (px in -patchHalf..patchHalf) {
                template[tIdx++] = (lastLuma[row + cx + px].toInt() and 0xFF).toFloat() - mean
            }
        }
        templateMean = mean
        hasTemplate = true
        pendingLockNormX = -1f
        pendingLockNormY = -1f
        // Also capture NanoTrack deep semantic 4×4 template on lock
        val nt = nanoTrack
        if (nt != null && nnTemplate == null) {
            val feat = nt.extractFeaturesFromLuma(lastLuma, bufW, bufH, nx, ny)
            if (feat != null) {
                nnTemplate = nt.captureTemplate(feat)
                nnActive = true
            }
        }
    }

    private fun patchSadZeroMean(cx: Int, cy: Int, w: Int, luma: ByteArray, stride: Int): Float {
        var sum = 0f
        var cnt = 0
        for (py in -patchHalf..patchHalf step 2) {
            val row = (cy + py) * w
            for (px in -patchHalf..patchHalf step 2) {
                sum += (luma[row + cx + px].toInt() and 0xFF).toFloat()
                cnt++
            }
        }
        val mean = sum / cnt.coerceAtLeast(1)
        var sad = 0f
        for (py in -patchHalf..patchHalf step stride) {
            val row = (cy + py) * w
            val tRow = (py + patchHalf) * patchSize
            for (px in -patchHalf..patchHalf step stride) {
                val v = (luma[row + cx + px].toInt() and 0xFF).toFloat() - mean
                sad += abs(v - template[tRow + px + patchHalf])
            }
        }
        return sad
    }
}
