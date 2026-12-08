// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.opmodes

import com.areslib.action.RobotAction
import com.areslib.control.turret.AxonTurretServoController
import com.areslib.math.geometry.Pose2d
import com.areslib.math.geometry.Rotation2d
import com.areslib.state.Alliance
import com.areslib.util.RobotClock
import com.qualcomm.robotcore.eventloop.opmode.TeleOp
import org.firstinspires.ftc.teamcode.config.BiobuzzHardwareConfig
import org.firstinspires.ftc.teamcode.dsl.AresTeleOpBase
import org.firstinspires.ftc.teamcode.hardware.BiobuzzStatusLights
import org.firstinspires.ftc.teamcode.hardware.BiobuzzTurretHardware
import org.firstinspires.ftc.teamcode.shooter.BiobuzzFlywheelController
import org.firstinspires.ftc.teamcode.subsystems.biobuzz_shooter.BiobuzzShooterSubsystem
import org.firstinspires.ftc.teamcode.vision.BiobuzzAutoAimController
import org.firstinspires.ftc.teamcode.vision.BiobuzzTagClusters
import java.util.Locale

/**
 * Safe pit bring-up and calibration OpMode for the 2026-2027 BIOBUZZ robot.
 *
 * Drivetrain outputs remain disabled (`allowGeneratedDrive = false`) and all actuator checks
 * require holding the `left_bumper` deadman switch. Use this OpMode on a restrained robot before
 * setting [BiobuzzHardwareConfig.allowPhysicalHardware] = `true`:
 *
 * - **Y:** Zero Pinpoint + EKF pose to `(0, 0, 0 deg)` for tape-measure +1 m X / +1 m Y / +90 deg CCW checks.
 * - **Dpad Down:** Cycle Limelight 3A MegaTag pipeline through all 4 BIOBUZZ Hive cells (slots `1..4`).
 * - **Back:** Toggle Red / Blue alliance for live ballistic solution preview.
 * - **Left Bumper + Dpad Left / Right:** Jog Axon turret servo by `+/-0.01` to measure center, span, and analog volts.
 * - **Left Bumper + Dpad Up:** Move Axon turret to configured `centerServoPosition`.
 * - **Left Bumper + B / X:** Hold to test closed-loop Hive / Flower flywheel spinup (neutralizes on release).
 */
@TeleOp(name = "BIOBUZZ Pit Bring-Up", group = "BIOBUZZ Diagnostics")
class BiobuzzBringupDiagnosticOpMode : AresTeleOpBase() {
    override val allowGeneratedDrive = false

    var turretHardware: BiobuzzTurretHardware? = null
    var statusLights: BiobuzzStatusLights? = null
    var autoAim: BiobuzzAutoAimController = BiobuzzHardwareConfig.createAutoAimController()
    var flywheelController: BiobuzzFlywheelController = BiobuzzHardwareConfig.createFlywheelController()

    private var benchServoTarget: Double = BiobuzzHardwareConfig.turretCenterServoPosition
    private var selectedPipelineIndex: Int = 0
    private var selectedAlliance: Alliance = Alliance.RED
    private val previewTurretCmd = AxonTurretServoController.TurretCommand()

    private var prevY = false
    private var prevDpadLeft = false
    private var prevDpadRight = false
    private var prevDpadUp = false
    private var prevDpadDown = false
    private var prevBack = false

    override fun define() = teleOp {
        setup {
            if (turretHardware == null) {
                turretHardware = BiobuzzTurretHardware.attach(hardwareMap)
            }
            if (statusLights == null) {
                statusLights = BiobuzzStatusLights.attach(hardwareMap)
            }
            val turretActive = turretHardware?.isReadyForControl == true
            autoAim = BiobuzzHardwareConfig.createAutoAimController(turretCameraActive = turretActive)
            benchServoTarget = turretHardware?.controller?.centerServoPosition
                ?: BiobuzzHardwareConfig.turretCenterServoPosition
            robot.base.limelightIO?.configureMegaTagClusterPipelines(
                pipelines = BiobuzzTagClusters.pipelines,
                uploadMaps = true,
                autoSwitch = false,
                cameraPitchUpRadians = autoAim.cameraPitchUpRadians,
                minUprightAlignment = autoAim.minUprightAlignment,
            )
            selectedPipelineIndex = 0
            robot.base.limelightIO?.selectTargetCluster(BiobuzzTagClusters.pipelines[0].cluster.id)
        }
        onStart {
            autoAim.reset()
            turretHardware?.reset()
            prevY = false
            prevDpadLeft = false
            prevDpadRight = false
            prevDpadUp = false
            prevDpadDown = false
            prevBack = false
        }
        everyLoop {
            val nowMs = RobotClock.currentTimeMillis()
            val store = robot.base.store
            val turretHw = turretHardware
            turretHw?.readFeedback(nowMs)

            // 1. Alliance toggle (Back)
            if (gamepad1.back && !prevBack) {
                selectedAlliance = if (selectedAlliance == Alliance.RED) Alliance.BLUE else Alliance.RED
                store.dispatch(RobotAction.SetAlliance(selectedAlliance))
            }
            prevBack = gamepad1.back

            // 2. Pinpoint & Redux zeroing (Y) for bench tape-measure calibration
            if (gamepad1.y && !prevY) {
                robot.base.resetPose(Pose2d(0.0, 0.0, Rotation2d(0.0)), resetHardware = true)
                statusLights?.triggerResetConfirmation(nowMs)
            }
            prevY = gamepad1.y

            // 3. Limelight MegaTag pipeline cycle (Dpad Down)
            if (gamepad1.dpad_down && !prevDpadDown) {
                selectedPipelineIndex = (selectedPipelineIndex + 1) % BiobuzzTagClusters.pipelines.size
                robot.base.limelightIO?.selectTargetCluster(
                    BiobuzzTagClusters.pipelines[selectedPipelineIndex].cluster.id
                )
            }
            prevDpadDown = gamepad1.dpad_down

            // 4. Deadman-gated actuator tests (Left Bumper must be held)
            val deadmanHeld = gamepad1.left_bumper
            if (deadmanHeld) {
                if (gamepad1.dpad_left && !prevDpadLeft) {
                    benchServoTarget = (benchServoTarget + SERVO_JOG_STEP).coerceIn(0.0, 1.0)
                    turretHw?.commandServo(benchServoTarget)
                }
                if (gamepad1.dpad_right && !prevDpadRight) {
                    benchServoTarget = (benchServoTarget - SERVO_JOG_STEP).coerceIn(0.0, 1.0)
                    turretHw?.commandServo(benchServoTarget)
                }
                if (gamepad1.dpad_up && !prevDpadUp) {
                    benchServoTarget = turretHw?.controller?.centerServoPosition
                        ?: BiobuzzHardwareConfig.turretCenterServoPosition
                    turretHw?.commandServo(benchServoTarget)
                }
            }
            prevDpadLeft = gamepad1.dpad_left
            prevDpadRight = gamepad1.dpad_right
            prevDpadUp = gamepad1.dpad_up

            // 5. Deadman-gated flywheel closed-loop spinup test (neutralizes immediately on release)
            val state = store.state
            val currentShooter = BiobuzzShooterSubsystem.state(state)
            val batteryV = robot.base.powerManager.batteryVoltage
            val targetRpm = when {
                deadmanHeld && gamepad1.b -> HIVE_BENCH_TEST_RPM
                deadmanHeld && gamepad1.x -> FLOWER_BENCH_TEST_RPM
                else -> 0.0
            }
            val targetNominalV = when {
                deadmanHeld && gamepad1.b -> 11.3
                deadmanHeld && gamepad1.x -> 6.4
                else -> 0.0
            }
            val fwCmd = flywheelController.computeDualForTarget(
                targetRpm = targetRpm,
                nominalVoltage = targetNominalV,
                primaryMeasuredTicksPerSec = currentShooter.flywheelVelocity,
                secondaryMeasuredTicksPerSec = currentShooter.flywheel2Velocity,
                primaryAppliedVoltage = currentShooter.flywheelVoltage,
                secondaryAppliedVoltage = currentShooter.flywheel2Voltage,
                batteryVoltage = batteryV,
            )
            if (currentShooter.flywheelVoltage != fwCmd.primaryVoltage ||
                currentShooter.flywheel2Voltage != fwCmd.secondaryVoltage ||
                currentShooter.transferVoltage != 0.0
            ) {
                store.dispatch(
                    RobotAction.UpdateNamedSubsystemState(
                        BiobuzzShooterSubsystem.ID,
                        currentShooter.copy(
                            flywheelVoltage = fwCmd.primaryVoltage,
                            flywheel2Voltage = fwCmd.secondaryVoltage,
                            transferVoltage = 0.0,
                        ),
                    )
                )
            }

            // 6. Live ballistic & camera-lock preview (never commands the servo or shooter)
            val previewSol = if (turretHw != null && turretHw.isReadyForControl) {
                autoAim.solveTurretHiveShot(
                    state = state,
                    turret = turretHw.controller,
                    nowMs = nowMs,
                    preferRedAlliance = selectedAlliance == Alliance.RED,
                    outTurret = previewTurretCmd,
                )
                autoAim.solver.reusableSolution
            } else {
                autoAim.solveHiveShot(
                    state = state,
                    nowMs = nowMs,
                    preferRedAlliance = selectedAlliance == Alliance.RED,
                )
            }

            // Mirror live camera lock / fault / search state onto the goBILDA Prism underbody LEDs
            val lights = statusLights
            val cameraLocked = autoAim.lastAimSource == BiobuzzAutoAimController.AimSource.CAMERA_FINE_TUNED
            val hasBenchFault = fwCmd.hasSyncFault || (turretHw != null && turretHw.isReadyForControl && !turretHw.isFeedbackHealthy)
            lights?.update(
                nowMs = nowMs,
                alliance = selectedAlliance,
                isAiming = cameraLocked || autoAim.isSearchingForTags,
                isCameraLocked = cameraLocked,
                isReadyToFire = cameraLocked && (!deadmanHeld || fwCmd.isReadyToFire),
                isHiveVisiblePassive = autoAim.hasFreshUprightAllianceCluster(state, nowMs, selectedAlliance == Alliance.RED),
                hasFault = hasBenchFault,
                isSearching = autoAim.isSearchingForTags,
            )

            // 7. Live Driver Station telemetry
            val pose = state.drive.poseEstimator.estimatedPose
            val activePipeline = BiobuzzTagClusters.pipelines[selectedPipelineIndex]
            val visibleCluster = state.vision.clusterTargets.minByOrNull { it.rangeMeters }

            telemetry.addData(
                "Power",
                String.format(Locale.US, "Batt=%.2fV Scale=%.2f Deadman=%s", batteryV, robot.base.powerManager.powerScale, if (deadmanHeld) "HELD" else "SAFE"),
            )
            telemetry.addData(
                "Pinpoint",
                String.format(
                    Locale.US,
                    "Src=%s Health=%s X=%.3fm Y=%.3fm H=%.1fdeg",
                    robot.base.activeOdometrySource.name,
                    robot.base.pinpointIO?.healthStatus?.name ?: "NONE",
                    pose.x,
                    pose.y,
                    Math.toDegrees(pose.heading.radians),
                ),
            )
            telemetry.addData(
                "Turret",
                if (turretHw != null) {
                    String.format(
                        Locale.US,
                        "Servo=%s(cmd=%.3f) Analog=%s(%.3fV) Angle=%.1fdeg Vel=%.0fdeg/s Health=%s",
                        if (turretHw.hasServo) "OK" else "MISSING",
                        benchServoTarget,
                        if (turretHw.hasAnalogFeedback) "OK" else "MISSING",
                        turretHw.lastAnalogVolts,
                        Math.toDegrees(turretHw.controller.measuredAngleRadians),
                        Math.toDegrees(turretHw.controller.measuredVelocityRadPerSec),
                        if (turretHw.isFeedbackHealthy) "OK" else "FAULT/STALE",
                    )
                } else {
                    "DISABLED in BiobuzzHardwareConfig"
                },
            )
            telemetry.addData(
                "Limelight",
                if (visibleCluster != null) {
                    String.format(
                        Locale.US,
                        "Slot=P%d(%s) Nearest=%s tags=%d z=%.2fm x=%.2fm up=%.2f(%s) age=%dms | %s",
                        activePipeline.pipelineIndex,
                        activePipeline.cluster.id,
                        visibleCluster.clusterId,
                        visibleCluster.contributingTags,
                        visibleCluster.zMeters,
                        visibleCluster.xMeters,
                        visibleCluster.uprightAlignment(autoAim.cameraPitchUpRadians),
                        if (visibleCluster.isUpright(autoAim.cameraPitchUpRadians, autoAim.minUprightAlignment)) "UP" else "TIPPED/DOWN",
                        (nowMs - visibleCluster.timestampMs).coerceAtLeast(0L),
                        autoAim.formatCameraDiagnostic(),
                    )
                } else {
                    String.format(
                        Locale.US,
                        "Slot=P%d(%s) | %s",
                        activePipeline.pipelineIndex,
                        activePipeline.cluster.id,
                        autoAim.formatCameraDiagnostic(),
                    )
                },
            )
            telemetry.addData(
                "Flywheels",
                String.format(
                    Locale.US,
                    "Tgt=%.0fRPM FW1=%.0fRPM(%.2fV,%.1fA) FW2=%.0fRPM(%.2fV,%.1fA) SyncErr=%.0fRPM %s",
                    fwCmd.primaryTargetRpm,
                    fwCmd.primaryMeasuredRpm,
                    fwCmd.primaryVoltage,
                    currentShooter.flywheelCurrent,
                    fwCmd.secondaryMeasuredRpm,
                    fwCmd.secondaryVoltage,
                    currentShooter.flywheel2Current,
                    fwCmd.syncErrorRpm,
                    when {
                        fwCmd.hasSyncFault -> "SYNC_FAULT!"
                        fwCmd.isReadyToFire -> "READY"
                        else -> "SPINNING/IDLE"
                    },
                ),
            )
            telemetry.addData(
                "AimPreview",
                String.format(
                    Locale.US,
                    "Alliance=%s Src=%s Valid=%s Dist=%.2fm V=%.2fV LED=%s",
                    selectedAlliance.name,
                    autoAim.lastAimSource.name,
                    previewSol.isValid,
                    previewSol.horizontalNozzleDistanceMeters,
                    previewSol.recommendedFlywheelVoltage,
                    lights?.currentState?.name ?: "NONE",
                ),
            )
            telemetry.update()
        }
    }

    companion object {
        const val SERVO_JOG_STEP: Double = 0.01
        const val HIVE_BENCH_TEST_RPM: Double = 4500.0
        const val FLOWER_BENCH_TEST_RPM: Double = 2550.0
    }
}
