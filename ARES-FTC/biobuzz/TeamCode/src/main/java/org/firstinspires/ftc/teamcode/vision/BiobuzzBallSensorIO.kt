// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.vision

import com.areslib.math.geometry.Pose2d
import com.areslib.math.wrapAngle
import com.qualcomm.hardware.limelightvision.Limelight3A
import com.qualcomm.robotcore.hardware.HardwareMap
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Mutable zero-GC snapshot filled once per loop by [BiobuzzBallSensorIO.read].
 *
 * `txRadians` is positive-CCW (target to the **left** of the camera optical axis, matching ARES
 * CCW-positive heading convention), and `tyRadians` is vertical pitch above optical axis.
 */
class BallSensorReading {
    var hasTarget: Boolean = false
    var txRadians: Double = 0.0
    var tyRadians: Double = 0.0
    var areaPercent: Double = 0.0
    var timestampMs: Long = -1L

    fun clear() {
        hasTarget = false
        txRadians = 0.0
        tyRadians = 0.0
        areaPercent = 0.0
        timestampMs = -1L
    }

    fun isFresh(nowMs: Long, maxAgeMs: Long = DEFAULT_MAX_AGE_MS): Boolean =
        hasTarget &&
            timestampMs >= 0L &&
            nowMs >= timestampMs &&
            nowMs - timestampMs <= maxAgeMs &&
            txRadians.isFinite() &&
            tyRadians.isFinite() &&
            areaPercent.isFinite() &&
            areaPercent > 0.0

    companion object {
        const val DEFAULT_MAX_AGE_MS: Long = 200L
    }
}

/**
 * Hardware boundary for BIOBUZZ's low front-mounted smart ball-tracking camera (second Limelight 3A).
 *
 * Call [read] at most once per loop; controllers read only the cached [BallSensorReading].
 * Reusable directly in `BiobuzzAutoCalibOpMode`, `ARESStarterAuto`, and `ARESStarterTeleOp`.
 */
interface BiobuzzBallSensorIO : AutoCloseable {
    val isConnected: Boolean
    val cachedReading: BallSensorReading

    fun read(nowMs: Long): BallSensorReading

    override fun close() {}
}

/**
 * Concrete FTC driver for a secondary front-mounted **Limelight 3A** running a pollen-ball color
 * or neural-detector pipeline (configured under e.g. `"limelight_intake"` in HardwareMap).
 */
class LimelightBallSensorIO(
    private val limelight: Limelight3A,
    private val pipelineIndex: Int = 0,
    private val maxStalenessMs: Long = BallSensorReading.DEFAULT_MAX_AGE_MS,
) : BiobuzzBallSensorIO {
    override val cachedReading: BallSensorReading = BallSensorReading()
    override var isConnected: Boolean = false
        private set
    private var closed: Boolean = false

    init {
        require(pipelineIndex in 0..9) { "pipelineIndex must be in 0..9, got $pipelineIndex" }
        runCatching {
            limelight.start()
            limelight.pipelineSwitch(pipelineIndex)
        }
    }

    override fun read(nowMs: Long): BallSensorReading {
        cachedReading.clear()
        if (closed) {
            isConnected = false
            return cachedReading
        }
        try {
            val connected = limelight.isConnected()
            val result = limelight.getLatestResult()
            isConnected = connected
            if (
                connected &&
                result != null &&
                result.isValid() &&
                result.getPipelineIndex() == pipelineIndex &&
                result.ta.isFinite() && result.ta > 0.0 &&
                result.tx.isFinite() && result.ty.isFinite()
            ) {
                val stale = result.getStaleness()
                val linkAge = limelight.getTimeSinceLastUpdate()
                val capture = result.captureLatency
                val targeting = result.targetingLatency
                val age = maxOf(stale, linkAge) + capture + targeting
                if (stale < 0L || linkAge < 0L || capture < 0.0 || targeting < 0.0 ||
                    !age.isFinite() || age > maxStalenessMs || age > nowMs
                ) return cachedReading
                val sampleTs = nowMs - kotlin.math.ceil(age).toLong()
                // Limelight tx is positive right; negate to match ARES CCW-positive (left = +).
                cachedReading.hasTarget = true
                cachedReading.txRadians = -Math.toRadians(result.tx)
                cachedReading.tyRadians = Math.toRadians(result.ty)
                cachedReading.areaPercent = result.ta
                cachedReading.timestampMs = sampleTs
            }
        } catch (_: Throwable) {
            isConnected = false
            cachedReading.clear()
        }
        return cachedReading
    }

    override fun close() {
        if (closed) return
        closed = true
        isConnected = false
        cachedReading.clear()
        runCatching { limelight.stop() }
    }

    companion object {
        /** Attaches the optional front Limelight 3A if configured in [hardwareMap]; returns null if absent. */
        @JvmStatic
        fun attachOrNull(
            hardwareMap: HardwareMap,
            hardwareName: String = DEFAULT_HARDWARE_NAME,
            pipelineIndex: Int = 0,
        ): LimelightBallSensorIO? {
            val device = runCatching { hardwareMap.get(Limelight3A::class.java, hardwareName) }.getOrNull()
                ?: return null
            return LimelightBallSensorIO(device, pipelineIndex = pipelineIndex)
        }

        const val DEFAULT_HARDWARE_NAME: String = "limelight_intake"
    }
}

/**
 * Deterministic desktop simulation implementation of [BiobuzzBallSensorIO].
 *
 * Projects simulated floor pollen balls into the front Limelight 3A frustum so the exact same
 * intake-homing control path runs in simulation and on physical hardware.
 */
class SimBallSensorIO(
    private val poseProvider: () -> Pose2d,
    private val floorBallsProvider: () -> List<Pair<Double, Double>>,
    private val cameraForwardOffsetMeters: Double = 0.20,
    private val horizontalHalfFovRadians: Double = Math.toRadians(31.5),
    private val maxRangeMeters: Double = 2.0,
) : BiobuzzBallSensorIO {
    override val cachedReading: BallSensorReading = BallSensorReading()
    override val isConnected: Boolean = true

    override fun read(nowMs: Long): BallSensorReading {
        cachedReading.clear()
        val pose = poseProvider()
        val camX = pose.x + cameraForwardOffsetMeters * cos(pose.heading.radians)
        val camY = pose.y + cameraForwardOffsetMeters * sin(pose.heading.radians)
        var bestDist = Double.POSITIVE_INFINITY
        var bestBearing = 0.0
        for ((bx, by) in floorBallsProvider()) {
            val dx = bx - camX
            val dy = by - camY
            val dist = hypot(dx, dy)
            if (dist < 0.06 || dist > maxRangeMeters) continue
            val bearing = wrapAngle(atan2(dy, dx) - pose.heading.radians)
            if (abs(bearing) <= horizontalHalfFovRadians && dist < bestDist) {
                bestDist = dist
                bestBearing = bearing
            }
        }
        if (bestDist.isFinite()) {
            cachedReading.hasTarget = true
            cachedReading.txRadians = bestBearing
            cachedReading.tyRadians = -atan2(0.18, bestDist)
            // Approximate apparent area percent (~1/dist^2 clamped to 0.2..25%).
            cachedReading.areaPercent = (1.6 / (bestDist * bestDist)).coerceIn(0.2, 25.0)
            cachedReading.timestampMs = nowMs
        }
        return cachedReading
    }
}
