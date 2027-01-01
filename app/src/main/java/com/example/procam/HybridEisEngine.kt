package com.example.procam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Optional JNI bridge to `libprocam_core.so` (built from `rust/procam-core`).
 * Mirrors `aether-lens-main`'s universal pattern: runs native Rust automatically if bundled,
 * with identical zero-overhead Kotlin fallback so GitHub Actions builds cleanly without NDK.
 */
object RustCoreBridge {
    private val loaded: Boolean = runCatching {
        System.loadLibrary("procam_core")
        true
    }.getOrDefault(false)

    private external fun nativeEisCropScale(strength: Int): Float
    private external fun nativeEisCorrectionTarget(shakeRad: Float, strength: Int): Float
    private external fun nativeEisQuantize(value: Float): Float

    fun eisCropScale(strength: Int): Float = if (loaded) {
        runCatching { nativeEisCropScale(strength) }.getOrElse { 1f - strength.coerceIn(0, 100) / 100f * 0.22f }
    } else 1f - strength.coerceIn(0, 100) / 100f * 0.22f

    fun eisQuantize(value: Float, quantum: Float = 0.0015f): Float = if (loaded) {
        runCatching { nativeEisQuantize(value) }.getOrElse { (value / quantum).roundToInt() * quantum }
    } else (value / quantum).roundToInt() * quantum
}

data class UnitQuat(val w: Float, val x: Float, val y: Float, val z: Float) {
    fun normalized(): UnitQuat {
        val n = sqrt(w * w + x * x + y * y + z * z)
        return if (n > 1e-8f) UnitQuat(w / n, x / n, y / n, z / n) else IDENTITY
    }

    fun conjugate(): UnitQuat = UnitQuat(w, -x, -y, -z)

    operator fun times(o: UnitQuat): UnitQuat = UnitQuat(
        w = w * o.w - x * o.x - y * o.y - z * o.z,
        x = w * o.x + x * o.w + y * o.z - z * o.y,
        y = w * o.y - x * o.z + y * o.w + z * o.x,
        z = w * o.z + x * o.y - y * o.x + z * o.w
    )

    fun toSmallAngleAxis(): FloatArray {
        val q = if (w < 0f) UnitQuat(-w, -x, -y, -z) else this
        val sinHalf = sqrt(q.x * q.x + q.y * q.y + q.z * q.z)
        if (sinHalf < 1e-6f) return floatArrayOf(0f, 0f, 0f)
        val angle = 2f * atan2(sinHalf, q.w.coerceIn(-1f, 1f))
        val inv = angle / sinHalf
        return floatArrayOf(q.x * inv, q.y * inv, q.z * inv)
    }

    companion object {
        val IDENTITY = UnitQuat(1f, 0f, 0f, 0f)

        fun fromOmegaDt(wx: Float, wy: Float, wz: Float, dtSec: Float): UnitQuat {
            val mag = sqrt(wx * wx + wy * wy + wz * wz)
            val halfAngle = 0.5f * mag * dtSec
            if (halfAngle < 1e-7f) {
                return UnitQuat(1f, 0.5f * wx * dtSec, 0.5f * wy * dtSec, 0.5f * wz * dtSec).normalized()
            }
            val s = sin(halfAngle) / mag
            return UnitQuat(cos(halfAngle), wx * s, wy * s, wz * s).normalized()
        }

        fun slerp(a: UnitQuat, bIn: UnitQuat, t: Float): UnitQuat {
            var dot = a.w * bIn.w + a.x * bIn.x + a.y * bIn.y + a.z * bIn.z
            val b = if (dot < 0f) {
                dot = -dot
                UnitQuat(-bIn.w, -bIn.x, -bIn.y, -bIn.z)
            } else bIn
            if (dot > 0.9995f) {
                return UnitQuat(
                    a.w + t * (b.w - a.w),
                    a.x + t * (b.x - a.x),
                    a.y + t * (b.y - a.y),
                    a.z + t * (b.z - a.z)
                ).normalized()
            }
            val theta0 = acos(dot.coerceIn(-1f, 1f))
            val theta = theta0 * t
            val sinTheta = sin(theta)
            val sinTheta0 = sin(theta0)
            val s0 = cos(theta) - dot * sinTheta / sinTheta0
            val s1 = sinTheta / sinTheta0
            return UnitQuat(
                s0 * a.w + s1 * b.w,
                s0 * a.x + s1 * b.x,
                s0 * a.y + s1 * b.y,
                s0 * a.z + s1 * b.z
            ).normalized()
        }
    }
}

/**
 * ProCam v11.0 Hybrid EIS Engine — best of ALL attached stabilization repos:
 *  - From CinemaCam-main: 3D unit-quaternion gyro integrator + 16-row rolling-shutter skew solver
 *    packed as float[64] = 16 * vec4(du, dv, cosR, sinR) (kills jello wobble!).
 *  - From aether-lens-main: Hysteresis still-lock freeze (enter < 0.12 rad/s, exit > 0.26 rad/s)
 *    + quantized corrections so handheld tremor NEVER creeps or jitters when stopped!
 *  - From Horizoncam-main: Dedicated 200 Hz HandlerThread + 512-sample timestamped ring buffer.
 */
class HybridEisEngine(context: Context) : SensorEventListener {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    @Volatile private var running = false

    private val lock = Any()
    private val ringSize = 512
    private val tsRing = LongArray(ringSize)
    private val quatRing = arrayOfNulls<UnitQuat>(ringSize)
    private val omegaRing = FloatArray(ringSize)
    private var head = 0
    private var count = 0

    private var rawQuat = UnitQuat.IDENTITY
    private var smoothQuat = UnitQuat.IDENTITY
    private var lastTsNs = 0L
    private var speedEma = 0f
    private var stillTimerSec = 0f
    private var isStillLocked = true
    private var frozenQuat = UnitQuat.IDENTITY

    @Volatile var latestRsSkewNs: Long = 18_000_000L

    fun start() {
        if (running || gyroSensor == null) return
        reset()
        val ht = HandlerThread("ProCam-HybridEIS").apply { start() }
        val h = Handler(ht.looper)
        thread = ht
        handler = h
        running = true
        try {
            manager.registerListener(this, gyroSensor, 5_000, h)
        } catch (_: SecurityException) {
            runCatching { manager.registerListener(this, gyroSensor, SensorManager.SENSOR_DELAY_GAME, h) }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching { manager.unregisterListener(this) }
        thread?.quitSafely()
        thread = null
        handler = null
    }

    fun reset() {
        synchronized(lock) {
            quatRing.fill(null)
            head = 0
            count = 0
            rawQuat = UnitQuat.IDENTITY
            smoothQuat = UnitQuat.IDENTITY
            frozenQuat = UnitQuat.IDENTITY
            lastTsNs = 0L
            speedEma = 0f
            stillTimerSec = 0f
            isStillLocked = true
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_GYROSCOPE) return
        val wx = event.values[0]
        val wy = event.values[1]
        val wz = event.values[2]
        val ts = event.timestamp
        val mag = hypot(hypot(wx.toDouble(), wy.toDouble()), wz.toDouble()).toFloat()

        synchronized(lock) {
            if (lastTsNs != 0L) {
                val dtNs = ts - lastTsNs
                if (dtNs in 1L..100_000_000L) {
                    val dt = dtNs * 1e-9f
                    rawQuat = (rawQuat * UnitQuat.fromOmegaDt(wx, wy, wz, dt)).normalized()
                    val k = 1f - exp(-dt / 0.055f)
                    speedEma += (mag - speedEma) * k
                    if (isStillLocked) {
                        if (speedEma > STILL_EXIT_RAD_PER_SEC) {
                            isStillLocked = false
                            stillTimerSec = 0f
                        }
                    } else {
                        if (speedEma < STILL_ENTER_RAD_PER_SEC) {
                            stillTimerSec += dt
                            if (stillTimerSec >= STILL_ENTER_SECONDS) {
                                isStillLocked = true
                                frozenQuat = smoothQuat
                            }
                        } else {
                            stillTimerSec = 0f
                        }
                    }
                }
            }
            lastTsNs = ts
            tsRing[head] = ts
            quatRing[head] = rawQuat
            omegaRing[head] = mag
            head = (head + 1) % ringSize
            if (count < ringSize) count++
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * Computes 16-row rolling-shutter + 360° horizon-lock warps packed as float[64]:
     * each vec4 is (du, dv, cosR, sinR), guaranteed clamped inside the safe crop margin.
     */
    fun computeRowWarps(
        frameTimestampNs: Long,
        cropMarginFraction: Float,
        sensorOrientationDeg: Int,
        rollRadOverride: Float? = null,
        fovRadX: Float = 1.15f,
        fovRadY: Float = 1.75f
    ): FloatArray {
        val out = FloatArray(NUM_STRIPS * 4)
        for (i in 0 until NUM_STRIPS) {
            out[i * 4 + 2] = 1f
            out[i * 4 + 3] = 0f
        }
        val safeMaxShift = (cropMarginFraction.coerceIn(0.10f, 0.28f) * 0.48f)

        synchronized(lock) {
            if (count < 2) return out
            val centerQ = queryQuatLocked(frameTimestampNs) ?: return out

            // If hysteresis still-lock is engaged, FREEZE target path dead-still like a tripod!
            if (isStillLocked) {
                smoothQuat = frozenQuat
            } else {
                val omega = omegaRing[(head - 1 + ringSize) % ringSize]
                val alpha = when {
                    omega > 1.8f -> 0.22f
                    omega > 0.85f -> 0.12f
                    else -> 0.055f
                }
                smoothQuat = UnitQuat.slerp(smoothQuat, centerQ, alpha)
            }

            val orientRad = Math.toRadians(sensorOrientationDeg.toDouble()).toFloat()
            val cosO = cos(orientRad)
            val sinO = sin(orientRad)

            for (row in 0 until NUM_STRIPS) {
                val frac = (row + 0.5f) / NUM_STRIPS.toFloat() - 0.5f
                val rowTs = frameTimestampNs + (frac * latestRsSkewNs).toLong()
                val qRow = queryQuatLocked(rowTs) ?: centerQ
                val qCorr = (smoothQuat.conjugate() * qRow).normalized()
                val rv = qCorr.toSmallAngleAxis()

                val camPitch = cosO * rv[0] + sinO * rv[1]
                val camYaw = -sinO * rv[0] + cosO * rv[1]

                var du = RustCoreBridge.eisQuantize(camYaw / fovRadX).coerceIn(-safeMaxShift, safeMaxShift)
                var dv = RustCoreBridge.eisQuantize(camPitch / fovRadY).coerceIn(-safeMaxShift, safeMaxShift)
                val roll = rollRadOverride ?: rv[2]

                if (abs(du) >= safeMaxShift * 0.90f || abs(dv) >= safeMaxShift * 0.90f) {
                    smoothQuat = UnitQuat.slerp(smoothQuat, qRow, 0.16f)
                }

                out[row * 4] = du
                out[row * 4 + 1] = dv
                out[row * 4 + 2] = cos(roll)
                out[row * 4 + 3] = sin(roll)
            }
        }
        return out
    }

    private fun queryQuatLocked(tsNs: Long): UnitQuat? {
        if (count == 0) return null
        val oldestIdx = (head - count + ringSize) % ringSize
        val newestIdx = (head - 1 + ringSize) % ringSize
        if (tsNs <= tsRing[oldestIdx]) return quatRing[oldestIdx]
        if (tsNs >= tsRing[newestIdx]) return quatRing[newestIdx]
        var prevIdx = oldestIdx
        for (i in 1 until count) {
            val idx = (oldestIdx + i) % ringSize
            if (tsRing[idx] >= tsNs) {
                val q0 = quatRing[prevIdx] ?: return quatRing[idx]
                val q1 = quatRing[idx] ?: return q0
                val span = (tsRing[idx] - tsRing[prevIdx]).coerceAtLeast(1L)
                val t = ((tsNs - tsRing[prevIdx]).toFloat() / span.toFloat()).coerceIn(0f, 1f)
                return UnitQuat.slerp(q0, q1, t)
            }
            prevIdx = idx
        }
        return quatRing[newestIdx]
    }

    companion object {
        const val NUM_STRIPS = 16
        const val STILL_ENTER_RAD_PER_SEC = 0.12f
        const val STILL_EXIT_RAD_PER_SEC = 0.26f
        const val STILL_ENTER_SECONDS = 0.08f
    }
}
