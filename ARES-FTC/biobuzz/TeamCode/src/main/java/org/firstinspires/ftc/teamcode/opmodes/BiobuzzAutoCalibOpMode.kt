// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.opmodes

import com.areslib.action.RobotAction
import com.areslib.ftc.FtcBaseRobot
import com.areslib.networktables.NT4Server
import com.areslib.state.Alliance
import com.areslib.telemetry.schema.ShotCalibProtocol
import com.areslib.util.RobotClock
import com.qualcomm.robotcore.eventloop.opmode.TeleOp
import org.firstinspires.ftc.teamcode.calibration.BiobuzzAutoCalibController
import org.firstinspires.ftc.teamcode.calibration.CalibLoopInputs
import org.firstinspires.ftc.teamcode.config.BiobuzzHardwareConfig
import org.firstinspires.ftc.teamcode.dsl.AresTeleOpBase
import org.firstinspires.ftc.teamcode.hardware.BiobuzzStatusLights
import org.firstinspires.ftc.teamcode.hardware.BiobuzzTurretHardware
import org.firstinspires.ftc.teamcode.subsystems.biobuzz_intake.BiobuzzIntakeSubsystem
import org.firstinspires.ftc.teamcode.subsystems.biobuzz_shooter.BiobuzzShooterSubsystem
import org.firstinspires.ftc.teamcode.vision.BiobuzzBallSensorIO
import org.firstinspires.ftc.teamcode.vision.LimelightBallSensorIO

/**
 * Autonomous vision-guided shot auto-calibration OpMode for FTC BIOBUZZ.
 *
 * Accepts bounded, leased high-level calibration missions (`ARES/Calib/commandFrame`) from the
 * laptop Python AI orchestrator while running all high-rate 50–100 Hz control, turret aiming,
 * dual-flywheel RPM sync, front Limelight 3A ball homing, hard software geofencing, and the
 * 250 ms lease watchdog locally on the Control Hub.
 *
 * Physical DS STOP immediately disarms all outputs via ARES lifecycle teardown.
 */
@TeleOp(name = "BIOBUZZ AI Auto-Calibrator", group = "BIOBUZZ")
class BiobuzzAutoCalibOpMode : AresTeleOpBase() {
    override val allowGeneratedDrive: Boolean = false
    override val allowGeneratedControls: Boolean = false

    var calibController: BiobuzzAutoCalibController = BiobuzzAutoCalibController(
        solver = BiobuzzHardwareConfig.createSolver(),
        flywheelController = BiobuzzHardwareConfig.createFlywheelController(),
    )
    var turretHardware: BiobuzzTurretHardware? = null
    var ballSensorIO: BiobuzzBallSensorIO? = null
    var statusLights: BiobuzzStatusLights? = null

    private val commandBuffer = DoubleArray(ShotCalibProtocol.COMMAND_VALUE_COUNT)
    private val loopInputs = CalibLoopInputs()
    private val driveIntent = RobotAction.JoystickDriveIntent(0.0, 0.0, 0.0)

    override fun define() = teleOp {
        setup {
            check(!FtcBaseRobot.isAndroid || BiobuzzHardwareConfig.allowPhysicalHardware) {
                "Run 'BIOBUZZ Pit Bring-Up' first, then set BiobuzzHardwareConfig.allowPhysicalHardware = true."
            }
            if (turretHardware == null) {
                turretHardware = BiobuzzTurretHardware.attach(hardwareMap)
            }
            if (ballSensorIO == null && BiobuzzHardwareConfig.frontBallLimelightEnabled) {
                ballSensorIO = LimelightBallSensorIO.attachOrNull(
                    hardwareMap = hardwareMap,
                    hardwareName = BiobuzzHardwareConfig.frontBallLimelightName,
                    pipelineIndex = BiobuzzHardwareConfig.frontBallLimelightPipelineIndex,
                )
            }
            if (statusLights == null) {
                statusLights = BiobuzzStatusLights.attach(hardwareMap)
            }
            robot.base.mecanumIO.slewRateLimit = null
            robot.addTelemetry("Status", "BIOBUZZ AI Auto-Calibrator initialized (waiting for NT4 neutral frame).")
        }

        onStart {
            calibController.reset()
            turretHardware?.reset()
        }

        everyLoop {
            val nowMs = RobotClock.currentTimeMillis()
            val turretHw = turretHardware
            turretHw?.readFeedback(nowMs)
            val sensorReading = ballSensorIO?.read(nowMs)

            val store = robot.base.store
            val state = store.state
            val pose = state.drive.poseEstimator.estimatedPose
            val shooterState = BiobuzzShooterSubsystem.state(state)
            val intakeState = BiobuzzIntakeSubsystem.state(state)
            val fwCtrl = calibController.flywheelController

            loopInputs.nowMs = nowMs
            loopInputs.poseX = pose.x
            loopInputs.poseY = pose.y
            loopInputs.poseHeadingRad = pose.heading.radians
            loopInputs.vxFieldMps = state.drive.xVelocityMetersPerSecond
            loopInputs.vyFieldMps = state.drive.yVelocityMetersPerSecond
            loopInputs.batteryVoltage = robot.base.powerManager.batteryVoltage
            loopInputs.flywheel1Rpm = fwCtrl.ticksPerSecondToRpm(shooterState.flywheelVelocity)
            loopInputs.flywheel2Rpm = fwCtrl.ticksPerSecondToRpm(shooterState.flywheel2Velocity)
            loopInputs.flywheelEncodersValid = shooterState.flywheelVelocity.isFinite() && shooterState.flywheel2Velocity.isFinite()
            loopInputs.intakeCurrentAmps = intakeState.intakeCurrent
            loopInputs.transferCurrentAmps = shooterState.transferCurrent
            loopInputs.isRedAlliance = state.drive.alliance == Alliance.RED
            loopInputs.turretEnabled = turretHw?.isReadyForControl == true
            loopInputs.turretAngleRad = turretHw?.controller?.measuredAngleRadians ?: 0.0
            loopInputs.turretFeedbackValid = turretHw?.isFeedbackHealthy == true
            loopInputs.externalShotConfirmed = false
            if (sensorReading != null && sensorReading.isFresh(nowMs)) {
                loopInputs.ballSensor.hasTarget = true
                loopInputs.ballSensor.txRadians = sensorReading.txRadians
                loopInputs.ballSensor.tyRadians = sensorReading.tyRadians
                loopInputs.ballSensor.areaPercent = sensorReading.areaPercent
                loopInputs.ballSensor.timestampMs = sensorReading.timestampMs
            } else {
                loopInputs.ballSensor.clear()
            }

            val count = runCatching {
                NT4Server.copyDoubleArray(ShotCalibProtocol.COMMAND_FRAME_TOPIC, commandBuffer)
            }.getOrDefault(-1)

            val out = calibController.update(
                rawCommandFrame = if (count == ShotCalibProtocol.COMMAND_VALUE_COUNT) commandBuffer else null,
                inputs = loopInputs,
            )

            // Apply drive, turret, intake, and shooter intents through Redux store.
            driveIntent.targetXVelocity = out.cmdVxFieldMps
            driveIntent.targetYVelocity = out.cmdVyFieldMps
            driveIntent.targetAngularVelocity = out.cmdOmegaRadPerSec
            driveIntent.timestampMs = nowMs
            driveIntent.isFieldCentric = true
            driveIntent.fromHeadingHold = false
            driveIntent.isXLock = false
            store.dispatch(driveIntent)

            if (out.hasTurretTarget && turretHw?.isReadyForControl == true) {
                val cmd = turretHw.controller.commandTurretAngle(
                    desiredTurretAngleRadians = out.targetTurretAngleRad,
                    nowMs = nowMs,
                )
                turretHw.commandServo(cmd.servoPosition)
            }

            store.dispatch(
                RobotAction.UpdateNamedSubsystemState(
                    BiobuzzIntakeSubsystem.ID,
                    intakeState.copy(intakeVoltage = out.intakeVoltage.coerceIn(0.0, 12.0)),
                )
            )
            store.dispatch(
                RobotAction.UpdateNamedSubsystemState(
                    BiobuzzShooterSubsystem.ID,
                    shooterState.copy(
                        flywheelVoltage = out.flywheel1Voltage.coerceIn(0.0, 12.0),
                        flywheel2Voltage = out.flywheel2Voltage.coerceIn(0.0, 12.0),
                        transferVoltage = out.transferVoltage.coerceIn(0.0, 12.0),
                    ),
                )
            )

            // Publish atomic NT4 calibration telemetry back to the laptop AI orchestrator.
            NT4Server.publishTopic(ShotCalibProtocol.STATUS_FRAME_TOPIC, out.statusFrame)
            NT4Server.publishTopic(ShotCalibProtocol.BALL_SENSOR_TOPIC, out.ballSensorFrame)
            NT4Server.publishTopic(ShotCalibProtocol.HOPPER_HEALTH_TOPIC, out.hopperHealthFrame)
            if (out.shotEventEmitted) {
                NT4Server.publishTopic(ShotCalibProtocol.SHOT_EVENT_TOPIC, out.shotEventFrame)
            }
            NT4Server.flushServer()
        }

        onStop {
            calibController.reset()
            runCatching { ballSensorIO?.close() }
            ballSensorIO = null
        }
    }
}
