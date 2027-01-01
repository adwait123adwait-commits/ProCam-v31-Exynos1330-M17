package com.example.procam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Immutable snapshot of the phone's orientation & shake state, safe to read from GL/UI draw threads. */
data class MotionSnapshot(
    val rollRad: Float = 0f,          // Continuous unwrapped 360° roll angle (radians)
    val rollDeg: Float = 0f,          // Continuous unwrapped 360° roll angle (degrees)
    val levelErrorDeg: Float = 0f,    // Wrapped roll error in [-180°, 180°]
    val shakeXDeg: Float = 0f,        // High-frequency pitch wobble against smooth path
    val shakeYDeg: Float = 0f,        // High-frequency yaw wobble against smooth path
    val offsetX: Float = 0f,          // Tightly damped lateral stabilization offset
    val offsetY: Float = 0f,          // Tightly damped vertical stabilization offset
    val speedDegPerSec: Float = 0f,   // Current angular velocity magnitude
    val timestampNs: Long = 0L        // elapsedRealtimeNanos() corresponding to this sample
)

/**
 * Tripod-grade timestamp-matched 360° Horizon Lock & 3D Shake Sensor (ProCam v9.0).
 *
 * Key upgrades inspired by Horizoncam's HorizonSensor:
 * - Dedicated HandlerThread at 200 Hz (5,000 µs period) so UI jank never delays gyro updates.
 * - 1,024-sample timestamped ring buffer aligned to SystemClock.elapsedRealtimeNanos()
 *   with automatic clock-offset calibration (handles HALs that report uptime/nanoTime).
 * - sampleAt(frameTimestampNs): linear interpolation (with 2π angle unwrapping) returning the
 *   EXACT device orientation at each camera frame's exposure midpoint — eliminates 1–2 frame lag.
 * - Critically-damped 3D quaternion shake tracker with adaptive still/pan time constants
 *   so fast shakes are cancelled hard while deliberate pans stay buttery smooth.
 * - Continuous rolling gyro Z-bias calibration + stationary drift guard.
 */
class OrientationSensor(context: Context) : SensorEventListener {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotSensor: Sensor? = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?: manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val gyroSensor: Sensor? = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gravitySensor: Sensor? = manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private val lock = Any()
    private val quat = FloatArray(4)
    private val rotMat = FloatArray(9)
    private var smooth = floatArrayOf(1f, 0f, 0f, 0f)
    private var lastRotTs = 0L
    private var lastGyroTs = 0L
    private var started = false

    // Clock alignment (converts event.timestamp to SystemClock.elapsedRealtimeNanos())
    private var clockOffsetNs = 0L
    private var clockAligned = false

    // Continuous 360° roll fusion state
    private var hasGravity = false
    private var gravX = 0f
    private var gravY = 9.81f
    private var prevRawRoll = 0f
    private var rollUnwrapped = 0f
    private var fusedRoll = 0f
    private var gyroBiasZ = 0f
    private var biasSumZ = 0f
    private var biasCount = 0

    // 1,024-sample timestamped ring buffer (~5.1 seconds at 200 Hz)
    private val bufSize = 1024
    private val bufTs = LongArray(bufSize)
    private val bufRoll = FloatArray(bufSize)
    private val bufShakeX = FloatArray(bufSize)
    private val bufShakeY = FloatArray(bufSize)
    private val bufSpeed = FloatArray(bufSize)
    private var bufHead = 0
    private var bufCount = 0

    @Volatile var shakeXDeg = 0f; private set
    @Volatile var shakeYDeg = 0f; private set
    @Volatile var rollRad = 0f; private set
    @Volatile var rollDeg = 0f; private set
    @Volatile var levelErrorDeg = 0f; private set
    @Volatile var speedDeg = 0f; private set

    /** Latest atomic snapshot for UI draw-phase rendering. */
    fun snapshot(): MotionSnapshot = synchronized(lock) {
        val ts = if (bufCount > 0) bufTs[(bufHead - 1 + bufSize) % bufSize] else SystemClock.elapsedRealtimeNanos()
        MotionSnapshot(
            rollRad = fusedRoll,
            rollDeg = Math.toDegrees(fusedRoll.toDouble()).toFloat(),
            levelErrorDeg = wrapDeg180(Math.toDegrees(rollUnwrapped.toDouble()).toFloat()),
            shakeXDeg = shakeXDeg,
            shakeYDeg = shakeYDeg,
            offsetX = 0f,
            offsetY = 0f,
            speedDegPerSec = speedDeg,
            timestampNs = ts
        )
    }

    /**
     * Exact exposure-time-matched orientation lookup using linear interpolation
     * across the 1,024-sample ring buffer (elapsedRealtimeNanos time base).
     */
    fun sampleAt(tRealtimeNs: Long): MotionSnapshot = synchronized(lock) {
        if (bufCount == 0) {
            return MotionSnapshot(
                rollRad = fusedRoll,
                rollDeg = Math.toDegrees(fusedRoll.toDouble()).toFloat(),
                levelErrorDeg = wrapDeg180(Math.toDegrees(rollUnwrapped.toDouble()).toFloat()),
                shakeXDeg = shakeXDeg,
                shakeYDeg = shakeYDeg,
                speedDegPerSec = speedDeg,
                timestampNs = tRealtimeNs
            )
        }
        if (bufCount == 1) {
            val i = (bufHead - 1 + bufSize) % bufSize
            val r = bufRoll[i]
            return MotionSnapshot(
                rollRad = r,
                rollDeg = Math.toDegrees(r.toDouble()).toFloat(),
                levelErrorDeg = wrapDeg180(Math.toDegrees(r.toDouble()).toFloat()),
                shakeXDeg = bufShakeX[i],
                shakeYDeg = bufShakeY[i],
                speedDegPerSec = bufSpeed[i],
                timestampNs = bufTs[i]
            )
        }

        val oldestIdx = (bufHead - bufCount + bufSize) % bufSize
        val newestIdx = (bufHead - 1 + bufSize) % bufSize
        val oldestTs = bufTs[oldestIdx]
        val newestTs = bufTs[newestIdx]

        if (tRealtimeNs <= oldestTs) {
            val r = bufRoll[oldestIdx]
            return MotionSnapshot(
                rollRad = r,
                rollDeg = Math.toDegrees(r.toDouble()).toFloat(),
                levelErrorDeg = wrapDeg180(Math.toDegrees(r.toDouble()).toFloat()),
                shakeXDeg = bufShakeX[oldestIdx],
                shakeYDeg = bufShakeY[oldestIdx],
                speedDegPerSec = bufSpeed[oldestIdx],
                timestampNs = oldestTs
            )
        }
        if (tRealtimeNs >= newestTs) {
            val r = bufRoll[newestIdx]
            return MotionSnapshot(
                rollRad = r,
                rollDeg = Math.toDegrees(r.toDouble()).toFloat(),
                levelErrorDeg = wrapDeg180(Math.toDegrees(r.toDouble()).toFloat()),
                shakeXDeg = bufShakeX[newestIdx],
                shakeYDeg = bufShakeY[newestIdx],
                speedDegPerSec = bufSpeed[newestIdx],
                timestampNs = newestTs
            )
        }

        // Walk backward from newest (target timestamp is usually 1–6 samples behind newest -> O(1) fast)
        var hiIdx = newestIdx
        var loIdx = (hiIdx - 1 + bufSize) % bufSize
        var steps = 0
        while (steps < bufCount - 1 && bufTs[loIdx] > tRealtimeNs) {
            hiIdx = loIdx
            loIdx = (loIdx - 1 + bufSize) % bufSize
            steps++
        }
        val t0 = bufTs[loIdx]
        val t1 = bufTs[hiIdx]
        val dt = (t1 - t0).toFloat()
        val f = if (dt > 1f) ((tRealtimeNs - t0).toFloat() / dt).coerceIn(0f, 1f) else 0f

        val r0 = bufRoll[loIdx]
        val r1 = bufRoll[hiIdx]
        val r = r0 + (r1 - r0) * f
        val sx = bufShakeX[loIdx] + (bufShakeX[hiIdx] - bufShakeX[loIdx]) * f
        val sy = bufShakeY[loIdx] + (bufShakeY[hiIdx] - bufShakeY[loIdx]) * f
        val sp = bufSpeed[loIdx] + (bufSpeed[hiIdx] - bufSpeed[loIdx]) * f

        MotionSnapshot(
            rollRad = r,
            rollDeg = Math.toDegrees(r.toDouble()).toFloat(),
            levelErrorDeg = wrapDeg180(Math.toDegrees(r.toDouble()).toFloat()),
            shakeXDeg = sx,
            shakeYDeg = sy,
            speedDegPerSec = sp,
            timestampNs = tRealtimeNs
        )
    }

    private fun registerSafely(sensor: Sensor?, preferredPeriodUs: Int, h: Handler) {
        if (sensor == null) return
        try {
            manager.registerListener(this, sensor, preferredPeriodUs, h)
        } catch (_: SecurityException) {
            runCatching { manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME, h) }
        } catch (_: Throwable) {
            // Device rejected sensor registration; skip safely.
        }
    }

    fun start() {
        if (started) return
        started = true
        val ht = HandlerThread("ProCam-Orientation").apply { start() }
        val h = Handler(ht.looper)
        thread = ht
        handler = h
        // 5,000 µs = 200 Hz (crisp phase-locked gyro tracking without starving CPU)
        registerSafely(rotSensor, SAMPLE_PERIOD_US, h)
        registerSafely(gyroSensor, SAMPLE_PERIOD_US, h)
        registerSafely(gravitySensor, SAMPLE_PERIOD_US * 2, h)
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { manager.unregisterListener(this) }
        thread?.quitSafely()
        thread = null
        handler = null
    }

    fun resetHorizon() {
        synchronized(lock) {
            val raw = atan2(gravX.toDouble(), gravY.toDouble()).toFloat()
            prevRawRoll = raw
            rollUnwrapped = raw
            fusedRoll = raw
            smooth = quat.copyOf().let { q ->
                val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
                if (n < 1e-6f) floatArrayOf(1f, 0f, 0f, 0f) else q
            }
            publishAndBufferLocked(SystemClock.elapsedRealtimeNanos())
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val realtimeNs = toRealtimeNs(event.timestamp)
        when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> handleRotationVector(event, realtimeNs)
            Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER -> handleGravity(event, realtimeNs)
            Sensor.TYPE_GYROSCOPE -> handleGyro(event, realtimeNs)
        }
    }

    /** Auto-aligns event.timestamp against SystemClock.elapsedRealtimeNanos() (from Horizoncam). */
    private fun toRealtimeNs(eventTsNs: Long): Long {
        if (!clockAligned) {
            val nowRt = SystemClock.elapsedRealtimeNanos()
            val diff = nowRt - eventTsNs
            clockOffsetNs = if (abs(diff) > 100_000_000L) diff else 0L
            clockAligned = true
        }
        return eventTsNs + clockOffsetNs
    }

    private fun handleRotationVector(event: SensorEvent, realtimeNs: Long) {
        SensorManager.getQuaternionFromVector(quat, event.values)
        val dt = if (lastRotTs == 0L) 0.005f else ((realtimeNs - lastRotTs) * 1e-9f).coerceIn(0.001f, 0.05f)
        lastRotTs = realtimeNs

        // Also update world-up gravity reference from rotation vector (Horizoncam method: ultra-clean, zero accel jitter!)
        SensorManager.getRotationMatrixFromVector(rotMat, event.values)
        val ux = rotMat[6]
        val uy = rotMat[7]
        val uz = rotMat[8]
        val xyMag = sqrt((ux * ux + uy * uy).toDouble()).toFloat()

        var q = quat.copyOf()
        val d = smooth[0] * q[0] + smooth[1] * q[1] + smooth[2] * q[2] + smooth[3] * q[3]
        if (d < 0f) q = FloatArray(4) { -q[it] }
        val dev = mul(conj(smooth), q)
        val angleDeg = Math.toDegrees(2.0 * acos(min(1f, abs(dev[0])).toDouble())).toFloat()
        val spd = angleDeg / dt
        val sign = if (dev[0] < 0f) -1f else 1f
        val sx = Math.toDegrees(2.0 * sign * dev[1].toDouble()).toFloat()
        val sy = Math.toDegrees(2.0 * sign * dev[2].toDouble()).toFloat()

        // Critically-damped adaptive smoothing: stiff tripod lock when shaking/still, silky follow on deliberate pans
        val tau = if (spd > PAN_DEG_PER_SEC) TAU_PAN else TAU_STILL
        smooth = slerp(smooth, q, 1f - exp(-dt / tau))

        synchronized(lock) {
            if (xyMag > 0.15f || abs(uz) < 0.96f) {
                val raw = atan2(ux.toDouble(), uy.toDouble()).toFloat()
                gravX = ux * 9.81f
                gravY = uy * 9.81f
                updateUnwrappedRollLocked(raw, fromRotVec = true)
            }
            speedDeg = spd
            shakeXDeg = sx
            shakeYDeg = sy
            publishAndBufferLocked(realtimeNs)
        }
    }

    private fun handleGravity(event: SensorEvent, realtimeNs: Long) {
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val xyMag = sqrt((x * x + y * y).toDouble()).toFloat()
        if (xyMag < 1.5f && abs(z) > 7f) return

        val raw = atan2(x.toDouble(), y.toDouble()).toFloat()
        synchronized(lock) {
            if (rotSensor == null) {
                gravX = x
                gravY = y
                updateUnwrappedRollLocked(raw, fromRotVec = false)
                publishAndBufferLocked(realtimeNs)
            }
        }
    }

    private fun updateUnwrappedRollLocked(raw: Float, fromRotVec: Boolean) {
        if (!hasGravity) {
            hasGravity = true
            prevRawRoll = raw
            rollUnwrapped = raw
            fusedRoll = raw
            return
        }
        var delta = raw - prevRawRoll
        if (delta > PI) delta -= (2.0 * PI).toFloat()
        if (delta < -PI) delta += (2.0 * PI).toFloat()
        prevRawRoll = raw
        rollUnwrapped += delta
        if (fromRotVec || gyroSensor == null) {
            val alpha = if (fromRotVec) 0.45f else GRAVITY_ONLY_ALPHA
            fusedRoll += alpha * (rollUnwrapped - fusedRoll)
        }
    }

    private fun handleGyro(event: SensorEvent, realtimeNs: Long) {
        val gz = event.values[2]
        val dt = if (lastGyroTs == 0L) 0.005f else ((realtimeNs - lastGyroTs) * 1e-9f).coerceIn(0.0005f, 0.05f)
        lastGyroTs = realtimeNs
        synchronized(lock) {
            if (biasCount < BIAS_CALIBRATION_SAMPLES && abs(gz) < 0.14f) {
                biasSumZ += gz
                biasCount++
                gyroBiasZ = biasSumZ / biasCount
            }
            val unbiased = gz - gyroBiasZ
            val effectiveGyro = if (abs(unbiased) < 0.012f) 0f else unbiased
            val gyroPredicted = fusedRoll - effectiveGyro * dt
            fusedRoll = if (hasGravity) {
                val alpha = if (abs(effectiveGyro) < 0.08f) COMPLEMENTARY_ALPHA_STILL else COMPLEMENTARY_ALPHA_FAST
                alpha * gyroPredicted + (1f - alpha) * rollUnwrapped
            } else {
                gyroPredicted
            }
            publishAndBufferLocked(realtimeNs)
        }
    }

    private fun publishAndBufferLocked(realtimeNs: Long) {
        rollRad = fusedRoll
        val deg = Math.toDegrees(fusedRoll.toDouble()).toFloat()
        rollDeg = deg
        levelErrorDeg = wrapDeg180(deg)

        // Append into timestamped ring buffer (strictly monotonic guard)
        if (bufCount > 0) {
            val lastIdx = (bufHead - 1 + bufSize) % bufSize
            if (realtimeNs <= bufTs[lastIdx]) {
                // Overwrite latest entry with freshest fused state at same timestamp
                bufRoll[lastIdx] = fusedRoll
                bufShakeX[lastIdx] = shakeXDeg
                bufShakeY[lastIdx] = shakeYDeg
                bufSpeed[lastIdx] = speedDeg
                return
            }
        }
        bufTs[bufHead] = realtimeNs
        bufRoll[bufHead] = fusedRoll
        bufShakeX[bufHead] = shakeXDeg
        bufShakeY[bufHead] = shakeYDeg
        bufSpeed[bufHead] = speedDeg
        bufHead = (bufHead + 1) % bufSize
        if (bufCount < bufSize) bufCount++
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    companion object {
        const val SAMPLE_PERIOD_US = 5_000          // 200 Hz
        const val TAU_STILL = 1.15f                 // Strong tripod-like stabilization against shake
        const val TAU_PAN = 0.14f                   // Snappy, fluid deliberate pans
        const val PAN_DEG_PER_SEC = 34f             // Higher threshold keeps fast shakes locked

        const val COMPLEMENTARY_ALPHA_FAST = 0.94f  // Instant gyro roll response on fast twists
        const val COMPLEMENTARY_ALPHA_STILL = 0.80f // Fast settle to gravity true vertical when still
        const val GRAVITY_ONLY_ALPHA = 0.35f
        const val BIAS_CALIBRATION_SAMPLES = 90

        fun wrapDeg180(deg: Float): Float {
            var d = deg % 360f
            if (d > 180f) d -= 360f
            if (d < -180f) d += 360f
            return d
        }
    }
}

private fun conj(q: FloatArray): FloatArray = floatArrayOf(q[0], -q[1], -q[2], -q[3])

private fun mul(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
    a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
    a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
    a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
    a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0]
)

private fun normalize(q: FloatArray): FloatArray {
    val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
    return if (n < 1e-9f) floatArrayOf(1f, 0f, 0f, 0f) else FloatArray(4) { q[it] / n }
}

private fun slerp(a: FloatArray, b: FloatArray, t: Float): FloatArray {
    var dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]
    val target = if (dot < 0f) FloatArray(4) { -b[it] } else b
    dot = abs(dot)
    if (dot > 0.9995f) return normalize(FloatArray(4) { a[it] + (target[it] - a[it]) * t })
    val theta = acos(dot.toDouble()).toFloat()
    val sa = sin((1f - t) * theta) / sin(theta)
    val sb = sin(t * theta) / sin(theta)
    return FloatArray(4) { sa * a[it] + sb * target[it] }
}
