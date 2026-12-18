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
 * Integrates one continuous field heading across IMU dropouts. The first returning
 * IMU sample only anchors subsequent deltas. Wheel deltas cover the transition.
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

    private var previousImuHeading = 0.0
    private var previousImuValid = false

    fun prepare(pose: Pose2d, cachedImuInputs: ImuInputs) {
        wheelFallbackHeadingRadians = pose.heading.radians
        hasWheelFallbackHeadingBaseline = false
        previousImuHeading = cachedImuInputs.headingRadians
        previousImuValid = cachedImuInputs.timestampMs > 0L && previousImuHeading.isFinite()
        fallbackOdometry.reset(pose)
    }

    fun getPoseUpdate(
        timestampMs: Long,
        estimatedPose: Pose2d,
        configuredTicksPerMeter: Double,
        cachedImuInputs: ImuInputs,
    ): RobotAction.PoseUpdate {
        val flPos = mecanumIO.flIO.position
        val frPos = mecanumIO.frIO.position
        val rlPos = mecanumIO.rlIO.position
        val rrPos = mecanumIO.rrIO.position
        val hasValidImu = cachedImuInputs.timestampMs > 0L
        if (!flPos.isFinite() || !frPos.isFinite() || !rlPos.isFinite() || !rrPos.isFinite() ||
            (hasValidImu && !cachedImuInputs.headingRadians.isFinite())
        ) {
            // Never integrate through a gap in encoder feedback or mix pose epochs.
            prepare(estimatedPose, cachedImuInputs)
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
        if (!hasWheelFallbackHeadingBaseline || timestampMs > lastFallbackHeadingTimestampMs) {
            val delta = when {
                hasValidImu && previousImuValid -> wrapAngle(cachedImuInputs.headingRadians - previousImuHeading)
                !hasWheelFallbackHeadingBaseline -> 0.0
                else -> {
                    val radius = (trackWidthMeters + wheelBaseMeters) * 0.5
                    require(radius.isFinite() && radius > 1e-6 && effectiveTpm.isFinite() && effectiveTpm > 0.0)
                    val left = (flPos - lastFallbackFlTicks) + (rlPos - lastFallbackRlTicks)
                    val right = (frPos - lastFallbackFrTicks) + (rrPos - lastFallbackRrTicks)
                    (right - left) / (4.0 * effectiveTpm * radius)
                }
            }
            require(delta.isFinite())
            wheelFallbackHeadingRadians = wrapAngle(wheelFallbackHeadingRadians + delta)
            if (!hasValidImu) {
                cachedImuInputs.yawVelocityRadPerSec = if (hasWheelFallbackHeadingBaseline) {
                    delta * 1000.0 / (timestampMs - lastFallbackHeadingTimestampMs)
                } else 0.0
            }
            previousImuValid = hasValidImu
            previousImuHeading = cachedImuInputs.headingRadians
            lastFallbackFlTicks = flPos
            lastFallbackFrTicks = frPos
            lastFallbackRlTicks = rlPos
            lastFallbackRrTicks = rrPos
            lastFallbackHeadingTimestampMs = timestampMs
            hasWheelFallbackHeadingBaseline = true
        }
        return fallbackOdometry.getFallbackPoseUpdate(
            timestampMs, flPos, frPos, rlPos, rrPos,
            configuredTicksPerMeter, defaultTicksPerMeter,
            wheelFallbackHeadingRadians, cachedImuInputs.yawVelocityRadPerSec,
        )
    }
}
