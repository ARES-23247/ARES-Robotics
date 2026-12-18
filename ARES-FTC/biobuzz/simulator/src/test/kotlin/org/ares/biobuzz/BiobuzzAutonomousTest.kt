package org.ares.biobuzz

import com.areslib.action.RobotAction
import com.areslib.control.turret.AxonTurretServoController
import com.areslib.math.estimation.PoseEstimatorSnapshot
import com.areslib.math.geometry.Pose2d
import com.areslib.math.geometry.Rotation2d
import com.areslib.math.geometry.Translation2d
import com.areslib.networktables.NT4Instance
import com.areslib.pathing.CommandKey
import com.areslib.pathing.NamedCommands
import com.areslib.pathing.PathPlannerParser
import com.areslib.routine.RoutineAlliance
import com.areslib.routine.RoutineStepKind
import com.areslib.sequencer.TaskResources
import com.areslib.sim.model.MecanumRobotDouble
import com.areslib.sim.opmode.SimOpModeRunner
import com.areslib.state.Alliance
import com.areslib.state.DriveState
import com.areslib.state.RobotFieldManager
import com.areslib.state.RobotState
import com.areslib.state.SuperstructureState
import com.areslib.util.RobotClock
import com.qualcomm.robotcore.hardware.DcMotorEx
import org.firstinspires.ftc.teamcode.auto.BiobuzzAimAndShootTask
import org.firstinspires.ftc.teamcode.auto.BiobuzzAutoCapabilities
import org.firstinspires.ftc.teamcode.dsl.FtcFieldEnvelope
import org.firstinspires.ftc.teamcode.dsl.isFtcRobotPathSweepCollisionFree
import org.firstinspires.ftc.teamcode.dsl.validateFtcAutonomousBounds
import org.firstinspires.ftc.teamcode.generated.GeneratedAresProject
import org.firstinspires.ftc.teamcode.opmodes.ARESStarterAuto
import org.firstinspires.ftc.teamcode.subsystems.biobuzz_shooter.BiobuzzShooterState
import org.firstinspires.ftc.teamcode.subsystems.biobuzz_shooter.BiobuzzShooterSubsystem
import org.firstinspires.ftc.teamcode.vision.BiobuzzAutoAimController
import org.junit.After
import org.junit.Test
import kotlin.test.*

class BiobuzzAutonomousTest {
    @After
    fun cleanup() {
        NT4Instance.defaultInstance.closeServer()
        RobotClock.useSystemTime()
    }

    @Test
    fun `all four field-geometry autos pass obstacle sweep preflight and descending-arc Hive ballistics`() {
        val field = BiobuzzField.document()
        RobotFieldManager.setActiveConfig(field)
        val envelope = FtcFieldEnvelope(
            fieldWidthMeters = field.resolvedWidthMeters,
            fieldHeightMeters = field.resolvedHeightMeters,
            robotLengthMeters = GeneratedAresProject.ROBOT_LENGTH_METERS,
            robotWidthMeters = GeneratedAresProject.ROBOT_WIDTH_METERS,
        )

        val expectedIds = listOf(
            "biobuzz-red-scoring",
            "biobuzz-red-audience",
            "biobuzz-blue-scoring",
            "biobuzz-blue-audience",
        )
        // Teams can add routines with other purposes. Check every bundled Hive routine in catalog order.
        val hiveEntries = GeneratedAresProject.autonomousEntries.filter { it.entryId in expectedIds }
        assertEquals(expectedIds, hiveEntries.map { it.entryId })

        val autoAim = BiobuzzAutoAimController()
        for (entry in GeneratedAresProject.autonomousEntries) {
            val alliance = when (entry.authoredAlliance) {
                RoutineAlliance.RED -> Alliance.RED
                RoutineAlliance.BLUE -> Alliance.BLUE
            }
            val violations = validateFtcAutonomousBounds(
                entry = entry,
                routines = GeneratedAresProject.routines,
                envelope = envelope,
                selectedAlliance = alliance,
            )
            assertTrue(
                violations.isEmpty(),
                "Auto '${entry.entryId}' failed field/obstacle preflight: $violations",
            )

            // Verify every runtime Hermite spline between consecutive DRIVE_TO steps also passes
            // isFtcRobotPathSweepCollisionFree against all BIOBUZZ obstacles and wall bounds.
            val routine = requireNotNull(GeneratedAresProject.routines[entry.routineId])
            var cursor = Pose2d(
                entry.startingPose.xMeters,
                entry.startingPose.yMeters,
                Rotation2d(entry.startingPose.headingRadians),
            )
            for (step in routine.steps) {
                if (step.kind != RoutineStepKind.DRIVE_TO) continue
                val target = requireNotNull(step.drive).target
                val nextPose = Pose2d(target.xMeters, target.yMeters, Rotation2d(target.headingRadians))
                val path = PathPlannerParser.generatePath(
                    points = listOf(Translation2d(cursor.x, cursor.y), Translation2d(nextPose.x, nextPose.y)),
                    startHeading = cursor.heading,
                    endHeading = nextPose.heading,
                    maxVelocityMps = 1.5,
                    maxAccelerationMps2 = 1.5,
                )
                assertTrue(
                    isFtcRobotPathSweepCollisionFree(path, envelope, field.obstacles),
                    "Auto '${entry.entryId}' Hermite spline for '${step.stepId}' (${cursor.x},${cursor.y}) -> (${nextPose.x},${nextPose.y}) clips wall or obstacle",
                )
                cursor = nextPose
            }

            if (entry !in hiveEntries) continue
            // Verify starting pose is inside the descending-arc Hive shooting sweet spot for that alliance & half.
            autoAim.reset()
            val startState = RobotState(
                drive = DriveState(
                    alliance = alliance,
                    poseEstimator = PoseEstimatorSnapshot(
                        estimatedPoseX = entry.startingPose.xMeters,
                        estimatedPoseY = entry.startingPose.yMeters,
                        estimatedPoseHeading = entry.startingPose.headingRadians,
                    ),
                ),
            )
            val sol = autoAim.solveOdometryHiveShot(startState)
            assertTrue(sol.isValid, "Auto '${entry.entryId}' starting pose must have a valid Hive shot")
            assertTrue(sol.isDescendingArc, "Auto '${entry.entryId}' shot must enter Hive on descending arc")
            assertTrue(sol.isWithinVoltageBounds, "Auto '${entry.entryId}' shot must fit flywheel voltage bounds")
        }
    }

    @Test
    fun `BiobuzzAimAndShootTask in Axon turret mode gates feeder on analog feedback and neutralizes on end`() {
        RobotClock.useMockTime(1000L)
        val turret = AxonTurretServoController(
            centerServoPosition = 0.5,
            turretRadiansPerServoUnit = Math.toRadians(360.0),
            analogCenterVolts = 1.65,
            turretRadiansPerVolt = Math.toRadians(355.0) / 3.3,
        )
        val autoAim = BiobuzzAutoAimController(cameraMountedOnTurret = true)
        var lastServoCommand = Double.NaN
        BiobuzzAutoCapabilities.registerAll(
            autoAim = autoAim,
            turret = turret,
            turretServoSetter = { lastServoCommand = it },
        )

        // All 5 BIOBUZZ actions must resolve via NamedCommands.
        for (key in listOf(
            "biobuzz.intake.start",
            "biobuzz.intake.stop",
            "biobuzz.shoot.hive",
            "biobuzz.shoot.flower",
            "biobuzz.shooter.stop",
        )) {
            assertNotNull(NamedCommands.create(CommandKey(key), 1000L), "Missing NamedCommand '$key'")
        }

        val task = BiobuzzAimAndShootTask(
            name = "Test Turret Shoot Hive",
            autoAim = autoAim,
            targetFlower = false,
            turret = turret,
            turretServoSetter = { lastServoCommand = it },
            maxDurationMs = 2000L,
            feedDurationMs = 200L,
        )
        assertEquals(BiobuzzAutoCapabilities.SHOOTER_RESOURCES, task.requiredResources, "Turret shot must not lock DRIVE")

        fun stateWithFlywheel(flywheelV: Double): RobotState = RobotState(
            drive = DriveState(
                alliance = Alliance.RED,
                poseEstimator = PoseEstimatorSnapshot(-1.49, 1.49, 0.0),
            ),
            superstructure = SuperstructureState(
                subsystems = mapOf(
                    BiobuzzShooterSubsystem.ID to BiobuzzShooterState(
                        flywheelVoltage = flywheelV,
                        transferVoltage = 0.0,
                    )
                ),
            ),
        )

        // Turret is at 0 rad (not yet aimed at Hive) -> flywheel spins up, feeder stays 0 V, servo commanded!
        assertTrue(turret.updateFeedback(1.65, 1000L))
        task.initialize(stateWithFlywheel(0.0))
        val actionsSpinup = task.execute(stateWithFlywheel(0.0), 0L)
        assertTrue(lastServoCommand.isFinite() && lastServoCommand != 0.5)
        val spinupState = actionsSpinup.filterIsInstance<RobotAction.UpdateNamedSubsystemState>()
            .single().state as BiobuzzShooterState
        assertTrue(spinupState.flywheelVoltage > 10.0)
        assertEquals(0.0, spinupState.transferVoltage, 1e-12)

        // Settle analog feedback onto target angle & bring flywheel up to speed -> feeder unlocks!
        val targetAngle = turret.reusableCommand.targetAngleRadians
        val targetVolts = turret.analogCenterVolts + targetAngle / turret.turretRadiansPerVolt
        var t = 1020L
        repeat(10) {
            assertTrue(turret.updateFeedback(targetVolts, t))
            t += 20L
        }
        RobotClock.useMockTime(t - 20L)
        val actionsReady = task.execute(stateWithFlywheel(spinupState.flywheelVoltage), 200L)
        val readyState = actionsReady.filterIsInstance<RobotAction.UpdateNamedSubsystemState>()
            .single().state as BiobuzzShooterState
        assertEquals(12.0, readyState.transferVoltage, 1e-12)
        assertFalse(task.isCompleted(stateWithFlywheel(spinupState.flywheelVoltage), 200L))

        // After feedDurationMs (200 ms) of active feeding -> completes and neutralizes shooter to 0 V!
        RobotClock.useMockTime(t + 200L)
        assertTrue(turret.updateFeedback(targetVolts, t + 200L))
        val actionsDone = task.execute(stateWithFlywheel(spinupState.flywheelVoltage), 420L)
        val doneState = actionsDone.filterIsInstance<RobotAction.UpdateNamedSubsystemState>()
            .single().state as BiobuzzShooterState
        assertEquals(0.0, doneState.flywheelVoltage, 1e-12)
        assertEquals(0.0, doneState.transferVoltage, 1e-12)
        assertTrue(task.isCompleted(stateWithFlywheel(0.0), 420L))

        // Interrupted end also neutralizes safely.
        val interrupted = task.end(stateWithFlywheel(11.0), interrupted = true)
        val interruptedState = interrupted.filterIsInstance<RobotAction.UpdateNamedSubsystemState>()
            .single().state as BiobuzzShooterState
        assertEquals(0.0, interruptedState.flywheelVoltage, 1e-12)
        assertEquals(0.0, interruptedState.transferVoltage, 1e-12)
    }

    @Test
    fun `ARESStarterAuto initializes MegaTag clusters runs default field-geometry auto and stops safely`() {
        RobotClock.useMockTime(2000L)
        val hardware = MecanumRobotDouble()
        val opMode = ARESStarterAuto()
        val lifecycle = requireNotNull(SimOpModeRunner.createOpModeInstance(opMode, null))
        try {
            lifecycle.initialize(hardware.hardwareMap)
            assertEquals(setOf(1, 2, 3, 4), hardware.limelight.uploadedFieldmaps.keys)
            lifecycle.start()
            repeat(5) { step ->
                RobotClock.useMockTime(2020L + step * 20L)
                hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
                lifecycle.tick()
            }
            lifecycle.stop()
            val intake = hardware.hardwareMap.get(DcMotorEx::class.java, "intake")
            val flywheel = hardware.hardwareMap.get(DcMotorEx::class.java, "flywheel")
            val transfer = hardware.hardwareMap.get(DcMotorEx::class.java, "transfer")
            assertEquals(0.0, intake.power, 1e-12)
            assertEquals(0.0, flywheel.power, 1e-12)
            assertEquals(0.0, transfer.power, 1e-12)
            assertEquals(0.0, hardware.fl.power, 1e-12)
        } finally {
            lifecycle.stop()
        }
    }
}
