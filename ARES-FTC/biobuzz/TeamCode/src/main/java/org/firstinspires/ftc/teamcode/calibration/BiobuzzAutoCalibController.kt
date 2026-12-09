// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.calibration

import com.areslib.control.ballistics.BiobuzzBallisticSolver
import com.areslib.math.geometry.Pose2d
import com.areslib.math.wrapAngle
import com.areslib.telemetry.schema.ShotCalibFrameGate
import com.areslib.telemetry.schema.ShotCalibMissionResult
import com.areslib.telemetry.schema.ShotCalibMissionType
import com.areslib.telemetry.schema.ShotCalibProtocol
import org.firstinspires.ftc.teamcode.shooter.BiobuzzFlywheelController
import org.firstinspires.ftc.teamcode.vision.BallSensorReading
import org.firstinspires.ftc.teamcode.vision.BiobuzzAutoAimController
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Hard robot-side field geofence & central Hive keep-out box enforced locally on the Control Hub.
 *
 * Rejects unsafe target poses/segments before motion begins and clamps velocities approaching any
 * perimeter wall or central Hive leg within [boundaryMarginMeters].
 */
class BiobuzzCalibGeofence(
    val minXMeters: Double = -1.52,
    val maxXMeters: Double = 1.52,
    val minYMeters: Double = -1.52,
    val maxYMeters: Double = 1.52,
    val hiveKeepOutHalfX: Double = 0.72,
    val hiveKeepOutHalfY: Double = 0.68,
    val boundaryMarginMeters: Double = 0.04,
) {
    fun isPointSafe(x: Double, y: Double): Boolean {
        if (!x.isFinite() || !y.isFinite()) return false
        if (
            x < minXMeters + boundaryMarginMeters ||
            x > maxXMeters - boundaryMarginMeters ||
            y < minYMeters + boundaryMarginMeters ||
            y > maxYMeters - boundaryMarginMeters
        ) {
            return false
        }
        if (abs(x) < hiveKeepOutHalfX && abs(y) < hiveKeepOutHalfY) return false
        return true
    }

    fun isSegmentSafe(x0: Double, y0: Double, x1: Double, y1: Double, samples: Int = 24): Boolean {
        if (!isPointSafe(x0, y0) || !isPointSafe(x1, y1)) return false
        for (i in 1 until samples) {
            val t = i.toDouble() / samples.toDouble()
            val x = x0 + (x1 - x0) * t
            val y = y0 + (y1 - y0) * t
            if (!isPointSafe(x, y)) return false
        }
        return true
    }

    /**
     * Clamps [vxIn]/[vyIn] into [outVxVy] so the robot cannot push past outer walls or into the
     * central Hive keep-out box. Returns `true` if any clamping occurred.
     */
    fun clampVelocity(x: Double, y: Double, vxIn: Double, vyIn: Double, outVxVy: DoubleArray): Boolean {
        var vx = if (vxIn.isFinite()) vxIn else 0.0
        var vy = if (vyIn.isFinite()) vyIn else 0.0
        var clamped = false

        if (x <= minXMeters + boundaryMarginMeters && vx < 0.0) { vx = 0.0; clamped = true }
        if (x >= maxXMeters - boundaryMarginMeters && vx > 0.0) { vx = 0.0; clamped = true }
        if (y <= minYMeters + boundaryMarginMeters && vy < 0.0) { vy = 0.0; clamped = true }
        if (y >= maxYMeters - boundaryMarginMeters && vy > 0.0) { vy = 0.0; clamped = true }

        // Prevent pushing into central Hive keep-out rectangle.
        val nearHiveX = abs(x) < hiveKeepOutHalfX + boundaryMarginMeters
        val nearHiveY = abs(y) < hiveKeepOutHalfY + boundaryMarginMeters
        if (nearHiveX && nearHiveY) {
            if (abs(x) >= hiveKeepOutHalfX && abs(y) < hiveKeepOutHalfY) {
                if ((x < 0.0 && vx > 0.0) || (x > 0.0 && vx < 0.0)) { vx = 0.0; clamped = true }
            } else if (abs(y) >= hiveKeepOutHalfY && abs(x) < hiveKeepOutHalfX) {
                if ((y < 0.0 && vy > 0.0) || (y > 0.0 && vy < 0.0)) { vy = 0.0; clamped = true }
            } else {
                // Corner approach: push away from center only.
                if (x * vx + y * vy < 0.0) { vx = 0.0; vy = 0.0; clamped = true }
            }
        }
        outVxVy[0] = vx
        outVxVy[1] = vy
        return clamped
    }
}

/**
 * Software-first shot-fired detector monitoring dual-flywheel RPM dip during a transfer feed pulse.
 *
 * Requires zero extra hopper sensors: detects a ball leaving the flywheels when average RPM drops
 * by at least [dipThresholdRpm] below the pre-feed baseline, or flags `NO_BALL` after [maxFeedPulseMs].
 */
class FlywheelShotDipDetector(
    val dipThresholdRpm: Double = 70.0,
    val maxFeedPulseMs: Long = 700L,
) {
    private var armed: Boolean = false
    private var baselineRpm: Double = 0.0
    private var startMs: Long = 0L
    var lastObservedDipRpm: Double = 0.0
        private set

    fun reset() {
        armed = false
        baselineRpm = 0.0
        startMs = 0L
        lastObservedDipRpm = 0.0
    }

    fun arm(currentAvgRpm: Double, nowMs: Long) {
        armed = true
        baselineRpm = currentAvgRpm
        startMs = nowMs
        lastObservedDipRpm = 0.0
    }

    enum class Status { IDLE, FEEDING, SHOT_DETECTED, TIMED_OUT_NO_BALL }

    fun update(currentAvgRpm: Double, nowMs: Long, externalShotConfirmed: Boolean = false): Status {
        if (!armed) return Status.IDLE
        if (currentAvgRpm > baselineRpm) {
            baselineRpm = currentAvgRpm
        }
        val dip = (baselineRpm - currentAvgRpm).coerceAtLeast(0.0)
        if (dip > lastObservedDipRpm) lastObservedDipRpm = dip
        if (externalShotConfirmed || dip >= dipThresholdRpm) {
            armed = false
            return Status.SHOT_DETECTED
        }
        if (nowMs - startMs >= maxFeedPulseMs) {
            armed = false
            return Status.TIMED_OUT_NO_BALL
        }
        return Status.FEEDING
    }
}

/** Preallocated sensor snapshot consumed by [BiobuzzAutoCalibController.update]. */
class CalibLoopInputs {
    var nowMs: Long = 0L
    var poseX: Double = 0.0
    var poseY: Double = 0.0
    var poseHeadingRad: Double = 0.0
    var vxFieldMps: Double = 0.0
    var vyFieldMps: Double = 0.0
    var batteryVoltage: Double = 12.0
    var flywheel1Rpm: Double = 0.0
    var flywheel2Rpm: Double = 0.0
    var flywheelEncodersValid: Boolean = true
    var intakeCurrentAmps: Double = 0.0
    var transferCurrentAmps: Double = 0.0
    var isRedAlliance: Boolean = true
    var turretEnabled: Boolean = true
    var turretAngleRad: Double = 0.0
    var turretFeedbackValid: Boolean = true
    var externalShotConfirmed: Boolean = false
    val ballSensor: BallSensorReading = BallSensorReading()
}

/** Preallocated actuator + NT4 telemetry output produced by [BiobuzzAutoCalibController.update]. */
class CalibLoopOutputs {
    var cmdVxFieldMps: Double = 0.0
    var cmdVyFieldMps: Double = 0.0
    var cmdOmegaRadPerSec: Double = 0.0
    var flywheel1Voltage: Double = 0.0
    var flywheel2Voltage: Double = 0.0
    var transferVoltage: Double = 0.0
    var intakeVoltage: Double = 0.0
    var targetTurretAngleRad: Double = 0.0
    var hasTurretTarget: Boolean = false
    var shotEventEmitted: Boolean = false
    var geofenceClamped: Boolean = false

    val statusFrame: DoubleArray = DoubleArray(ShotCalibProtocol.STATUS_VALUE_COUNT)
    val shotEventFrame: DoubleArray = DoubleArray(ShotCalibProtocol.SHOT_EVENT_VALUE_COUNT)
    val ballSensorFrame: DoubleArray = DoubleArray(ShotCalibProtocol.BALL_SENSOR_VALUE_COUNT)
    val hopperHealthFrame: DoubleArray = DoubleArray(ShotCalibProtocol.HOPPER_HEALTH_VALUE_COUNT)

    fun clearActuators() {
        cmdVxFieldMps = 0.0
        cmdVyFieldMps = 0.0
        cmdOmegaRadPerSec = 0.0
        flywheel1Voltage = 0.0
        flywheel2Voltage = 0.0
        transferVoltage = 0.0
        intakeVoltage = 0.0
        hasTurretTarget = false
        shotEventEmitted = false
        geofenceClamped = false
    }
}

/**
 * Reusable zero-GC high-level calibration mission controller running identically on the physical
 * BIOBUZZ Control Hub (`BiobuzzAutoCalibOpMode`) and inside the desktop simulator harness.
 */
class BiobuzzAutoCalibController(
    val solver: BiobuzzBallisticSolver = BiobuzzBallisticSolver(),
    val flywheelController: BiobuzzFlywheelController = BiobuzzFlywheelController(),
    val geofence: BiobuzzCalibGeofence = BiobuzzCalibGeofence(),
    val gate: ShotCalibFrameGate = ShotCalibFrameGate(ShotCalibProtocol.DEFAULT_LEASE_TIMEOUT_MS),
    val dipDetector: FlywheelShotDipDetector = FlywheelShotDipDetector(),
    val positionToleranceMeters: Double = 0.045,
    val headingToleranceRad: Double = Math.toRadians(3.5),
    val aimToleranceRad: Double = Math.toRadians(3.0),
) {
    private enum class StrafePhase { APPROACH_START, STRAFE_AND_FIRE, DECELERATE }

    private var activeMissionId: Long = 0L
    private var activeMissionType: ShotCalibMissionType = ShotCalibMissionType.IDLE_NEUTRAL
    private var activeMissionStartMs: Long = 0L
    private var lastCompletedMissionId: Long = 0L
    private var lastMissionResult: ShotCalibMissionResult = ShotCalibMissionResult.NONE
    private var strafePhase: StrafePhase = StrafePhase.APPROACH_START
    private var shotFiredInMission: Boolean = false
    private var feedingActive: Boolean = false
    private var shotSequence: Long = 0L
    private var lastSyncFault: Boolean = false
    private var lastHiveCellIndex: Int = -1

    private val clampedVelScratch = DoubleArray(2)
    private val solutionScratch = BiobuzzBallisticSolver.BallisticSolution()

    val reusableOutputs: CalibLoopOutputs = CalibLoopOutputs()

    fun reset() {
        activeMissionId = 0L
        activeMissionType = ShotCalibMissionType.IDLE_NEUTRAL
        activeMissionStartMs = 0L
        lastCompletedMissionId = 0L
        lastMissionResult = ShotCalibMissionResult.NONE
        strafePhase = StrafePhase.APPROACH_START
        shotFiredInMission = false
        feedingActive = false
        lastSyncFault = false
        dipDetector.reset()
        reusableOutputs.clearActuators()
    }

    fun update(
        rawCommandFrame: DoubleArray?,
        inputs: CalibLoopInputs,
        out: CalibLoopOutputs = reusableOutputs,
    ): CalibLoopOutputs {
        out.clearActuators()
        val nowMs = inputs.nowMs
        val fresh = gate.observe(rawCommandFrame, nowMs, ShotCalibProtocol.MAX_LINEAR_SPEED_MPS)

        if (!fresh || !gate.motionAuthorized) {
            if (activeMissionType != ShotCalibMissionType.IDLE_NEUTRAL) {
                finishMission(
                    if (gate.missionType == ShotCalibMissionType.IDLE_NEUTRAL && fresh) {
                        ShotCalibMissionResult.SUCCEEDED
                    } else {
                        ShotCalibMissionResult.ABORTED_LEASE
                    }
                )
            }
            populateTelemetryFrames(inputs, out)
            return out
        }

        // Start a newly commanded mission ID (each mission runs to completion once).
        if (gate.missionId != activeMissionId && gate.missionId != lastCompletedMissionId) {
            startMission(gate.missionId, gate.missionType, inputs)
        }

        if (activeMissionType != ShotCalibMissionType.IDLE_NEUTRAL) {
            stepActiveMission(inputs, out)
        }

        // Final hard geofence velocity safety clamp on every active tick.
        if (out.cmdVxFieldMps != 0.0 || out.cmdVyFieldMps != 0.0) {
            out.geofenceClamped = geofence.clampVelocity(
                inputs.poseX,
                inputs.poseY,
                out.cmdVxFieldMps,
                out.cmdVyFieldMps,
                clampedVelScratch,
            )
            out.cmdVxFieldMps = clampedVelScratch[0].coerceIn(
                -ShotCalibProtocol.MAX_LINEAR_SPEED_MPS,
                ShotCalibProtocol.MAX_LINEAR_SPEED_MPS,
            )
            out.cmdVyFieldMps = clampedVelScratch[1].coerceIn(
                -ShotCalibProtocol.MAX_LINEAR_SPEED_MPS,
                ShotCalibProtocol.MAX_LINEAR_SPEED_MPS,
            )
        }
        out.cmdOmegaRadPerSec = out.cmdOmegaRadPerSec.coerceIn(-MAX_OMEGA_RAD_PER_SEC, MAX_OMEGA_RAD_PER_SEC)

        populateTelemetryFrames(inputs, out)
        return out
    }

    private fun startMission(id: Long, type: ShotCalibMissionType, inputs: CalibLoopInputs) {
        activeMissionId = id
        activeMissionType = type
        activeMissionStartMs = inputs.nowMs
        strafePhase = StrafePhase.APPROACH_START
        shotFiredInMission = false
        feedingActive = false
        lastSyncFault = false
        dipDetector.reset()

        val safe = when (type) {
            ShotCalibMissionType.GO_TO_POSE, ShotCalibMissionType.PARK_SAFE ->
                geofence.isSegmentSafe(inputs.poseX, inputs.poseY, gate.param(0), gate.param(1))
            ShotCalibMissionType.INTAKE_BALL_AT ->
                geofence.isSegmentSafe(inputs.poseX, inputs.poseY, gate.param(0), gate.param(1))
            ShotCalibMissionType.STRAFE_AND_SHOOT ->
                geofence.isSegmentSafe(inputs.poseX, inputs.poseY, gate.param(0), gate.param(1)) &&
                    geofence.isSegmentSafe(gate.param(0), gate.param(1), gate.param(2), gate.param(3))
            ShotCalibMissionType.FIRE_STATIONARY_SHOT ->
                geofence.isPointSafe(inputs.poseX, inputs.poseY)
            ShotCalibMissionType.IDLE_NEUTRAL -> true
        }
        if (!safe) {
            finishMission(ShotCalibMissionResult.REJECTED_GEOFENCE)
        }
    }

    private fun finishMission(result: ShotCalibMissionResult) {
        lastCompletedMissionId = activeMissionId
        lastMissionResult = result
        activeMissionType = ShotCalibMissionType.IDLE_NEUTRAL
        feedingActive = false
        dipDetector.reset()
    }

    private fun stepActiveMission(inputs: CalibLoopInputs, out: CalibLoopOutputs) {
        when (activeMissionType) {
            ShotCalibMissionType.GO_TO_POSE -> stepGoToPose(
                targetX = gate.param(0),
                targetY = gate.param(1),
                targetHeading = gate.param(2),
                maxVel = gate.param(3),
                inputs = inputs,
                out = out,
            )
            ShotCalibMissionType.PARK_SAFE -> stepGoToPose(
                targetX = gate.param(0),
                targetY = gate.param(1),
                targetHeading = gate.param(2),
                maxVel = 0.9,
                inputs = inputs,
                out = out,
            )
            ShotCalibMissionType.INTAKE_BALL_AT -> stepIntakeBall(inputs, out)
            ShotCalibMissionType.FIRE_STATIONARY_SHOT -> stepStationaryShot(inputs, out)
            ShotCalibMissionType.STRAFE_AND_SHOOT -> stepStrafeAndShoot(inputs, out)
            ShotCalibMissionType.IDLE_NEUTRAL -> {}
        }
    }

    private fun stepGoToPose(
        targetX: Double,
        targetY: Double,
        targetHeading: Double,
        maxVel: Double,
        inputs: CalibLoopInputs,
        out: CalibLoopOutputs,
    ) {
        if (inputs.nowMs - activeMissionStartMs > 12_000L) {
            finishMission(ShotCalibMissionResult.TIMEOUT)
            return
        }
        val dx = targetX - inputs.poseX
        val dy = targetY - inputs.poseY
        val dist = hypot(dx, dy)
        val hErr = wrapAngle(targetHeading - inputs.poseHeadingRad)
        if (dist <= positionToleranceMeters && abs(hErr) <= headingToleranceRad) {
            finishMission(ShotCalibMissionResult.SUCCEEDED)
            return
        }
        driveToward(dx, dy, dist, hErr, maxVel, out)
    }

    private fun stepIntakeBall(inputs: CalibLoopInputs, out: CalibLoopOutputs) {
        val ballX = gate.param(0)
        val ballY = gate.param(1)
        val approachHeading = gate.param(2)
        val maxDurMs = (gate.param(3) * 1000.0).toLong().coerceIn(500L, 15_000L)
        if (inputs.nowMs - activeMissionStartMs > maxDurMs) {
            finishMission(ShotCalibMissionResult.TIMEOUT)
            return
        }

        val dx = ballX - inputs.poseX
        val dy = ballY - inputs.poseY
        val dist = hypot(dx, dy)
        out.intakeVoltage = 12.0

        if (dist <= 0.14) {
            finishMission(ShotCalibMissionResult.SUCCEEDED)
            return
        }

        // Use the front Limelight 3A when within 1.1 m and a fresh ball lock is available.
        val desiredHeading = if (dist < 1.1 && inputs.ballSensor.isFresh(inputs.nowMs)) {
            wrapAngle(inputs.poseHeadingRad + inputs.ballSensor.txRadians)
        } else if (dist > 0.25) {
            atan2(dy, dx)
        } else {
            approachHeading
        }
        val hErr = wrapAngle(desiredHeading - inputs.poseHeadingRad)
        val speed = if (dist < 0.50) 0.45 else 0.90
        driveToward(dx, dy, dist, hErr, speed, out)
    }

    private fun stepStationaryShot(inputs: CalibLoopInputs, out: CalibLoopOutputs) {
        val targetType = gate.param(0).toInt()
        val targetRpm = gate.param(1)
        val yawOffsetRad = gate.param(2)
        val maxWaitMs = (gate.param(3) * 1000.0).toLong().coerceIn(800L, 15_000L)
        if (inputs.nowMs - activeMissionStartMs > maxWaitMs) {
            finishMission(ShotCalibMissionResult.TIMEOUT)
            return
        }

        val aimReady = solveAndAim(
            inputs = inputs,
            targetType = targetType,
            yawOffsetRad = yawOffsetRad,
            sotmLeadScale = 1.0,
            feederDelaySec = 0.0,
            out = out,
        )
        val fwCmd = commandFlywheelRpm(targetRpm, inputs, out)
        if (fwCmd.hasSyncFault) {
            lastSyncFault = true
            out.clearActuators()
            finishMission(ShotCalibMissionResult.FAULT_SYNC)
            return
        }

        val avgRpm = 0.5 * (inputs.flywheel1Rpm + inputs.flywheel2Rpm)
        if (!feedingActive && aimReady && fwCmd.isReadyToFire) {
            feedingActive = true
            dipDetector.arm(avgRpm, inputs.nowMs)
        }
        if (feedingActive) {
            out.transferVoltage = 12.0
            when (dipDetector.update(avgRpm, inputs.nowMs, inputs.externalShotConfirmed)) {
                FlywheelShotDipDetector.Status.SHOT_DETECTED -> {
                    out.transferVoltage = 0.0
                    emitShotEvent(inputs, targetType, targetRpm, yawOffsetRad, 1.0, 0.0, out)
                    finishMission(ShotCalibMissionResult.SUCCEEDED)
                }
                FlywheelShotDipDetector.Status.TIMED_OUT_NO_BALL -> {
                    out.transferVoltage = 0.0
                    finishMission(ShotCalibMissionResult.NO_BALL)
                }
                else -> {}
            }
        }
    }

    private fun stepStrafeAndShoot(inputs: CalibLoopInputs, out: CalibLoopOutputs) {
        if (inputs.nowMs - activeMissionStartMs > 16_000L) {
            finishMission(ShotCalibMissionResult.TIMEOUT)
            return
        }
        val startX = gate.param(0)
        val startY = gate.param(1)
        val endX = gate.param(2)
        val endY = gate.param(3)
        val strafeSpeed = gate.param(4)
        val targetType = gate.param(5).toInt()
        val targetRpm = gate.param(6)
        val yawOffsetRad = gate.param(7)
        val sotmLeadScale = gate.param(8)
        val feederDelaySec = gate.param(9)

        val segDx = endX - startX
        val segDy = endY - startY
        val segLen = hypot(segDx, segDy).coerceAtLeast(0.1)
        val ux = segDx / segLen
        val uy = segDy / segLen

        // During APPROACH_START, pre-aim using the planned strafe velocity so the turret is already
        // led before acceleration starts and ready to fire cleanly inside the steady-speed window.
        val aimVx = if (strafePhase == StrafePhase.APPROACH_START) ux * strafeSpeed else inputs.vxFieldMps
        val aimVy = if (strafePhase == StrafePhase.APPROACH_START) uy * strafeSpeed else inputs.vyFieldMps
        val aimReady = solveAndAim(
            inputs = inputs,
            targetType = targetType,
            yawOffsetRad = yawOffsetRad,
            sotmLeadScale = sotmLeadScale,
            feederDelaySec = feederDelaySec,
            out = out,
            overrideVxMps = aimVx,
            overrideVyMps = aimVy,
        )
        // Scale calibrated midpoint RPM by the live ratio of virtual-target required launch speed
        // to stationary launch speed at the segment midpoint so radial SOTM motion is compensated.
        val effectiveRpm = computeSotmCompensatedRpm(
            baseTargetRpm = targetRpm,
            midX = 0.5 * (startX + endX),
            midY = 0.5 * (startY + endY),
            targetType = targetType,
            isRedAlliance = inputs.isRedAlliance,
        )
        val fwCmd = commandFlywheelRpm(effectiveRpm, inputs, out)
        if (fwCmd.hasSyncFault) {
            lastSyncFault = true
            out.clearActuators()
            finishMission(ShotCalibMissionResult.FAULT_SYNC)
            return
        }

        when (strafePhase) {
            StrafePhase.APPROACH_START -> {
                val dx = startX - inputs.poseX
                val dy = startY - inputs.poseY
                val dist = hypot(dx, dy)
                val hErr = wrapAngle(0.0 - inputs.poseHeadingRad)
                if (dist <= 0.06 && abs(hErr) <= headingToleranceRad && aimReady && fwCmd.isReadyToFire) {
                    strafePhase = StrafePhase.STRAFE_AND_FIRE
                } else {
                    driveToward(dx, dy, dist, hErr, 0.9, out)
                }
            }
            StrafePhase.STRAFE_AND_FIRE -> {
                val along = (inputs.poseX - startX) * ux + (inputs.poseY - startY) * uy
                val progress = along / segLen
                val crossErr = -(inputs.poseX - startX) * uy + (inputs.poseY - startY) * ux
                // Steady velocity along segment + gentle lateral track-keeping correction.
                out.cmdVxFieldMps = ux * strafeSpeed - (-uy) * (crossErr * 2.0).coerceIn(-0.4, 0.4)
                out.cmdVyFieldMps = uy * strafeSpeed - (ux) * (crossErr * 2.0).coerceIn(-0.4, 0.4)

                val avgRpm = 0.5 * (inputs.flywheel1Rpm + inputs.flywheel2Rpm)
                if (!shotFiredInMission && !feedingActive && progress in 0.22..0.86 && aimReady && fwCmd.isReadyToFire) {
                    feedingActive = true
                    dipDetector.arm(avgRpm, inputs.nowMs)
                }
                if (feedingActive) {
                    out.transferVoltage = 12.0
                    when (dipDetector.update(avgRpm, inputs.nowMs, inputs.externalShotConfirmed)) {
                        FlywheelShotDipDetector.Status.SHOT_DETECTED -> {
                            out.transferVoltage = 0.0
                            feedingActive = false
                            shotFiredInMission = true
                            emitShotEvent(
                                inputs,
                                targetType,
                                effectiveRpm,
                                yawOffsetRad,
                                sotmLeadScale,
                                feederDelaySec,
                                out,
                            )
                            strafePhase = StrafePhase.DECELERATE
                        }
                        FlywheelShotDipDetector.Status.TIMED_OUT_NO_BALL -> {
                            out.transferVoltage = 0.0
                            feedingActive = false
                            finishMission(ShotCalibMissionResult.NO_BALL)
                            return
                        }
                        else -> {}
                    }
                }
                if (progress >= 0.95) {
                    strafePhase = StrafePhase.DECELERATE
                }
            }
            StrafePhase.DECELERATE -> {
                out.cmdVxFieldMps = 0.0
                out.cmdVyFieldMps = 0.0
                finishMission(
                    when {
                        shotFiredInMission -> ShotCalibMissionResult.SUCCEEDED
                        feedingActive -> ShotCalibMissionResult.NO_BALL
                        else -> ShotCalibMissionResult.TIMEOUT
                    }
                )
            }
        }
    }

    private fun solveAndAim(
        inputs: CalibLoopInputs,
        targetType: Int,
        yawOffsetRad: Double,
        sotmLeadScale: Double,
        feederDelaySec: Double,
        out: CalibLoopOutputs,
        overrideVxMps: Double = inputs.vxFieldMps,
        overrideVyMps: Double = inputs.vyFieldMps,
    ): Boolean {
        val targetX: Double
        val targetY: Double
        val targetZ: Double
        if (targetType == ShotCalibProtocol.TARGET_FLOWER) {
            var bestIdx = 0
            var bestD = Double.POSITIVE_INFINITY
            for (i in BiobuzzAutoAimController.FLOWER_COORDINATES_METERS.indices) {
                val fx = BiobuzzAutoAimController.FLOWER_COORDINATES_METERS[i][0]
                val fy = BiobuzzAutoAimController.FLOWER_COORDINATES_METERS[i][1]
                val d = hypot(fx - inputs.poseX, fy - inputs.poseY)
                if (d < bestD) { bestD = d; bestIdx = i }
            }
            targetX = BiobuzzAutoAimController.FLOWER_COORDINATES_METERS[bestIdx][0]
            targetY = BiobuzzAutoAimController.FLOWER_COORDINATES_METERS[bestIdx][1]
            targetZ = BiobuzzBallisticSolver.FLOWER_POLLEN_ENTRY_HEIGHT_METERS
        } else {
            val cellIndex = BiobuzzBallisticSolver.hiveCellIndexForFieldHalf(inputs.poseX, lastHiveCellIndex)
            lastHiveCellIndex = cellIndex
            targetX = BiobuzzBallisticSolver.activeHiveCellCenterX(0.0, cellIndex)
            targetY = BiobuzzBallisticSolver.hivePivotYMeters(inputs.isRedAlliance)
            targetZ = BiobuzzBallisticSolver.HIVE_POLLEN_ENTRY_HEIGHT_METERS
        }

        val pose = Pose2d(inputs.poseX, inputs.poseY, com.areslib.math.geometry.Rotation2d(inputs.poseHeadingRad))
        solver.solveShot(
            robotPose = pose,
            targetX = targetX,
            targetY = targetY,
            targetZ = targetZ,
            robotVxMps = overrideVxMps,
            robotVyMps = overrideVyMps,
            out = solutionScratch,
            sotmLeadScale = sotmLeadScale,
            feederLaunchDelaySeconds = feederDelaySec,
        )
        if (!solutionScratch.isValid) return false

        val trimmedAimHeading = wrapAngle(solutionScratch.aimHeadingRadians + yawOffsetRad)
        return if (inputs.turretEnabled && inputs.turretFeedbackValid) {
            val desiredTurret = wrapAngle(trimmedAimHeading - inputs.poseHeadingRad)
            out.targetTurretAngleRad = desiredTurret
            out.hasTurretTarget = true
            abs(wrapAngle(desiredTurret - inputs.turretAngleRad)) <= aimToleranceRad
        } else {
            val err = wrapAngle(trimmedAimHeading - inputs.poseHeadingRad)
            out.cmdOmegaRadPerSec = (err * 3.5).coerceIn(-MAX_OMEGA_RAD_PER_SEC, MAX_OMEGA_RAD_PER_SEC)
            abs(err) <= aimToleranceRad
        }
    }

    private val midSolutionScratch = BiobuzzBallisticSolver.BallisticSolution()

    private fun computeSotmCompensatedRpm(
        baseTargetRpm: Double,
        midX: Double,
        midY: Double,
        targetType: Int,
        isRedAlliance: Boolean,
    ): Double {
        if (!solutionScratch.isValid || solutionScratch.requiredLaunchSpeedMps <= 0.1) return baseTargetRpm
        val targetX: Double
        val targetY: Double
        val targetZ: Double
        if (targetType == ShotCalibProtocol.TARGET_FLOWER) {
            var bestIdx = 0
            var bestD = Double.POSITIVE_INFINITY
            for (i in BiobuzzAutoAimController.FLOWER_COORDINATES_METERS.indices) {
                val fx = BiobuzzAutoAimController.FLOWER_COORDINATES_METERS[i][0]
                val fy = BiobuzzAutoAimController.FLOWER_COORDINATES_METERS[i][1]
                val d = hypot(fx - midX, fy - midY)
                if (d < bestD) { bestD = d; bestIdx = i }
            }
            targetX = BiobuzzAutoAimController.FLOWER_COORDINATES_METERS[bestIdx][0]
            targetY = BiobuzzAutoAimController.FLOWER_COORDINATES_METERS[bestIdx][1]
            targetZ = BiobuzzBallisticSolver.FLOWER_POLLEN_ENTRY_HEIGHT_METERS
        } else {
            val cellIndex = BiobuzzBallisticSolver.hiveCellIndexForFieldHalf(midX, lastHiveCellIndex)
            targetX = BiobuzzBallisticSolver.activeHiveCellCenterX(0.0, cellIndex)
            targetY = BiobuzzBallisticSolver.hivePivotYMeters(isRedAlliance)
            targetZ = BiobuzzBallisticSolver.HIVE_POLLEN_ENTRY_HEIGHT_METERS
        }
        solver.solveShot(
            robotPose = Pose2d(midX, midY, com.areslib.math.geometry.Rotation2d(0.0)),
            targetX = targetX,
            targetY = targetY,
            targetZ = targetZ,
            robotVxMps = 0.0,
            robotVyMps = 0.0,
            out = midSolutionScratch,
        )
        if (!midSolutionScratch.isValid || midSolutionScratch.requiredLaunchSpeedMps <= 0.1) return baseTargetRpm
        val ratio = (solutionScratch.requiredLaunchSpeedMps / midSolutionScratch.requiredLaunchSpeedMps)
            .coerceIn(0.85, 1.15)
        return (baseTargetRpm * ratio).coerceIn(ShotCalibProtocol.MIN_SAFE_RPM, ShotCalibProtocol.MAX_SAFE_RPM)
    }

    private fun commandFlywheelRpm(
        targetRpm: Double,
        inputs: CalibLoopInputs,
        out: CalibLoopOutputs,
    ): BiobuzzFlywheelController.DualFlywheelCommand {
        val nominalV = (flywheelController.kSVolts + flywheelController.kVVoltsPerRpm * targetRpm)
            .coerceIn(0.0, 12.0)
        val cmd = flywheelController.computeDualForTarget(
            targetRpm = targetRpm,
            nominalVoltage = nominalV,
            primaryMeasuredTicksPerSec = flywheelController.rpmToTicksPerSecond(inputs.flywheel1Rpm),
            secondaryMeasuredTicksPerSec = flywheelController.rpmToTicksPerSecond(inputs.flywheel2Rpm),
            primaryAppliedVoltage = nominalV,
            secondaryAppliedVoltage = nominalV,
            batteryVoltage = inputs.batteryVoltage,
            encoderFeedbackAvailable = inputs.flywheelEncodersValid,
        )
        out.flywheel1Voltage = cmd.primaryVoltage
        out.flywheel2Voltage = cmd.secondaryVoltage
        return cmd
    }

    private fun emitShotEvent(
        inputs: CalibLoopInputs,
        targetType: Int,
        targetRpm: Double,
        yawOffsetRad: Double,
        sotmLeadScale: Double,
        feederDelaySec: Double,
        out: CalibLoopOutputs,
    ) {
        shotSequence++
        val f = out.shotEventFrame
        f[ShotCalibProtocol.SHOT_SEQ_INDEX] = shotSequence.toDouble()
        f[ShotCalibProtocol.SHOT_FIRE_TS_INDEX] = inputs.nowMs.toDouble()
        f[ShotCalibProtocol.SHOT_TARGET_TYPE_INDEX] = targetType.toDouble()
        f[ShotCalibProtocol.SHOT_NOZZLE_DIST_INDEX] = solutionScratch.horizontalNozzleDistanceMeters
        f[ShotCalibProtocol.SHOT_TARGET_RPM_INDEX] = targetRpm
        f[ShotCalibProtocol.SHOT_MEAS_RPM1_INDEX] = inputs.flywheel1Rpm
        f[ShotCalibProtocol.SHOT_MEAS_RPM2_INDEX] = inputs.flywheel2Rpm
        f[ShotCalibProtocol.SHOT_YAW_OFFSET_INDEX] = yawOffsetRad
        f[ShotCalibProtocol.SHOT_TURRET_ANGLE_INDEX] = inputs.turretAngleRad
        f[ShotCalibProtocol.SHOT_POSE_X_INDEX] = inputs.poseX
        f[ShotCalibProtocol.SHOT_POSE_Y_INDEX] = inputs.poseY
        f[ShotCalibProtocol.SHOT_POSE_HEADING_INDEX] = inputs.poseHeadingRad
        f[ShotCalibProtocol.SHOT_VX_INDEX] = inputs.vxFieldMps
        f[ShotCalibProtocol.SHOT_VY_INDEX] = inputs.vyFieldMps
        f[ShotCalibProtocol.SHOT_SOTM_LEAD_SCALE_INDEX] = sotmLeadScale
        f[ShotCalibProtocol.SHOT_FEEDER_DELAY_INDEX] = feederDelaySec
        out.shotEventEmitted = true
    }

    private fun driveToward(
        dx: Double,
        dy: Double,
        dist: Double,
        hErr: Double,
        maxVel: Double,
        out: CalibLoopOutputs,
    ) {
        val clampedMax = maxVel.coerceIn(0.1, ShotCalibProtocol.MAX_LINEAR_SPEED_MPS)
        if (dist > 1e-4) {
            val speed = (dist * 2.4).coerceAtMost(clampedMax)
            out.cmdVxFieldMps = (dx / dist) * speed
            out.cmdVyFieldMps = (dy / dist) * speed
        }
        out.cmdOmegaRadPerSec = (hErr * 3.0).coerceIn(-MAX_OMEGA_RAD_PER_SEC, MAX_OMEGA_RAD_PER_SEC)
    }

    private fun populateTelemetryFrames(inputs: CalibLoopInputs, out: CalibLoopOutputs) {
        val st = out.statusFrame
        st[ShotCalibProtocol.STATUS_VERSION_INDEX] = ShotCalibProtocol.VERSION
        st[ShotCalibProtocol.STATUS_SESSION_INDEX] = gate.activeSessionId.toDouble()
        st[ShotCalibProtocol.STATUS_LAST_SEQUENCE_INDEX] = gate.acceptedSequence.toDouble()
        st[ShotCalibProtocol.STATUS_RECEIVER_CODE_INDEX] = gate.status.code.toDouble()
        st[ShotCalibProtocol.STATUS_FSM_STATE_INDEX] = activeMissionType.code.toDouble()
        st[ShotCalibProtocol.STATUS_ACTIVE_MISSION_ID_INDEX] = activeMissionId.toDouble()
        st[ShotCalibProtocol.STATUS_COMPLETED_MISSION_ID_INDEX] = lastCompletedMissionId.toDouble()
        st[ShotCalibProtocol.STATUS_MISSION_RESULT_INDEX] = lastMissionResult.code.toDouble()
        st[ShotCalibProtocol.STATUS_POSE_X_INDEX] = inputs.poseX
        st[ShotCalibProtocol.STATUS_POSE_Y_INDEX] = inputs.poseY
        st[ShotCalibProtocol.STATUS_POSE_HEADING_INDEX] = inputs.poseHeadingRad
        st[ShotCalibProtocol.STATUS_BATTERY_V_INDEX] = inputs.batteryVoltage

        val bs = out.ballSensorFrame
        val bsFresh = inputs.ballSensor.isFresh(inputs.nowMs)
        bs[0] = if (bsFresh) 1.0 else 0.0
        bs[1] = if (bsFresh) inputs.ballSensor.txRadians else 0.0
        bs[2] = if (bsFresh) inputs.ballSensor.tyRadians else 0.0
        bs[3] = if (bsFresh) inputs.ballSensor.areaPercent else 0.0
        bs[4] = if (bsFresh) (inputs.nowMs - inputs.ballSensor.timestampMs).toDouble() else -1.0

        val hh = out.hopperHealthFrame
        hh[0] = inputs.intakeCurrentAmps
        hh[1] = inputs.transferCurrentAmps
        hh[2] = dipDetector.lastObservedDipRpm
        hh[3] = if (lastSyncFault) 1.0 else 0.0
        hh[4] = if (out.geofenceClamped) 1.0 else 0.0
    }

    companion object {
        const val MAX_OMEGA_RAD_PER_SEC: Double = 2.5
    }
}
