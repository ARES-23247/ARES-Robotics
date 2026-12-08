// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.opmodes

import com.areslib.action.RobotAction
import com.areslib.control.ballistics.BiobuzzBallisticSolver
import com.areslib.ftc.FtcBaseRobot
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
import org.firstinspires.ftc.teamcode.shooter.BiobuzzShotTable
import org.firstinspires.ftc.teamcode.subsystems.biobuzz_shooter.BiobuzzShooterSubsystem
import org.firstinspires.ftc.teamcode.vision.BiobuzzAutoAimController
import org.firstinspires.ftc.teamcode.vision.BiobuzzTagClusters
import kotlin.math.abs

/**
 * BIOBUZZ TeleOp OpMode.
 *
 * Drivetrain, intake, dual-flywheel shooter, reducers, IO, and base bindings come from the
 * canonical `.ares` Robot Builder documents.
 *
 * - **`left_bumper` / `right_bumper`:** Two-stage Pinpoint odometry + Limelight fine-tune Hive / Flower
 *   auto-aim, synced dual-motor flywheel RPM control, Axon turret aiming (with bounded tag search and
 *   tipped-cell opposite redirect when `turret_servo` + `turret_analog` are present), and feeder interlock.
 * - **`Y`:** Quick heading-only Pinpoint/EKF reset (robot facing straight away from your driver wall).
 * - **`dpad_left`:** Full `(X, Y, Heading)` bumper-flush reset in your alliance's **Scoring corner**.
 * - **`dpad_right`:** Full `(X, Y, Heading)` bumper-flush reset in your alliance's **Audience corner**.
 * - **goBILDA Prism (`"prism"`):** Live lock-on & fault underbody LEDs (`SOLID_GREEN` locked & ready,
 *   `PULSE_GREEN` camera locked / spinning up, `PULSE_YELLOW` searching, `SOLID_YELLOW` odometry aim,
 *   `SOLID_CYAN` passive Hive in view, `SOLID_WHITE` reset confirmed, `EMERGENCY_LIGHTS` sync/wire fault).
 */
@TeleOp(name = "BIOBUZZ TeleOp", group = "BIOBUZZ")
class ARESStarterTeleOp : AresTeleOpBase() {
    override val allowGeneratedDrive = true
    var useMegaTagClusterPipelines: Boolean = false
    /**
     * Optional alliance scope for MegaTag cluster mode. When set, only that alliance's two Hive
     * cell pipelines are configured so blind fallback toggling alternates strictly between your
     * own alliance's two cells (slots 1<->2 for Red, 3<->4 for Blue).
     */
    var megaTagAllianceFilter: Alliance? = null
    var autoAim: BiobuzzAutoAimController = BiobuzzHardwareConfig.createAutoAimController()
    var flywheelController: BiobuzzFlywheelController = BiobuzzHardwareConfig.createFlywheelController()
    var turretHardware: BiobuzzTurretHardware? = null
    var statusLights: BiobuzzStatusLights? = null

    private var autoAimActiveLastLoop = false
    private var prevResetHeadingY = false
    private var prevResetScoringCorner = false
    private var prevResetAudienceCorner = false
    private var lastDispatchedPrismUs = -1

    override fun define() = teleOp {
        setup {
            check(!FtcBaseRobot.isAndroid || BiobuzzHardwareConfig.allowPhysicalHardware) {
                "Run 'BIOBUZZ Pit Bring-Up' first, then set BiobuzzHardwareConfig.allowPhysicalHardware = true."
            }
            if (turretHardware == null) {
                turretHardware = BiobuzzTurretHardware.attach(hardwareMap)
            }
            if (statusLights == null) {
                statusLights = BiobuzzStatusLights.attach(hardwareMap)
            }
            val turretActive = turretHardware?.isReadyForControl == true
            autoAim = BiobuzzHardwareConfig.createAutoAimController(turretCameraActive = turretActive)
            if (useMegaTagClusterPipelines) {
                val configuredPipelines = megaTagAllianceFilter?.let(BiobuzzTagClusters::pipelinesForAlliance)
                    ?: BiobuzzTagClusters.pipelines
                robot.base.limelightIO?.configureMegaTagClusterPipelines(
                    pipelines = configuredPipelines,
                    uploadMaps = true,
                    autoSwitch = true,
                    cameraPitchUpRadians = autoAim.cameraPitchUpRadians,
                    minUprightAlignment = autoAim.minUprightAlignment,
                )
            } else {
                robot.base.limelightIO?.configureTargetClusters(BiobuzzTagClusters.clusters)
            }
        }
        onStart {
            generatedHeadingLock = false
            autoAimActiveLastLoop = false
            prevResetHeadingY = false
            prevResetScoringCorner = false
            prevResetAudienceCorner = false
            lastDispatchedPrismUs = -1
            autoAim.reset()
            turretHardware?.reset()
        }
        everyLoop {
            val nowMs = RobotClock.currentTimeMillis()
            val turretHw = turretHardware
            // Read the Axon analog feedback wire once per loop so capture-time turret angles stay fresh.
            turretHw?.readFeedback(nowMs)

            val store = robot.base.store
            val state = store.state
            val alliance = megaTagAllianceFilter ?: state.drive.alliance

            // --- Driver odometry recovery resets (instant software offset, no IMU pause) ---
            val resetHeading = gamepad1.y && !prevResetHeadingY
            val resetScoring = gamepad1.dpad_left && !prevResetScoringCorner
            val resetAudience = gamepad1.dpad_right && !prevResetAudienceCorner
            prevResetHeadingY = gamepad1.y
            prevResetScoringCorner = gamepad1.dpad_left
            prevResetAudienceCorner = gamepad1.dpad_right

            if (resetHeading || resetScoring || resetAudience) {
                val currentPose = state.drive.poseEstimator.estimatedPose
                val corner = BiobuzzHardwareConfig.cornerResetCenterOffsetMeters
                val targetPose = when {
                    resetScoring -> if (alliance == Alliance.RED) {
                        Pose2d(-corner, corner, Rotation2d(0.0))
                    } else {
                        Pose2d(corner, -corner, Rotation2d(Math.PI))
                    }
                    resetAudience -> if (alliance == Alliance.RED) {
                        Pose2d(corner, corner, Rotation2d(Math.PI))
                    } else {
                        Pose2d(-corner, -corner, Rotation2d(0.0))
                    }
                    else -> {
                        // Red driver station is North (+Y) -> facing away is -90 deg; Blue is South (-Y) -> +90 deg.
                        val awayHeading = if (alliance == Alliance.RED) -Math.PI * 0.5 else Math.PI * 0.5
                        Pose2d(currentPose.x, currentPose.y, Rotation2d(awayHeading))
                    }
                }
                robot.base.resetPose(targetPose, resetHardware = false)
                autoAim.clearSearchState()
                statusLights?.triggerResetConfirmation(nowMs)
            }

            val batteryV = robot.base.powerManager.batteryVoltage
            val currentShooter = BiobuzzShooterSubsystem.state(state)
            val aimHive = gamepad1.left_bumper
            val aimFlower = gamepad1.right_bumper
            var readyToFire = false
            var hasFault = false

            if (aimHive || aimFlower) {
                val targetFlower = !aimHive
                if (turretHw != null && turretHw.isReadyForControl) {
                    val turretCmd = if (aimHive) {
                        autoAim.solveTurretHiveShot(
                            state = state,
                            turret = turretHw.controller,
                            nowMs = nowMs,
                            preferRedAlliance = megaTagAllianceFilter?.let { it == Alliance.RED },
                        )
                    } else {
                        autoAim.solveTurretFlowerShot(state, turretHw.controller, nowMs)
                    }
                    // If a tipped Hive cell redirected search to the opposite cell, nudge Limelight's pipeline too.
                    autoAim.searchSuggestedClusterId?.let { suggestedId ->
                        robot.base.limelightIO?.selectTargetCluster(suggestedId)
                    }
                    val solution = autoAim.solver.reusableSolution
                    if (solution.isValid) {
                        turretHw.commandServo(turretCmd.servoPosition)
                        val fw = flywheelController.computeDualForShot(
                            solution = solution,
                            targetFlower = targetFlower,
                            primaryMeasuredTicksPerSec = currentShooter.flywheelVelocity,
                            secondaryMeasuredTicksPerSec = currentShooter.flywheel2Velocity,
                            primaryAppliedVoltage = currentShooter.flywheelVoltage,
                            secondaryAppliedVoltage = currentShooter.flywheel2Voltage,
                            batteryVoltage = batteryV,
                        )
                        readyToFire = turretCmd.isAtPosition && fw.isReadyToFire
                        hasFault = fw.hasSyncFault || !turretHw.isFeedbackHealthy
                        val gatedFeeder = if (gamepad1.right_trigger > 0.05f) {
                            if (readyToFire) {
                                gamepad1.right_trigger.toDouble() * 12.0
                            } else {
                                0.0
                            }
                        } else {
                            currentShooter.transferVoltage
                        }
                        store.dispatch(
                            RobotAction.UpdateNamedSubsystemState(
                                BiobuzzShooterSubsystem.ID,
                                currentShooter.copy(
                                    flywheelVoltage = fw.primaryVoltage,
                                    flywheel2Voltage = fw.secondaryVoltage,
                                    transferVoltage = gatedFeeder,
                                ),
                            )
                        )
                    } else {
                        hasFault = !turretHw.isFeedbackHealthy
                    }
                } else {
                    val solution = if (aimHive) {
                        autoAim.solveHiveShot(
                            state = state,
                            nowMs = nowMs,
                            preferRedAlliance = megaTagAllianceFilter?.let { it == Alliance.RED },
                        )
                    } else {
                        autoAim.solveNearestFlowerShot(state)
                    }
                    if (solution.isValid) {
                        val fw = flywheelController.computeDualForShot(
                            solution = solution,
                            targetFlower = targetFlower,
                            primaryMeasuredTicksPerSec = currentShooter.flywheelVelocity,
                            secondaryMeasuredTicksPerSec = currentShooter.flywheel2Velocity,
                            primaryAppliedVoltage = currentShooter.flywheelVoltage,
                            secondaryAppliedVoltage = currentShooter.flywheel2Voltage,
                            batteryVoltage = batteryV,
                        )
                        val aimed = abs(solution.headingErrorRadians) <=
                            BiobuzzBallisticSolver.DEFAULT_HEADING_TOLERANCE_RAD
                        readyToFire = aimed && fw.isReadyToFire
                        hasFault = fw.hasSyncFault
                        val gatedFeeder = if (gamepad1.right_trigger > 0.05f) {
                            if (readyToFire) {
                                gamepad1.right_trigger.toDouble() * 12.0
                            } else {
                                0.0
                            }
                        } else {
                            currentShooter.transferVoltage
                        }
                        store.dispatch(
                            RobotAction.UpdateNamedSubsystemState(
                                BiobuzzShooterSubsystem.ID,
                                currentShooter.copy(
                                    flywheelVoltage = fw.primaryVoltage,
                                    flywheel2Voltage = fw.secondaryVoltage,
                                    transferVoltage = gatedFeeder,
                                ),
                            )
                        )
                        val pose = state.drive.poseEstimator.estimatedPose
                        val omega = autoAim.computeAimOmegaRadiansPerSecond(pose, solution)
                        store.dispatch(
                            RobotAction.JoystickDriveIntent(
                                targetXVelocity = state.drive.xVelocityMetersPerSecond,
                                targetYVelocity = state.drive.yVelocityMetersPerSecond,
                                targetAngularVelocity = omega,
                                timestampMs = nowMs,
                                isFieldCentric = true,
                                fromHeadingHold = true,
                            )
                        )
                    }
                }
                autoAimActiveLastLoop = true
            } else {
                if (autoAimActiveLastLoop) {
                    autoAim.clearSearchState()
                    if (!gamepad1.b && !gamepad1.x) {
                        store.dispatch(
                            RobotAction.UpdateNamedSubsystemState(
                                BiobuzzShooterSubsystem.ID,
                                currentShooter.copy(flywheelVoltage = 0.0, flywheel2Voltage = 0.0),
                            )
                        )
                    }
                    autoAimActiveLastLoop = false
                } else {
                    // Keep both flywheel motors synced during manual B / X preset presses as well.
                    val manualNominalV = when {
                        gamepad1.b -> MANUAL_HIVE_VOLTAGE
                        gamepad1.x -> MANUAL_FLOWER_VOLTAGE
                        else -> 0.0
                    }
                    if (manualNominalV > 0.0) {
                        val manualRpm = BiobuzzShotTable.DEFAULT_MAX_FLYWHEEL_RPM_AT_12V * (manualNominalV / 12.0)
                        val fw = flywheelController.computeDualForTarget(
                            targetRpm = manualRpm,
                            nominalVoltage = manualNominalV,
                            primaryMeasuredTicksPerSec = currentShooter.flywheelVelocity,
                            secondaryMeasuredTicksPerSec = currentShooter.flywheel2Velocity,
                            primaryAppliedVoltage = currentShooter.flywheelVoltage,
                            secondaryAppliedVoltage = currentShooter.flywheel2Voltage,
                            batteryVoltage = batteryV,
                        )
                        hasFault = fw.hasSyncFault
                        if (currentShooter.flywheelVoltage != fw.primaryVoltage ||
                            currentShooter.flywheel2Voltage != fw.secondaryVoltage
                        ) {
                            store.dispatch(
                                RobotAction.UpdateNamedSubsystemState(
                                    BiobuzzShooterSubsystem.ID,
                                    currentShooter.copy(
                                        flywheelVoltage = fw.primaryVoltage,
                                        flywheel2Voltage = fw.secondaryVoltage,
                                    ),
                                )
                            )
                        }
                    } else if (currentShooter.flywheel2Voltage != 0.0) {
                        store.dispatch(
                            RobotAction.UpdateNamedSubsystemState(
                                BiobuzzShooterSubsystem.ID,
                                currentShooter.copy(flywheel2Voltage = 0.0),
                            )
                        )
                    }
                }
            }

            // --- goBILDA Prism underbody / lock-on status LEDs ---
            val lights = statusLights
            if (lights != null) {
                val isCameraLocked = (aimHive || aimFlower) &&
                    autoAim.lastAimSource == BiobuzzAutoAimController.AimSource.CAMERA_FINE_TUNED
                val passiveVisible = !(aimHive || aimFlower) && autoAim.hasFreshUprightAllianceCluster(
                    state = state,
                    nowMs = nowMs,
                    preferRedAlliance = alliance == Alliance.RED,
                )
                val preset = lights.update(
                    nowMs = nowMs,
                    alliance = alliance,
                    isAiming = aimHive || aimFlower,
                    isCameraLocked = isCameraLocked,
                    isReadyToFire = readyToFire,
                    isHiveVisiblePassive = passiveVisible,
                    hasFault = hasFault,
                    isSearching = autoAim.isSearchingForTags,
                )
                if (preset.pulseWidthUs != lastDispatchedPrismUs) {
                    lastDispatchedPrismUs = preset.pulseWidthUs
                    store.dispatch(
                        RobotAction.SetPrismDriver(lights.hardwareName, preset.pulseWidthUs, nowMs)
                    )
                }
            }
        }
    }

    companion object {
        const val MANUAL_HIVE_VOLTAGE: Double = 12.0
        const val MANUAL_FLOWER_VOLTAGE: Double = 6.372413793103449
    }
}
