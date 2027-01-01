package com.example.procam

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.os.Build
import android.view.View
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Curated photographic filters (ProCam v11.0).
 *
 * Fixes vs v10.0:
 * - B&W is now TRUE 100% monochrome (zero color!) BOTH in the live viewfinder (via hardware
 *   ColorMatrix RenderEffect on Android 12+) AND in saved JPEGs (U=128, V=128).
 * - Warm, Cool, Vivid, Rich, Cinematic, and Vintage now have strong, unmistakable, tasteful
 *   color grading instead of subtle 3% tints!
 */
enum class PhotoFilter(
    val label: String,
    val swatchColors: List<Color>,
    val previewTint: Color
) {
    NATURAL(
        label = "Natural",
        swatchColors = listOf(Color(0xFF9EA3AE), Color(0xFFD8DCE3)),
        previewTint = Color.Transparent
    ),
    VIVID(
        label = "Vivid",
        swatchColors = listOf(Color(0xFFFF5E5B), Color(0xFFFFD60A), Color(0xFF00CECB)),
        previewTint = Color.Transparent
    ),
    RICH(
        label = "Rich",
        swatchColors = listOf(Color(0xFF2B2118), Color(0xFFB56E3E), Color(0xFFE0B078)),
        previewTint = Color.Transparent
    ),
    WARM(
        label = "Warm",
        swatchColors = listOf(Color(0xFFFF9F43), Color(0xFFFFD166)),
        previewTint = Color.Transparent
    ),
    COOL(
        label = "Cool",
        swatchColors = listOf(Color(0xFF2E86DE), Color(0xFF54A0FF)),
        previewTint = Color.Transparent
    ),
    BW(
        label = "B&W",
        swatchColors = listOf(Color(0xFF1E1E1E), Color(0xFFFAFAFA)),
        previewTint = Color.Transparent
    ),
    CINEMATIC(
        label = "Cinematic",
        swatchColors = listOf(Color(0xFF0F4C5C), Color(0xFFE36414)),
        previewTint = Color.Transparent
    ),
    VINTAGE(
        label = "Vintage",
        swatchColors = listOf(Color(0xFF8C6D46), Color(0xFFD4BA8A)),
        previewTint = Color.Transparent
    ),
    REFINED(
        label = "Refined",
        swatchColors = listOf(Color(0xFF4A5568), Color(0xFFC9B8A3)),
        previewTint = Color.Transparent
    ),
    AMBER(
        label = "Amber",
        swatchColors = listOf(Color(0xFF9C4221), Color(0xFFF6AD55)),
        previewTint = Color.Transparent
    ),
    NOIR(
        label = "Noir",
        swatchColors = listOf(Color(0xFF0A0A0A), Color(0xFF8A8A8A)),
        previewTint = Color.Transparent
    ),
    SUNNY(
        label = "Sunny",
        swatchColors = listOf(Color(0xFFF6E05E), Color(0xFF63B3ED)),
        previewTint = Color.Transparent
    ),
    SUNLIT(
        label = "Sunlit",
        swatchColors = listOf(Color(0xFFD69E2E), Color(0xFFFFF5CC)),
        previewTint = Color.Transparent
    ),
    PORCELAIN(
        label = "Porcelain",
        swatchColors = listOf(Color(0xFFEBDCD0), Color(0xFFFAF5F0)),
        previewTint = Color.Transparent
    ),
    NEGATIVE(
        label = "Negative",
        swatchColors = listOf(Color(0xFF2D5A52), Color(0xFFC4A77D)),
        previewTint = Color.Transparent
    ),
    POSITIVE(
        label = "Positive",
        swatchColors = listOf(Color(0xFF1A365D), Color(0xFFE53E3E)),
        previewTint = Color.Transparent
    ),
    TEXTURED(
        label = "Textured",
        swatchColors = listOf(Color(0xFF2B2B2B), Color(0xFFB8A99A)),
        previewTint = Color.Transparent
    ),
    FILM_400(
        label = "Film 400",
        swatchColors = listOf(Color(0xFF2B6CB0), Color(0xFFF6E05E)),
        previewTint = Color.Transparent
    ),
    FILM_160(
        label = "Film 160",
        swatchColors = listOf(Color(0xFF805AD5), Color(0xFFFBB6CE)),
        previewTint = Color.Transparent
    ),
    FILM_200(
        label = "Film 200",
        swatchColors = listOf(Color(0xFFB7791F), Color(0xFFFBD38D)),
        previewTint = Color.Transparent
    ),
    CCD(
        label = "CCD",
        swatchColors = listOf(Color(0xFF00B5D8), Color(0xFFF6AD55)),
        previewTint = Color.Transparent
    ),
    LOG_FLAT(
        label = "LOG",
        swatchColors = listOf(Color(0xFF6B7280), Color(0xFFD1D5DB)),
        previewTint = Color.Transparent
    );

    /** True Android ColorMatrix applied live to PreviewView on Android 12+! */
    fun toColorMatrix(): ColorMatrix {
        val m = ColorMatrix()
        when (this) {
            NATURAL -> Unit
            VIVID -> {
                m.setSaturation(1.75f)
                m.postConcat(contrastMatrix(1.18f, -18f))
            }
            RICH -> {
                m.setSaturation(1.30f)
                m.postConcat(contrastMatrix(1.28f, -32f))
                m.postConcat(ColorMatrix(floatArrayOf(
                    1.12f, 0f, 0f, 0f, 6f,
                    0f, 1.00f, 0f, 0f, -2f,
                    0f, 0f, 0.86f, 0f, -10f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            WARM -> {
                m.setSaturation(1.22f)
                m.postConcat(ColorMatrix(floatArrayOf(
                    1.24f, 0f, 0f, 0f, 22f,
                    0f, 1.06f, 0f, 0f, 8f,
                    0f, 0f, 0.68f, 0f, -22f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            COOL -> {
                m.setSaturation(1.16f)
                m.postConcat(ColorMatrix(floatArrayOf(
                    0.74f, 0f, 0f, 0f, -18f,
                    0f, 1.04f, 0f, 0f, 6f,
                    0f, 0f, 1.32f, 0f, 28f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            BW -> {
                // TRUE 100% BLACK & WHITE (saturation = 0.0 -> zero color!) + Leica contrast
                m.setSaturation(0f)
                m.postConcat(contrastMatrix(1.38f, -34f))
            }
            CINEMATIC -> {
                // Strong Teal & Orange blockbuster split-tone
                m.setSaturation(1.18f)
                m.postConcat(contrastMatrix(1.24f, -18f))
                m.postConcat(ColorMatrix(floatArrayOf(
                    1.16f, 0.02f, -0.08f, 0f, 10f,
                    -0.02f, 1.05f, 0.04f, 0f, 4f,
                    -0.08f, 0.08f, 1.18f, 0f, 18f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            VINTAGE -> {
                // Faded retro warm film with lifted milky shadows
                m.setSaturation(0.45f)
                m.postConcat(ColorMatrix(floatArrayOf(
                    1.08f, 0.14f, 0f, 0f, 28f,
                    0.06f, 0.94f, 0f, 0f, 22f,
                    0f, 0f, 0.66f, 0f, 14f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            REFINED -> {
                // Vivo ZEISS Refined: balanced subtle warmth + crisp midtones
                m.setSaturation(1.08f)
                m.postConcat(contrastMatrix(1.12f, -12f))
                m.postConcat(ColorMatrix(floatArrayOf(
                    1.05f, 0f, 0f, 0f, 4f,
                    0f, 1.02f, 0f, 0f, 2f,
                    0f, 0f, 0.96f, 0f, -4f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            AMBER -> {
                m.setSaturation(1.22f)
                m.postConcat(contrastMatrix(1.18f, -18f))
                m.postConcat(ColorMatrix(floatArrayOf(
                    1.28f, 0f, 0f, 0f, 18f,
                    0f, 1.04f, 0f, 0f, 4f,
                    0f, 0f, 0.68f, 0f, -20f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            NOIR -> {
                // Dramatic deep monochrome
                m.setSaturation(0f)
                m.postConcat(contrastMatrix(1.52f, -52f))
            }
            SUNNY -> {
                m.setSaturation(1.28f)
                m.postConcat(ColorMatrix(floatArrayOf(
                    1.14f, 0f, 0f, 0f, 16f,
                    0f, 1.12f, 0f, 0f, 12f,
                    0f, 0f, 0.98f, 0f, 4f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            SUNLIT -> {
                m.setSaturation(1.14f)
                m.postConcat(ColorMatrix(floatArrayOf(
                    1.22f, 0f, 0f, 0f, 26f,
                    0f, 1.10f, 0f, 0f, 18f,
                    0f, 0f, 0.78f, 0f, -6f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            PORCELAIN -> {
                // Soft airy skin-brightening portrait style
                m.setSaturation(0.84f)
                m.postConcat(contrastMatrix(0.94f, 18f))
                m.postConcat(ColorMatrix(floatArrayOf(
                    1.04f, 0f, 0f, 0f, 8f,
                    0f, 1.02f, 0f, 0f, 6f,
                    0f, 0f, 1.00f, 0f, 10f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            NEGATIVE -> {
                // Cool-green shadow analog negative film look
                m.setSaturation(0.92f)
                m.postConcat(contrastMatrix(1.06f, 6f))
                m.postConcat(ColorMatrix(floatArrayOf(
                    0.96f, 0f, 0f, 0f, -4f,
                    0f, 1.08f, 0f, 0f, 10f,
                    0f, 0f, 0.94f, 0f, 6f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            POSITIVE -> {
                // Punchy slide film
                m.setSaturation(1.42f)
                m.postConcat(contrastMatrix(1.26f, -26f))
            }
            TEXTURED -> {
                // Gritty editorial street look
                m.setSaturation(0.70f)
                m.postConcat(contrastMatrix(1.32f, -30f))
            }
            FILM_400 -> {
                m.setSaturation(1.18f)
                m.postConcat(contrastMatrix(1.08f, 4f))
                m.postConcat(ColorMatrix(floatArrayOf(
                    1.06f, 0f, 0f, 0f, 8f,
                    0f, 1.04f, 0f, 0f, 6f,
                    0f, 0f, 1.12f, 0f, 10f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            FILM_160 -> {
                m.setSaturation(0.96f)
                m.postConcat(contrastMatrix(0.98f, 12f))
                m.postConcat(ColorMatrix(floatArrayOf(
                    1.08f, 0f, 0f, 0f, 10f,
                    0f, 0.98f, 0f, 0f, 4f,
                    0f, 0f, 1.06f, 0f, 12f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            FILM_200 -> {
                m.setSaturation(1.16f)
                m.postConcat(contrastMatrix(1.10f, -2f))
                m.postConcat(ColorMatrix(floatArrayOf(
                    1.18f, 0f, 0f, 0f, 14f,
                    0f, 1.05f, 0f, 0f, 6f,
                    0f, 0f, 0.80f, 0f, -10f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            CCD -> {
                // Early 2000s digital CCD cool-cyan pop
                m.setSaturation(1.24f)
                m.postConcat(contrastMatrix(1.14f, 2f))
                m.postConcat(ColorMatrix(floatArrayOf(
                    0.96f, 0f, 0f, 0f, 4f,
                    0f, 1.08f, 0f, 0f, 8f,
                    0f, 0f, 1.16f, 0f, 14f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            LOG_FLAT -> {
                // Flat cinematic LOG profile (low contrast + lifted shadows for grading!)
                m.setSaturation(0.42f)
                m.postConcat(contrastMatrix(0.70f, 38f))
            }
        }
        return m
    }

    /** Applies the live hardware ColorMatrix directly to the camera PreviewView! */
    fun applyLiveToView(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (this == NATURAL) {
                view.setRenderEffect(null)
            } else {
                view.setRenderEffect(RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(toColorMatrix())))
            }
        }
    }

    /** Fast, strong in-place YUV color grading baked directly into saved JPEGs. */
    fun applyToYuv(f: YuvFrame) {
        if (this == NATURAL) return
        val y = f.y
        val u = f.u
        val v = f.v

        when (this) {
            NATURAL -> return
            VIVID -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val c = l + 0.22f * l * (1f - l) * (l - 0.48f) * 2f
                    y[i] = (c * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
                scaleChroma(u, 1.48f, 0f)
                scaleChroma(v, 1.48f, 0f)
            }
            RICH -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val c = l.pow(1.12f) + 0.22f * l * (1f - l) * (l - 0.50f) * 2f
                    y[i] = (c * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
                scaleChroma(u, 1.18f, -6f)
                scaleChroma(v, 1.24f, 8f)
            }
            WARM -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    y[i] = ((l * 1.03f).coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                }
                scaleChroma(u, 1.12f, -22f)
                scaleChroma(v, 1.15f, 24f)
            }
            COOL -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val c = l + 0.10f * l * (1f - l) * (l - 0.50f) * 2f
                    y[i] = (c * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
                scaleChroma(u, 1.12f, 24f)
                scaleChroma(v, 1.08f, -18f)
            }
            BW -> {
                // TRUE 100% BLACK & WHITE: zero chroma everywhere + crisp contrast
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val c = l + 0.30f * l * (1f - l) * (l - 0.46f) * 2f
                    y[i] = (c * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
                u.fill(128.toByte())
                v.fill(128.toByte())
            }
            CINEMATIC -> {
                val cw = f.width / 2
                val ch = f.height / 2
                for (cy in 0 until ch) {
                    val yRow = cy * 2 * f.width
                    for (cx in 0 until cw) {
                        val idx = cy * cw + cx
                        val luma = (y[yRow + cx * 2].toInt() and 0xFF) / 255f
                        val du = (u[idx].toInt() and 0xFF) - 128f
                        val dv = (v[idx].toInt() and 0xFF) - 128f
                        val shadowAmt = (1f - luma).coerceIn(0f, 1f)
                        val hiAmt = luma.coerceIn(0f, 1f)
                        val nu = 128f + du * 1.15f + 22f * shadowAmt - 18f * hiAmt
                        val nv = 128f + dv * 1.18f - 16f * shadowAmt + 22f * hiAmt
                        u[idx] = nu.roundToInt().coerceIn(0, 255).toByte()
                        v[idx] = nv.roundToInt().coerceIn(0, 255).toByte()
                    }
                }
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val matte = 0.055f + l * 0.89f
                    val s = matte + 0.18f * matte * (1f - matte) * (matte - 0.5f) * 2f
                    y[i] = (s * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
            }
            VINTAGE -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val faded = 0.08f + l * 0.82f
                    y[i] = (faded * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
                scaleChroma(u, 0.58f, -20f)
                scaleChroma(v, 0.65f, 22f)
            }
            REFINED -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val c = l + 0.14f * l * (1f - l) * (l - 0.5f) * 2f
                    y[i] = (c * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
                scaleChroma(u, 1.06f, -4f)
                scaleChroma(v, 1.08f, 4f)
            }
            AMBER -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val c = l + 0.18f * l * (1f - l) * (l - 0.5f) * 2f
                    y[i] = (c * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
                scaleChroma(u, 1.12f, -22f)
                scaleChroma(v, 1.18f, 26f)
            }
            NOIR -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val c = l.pow(1.22f) + 0.36f * l * (1f - l) * (l - 0.45f) * 2f
                    y[i] = (c * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
                u.fill(128.toByte())
                v.fill(128.toByte())
            }
            SUNNY -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    y[i] = ((l * 1.06f).coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                }
                scaleChroma(u, 1.24f, -8f)
                scaleChroma(v, 1.20f, 10f)
            }
            SUNLIT -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val lifted = (0.04f + l * 0.98f).coerceIn(0f, 1f)
                    y[i] = (lifted * 255f).roundToInt().toByte()
                }
                scaleChroma(u, 1.10f, -18f)
                scaleChroma(v, 1.16f, 20f)
            }
            PORCELAIN -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val soft = (0.05f + l.pow(0.92f) * 0.92f).coerceIn(0f, 1f)
                    y[i] = (soft * 255f).roundToInt().toByte()
                }
                scaleChroma(u, 0.86f, 4f)
                scaleChroma(v, 0.86f, 2f)
            }
            NEGATIVE -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val matte = (0.04f + l * 0.92f).coerceIn(0f, 1f)
                    y[i] = (matte * 255f).roundToInt().toByte()
                }
                scaleChroma(u, 0.94f, 6f)
                scaleChroma(v, 0.92f, -8f)
            }
            POSITIVE -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val c = l + 0.28f * l * (1f - l) * (l - 0.48f) * 2f
                    y[i] = (c * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
                scaleChroma(u, 1.38f, 0f)
                scaleChroma(v, 1.38f, 0f)
            }
            TEXTURED -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val c = l.pow(1.08f) + 0.30f * l * (1f - l) * (l - 0.48f) * 2f
                    y[i] = (c * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
                scaleChroma(u, 0.72f, 0f)
                scaleChroma(v, 0.72f, 0f)
            }
            FILM_400 -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val matte = (0.04f + l * 0.93f).coerceIn(0f, 1f)
                    y[i] = (matte * 255f).roundToInt().toByte()
                }
                scaleChroma(u, 1.16f, 6f)
                scaleChroma(v, 1.12f, 4f)
            }
            FILM_160 -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val soft = (0.05f + l * 0.91f).coerceIn(0f, 1f)
                    y[i] = (soft * 255f).roundToInt().toByte()
                }
                scaleChroma(u, 0.96f, 8f)
                scaleChroma(v, 0.96f, 6f)
            }
            FILM_200 -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val c = l + 0.14f * l * (1f - l) * (l - 0.5f) * 2f
                    y[i] = (c * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
                scaleChroma(u, 1.10f, -14f)
                scaleChroma(v, 1.16f, 16f)
            }
            CCD -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val c = l + 0.16f * l * (1f - l) * (l - 0.5f) * 2f
                    y[i] = (c * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
                scaleChroma(u, 1.24f, 12f)
                scaleChroma(v, 1.14f, -6f)
            }
            LOG_FLAT -> {
                for (i in y.indices) {
                    val l = (y[i].toInt() and 0xFF) / 255f
                    val flat = (0.14f + l * 0.72f).coerceIn(0f, 1f)
                    y[i] = (flat * 255f).roundToInt().toByte()
                }
                scaleChroma(u, 0.45f, 0f)
                scaleChroma(v, 0.45f, 0f)
            }
        }
    }

    private fun scaleChroma(plane: ByteArray, mult: Float, bias: Float) {
        for (i in plane.indices) {
            val d = (plane[i].toInt() and 0xFF) - 128f
            plane[i] = (128f + d * mult + bias).roundToInt().coerceIn(0, 255).toByte()
        }
    }
}

private fun contrastMatrix(contrast: Float, translate: Float): ColorMatrix =
    ColorMatrix(floatArrayOf(
        contrast, 0f, 0f, 0f, translate,
        0f, contrast, 0f, 0f, translate,
        0f, 0f, contrast, 0f, translate,
        0f, 0f, 0f, 1f, 0f
    ))

@Composable
fun LiquidGlassFilterBox(
    selected: PhotoFilter,
    onSelect: (PhotoFilter) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .liquidGlassCard(radius = 20.dp)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "FILTERS",
                color = Color.White.copy(alpha = 0.68f),
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.1.sp
            )
            Text(
                text = selected.label,
                color = GlassAccentYellow,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            PhotoFilter.entries.forEach { f ->
                val isSelected = f == selected
                val scale by animateFloatAsState(
                    targetValue = if (isSelected) 1.06f else 1f,
                    animationSpec = spring(dampingRatio = 0.62f, stiffness = Spring.StiffnessMedium),
                    label = "filterScale"
                )
                val labelColor by animateColorAsState(
                    targetValue = if (isSelected) GlassAccentYellow else Color.White.copy(alpha = 0.80f),
                    animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                    label = "filterLabel"
                )
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                        }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onSelect(f) }
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Brush.linearGradient(f.swatchColors))
                            .border(
                                width = if (isSelected) 2.dp else 1.dp,
                                color = if (isSelected) GlassAccentYellow else Color.White.copy(alpha = 0.35f),
                                shape = RoundedCornerShape(12.dp)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isSelected) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.92f))
                            )
                        }
                    }
                    Text(
                        text = f.label,
                        color = labelColor,
                        fontSize = 10.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }
        }
    }
}
