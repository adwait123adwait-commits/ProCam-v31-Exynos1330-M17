package com.example.procam

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Size
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Hardware profile of a single Camera2 lens (physical or logical). */
data class LensInfo(
    val cameraId: String,
    val focalLengthMm: Float,
    val equiv35mm: Float,
    val fovLongDeg: Float,
    val fovShortDeg: Float,
    val hasOis: Boolean,
    val hasUltraHighRes: Boolean,
    val maxWidth: Int,
    val maxHeight: Int
)

/** Discovered rear camera array for true hardware lens switching (e.g., 0.6x 5MP UW -> 1x 50MP OIS). */
data class RearLensSet(
    val main: LensInfo?,
    val ultraWide: LensInfo?,
    val tele: LensInfo?,
    val allBack: List<LensInfo>,
    val isExynos1330Class: Boolean,
    val isGalaxyM17: Boolean
)

/**
 * Inspects every back-facing Camera2 device (including standalone ultra-wide IDs hidden behind
 * logical cameras on Samsung Exynos 1330 / Galaxy M17 5G phones) so 0.6x switches to the
 * actual hardware ultra-wide sensor and 50MP OIS is verified directly from CameraCharacteristics.
 */
object CameraLensFinder {

    fun discoverRearLenses(context: Context): RearLensSet {
        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val list = ArrayList<LensInfo>()

        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.lowercase() else ""
        val hardware = "${Build.HARDWARE} ${Build.BOARD} ${Build.MODEL} ${Build.DEVICE}".lowercase()
        val isExynos1330 = socModel.contains("8535") || socModel.contains("1330") ||
            hardware.contains("s5e8535") || hardware.contains("exynos1330") ||
            hardware.contains("universal8535") || hardware.contains("m17") ||
            hardware.contains("a17") || hardware.contains("f17") ||
            hardware.contains("m14") || hardware.contains("a16")
        val isM17 = hardware.contains("m17") || hardware.contains("sm-m17")

        // Probe BOTH top-level cameraIdList AND hidden physicalCameraIds behind logical cameras
        // (breaks through Samsung One UI logical-camera wrappers that hide the unbinned 50MP OIS sensor!)
        val candidateIds = LinkedHashSet<String>()
        for (id in mgr.cameraIdList) {
            candidateIds.add(id)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching {
                    val chars = mgr.getCameraCharacteristics(id)
                    candidateIds.addAll(chars.physicalCameraIds)
                }
            }
        }
        for (id in candidateIds) {
            try {
                val c = mgr.getCameraCharacteristics(id)
                val facing = c.get(CameraCharacteristics.LENS_FACING) ?: continue
                if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

                val fls = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: continue
                val fl = fls.minOrNull() ?: continue
                val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: continue
                if (phys.width <= 0f || phys.height <= 0f) continue

                val diag = sqrt((phys.width * phys.width + phys.height * phys.height).toDouble()).toFloat()
                // 35mm full-frame diagonal = 43.2666 mm
                val equiv35 = fl * (43.2666f / diag)
                val fovLong = Math.toDegrees(2.0 * atan(max(phys.width, phys.height) / (2.0 * fl))).toFloat()
                val fovShort = Math.toDegrees(2.0 * atan(min(phys.width, phys.height) / (2.0 * fl))).toFloat()

                val oisModes = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
                val hasOis = oisModes.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON)

                var hasUltra = false
                val streamMap = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                var maxSize = streamMap?.getOutputSizes(ImageFormat.JPEG)
                    ?.maxByOrNull { it.width.toLong() * it.height.toLong() } ?: Size(0, 0)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                    hasUltra = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR)
                    val maxMap = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                    val hiJpeg = maxMap?.getOutputSizes(ImageFormat.JPEG)
                        ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
                    val hiRaw = maxMap?.getOutputSizes(ImageFormat.RAW_SENSOR)
                        ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
                    val hiSize = listOfNotNull(hiJpeg, hiRaw)
                        .maxByOrNull { it.width.toLong() * it.height.toLong() }
                    if (hiSize != null && hiSize.width.toLong() * hiSize.height > maxSize.width.toLong() * maxSize.height) {
                        maxSize = hiSize
                    }
                    // Even if OEM doesn't set ULTRA_HIGH_RES flag, mark true if maxMap exposes >= 40MP!
                    if (hiSize != null && hiSize.width.toLong() * hiSize.height >= 40_000_000L) {
                        hasUltra = true
                    }
                }

                list.add(
                    LensInfo(
                        cameraId = id,
                        focalLengthMm = fl,
                        equiv35mm = equiv35,
                        fovLongDeg = fovLong,
                        fovShortDeg = fovShort,
                        hasOis = hasOis,
                        hasUltraHighRes = hasUltra,
                        maxWidth = maxSize.width,
                        maxHeight = maxSize.height
                    )
                )
            } catch (_: Exception) {
                // Skip restricted / virtual vendor IDs safely
            }
        }

        // Main lens: prefer highest-res OIS-capable lens (50MP f/1.8 OIS on Galaxy M17), then cameraId "0"
        val main = list.filter { it.hasOis }
            .maxByOrNull { it.maxWidth.toLong() * it.maxHeight.toLong() }
            ?: list.firstOrNull { it.cameraId == "0" }
            ?: list.maxByOrNull { it.maxWidth.toLong() * it.maxHeight.toLong() }

        // Separate ultra-wide lens: strictly shorter focal length than main (equiv < 19mm or fovLong > 90°)
        val ultraWide = list
            .filter { it.cameraId != main?.cameraId }
            .filter {
                val mainEquiv = main?.equiv35mm ?: 24f
                it.equiv35mm < mainEquiv * 0.78f || it.fovLongDeg >= 88f
            }
            .minByOrNull { it.equiv35mm }

        // Separate telephoto lens if present
        val tele = list
            .filter { it.cameraId != main?.cameraId && it.cameraId != ultraWide?.cameraId }
            .filter {
                val mainEquiv = main?.equiv35mm ?: 24f
                it.equiv35mm > mainEquiv * 1.6f
            }
            .maxByOrNull { it.equiv35mm }

        return RearLensSet(
            main = main,
            ultraWide = ultraWide,
            tele = tele,
            allBack = list,
            isExynos1330Class = isExynos1330,
            isGalaxyM17 = isM17
        )
    }
}
