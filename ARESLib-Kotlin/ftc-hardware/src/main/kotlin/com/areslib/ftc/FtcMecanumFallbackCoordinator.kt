package com.areslib.ftc

import com.areslib.action.RobotAction
import com.areslib.ftc.drivetrain.MecanumFallbackOdometry
import com.areslib.ftc.drivetrain.MecanumHardwareIO
import com.areslib.hardware.sensor.ImuInputs
import com.areslib.math.geometry.Pose2d
import com.areslib.math.wrapAngle

/**
 * Coordinates dead-reckoning fallback odometry for [FtcMecanumRobot] when Pinpoint is unavailable.
 *
 * Refreshes aged motor encoder samples after slow I2C stalls, falls back to differential wheel-encoder
 * heading integration when no Control Hub IMU sample is available, and fails closed to a held pose
 * with `motionMeasurementsValid = false` whenever encoders or IMU readings are non-finite.
 */
internal class FtcMecanumFallbackCoordinator(
    private val mecanumIO: MecanumHardwareIO,
    private val trackWidthMeters: Double,
    private val wheelBaseMeters: Double,
    private val defaultTicksPerMeter: Double,
) {
    private val fallbackOdometry = MecanumFallbackOdometry()
    private var wheelFallbackHeadingRadians: Double = 0.0
    private var lastFallbackFlTicks: Double = 0.0
    private var lastFallbackFrTicks: Double = 0.0
    private var lastFallbackRlTicks: Double = 0.0
    private var lastFallbackRrTicks: Double = 0.0
    private var lastFallbackHeadingTimestampMs: Long = 0L
    private var hasWheelFallbackHeadingBaseline: Boolean = false

    fun prepare(pose: Pose2d, cachedImuInputs: ImuInputs) {
        if (cachedImuInputs.timestampMs <= 0L) {
            wheelFallbackHeadingRadians = pose.heading.radians
            hasWheelFallbackHeadingBaseline = false
            cachedImuInputs.headingRadians = wheelFallbackHeadingRadians
            cachedImuInputs.yawVelocityRadPerSec = 0.0
            fallbackOdometry.reset(pose, wheelFallbackHeadingRadians)
        } else {
            fallbackOdometry.reset(pose, cachedImuInputs.headingRadians)
        }
    }

    fun getPoseUpdate(
        timestampMs: Long,
        estimatedPose: Pose2d,
        configuredTicksPerMeter: Double,
        cachedImuInputs: ImuInputs,
    ): RobotAction.PoseUpdate {
        if (!allEncodersFinite()) {
            // A slow Pinpoint I2C timeout (>100 ms) can age out the frame's motor encoder samples
            // before fallback runs; re-reading once prevents spurious NaN rejections mid-match.
            mecanumIO.refresh()
        }
        val flPos = mecanumIO.flIO.position
        val frPos = mecanumIO.frIO.position
        val rlPos = mecanumIO.rlIO.position
        val rrPos = mecanumIO.rrIO.position
        val hasValidImu = cachedImuInputs.timestampMs > 0L
        if (!flPos.isFinite() || !frPos.isFinite() || !rlPos.isFinite() || !rrPos.isFinite() ||
            (hasValidImu && !cachedImuInputs.headingRadians.isFinite())
        ) {
            return RobotAction.PoseUpdate(
                xMeters = estimatedPose.x,
                yMeters = estimatedPose.y,
                headingRadians = estimatedPose.heading.radians,
                timestampMs = timestampMs,
                motionMeasurementsValid = false,
            )
        }
        val effectiveTpm = if (configuredTicksPerMeter.isFinite() && configuredTicksPerMeter > 0.0) {
            configuredTicksPerMeter
        } else {
            defaultTicksPerMeter
        }
        val rawHeading: Double
        val angularVelocity: Double
        if (hasValidImu) {
            rawHeading = cachedImuInputs.headingRadians
            angularVelocity = cachedImuInputs.yawVelocityRadPerSec
        } else {
            if (hasWheelFallbackHeadingBaseline && timestampMs > lastFallbackHeadingTimestampMs) {
                val effectiveRadius = (trackWidthMeters + wheelBaseMeters) * 0.5
                if (effectiveTpm.isFinite() && effectiveTpm > 0.0 && effectiveRadius.isFinite() && effectiveRadius > 1e-6) {
                    val dFl = (flPos - lastFallbackFlTicks) / effectiveTpm
                    val dFr = (frPos - lastFallbackFrTicks) / effectiveTpm
                    val dRl = (rlPos - lastFallbackRlTicks) / effectiveTpm
                    val dRr = (rrPos - lastFallbackRrTicks) / effectiveTpm
                    val deltaTheta = (-dFl + dFr - dRl + dRr) / (4.0 * effectiveRadius)
                    val dtSeconds = (timestampMs - lastFallbackHeadingTimestampMs) / 1000.0
                    if (deltaTheta.isFinite()) {
                        wheelFallbackHeadingRadians = wrapAngle(wheelFallbackHeadingRadians + deltaTheta)
                        cachedImuInputs.headingRadians = wheelFallbackHeadingRadians
                        cachedImuInputs.yawVelocityRadPerSec = if (dtSeconds > 0.0) deltaTheta / dtSeconds else 0.0
                    }
                }
            } else {
                cachedImuInputs.headingRadians = wheelFallbackHeadingRadians
                cachedImuInputs.yawVelocityRadPerSec = 0.0
            }
            lastFallbackFlTicks = flPos
            lastFallbackFrTicks = frPos
            lastFallbackRlTicks = rlPos
            lastFallbackRrTicks = rrPos
            lastFallbackHeadingTimestampMs = timestampMs
            hasWheelFallbackHeadingBaseline = true
            rawHeading = wheelFallbackHeadingRadians
            angularVelocity = cachedImuInputs.yawVelocityRadPerSec
        }
        return fallbackOdometry.getFallbackPoseUpdate(
            timestampMs, flPos, frPos, rlPos, rrPos,
            configuredTicksPerMeter, defaultTicksPerMeter,
            rawHeading, angularVelocity,
        )
    }

    private fun allEncodersFinite(): Boolean =
        mecanumIO.flIO.position.isFinite() &&
            mecanumIO.frIO.position.isFinite() &&
            mecanumIO.rlIO.position.isFinite() &&
            mecanumIO.rrIO.position.isFinite()
}
