package com.example.procam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.util.Range
import android.util.Rational
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Manual camera settings.
 * Separates [aeManual] (ISO/Shutter) from [wbManual] (Kelvin) so adjusting ISO or Shutter
 * keeps Auto White Balance active and NEVER causes a green color cast on Samsung Exynos 1330 ISPs.
 */
data class ProSettings(
    val aeManual: Boolean = false,
    val wbManual: Boolean = false,
    val iso: Int = 200,
    val shutterNs: Long = 8_000_000L,   // 1/125 s
    val evIndex: Int = 0,
    val kelvin: Int = 5500
) {
    val isAnyManual: Boolean get() = aeManual || wbManual
}

private enum class ProTab { ISO, SHUTTER, EV, WB }

/** Safe 3x3 identity ColorSpaceTransform required whenever COLOR_CORRECTION_MODE_TRANSFORM_MATRIX is set. */
private val IDENTITY_CCM = ColorSpaceTransform(
    arrayOf(
        Rational(1, 1), Rational(0, 1), Rational(0, 1),
        Rational(0, 1), Rational(1, 1), Rational(0, 1),
        Rational(0, 1), Rational(0, 1), Rational(1, 1)
    )
)

/**
 * Properly normalized RGGB white-balance gains for manual Kelvin control.
 * Clamped safely so no channel ever hits 0 (which produces a solid green/magenta preview).
 */
fun whiteBalanceGains(kelvin: Int): FloatArray {
    val t = (kelvin.coerceIn(2500, 8000)) / 100.0
    val r = if (t <= 66) 255.0 else 329.698727446 * (t - 60).pow(-0.1332047592)
    val g = if (t <= 66) 99.4708025861 * ln(t) - 161.1195681661 else 288.1221695283 * (t - 60).pow(-0.0755148492)
    val b = when {
        t >= 66 -> 255.0
        t <= 19 -> 20.0
        else -> 138.5177312231 * ln(t - 10) - 305.0447927307
    }
    val rr = r.coerceIn(40.0, 255.0)
    val gg = g.coerceIn(40.0, 255.0)
    val bb = b.coerceIn(40.0, 255.0)
    // Scale relative to green=1.0 and clamp within hardware-safe gain range for Exynos 1330 ISP
    val rGain = (gg / rr).toFloat().coerceIn(0.75f, 2.6f)
    val bGain = (gg / bb).toFloat().coerceIn(0.75f, 2.6f)
    return floatArrayOf(rGain, 1.0f, bGain)
}

@OptIn(ExperimentalCamera2Interop::class)
fun isoRangeOf(camera: Camera): Range<Int>? = try {
    Camera2CameraInfo.from(camera.cameraInfo).getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
} catch (e: Exception) {
    null
}

@OptIn(ExperimentalCamera2Interop::class)
fun shutterRangeOf(camera: Camera): Range<Long>? = try {
    Camera2CameraInfo.from(camera.cameraInfo).getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
} catch (e: Exception) {
    null
}

/**
 * Adds Pro settings safely to Camera2 capture requests.
 * FIX for green screen bug on Samsung Exynos 1330 / Galaxy M17 50MP OIS:
 * - Always supplies IDENTITY_CCM alongside COLOR_CORRECTION_GAINS when manual WB is enabled.
 * - Keeps CONTROL_AWB_MODE_AUTO & COLOR_CORRECTION_MODE_FAST when only ISO/Shutter/EV is changed.
 */
@OptIn(ExperimentalCamera2Interop::class)
fun addProOptions(b: CaptureRequestOptions.Builder, p: ProSettings, isoRange: Range<Int>?, shutterRange: Range<Long>?) {
    if (p.aeManual) {
        val iso = if (isoRange != null) p.iso.coerceIn(isoRange.lower, isoRange.upper) else p.iso
        val shutter = if (shutterRange != null) p.shutterNs.coerceIn(shutterRange.lower, shutterRange.upper) else p.shutterNs
        b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
        b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, shutter)
    } else {
        b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, p.evIndex)
    }

    if (p.wbManual) {
        val g = whiteBalanceGains(p.kelvin)
        b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        b.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
        b.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_TRANSFORM, IDENTITY_CCM)
        b.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(g[0], g[1], g[1], g[2]))
    } else {
        b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        b.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY)
    }
}

/**
 * Compact Liquid Glass floating Pro Mode overlay.
 * Only touches AE when editing ISO/Shutter, only touches WB when editing Kelvin,
 * and provides a one-tap Reset/Auto pill.
 */
@Composable
fun ProPanel(value: ProSettings, onChange: (ProSettings) -> Unit) {
    var activeTab by remember { mutableStateOf(if (value.aeManual) ProTab.ISO else ProTab.EV) }
    val shutterLabel = if (value.shutterNs >= 1_000_000_000L) {
        "${value.shutterNs / 1_000_000_000}s"
    } else {
        "1/${(1_000_000_000L / value.shutterNs.coerceAtLeast(1L))}"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .liquidGlassCard(radius = 18.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(28.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            when (activeTab) {
                ProTab.ISO -> {
                    val pos = (ln(value.iso / 100.0) / ln(2.0) / 5.0).toFloat().coerceIn(0f, 1f)
                    Slider(
                        value = pos,
                        onValueChange = {
                            onChange(value.copy(aeManual = true, iso = (100 * 2.0.pow(it * 5.0)).roundToInt()))
                        },
                        colors = SliderDefaults.colors(
                            thumbColor = GlassAccentYellow,
                            activeTrackColor = GlassAccentYellow,
                            inactiveTrackColor = Color.White.copy(alpha = 0.22f)
                        ),
                        modifier = Modifier.weight(1f)
                    )
                }
                ProTab.SHUTTER -> {
                    val pos = (ln(value.shutterNs / 125_000.0) / ln(2.0) / 13.0).toFloat().coerceIn(0f, 1f)
                    Slider(
                        value = pos,
                        onValueChange = {
                            onChange(value.copy(aeManual = true, shutterNs = (125_000 * 2.0.pow(it * 13.0)).toLong()))
                        },
                        colors = SliderDefaults.colors(
                            thumbColor = GlassAccentYellow,
                            activeTrackColor = GlassAccentYellow,
                            inactiveTrackColor = Color.White.copy(alpha = 0.22f)
                        ),
                        modifier = Modifier.weight(1f)
                    )
                }
                ProTab.EV -> {
                    Slider(
                        value = value.evIndex.toFloat(),
                        onValueChange = {
                            onChange(value.copy(aeManual = false, evIndex = it.roundToInt()))
                        },
                        valueRange = -3f..3f,
                        colors = SliderDefaults.colors(
                            thumbColor = GlassAccentYellow,
                            activeTrackColor = GlassAccentYellow,
                            inactiveTrackColor = Color.White.copy(alpha = 0.22f)
                        ),
                        modifier = Modifier.weight(1f)
                    )
                }
                ProTab.WB -> {
                    Slider(
                        value = value.kelvin.toFloat(),
                        onValueChange = {
                            onChange(value.copy(wbManual = true, kelvin = it.roundToInt()))
                        },
                        valueRange = 2500f..8000f,
                        colors = SliderDefaults.colors(
                            thumbColor = GlassAccentYellow,
                            activeTrackColor = GlassAccentYellow,
                            inactiveTrackColor = Color.White.copy(alpha = 0.22f)
                        ),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            ProChip("ISO", "${value.iso}", selected = activeTab == ProTab.ISO, activeManual = value.aeManual) {
                activeTab = ProTab.ISO
            }
            ProChip("S", shutterLabel, selected = activeTab == ProTab.SHUTTER, activeManual = value.aeManual) {
                activeTab = ProTab.SHUTTER
            }
            ProChip("EV", "%+d".format(value.evIndex), selected = activeTab == ProTab.EV, activeManual = !value.aeManual && value.evIndex != 0) {
                activeTab = ProTab.EV
            }
            ProChip("WB", if (value.wbManual) "${value.kelvin}K" else "AUTO", selected = activeTab == ProTab.WB, activeManual = value.wbManual) {
                activeTab = ProTab.WB
            }
            Text(
                text = if (value.isAnyManual) "AUTO" else "M",
                color = if (value.isAnyManual) Color.Black else Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (value.isAnyManual) GlassAccentYellow else Color.White.copy(alpha = 0.20f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        if (value.isAnyManual) {
                            onChange(ProSettings())
                        } else {
                            onChange(value.copy(aeManual = true))
                        }
                    }
                    .padding(horizontal = 9.dp, vertical = 5.dp)
            )
        }
    }
}

@Composable
private fun ProChip(
    label: String,
    readout: String,
    selected: Boolean,
    activeManual: Boolean,
    onClick: () -> Unit
) {
    val textColor by animateColorAsState(
        targetValue = when {
            selected -> GlassAccentYellow
            activeManual -> Color.White
            else -> Color.White.copy(alpha = 0.72f)
        },
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "proChipColor"
    )
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) Color.White.copy(alpha = 0.16f) else Color.Transparent)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(label, color = textColor.copy(alpha = 0.75f), fontSize = 9.sp, fontWeight = FontWeight.SemiBold)
        Text(readout, color = textColor, fontSize = 11.sp, fontWeight = if (selected || activeManual) FontWeight.Bold else FontWeight.Medium)
    }
}
