package org.aresfirst.marvin.robot

import com.areslib.control.assist.ShotResult
import com.areslib.action.RobotAction
import com.areslib.frc.FrcSwerveRobot
import org.aresfirst.marvin.marvin.MarvinShooterSubsystem
import org.aresfirst.marvin.marvin.MarvinConfig
import org.aresfirst.marvin.marvin.marvin
import org.aresfirst.marvin.marvin.SetClimberVoltage
import org.aresfirst.marvin.marvin.SetCowlAngle
import org.aresfirst.marvin.marvin.SetFeederSpeed
import org.aresfirst.marvin.marvin.SetFloorSpeed
import org.aresfirst.marvin.marvin.SetFlywheelActive
import org.aresfirst.marvin.marvin.SetFlywheelSpeed
import org.aresfirst.marvin.marvin.SetIntakePivot
import org.aresfirst.marvin.marvin.SetIntakeRollers
import org.aresfirst.marvin.marvin.LatchMechanismSafetyFault
import org.aresfirst.marvin.marvin.StartSlamtake
import org.aresfirst.marvin.marvin.StopSlamtake
import com.areslib.math.InputMath
import com.areslib.telemetry.GamepadState
import edu.wpi.first.wpilibj.DriverStation
import edu.wpi.first.wpilibj.GenericHID
import edu.wpi.first.wpilibj.XboxController

/**
 * Converts the two cached Xbox-controller snapshots into Redux setpoints and a field-relative
 * swerve command during teleop.
 *
 * Translational inputs are meters per second in the blue-origin WPILib field frame; heading and
 * angular velocity are CCW-positive radians. Red-alliance translation is rotated by 180 degrees
 * so driver-forward remains away from the alliance wall. The controller dispatches only changed
 * setpoints on the 20 ms robot loop and never reads mechanism hardware directly.
 *
 * Command priority is intentionally explicit: copilot X-lock owns only the drivetrain while
 * mechanism release handling continues;
 * driver shooting owns automatic aim; unjam overrides slamtake and manual intake; an active
 * slamtake owns its mechanism targets until the reducer ends it.
 */
class FRCTeleOpDriveController(
    private val robot: FrcSwerveRobot,
    private val marvinShooter: MarvinShooterSubsystem,
    private val controller: XboxController,
    private val coPilotController: XboxController,
    private val controllerState: GamepadState,
    private val coPilotControllerState: GamepadState
) {
    private var intakeDeployed = false
    private var lastBeached = false
    private var rumbleStartTimestampMs: Long = 0
    private var lastRumbleDeactivationMs: Long = 0
    private var rumbleActive = false
    private var rumbleCoolingDown = false
    private var controllerFaultLatched = false
    private var aButtonWasPressed = false
    private val shotResult = ShotResult()

    /**
     * Alliance used to interpret field-relative driver input.
     *
     * Assigning this also keeps the shared Redux drive state synchronized with Driver Station
     * state, avoiding an alliance mismatch between input handling and other drive consumers.
     */
    var cachedAlliance: DriverStation.Alliance = DriverStation.Alliance.Blue
        set(value) {
            field = value
            val reduxAlliance = when (value) {
                DriverStation.Alliance.Red -> com.areslib.state.Alliance.RED
                DriverStation.Alliance.Blue -> com.areslib.state.Alliance.BLUE
            }
            if (robot.store.state.drive.alliance != reduxAlliance) {
                robot.store.dispatch(RobotAction.SetAlliance(reduxAlliance))
            }
        }
    /** Active alliance speaker target in blue-origin field coordinates, in meters. */
    var speakerTranslation = org.aresfirst.marvin.marvin.MarvinConfig.FieldTargets.blueSpeaker

    /**
     * True when a drivetrain assist (copilot X-lock or speaker/shuttle aiming) owned the most
     * recent frame's drivetrain command. The generated controls runtime suppresses its stick
     * drive while this is set so scheme bindings cannot override an assisted frame.
     */
    var drivetrainAssistActive = false
        private set

    /** True once [latchControllerAllStop] has latched a fault in TeleOp. */
    val isFaultLatched: Boolean
        get() = controllerFaultLatched

    /** Clears the local controller-fault guard; the robot shell separately validates hardware health. */
    fun teleopInit() {
        if (rumbleActive) {
            rumbleActive = false
            setBothRumble(0.0)
        }
        rumbleCoolingDown = false
        lastBeached = false
        drivetrainAssistActive = false
        controllerFaultLatched = false
        aButtonWasPressed = false
        marvinShooter.cancelTransfer()
    }

    /** Runs the drivetrain-only control path used by localization calibration in Test mode. */
    fun drivePeriodic() {
        if (controllerFaultLatched) {
            robot.safeHardware()
            return
        }
        try {
            if (coPilotControllerState.x) {
                robot.drive.joystickDrive(0.0, 0.0, 0.0, isXLock = true)
                return
            }
            val allianceScale = if (cachedAlliance == DriverStation.Alliance.Red) -1.0 else 1.0
            val forward = InputMath.applyDeadband(-controllerState.leftStickY.toDouble(), JOYSTICK_DEADBAND) *
                MAX_TELEOP_SPEED_MPS * allianceScale
            val strafe = InputMath.applyDeadband(-controllerState.leftStickX.toDouble(), JOYSTICK_DEADBAND) *
                MAX_TELEOP_SPEED_MPS * allianceScale
            val rotation = InputMath.applyDeadband(-controllerState.rightStickX.toDouble(), JOYSTICK_DEADBAND) *
                MAX_TELEOP_ROTATION_RAD_PER_SEC
            robot.drive.joystickDrive(forward, strafe, rotation, isFieldCentric = true)
        } catch (error: Throwable) {
            latchControllerAllStop("drivePeriodic", error)
        }
    }

    /** Processes one cached 20 ms input snapshot and emits drive/mechanism setpoints. */
    fun teleopPeriodic() {
        if (controllerFaultLatched) {
            robot.safeHardware()
            return
        }
        try {
            val marvin = robot.store.state.superstructure.marvin

            val rawForward = InputMath.applyDeadband(-controllerState.leftStickY.toDouble(), JOYSTICK_DEADBAND) *
                MAX_TELEOP_SPEED_MPS
            val rawStrafe = InputMath.applyDeadband(-controllerState.leftStickX.toDouble(), JOYSTICK_DEADBAND) *
                MAX_TELEOP_SPEED_MPS
            
            // Field coordinates are blue-origin. Rotate translation intent 180 degrees
            // on red so pushing away from either alliance wall remains driver-forward.
            val allianceScale = if (cachedAlliance == DriverStation.Alliance.Red) -1.0 else 1.0
            val forward = rawForward * allianceScale
            val strafe = rawStrafe * allianceScale
            
            var rotation = InputMath.applyDeadband(-controllerState.rightStickX.toDouble(), JOYSTICK_DEADBAND) *
                MAX_TELEOP_ROTATION_RAD_PER_SEC

            val currentPose = robot.store.state.drive.poseEstimator.estimatedPose

            // ── Copilot Swerve Lock Override ──
            val xLockRequested = coPilotControllerState.x

            // ── Driver / Copilot Shooting Triggers ──
            val rtPressed = controllerState.rightTrigger > 0.5f
            val rbPressed = controllerState.rightBumper
            val bPressed = controllerState.b
            val copilotRtPressed = coPilotControllerState.rightTrigger > 0.5f
            val copilotRbPressed = coPilotControllerState.rightBumper
            val shootingRequested = rtPressed || rbPressed || bPressed
            if (!shootingRequested) {
                marvinShooter.cancelTransfer()
            }
            var targetFlywheelSpeed = marvin.flywheel.targetVelocityRpm
            var targetCowlAngle = marvin.cowl.targetAngleRotations

            var aimOwnsRotation = false
            rotation = when {
                rtPressed -> {
                    aimOwnsRotation = true
                    // Shoot-on-the-Move (SOTM) Speaker Aiming
                    marvinShooter.updateShootOnTheMove(
                        currentPose = currentPose,
                        targetTranslation = speakerTranslation,
                        shotResult = shotResult
                    )
                }
                rbPressed -> {
                    aimOwnsRotation = true
                    // Aim and Shuttle
                    val isRed = cachedAlliance == DriverStation.Alliance.Red
                    val shuttleTarget = if (isRed) {
                        MarvinConfig.FieldTargets.redShuttle
                    } else {
                        MarvinConfig.FieldTargets.blueShuttle
                    }

                    marvinShooter.updateShootOnTheMove(
                        currentPose = currentPose,
                        targetTranslation = shuttleTarget,
                        shotResult = shotResult,
                        runFloorRollers = true
                    )
                }
                bPressed -> {
                    aimOwnsRotation = true
                    // Static Shoot (Speaker Aiming)
                    marvinShooter.updateStaticShoot(
                        currentPose = currentPose,
                        targetTranslation = speakerTranslation
                    )
                }
                else -> rotation
            }

            val targetFlywheelActive = when {
                copilotRtPressed -> {
                    targetFlywheelSpeed = MarvinConfig.OperatorShotPresets.CLOSE_FLYWHEEL_RPM
                    targetCowlAngle = MarvinConfig.OperatorShotPresets.CLOSE_COWL_ROTATIONS
                    true
                }
                copilotRbPressed -> {
                    targetFlywheelSpeed = MarvinConfig.OperatorShotPresets.MID_FLYWHEEL_RPM
                    targetCowlAngle = MarvinConfig.OperatorShotPresets.MID_COWL_ROTATIONS
                    true
                }
                else -> false
            }

            // Dispatch flywheel & cowl changes only
            if (!rtPressed && !rbPressed && !bPressed) {
                val currentFlywheelActive = robot.store.state.superstructure.marvin.flywheelActive
                if (currentFlywheelActive != targetFlywheelActive) {
                    robot.store.dispatch(SetFlywheelActive(targetFlywheelActive, com.areslib.util.RobotClock.currentTimeMillis()))
                }
                when {
                    targetFlywheelActive && marvin.flywheel.targetVelocityRpm != targetFlywheelSpeed -> {
                        robot.store.dispatch(SetFlywheelSpeed(targetFlywheelSpeed))
                    }
                    !targetFlywheelActive && marvin.flywheel.targetVelocityRpm != 0.0 -> {
                        // Releasing the spin-up buttons must zero the target, otherwise the
                        // flywheel keeps spinning at the last commanded RPM indefinitely.
                        robot.store.dispatch(SetFlywheelSpeed(0.0))
                    }
                }
                if (targetFlywheelActive && marvin.cowl.targetAngleRotations != targetCowlAngle) {
                    robot.store.dispatch(SetCowlAngle(targetCowlAngle))
                }
            }

            drivetrainAssistActive = xLockRequested || aimOwnsRotation

            // Apply drive command without skipping mechanism processing while X-locked.
            if (xLockRequested) {
                robot.drive.joystickDrive(0.0, 0.0, 0.0, isXLock = true)
            } else {
                robot.drive.joystickDrive(forward, strafe, rotation, isFieldCentric = true)
            }

            // ── A Button: Start Slamtake Sequence ──
            val aPressed = controllerState.a
            val aRising = aPressed && !aButtonWasPressed
            aButtonWasPressed = aPressed
            var isSlamtakeActive = robot.store.state.superstructure.marvin.slamtakeActive
            if (aRising && !isSlamtakeActive) {
                robot.store.dispatch(StartSlamtake())
                isSlamtakeActive = true
            }

            // ── Left Bumper: Unjam ──
            val lbPressed = controllerState.leftBumper

            // ── Left Trigger: Intake/Feeder active run ──
            val ltPressed = controllerState.leftTrigger > 0.5f
            val copilotLtPressed = coPilotControllerState.leftTrigger > 0.5f

            // ── POV Left/Right: Manual Intake Deploy Override ──
            when {
                controllerState.dpadRight -> intakeDeployed = true
                controllerState.dpadLeft -> intakeDeployed = false
            }

            // Dispatch states according to pilot control priorities
            var targetPivot = intakeDeployed
            var targetIntakeRollers = 0.0
            var targetFloorSpeed = 0.0
            var targetFeederSpeed = 0.0

            when {
                lbPressed -> {
                    // Unjam sequence takes top priority
                    if (isSlamtakeActive) {
                        robot.store.dispatch(StopSlamtake())
                        isSlamtakeActive = false
                    }
                    targetPivot = true
                    targetIntakeRollers = -5.0
                    targetFloorSpeed = -5.0
                    targetFeederSpeed = -5.0
                }
                isSlamtakeActive -> {
                    // The reducer's active slamtake state machine owns these targets.
                }
                ltPressed -> {
                    // Active manual intake
                    targetPivot = true
                    targetIntakeRollers = 10.0
                    targetFloorSpeed = 10.0
                    targetFeederSpeed = 10.0
                }
                copilotLtPressed -> {
                    // Copilot manual feed override
                    targetPivot = intakeDeployed
                    targetIntakeRollers = 10.0
                    targetFloorSpeed = 10.0
                    targetFeederSpeed = 10.0
                }
                else -> {
                    // Default stop everything
                    targetPivot = intakeDeployed
                    targetIntakeRollers = 0.0
                    if (!rtPressed && !rbPressed && !bPressed) {
                        targetFloorSpeed = 0.0
                        targetFeederSpeed = 0.0
                    } else {
                        val latestMarvin = robot.store.state.superstructure.marvin
                        targetFloorSpeed = latestMarvin.floor.targetVelocityRps
                        targetFeederSpeed = latestMarvin.feeder.targetVelocityRps
                    }
                }
            }

            // Only dispatch changes to avoid hot-path Redux allocations
            if (!isSlamtakeActive) {
                val latestMarvin = robot.store.state.superstructure.marvin
                if (latestMarvin.intake.isDeployed != targetPivot) {
                    robot.store.dispatch(SetIntakePivot(deployed = targetPivot))
                }
                if (latestMarvin.intake.targetRollerVelocityRps != targetIntakeRollers) {
                    robot.store.dispatch(SetIntakeRollers(targetIntakeRollers))
                }
                if (latestMarvin.floor.targetVelocityRps != targetFloorSpeed) {
                    robot.store.dispatch(SetFloorSpeed(targetFloorSpeed))
                }
                if (latestMarvin.feeder.targetVelocityRps != targetFeederSpeed) {
                    robot.store.dispatch(SetFeederSpeed(targetFeederSpeed))
                }
            }

            // ── POV Up/Down: Climber Voltage (Driver or Copilot) ──
            val povUp = controllerState.dpadUp || coPilotControllerState.dpadUp
            val povDown = controllerState.dpadDown || coPilotControllerState.dpadDown
            val targetClimberVoltage = when {
                povUp -> 6.0
                povDown -> -6.0
                else -> 0.0
            }
            if (marvin.climber.targetVoltage != targetClimberVoltage) {
                robot.store.dispatch(SetClimberVoltage(targetClimberVoltage))
            }

            // ── Beach / Traction Loss detection ──
            updateTractionFeedback(robot.isBeached, com.areslib.util.RobotClock.currentTimeMillis())
        } catch (e: Throwable) {
            latchControllerAllStop("teleopPeriodic", e)
        }
    }

    /** Updates edge-triggered traction feedback without repeated HID writes on held input. */
    internal fun updateTractionFeedback(beached: Boolean, nowMs: Long) {
        val rising = beached && !lastBeached
        if (beached != lastBeached) {
            lastBeached = beached
            robot.telemetry.putBoolean("Diagnostics/Beached", beached)
        }
        if (rumbleCoolingDown && nowMs < lastRumbleDeactivationMs) {
            // Rebase after a clock rewind instead of suppressing notifications indefinitely.
            lastRumbleDeactivationMs = nowMs
        }
        if (rumbleActive && (!beached || nowMs < rumbleStartTimestampMs ||
            elapsedAtLeast(nowMs, rumbleStartTimestampMs, 1000L))) {
            rumbleActive = false
            rumbleCoolingDown = true
            lastRumbleDeactivationMs = nowMs
            setBothRumble(0.0)
        }
        if (rising && !rumbleActive && (!rumbleCoolingDown ||
            elapsedAtLeast(nowMs, lastRumbleDeactivationMs, 2000L))) {
            rumbleActive = true
            rumbleStartTimestampMs = nowMs
            setBothRumble(1.0)
        }
    }

    private fun setBothRumble(value: Double) {
        val failures = org.aresfirst.marvin.FrcCleanupFailures()
        failures.attempt { controller.setRumble(GenericHID.RumbleType.kBothRumble, value) }
        failures.attempt { coPilotController.setRumble(GenericHID.RumbleType.kBothRumble, value) }
        failures.throwIfAny()
    }

    private fun elapsedAtLeast(now: Long, start: Long, duration: Long): Boolean {
        if (now < start) return false
        val elapsed = now - start
        return elapsed < 0L || elapsed >= duration // A signed overflow is a very long forward interval.
    }

    internal fun latchControllerAllStop(source: String, error: Throwable) {
        controllerFaultLatched = true
        drivetrainAssistActive = false
        rumbleActive = false
        runCatching { setBothRumble(0.0) }
        runCatching {
            robot.store.dispatch(
                LatchMechanismSafetyFault(
                    "Exception in $source: ${error.message ?: error::class.java.simpleName}"
                )
            )
        }
        runCatching {
            DriverStation.reportError(
                "Exception in $source: ${error.message ?: error::class.java.simpleName}",
                false
            )
        }
        robot.safeHardware()
    }

    companion object {
        const val JOYSTICK_DEADBAND = 0.1
        const val MAX_TELEOP_SPEED_MPS = 4.5
        const val MAX_TELEOP_ROTATION_RAD_PER_SEC = Math.PI
    }
}
