package org.ares.biobuzz

import com.areslib.action.RobotAction
import com.areslib.control.ballistics.BiobuzzBallisticSolver
import com.areslib.ftc.FtcBaseRobot
import com.areslib.hardware.actuator.PrismPwmPreset
import com.areslib.hardware.vision.ClusterTargetSnapshot
import com.areslib.math.estimation.PoseEstimatorSnapshot
import com.areslib.networktables.NT4Instance
import com.areslib.sim.model.MecanumRobotDouble
import com.areslib.sim.model.SimServo
import com.areslib.sim.opmode.SimOpModeRunner
import com.areslib.state.Alliance
import com.areslib.state.DriveState
import com.areslib.state.RobotState
import com.areslib.state.VisionState
import com.areslib.util.RobotClock
import com.qualcomm.robotcore.hardware.AnalogInput
import com.qualcomm.robotcore.hardware.DcMotorEx
import org.firstinspires.ftc.teamcode.config.BiobuzzHardwareConfig
import org.firstinspires.ftc.teamcode.generated.drivebase.GeneratedAresDrivebaseConfig
import org.firstinspires.ftc.teamcode.hardware.BiobuzzStatusLights
import org.firstinspires.ftc.teamcode.hardware.BiobuzzTurretHardware
import org.firstinspires.ftc.teamcode.opmodes.ARESStarterTeleOp
import org.firstinspires.ftc.teamcode.opmodes.BiobuzzBringupDiagnosticOpMode
import org.firstinspires.ftc.teamcode.shooter.BiobuzzFlywheelController
import org.firstinspires.ftc.teamcode.shooter.BiobuzzShotPoint
import org.firstinspires.ftc.teamcode.shooter.BiobuzzShotTable
import org.firstinspires.ftc.teamcode.vision.BiobuzzAutoAimController
import org.junit.After
import org.junit.Test
import kotlin.test.*

class BiobuzzHardwareReadinessTest {
    private class MockAnalogInput(var simulatedVolts: Double = 1.65) : AnalogInput() {
        override val voltage: Double get() = simulatedVolts
    }

    @After
    fun cleanup() {
        NT4Instance.defaultInstance.closeServer()
        RobotClock.useSystemTime()
    }

    @Test
    fun `generated BIOBUZZ drivetrain uses Pinpoint primary odometry with IMU fallback`() {
        assertEquals("PINPOINT", GeneratedAresDrivebaseConfig.Localization.PRIMARY_ODOMETRY.KIND)
        assertEquals("ftc.localization.pinpoint", GeneratedAresDrivebaseConfig.Localization.HEADING_SOURCE_UID)

        RobotClock.useMockTime(1000L)
        val hardware = MecanumRobotDouble()
        val opMode = ARESStarterTeleOp()
        val lifecycle = requireNotNull(SimOpModeRunner.createOpModeInstance(opMode, null))
        try {
            lifecycle.initialize(hardware.hardwareMap)
            val robot = requireNotNull(FtcBaseRobot.activeInstance)
            assertNotNull(robot.pinpointIO, "Pinpoint primary odometry must instantiate PinpointIO")
            lifecycle.start()
            RobotClock.useMockTime(1020L)
            hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
            lifecycle.tick()
            assertNotNull(robot.pinpointIO)
        } finally {
            lifecycle.stop()
        }
    }

    @Test
    fun `closed-loop flywheel controller interpolates shot table compensates battery sag and gates readiness`() {
        val table = BiobuzzShotTable(
            hivePoints = listOf(
                BiobuzzShotPoint(1.40, 4200.0, 10.5),
                BiobuzzShotPoint(1.80, 4600.0, 11.5),
            ),
            flowerPoints = listOf(
                BiobuzzShotPoint(0.60, 2200.0, 5.5),
                BiobuzzShotPoint(1.40, 3000.0, 7.5),
            ),
        )
        val midHive = table.lookupHive(1.60)
        assertEquals(4400.0, midHive.targetRpm, 1e-6)
        assertEquals(11.0, midHive.nominalVoltage, 1e-6)
        assertFalse(midHive.clampedToTableBounds)

        val lowClamp = table.lookupFlower(0.20)
        assertEquals(2200.0, lowClamp.targetRpm, 1e-6)
        assertTrue(lowClamp.clampedToTableBounds)

        val controller = BiobuzzFlywheelController(
            shotTable = table,
            encoderTicksPerRevolution = 28.0,
            useClosedLoopVelocity = true,
            kSVolts = 0.35,
            kVVoltsPerRpm = 0.0022,
            kPVoltsPerRpm = 0.0020,
            speedToleranceRpm = 100.0,
        )

        // Slow encoder -> closed-loop boosts voltage and blocks feeder (isAtSpeed == false)
        val slowTicks = controller.rpmToTicksPerSecond(3000.0)
        val cmdLowBatt = controller.computeForTarget(
            targetRpm = 4200.0,
            nominalVoltage = 10.5,
            measuredTicksPerSecond = slowTicks,
            appliedFlywheelVoltage = 10.5,
            batteryVoltage = 11.0,
            encoderFeedbackAvailable = true,
            out = BiobuzzFlywheelController.FlywheelCommand(),
        )
        val cmdHighBatt = controller.computeForTarget(
            targetRpm = 4200.0,
            nominalVoltage = 10.5,
            measuredTicksPerSecond = slowTicks,
            appliedFlywheelVoltage = 10.5,
            batteryVoltage = 13.2,
            encoderFeedbackAvailable = true,
            out = BiobuzzFlywheelController.FlywheelCommand(),
        )
        assertTrue(cmdLowBatt.usedClosedLoopEncoder)
        assertFalse(cmdLowBatt.isAtSpeed)
        assertTrue(cmdLowBatt.commandedVoltage > cmdHighBatt.commandedVoltage, "Lower battery must boost command voltage")
        assertTrue(cmdLowBatt.commandedVoltage <= 12.0)

        // At target RPM -> unlocks feeder (isAtSpeed == true)
        val atSpeedTicks = controller.rpmToTicksPerSecond(4180.0)
        val cmdReady = controller.computeForTarget(
            targetRpm = 4200.0,
            nominalVoltage = 10.5,
            measuredTicksPerSecond = atSpeedTicks,
            appliedFlywheelVoltage = 10.5,
            batteryVoltage = 12.0,
            encoderFeedbackAvailable = true,
        )
        assertTrue(cmdReady.isAtSpeed)

        // Zero target or invalid battery fails closed to 0 V
        val cmdZero = controller.computeForTarget(0.0, 0.0, atSpeedTicks, 10.5, batteryVoltage = 0.0)
        assertEquals(0.0, cmdZero.commandedVoltage, 1e-12)
        assertFalse(cmdZero.isAtSpeed)

        // Default ballistic table covers Hive descending-arc range cleanly
        val defaultTable = BiobuzzShotTable.defaultBallisticTable(BiobuzzBallisticSolver())
        val hive165 = defaultTable.lookupHive(1.37)
        assertTrue(hive165.nominalVoltage in 10.0..12.0)
    }

    @Test
    fun `ARESStarterTeleOp drives wired Axon turret hardware and fails closed on disconnected analog wire`() {
        RobotClock.useMockTime(3000L)
        val hardware = MecanumRobotDouble()
        val simServo = SimServo()
        val analog = MockAnalogInput(1.65)
        val turretController = BiobuzzHardwareConfig.createTurretController()
        val turretHw = BiobuzzTurretHardware(turretController, simServo, analog)

        val opMode = ARESStarterTeleOp().apply {
            turretHardware = turretHw
        }
        val lifecycle = requireNotNull(SimOpModeRunner.createOpModeInstance(opMode, null))
        try {
            lifecycle.initialize(hardware.hardwareMap)
            val robot = requireNotNull(FtcBaseRobot.activeInstance)
            robot.store.dispatch(RobotAction.SetAlliance(Alliance.RED))
            lifecycle.start()
            robot.resetPose(com.areslib.math.geometry.Pose2d(-1.49, 1.49, com.areslib.math.geometry.Rotation2d(0.0)), resetHardware = true)

            // Hold Hive aim + feed trigger while turret analog is still centered (not aimed yet).
            // Pinpoint raw pos stays at (0, 0) because resetPose(..., resetHardware = true) holds the (-1.49, 1.49) offset.
            opMode.gamepad1.left_bumper = true
            opMode.gamepad1.right_trigger = 1.0f
            RobotClock.useMockTime(3020L)
            hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
            lifecycle.tick()

            assertTrue(turretHw.isFeedbackHealthy)
            assertTrue(simServo.position != 0.5, "Axon turret servo must command toward Red Hive cell")
            val transfer = hardware.hardwareMap.get(DcMotorEx::class.java, "transfer")
            assertEquals(0.0, transfer.power, 1e-12, "Feeder must stay locked while turret is away from target")

            // Settle analog wire onto target angle & tick until velocity filter decays and flywheel is ready
            val targetAngle = turretController.reusableCommand.targetAngleRadians
            analog.simulatedVolts = turretController.analogCenterVolts +
                (targetAngle / turretController.turretRadiansPerVolt) * turretController.analogDirection
            var t = 3040L
            repeat(12) {
                RobotClock.useMockTime(t)
                hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
                lifecycle.tick()
                t += 20L
            }
            val cmd = turretController.reusableCommand
            assertTrue(
                cmd.isAtPosition,
                "Settled analog wire must report turret at position (pose=${robot.store.state.drive.poseEstimator.estimatedPose}, " +
                    "validSol=${opMode.autoAim.solver.reusableSolution.isValid}, errDeg=${Math.toDegrees(cmd.angleErrorRadians)}, " +
                    "velDegS=${Math.toDegrees(cmd.measuredVelocityRadPerSec)}, fbValid=${cmd.isFeedbackValid}, inLim=${cmd.isWithinLimits})"
            )
            assertTrue(transfer.power > 0.9, "Feeder must unlock once turret analog wire and flywheel are ready")

            // Simulate broken/unplugged analog wire (0.0 V) -> must fail closed and immediately lock feeder!
            analog.simulatedVolts = 0.0
            RobotClock.useMockTime(t)
            hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
            lifecycle.tick()
            assertFalse(turretHw.isFeedbackHealthy)
            assertEquals(0.0, transfer.power, 1e-12, "Disconnected analog wire must fail-closed and stop feeder")
        } finally {
            lifecycle.stop()
        }
    }

    @Test
    fun `BiobuzzBringupDiagnosticOpMode enforces deadman gating and cycles Limelight pipelines`() {
        RobotClock.useMockTime(4000L)
        val hardware = MecanumRobotDouble()
        val simServo = SimServo()
        val analog = MockAnalogInput(1.65)
        val turretHw = BiobuzzTurretHardware(BiobuzzHardwareConfig.createTurretController(), simServo, analog)
        val opMode = BiobuzzBringupDiagnosticOpMode().apply {
            turretHardware = turretHw
        }
        val lifecycle = requireNotNull(SimOpModeRunner.createOpModeInstance(opMode, null))
        try {
            lifecycle.initialize(hardware.hardwareMap)
            assertEquals(setOf(1, 2, 3, 4), hardware.limelight.uploadedFieldmaps.keys)
            assertEquals(1, hardware.limelight.activePipelineIndex)
            lifecycle.start()

            val flywheel = hardware.hardwareMap.get(DcMotorEx::class.java, "flywheel")
            val flywheel2 = hardware.hardwareMap.get(DcMotorEx::class.java, "flywheel2")

            // Without deadman (left_bumper), B and dpad_left must NOT move flywheels or servo!
            opMode.gamepad1.b = true
            opMode.gamepad1.dpad_left = true
            RobotClock.useMockTime(4020L)
            hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
            lifecycle.tick()
            assertEquals(0.0, flywheel.power, 1e-12)
            assertEquals(0.0, flywheel2.power, 1e-12)
            assertEquals(0.0, hardware.fl.power, 1e-12)
            assertEquals(0.0, simServo.position, 1e-9, "Servo must remain untouched without deadman")

            // Release dpad_left, then hold deadman + dpad_left + B -> jogs servo by +0.01 and spins BOTH flywheels!
            opMode.gamepad1.dpad_left = false
            RobotClock.useMockTime(4040L)
            lifecycle.tick()

            opMode.gamepad1.left_bumper = true
            opMode.gamepad1.dpad_left = true
            opMode.gamepad1.b = true
            RobotClock.useMockTime(4060L)
            lifecycle.tick()
            assertEquals(0.51, simServo.position, 1e-6)
            assertTrue(flywheel.power > 0.8, "Deadman + B must spin primary flywheel for bench verification")
            assertTrue(flywheel2.power > 0.8, "Deadman + B must spin secondary flywheel in sync")

            // Releasing deadman immediately neutralizes BOTH flywheels to 0 V!
            opMode.gamepad1.left_bumper = false
            RobotClock.useMockTime(4080L)
            lifecycle.tick()
            assertEquals(0.0, flywheel.power, 1e-12)
            assertEquals(0.0, flywheel2.power, 1e-12)

            // Dpad down cycles Limelight MegaTag pipeline from slot 1 to slot 2!
            opMode.gamepad1.dpad_down = true
            RobotClock.useMockTime(4100L)
            lifecycle.tick()
            assertEquals(2, hardware.limelight.activePipelineIndex)
        } finally {
            lifecycle.stop()
        }
    }

    @Test
    fun `dual flywheel sync gates feeder on wheel mismatch detects stalls and supports coupled mode`() {
        val independent = BiobuzzFlywheelController(
            syncMode = BiobuzzFlywheelController.SyncMode.INDEPENDENT_SHAFTS,
            speedToleranceRpm = 100.0,
            maxSyncErrorRpm = 120.0,
            syncFaultThresholdRpm = 500.0,
        )

        // Wheel 1 at target (4200 RPM) but Wheel 2 lagging (3950 RPM -> 250 RPM mismatch):
        // Wheel 2 must receive higher voltage and feeder must stay locked (isReadyToFire == false).
        val lagging = independent.computeDualForTarget(
            targetRpm = 4200.0,
            nominalVoltage = 10.5,
            primaryMeasuredTicksPerSec = independent.rpmToTicksPerSecond(4200.0),
            secondaryMeasuredTicksPerSec = independent.rpmToTicksPerSecond(3950.0),
            primaryAppliedVoltage = 10.5,
            secondaryAppliedVoltage = 10.5,
            batteryVoltage = 12.0,
            encoderFeedbackAvailable = true,
            out = BiobuzzFlywheelController.DualFlywheelCommand(),
        )
        assertTrue(lagging.primaryAtSpeed)
        assertFalse(lagging.secondaryAtSpeed)
        assertFalse(lagging.isSynced)
        assertFalse(lagging.hasSyncFault)
        assertFalse(lagging.isReadyToFire)
        assertTrue(lagging.secondaryVoltage > lagging.primaryVoltage, "Lagging secondary motor must get higher voltage")

        // Both wheels within speed & sync tolerance -> unlocks feeder!
        val synced = independent.computeDualForTarget(
            targetRpm = 4200.0,
            nominalVoltage = 10.5,
            primaryMeasuredTicksPerSec = independent.rpmToTicksPerSecond(4210.0),
            secondaryMeasuredTicksPerSec = independent.rpmToTicksPerSecond(4180.0),
            primaryAppliedVoltage = 10.5,
            secondaryAppliedVoltage = 10.5,
            batteryVoltage = 12.0,
            encoderFeedbackAvailable = true,
            out = BiobuzzFlywheelController.DualFlywheelCommand(),
        )
        assertTrue(synced.primaryAtSpeed)
        assertTrue(synced.secondaryAtSpeed)
        assertTrue(synced.isSynced)
        assertFalse(synced.hasSyncFault)
        assertTrue(synced.isReadyToFire)

        // Stalled wheel 2 (4200 vs 2000 RPM) -> flags sync fault and blocks firing!
        val stalled = independent.computeDualForTarget(
            targetRpm = 4200.0,
            nominalVoltage = 10.5,
            primaryMeasuredTicksPerSec = independent.rpmToTicksPerSecond(4200.0),
            secondaryMeasuredTicksPerSec = independent.rpmToTicksPerSecond(2000.0),
            primaryAppliedVoltage = 10.5,
            secondaryAppliedVoltage = 10.5,
            batteryVoltage = 12.0,
            encoderFeedbackAvailable = true,
            out = BiobuzzFlywheelController.DualFlywheelCommand(),
        )
        assertTrue(stalled.hasSyncFault)
        assertFalse(stalled.isReadyToFire)

        // Mechanically coupled mode sends identical voltage to both motors so PIDs never fight.
        val coupled = BiobuzzFlywheelController(
            syncMode = BiobuzzFlywheelController.SyncMode.MECHANICALLY_COUPLED,
        )
        val coupledCmd = coupled.computeDualForTarget(
            targetRpm = 4200.0,
            nominalVoltage = 10.5,
            primaryMeasuredTicksPerSec = coupled.rpmToTicksPerSecond(4100.0),
            secondaryMeasuredTicksPerSec = coupled.rpmToTicksPerSecond(3900.0),
            primaryAppliedVoltage = 10.5,
            secondaryAppliedVoltage = 10.5,
            batteryVoltage = 12.0,
            encoderFeedbackAvailable = true,
            out = BiobuzzFlywheelController.DualFlywheelCommand(),
        )
        assertEquals(coupledCmd.primaryVoltage, coupledCmd.secondaryVoltage, 1e-12)
    }

    @Test
    fun `BiobuzzAutoAimController enforces 2-frame distinct-timestamp confirmation and reports exact rejection reasons`() {
        val autoAim = BiobuzzAutoAimController(
            cameraConfirmFrames = 2,
            cameraConfirmGateMeters = 0.25,
            maxCameraDeviationFromHivePivotMeters = 0.65,
        )
        fun robotStateWith(vararg clusters: ClusterTargetSnapshot): RobotState = RobotState(
            drive = DriveState(
                alliance = Alliance.RED,
                // Robot at (-1.49, 1.49) facing Red Hive -X cell (-0.339, +0.324) at heading -45.3 deg
                poseEstimator = PoseEstimatorSnapshot(-1.49, 1.49, -0.79),
            ),
            vision = VisionState(clusterTargets = clusters.toList()),
        )

        // 1. No clusters visible -> NO_CLUSTER_VISIBLE, falls back to Stage 1 odometry
        autoAim.solveHiveShot(robotStateWith(), nowMs = 1000L)
        assertEquals(BiobuzzAutoAimController.AimSource.ODOMETRY_FIELD_HALF, autoAim.lastAimSource)
        assertEquals(BiobuzzAutoAimController.CameraRejectionReason.NO_CLUSTER_VISIBLE, autoAim.lastCameraRejectionReason)
        assertNull(autoAim.lastNearestClusterId)

        fun makeCluster(
            clusterId: String,
            xMeters: Double = 0.0,
            yMeters: Double = -0.2,
            zMeters: Double = 1.64,
            upY: Double = -1.0,
            tags: Int = 4,
            timestampMs: Long = 1000L,
        ): ClusterTargetSnapshot = ClusterTargetSnapshot(
            clusterId = clusterId,
            sourceId = "limelight",
            frameId = timestampMs,
            xMeters = xMeters,
            yMeters = yMeters,
            zMeters = zMeters,
            upX = 0.0,
            upY = upY,
            upZ = 0.0,
            visibleTags = tags,
            contributingTags = tags,
            spreadMeters = 0.01,
            timestampMs = timestampMs,
        )

        // 2. Wrong alliance cluster -> WRONG_ALLIANCE, nearest raw cluster still recorded
        val blueCluster = makeCluster(clusterId = "blue-scoring", timestampMs = 1000L)
        autoAim.solveHiveShot(robotStateWith(blueCluster), nowMs = 1000L)
        assertEquals(BiobuzzAutoAimController.CameraRejectionReason.WRONG_ALLIANCE, autoAim.lastCameraRejectionReason)
        assertEquals("blue-scoring", autoAim.lastNearestClusterId)
        assertTrue(autoAim.formatCameraDiagnostic().contains("WRONG_ALLIANCE"))

        // 3. Upside-down Red cluster -> CELL_UPSIDE_DOWN, reports tipped status even though unscorable
        val tippedRed = makeCluster(clusterId = "red-scoring", upY = 0.90, tags = 3, timestampMs = 1010L)
        autoAim.solveHiveShot(robotStateWith(tippedRed), nowMs = 1020L)
        assertEquals(BiobuzzAutoAimController.CameraRejectionReason.CELL_UPSIDE_DOWN, autoAim.lastCameraRejectionReason)
        assertEquals("red-scoring", autoAim.lastNearestClusterId)
        assertFalse(autoAim.lastNearestClusterIsUpright)
        assertTrue(autoAim.formatCameraDiagnostic().contains("UPSIDE_DOWN"))

        // 4. Stale upright Red cluster -> STALE_FRAME
        val staleRed = makeCluster(clusterId = "red-scoring", timestampMs = 500L)
        autoAim.solveHiveShot(robotStateWith(staleRed), nowMs = 1050L, maxClusterAgeMs = 250L)
        assertEquals(BiobuzzAutoAimController.CameraRejectionReason.STALE_FRAME, autoAim.lastCameraRejectionReason)

        // 5. Sanity radius violation (far-away bogus tag) -> OUTSIDE_HIVE_SANITY_RADIUS
        val bogusFarRed = staleRed.copy(zMeters = 3.5, timestampMs = 1060L)
        autoAim.solveHiveShot(robotStateWith(bogusFarRed), nowMs = 1060L)
        assertEquals(BiobuzzAutoAimController.CameraRejectionReason.OUTSIDE_HIVE_SANITY_RADIUS, autoAim.lastCameraRejectionReason)

        // 6. 2-frame distinct-timestamp confirmation:
        //    - Frame 1 (t=1100): stays on Stage 1 odometry with CONFIRMING_FRAMES (1/2)
        //    - Re-poll of same frame (t=1100 at nowMs=1110): must NOT falsely promote!
        //    - Frame 2 (t=1130): distinct timestamp within gate -> locks CAMERA_FINE_TUNED (NONE)!
        val frame1 = staleRed.copy(xMeters = -0.05, zMeters = 1.64, timestampMs = 1100L)
        autoAim.solveHiveShot(robotStateWith(frame1), nowMs = 1100L)
        assertEquals(BiobuzzAutoAimController.AimSource.ODOMETRY_FIELD_HALF, autoAim.lastAimSource)
        assertEquals(BiobuzzAutoAimController.CameraRejectionReason.CONFIRMING_FRAMES, autoAim.lastCameraRejectionReason)
        assertEquals(1, autoAim.cameraConfirmStreak)

        autoAim.solveHiveShot(robotStateWith(frame1), nowMs = 1110L)
        assertEquals(BiobuzzAutoAimController.AimSource.ODOMETRY_FIELD_HALF, autoAim.lastAimSource)
        assertEquals(BiobuzzAutoAimController.CameraRejectionReason.CONFIRMING_FRAMES, autoAim.lastCameraRejectionReason)
        assertEquals(1, autoAim.cameraConfirmStreak)

        val frame2 = frame1.copy(timestampMs = 1130L)
        autoAim.solveHiveShot(robotStateWith(frame2), nowMs = 1130L)
        assertEquals(BiobuzzAutoAimController.AimSource.CAMERA_FINE_TUNED, autoAim.lastAimSource)
        assertEquals(BiobuzzAutoAimController.CameraRejectionReason.NONE, autoAim.lastCameraRejectionReason)
        assertEquals(2, autoAim.cameraConfirmStreak)
        assertTrue(autoAim.formatCameraDiagnostic().startsWith("LOCKED red-scoring"))

        // Re-polling confirmed frame2 stays smoothly locked on Stage 2
        autoAim.solveHiveShot(robotStateWith(frame2), nowMs = 1140L)
        assertEquals(BiobuzzAutoAimController.AimSource.CAMERA_FINE_TUNED, autoAim.lastAimSource)
        assertEquals(BiobuzzAutoAimController.CameraRejectionReason.NONE, autoAim.lastCameraRejectionReason)

        // 7. On-turret camera with missing analog feedback reports TURRET_FEEDBACK_UNAVAILABLE
        val turretAutoAim = BiobuzzAutoAimController(cameraMountedOnTurret = true)
        turretAutoAim.solveHiveShot(robotStateWith(frame2), nowMs = 1140L)
        assertEquals(
            BiobuzzAutoAimController.CameraRejectionReason.TURRET_FEEDBACK_UNAVAILABLE,
            turretAutoAim.lastCameraRejectionReason,
        )
    }

    @Test
    fun `turret tag search sweeps when odometry drifts redirects on tipped cell and cancels immediately on lock`() {
        val turret = BiobuzzHardwareConfig.createTurretController()
        val autoAim = BiobuzzAutoAimController(
            cameraMountedOnTurret = true,
            cameraConfirmFrames = 2,
            enableTurretTagSearch = true,
            searchStartDelayMs = 300L,
            searchSweepAmplitudeRadians = Math.toRadians(35.0),
            searchSweepRateRadPerSec = 0.6,
            searchMaxDurationMs = 1500L,
        )
        fun stateWith(vararg clusters: ClusterTargetSnapshot): RobotState = RobotState(
            drive = DriveState(
                alliance = Alliance.RED,
                poseEstimator = PoseEstimatorSnapshot(-1.49, 1.49, 0.0),
            ),
            vision = VisionState(clusterTargets = clusters.toList()),
        )

        // Feed fresh stationary analog feedback at 0 rad
        assertTrue(turret.updateFeedback(turret.analogCenterVolts, 1000L))
        assertTrue(turret.updateFeedback(turret.analogCenterVolts, 1020L))

        // 1. Initial settle window (t=1020 < 1020+300): holds Stage 1 odometry without sweeping
        val cmdInitial = autoAim.solveTurretHiveShot(stateWith(), turret, nowMs = 1020L)
        assertFalse(autoAim.isSearchingForTags)
        assertEquals(0.0, autoAim.lastSearchOffsetRadians, 1e-12)
        val baseTargetAngle = cmdInitial.targetAngleRadians

        // 2. After searchStartDelayMs (t=1500 -> 480ms missing, 180ms into sweep): actively sweeping, feeder locked!
        assertTrue(turret.updateFeedback(turret.analogCenterVolts, 1500L))
        val cmdSweeping = autoAim.solveTurretHiveShot(stateWith(), turret, nowMs = 1500L)
        assertTrue(autoAim.isSearchingForTags, "Must sweep turret when tags stay missing past delay")
        assertTrue(kotlin.math.abs(autoAim.lastSearchOffsetRadians) > 0.05)
        assertNotEquals(baseTargetAngle, cmdSweeping.targetAngleRadians)
        assertFalse(cmdSweeping.isAtPosition, "Feeder must stay locked while sweeping for tags")

        // 3. Mid-sweep 2-frame lock cancels search immediately!
        val uprightCluster = ClusterTargetSnapshot(
            clusterId = "red-scoring",
            sourceId = "limelight",
            frameId = 1520L,
            xMeters = 0.0,
            yMeters = -0.2,
            zMeters = 1.64,
            upX = 0.0,
            upY = -1.0,
            upZ = 0.0,
            visibleTags = 4,
            contributingTags = 4,
            spreadMeters = 0.01,
            timestampMs = 1520L,
        )
        assertTrue(turret.updateFeedback(turret.analogCenterVolts, 1520L))
        autoAim.solveTurretHiveShot(stateWith(uprightCluster), turret, nowMs = 1520L)
        assertEquals(BiobuzzAutoAimController.CameraRejectionReason.CONFIRMING_FRAMES, autoAim.lastCameraRejectionReason)

        assertTrue(turret.updateFeedback(turret.analogCenterVolts, 1540L))
        autoAim.solveTurretHiveShot(stateWith(uprightCluster.copy(frameId = 1540L, timestampMs = 1540L)), turret, nowMs = 1540L)
        assertEquals(BiobuzzAutoAimController.AimSource.CAMERA_FINE_TUNED, autoAim.lastAimSource)
        assertFalse(autoAim.isSearchingForTags, "Confirmed camera lock must cancel search immediately")
        assertEquals(0.0, autoAim.lastSearchOffsetRadians, 1e-12)

        // 4. Tipped cell (red-scoring upside down) redirects immediately to opposite cell (red-audience)!
        autoAim.reset()
        assertTrue(turret.updateFeedback(turret.analogCenterVolts, 2000L))
        val tippedScoring = uprightCluster.copy(upY = 0.90, frameId = 2000L, timestampMs = 2000L)
        val cmdTipped = autoAim.solveTurretHiveShot(stateWith(tippedScoring), turret, nowMs = 2000L)
        assertTrue(autoAim.searchSwitchedToOppositeCell)
        assertEquals("red-audience", autoAim.searchSuggestedClusterId)
        assertTrue(autoAim.isSearchingForTags)
        assertFalse(cmdTipped.isAtPosition, "Must not fire while redirecting off a tipped cell")
        assertTrue(autoAim.lastOdometryTargetX > 0.0, "Redirected target must point at the +X Red Audience cell")

        // 5. After searchMaxDurationMs elapses with no tags, stops sweeping and falls back to Stage 1 odometry!
        autoAim.reset()
        assertTrue(turret.updateFeedback(turret.analogCenterVolts, 3000L))
        autoAim.solveTurretHiveShot(stateWith(), turret, nowMs = 3000L)
        assertTrue(turret.updateFeedback(turret.analogCenterVolts, 5000L))
        autoAim.solveTurretHiveShot(stateWith(), turret, nowMs = 5000L)
        assertFalse(autoAim.isSearchingForTags, "Search must time out cleanly to odometry fallback")
        assertEquals(0.0, autoAim.lastSearchOffsetRadians, 1e-12)
    }

    @Test
    fun `goBILDA Prism status lights reflect lock-on search faults and TeleOp corner and heading resets`() {
        // 1. Direct state-priority unit check on BiobuzzStatusLights
        val lights = BiobuzzStatusLights(driver = null)
        assertEquals(PrismPwmPreset.SOLID_RED, lights.update(100L, Alliance.RED, false, false, false, false, false))
        assertEquals(PrismPwmPreset.SOLID_BLUE, lights.update(100L, Alliance.BLUE, false, false, false, false, false))
        assertEquals(PrismPwmPreset.SOLID_CYAN, lights.update(100L, Alliance.RED, false, false, false, true, false))
        assertEquals(PrismPwmPreset.SOLID_YELLOW, lights.update(100L, Alliance.RED, true, false, false, false, false, isSearching = false))
        assertEquals(PrismPwmPreset.PULSE_YELLOW, lights.update(100L, Alliance.RED, true, false, false, false, false, isSearching = true))
        assertEquals(PrismPwmPreset.PULSE_GREEN, lights.update(100L, Alliance.RED, true, true, false, false, false))
        assertEquals(PrismPwmPreset.SOLID_GREEN, lights.update(100L, Alliance.RED, true, true, true, false, false))
        assertEquals(PrismPwmPreset.EMERGENCY_LIGHTS, lights.update(100L, Alliance.RED, true, true, true, false, hasFault = true))
        lights.triggerResetConfirmation(100L, durationMs = 500L)
        assertEquals(PrismPwmPreset.SOLID_WHITE, lights.update(300L, Alliance.RED, true, true, true, false, hasFault = true))
        assertEquals(PrismPwmPreset.SOLID_RED, lights.update(700L, Alliance.RED, false, false, false, false, false))

        // 2. End-to-end TeleOp check: dpad_left corner reset & Y heading reset + Prism white flash!
        RobotClock.useMockTime(6000L)
        val hardware = MecanumRobotDouble()
        val opMode = ARESStarterTeleOp()
        val lifecycle = requireNotNull(SimOpModeRunner.createOpModeInstance(opMode, null))
        try {
            lifecycle.initialize(hardware.hardwareMap)
            val robot = requireNotNull(FtcBaseRobot.activeInstance)
            robot.store.dispatch(RobotAction.SetAlliance(Alliance.RED))
            lifecycle.start()

            // Tap dpad_left -> bumper-flush Red Scoring corner (-1.6038, +1.6038, 0 rad) + SOLID_WHITE flash
            opMode.gamepad1.dpad_left = true
            RobotClock.useMockTime(6020L)
            hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
            lifecycle.tick()
            val afterCorner = robot.store.state.drive.poseEstimator.estimatedPose
            assertEquals(-BiobuzzHardwareConfig.cornerResetCenterOffsetMeters, afterCorner.x, 1e-4)
            assertEquals(BiobuzzHardwareConfig.cornerResetCenterOffsetMeters, afterCorner.y, 1e-4)
            assertEquals(0.0, afterCorner.heading.radians, 1e-4)
            assertEquals(PrismPwmPreset.SOLID_WHITE, opMode.statusLights?.currentPreset)

            // Release dpad_left, tap Y after flash expires -> resets heading to -90 deg (away from Red North wall), keeps X/Y
            opMode.gamepad1.dpad_left = false
            opMode.gamepad1.y = true
            RobotClock.useMockTime(6600L)
            hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
            lifecycle.tick()
            val afterHeading = robot.store.state.drive.poseEstimator.estimatedPose
            assertEquals(-BiobuzzHardwareConfig.cornerResetCenterOffsetMeters, afterHeading.x, 1e-3)
            assertEquals(BiobuzzHardwareConfig.cornerResetCenterOffsetMeters, afterHeading.y, 1e-3)
            assertEquals(-Math.PI * 0.5, afterHeading.heading.radians, 1e-4)
            assertEquals(PrismPwmPreset.SOLID_WHITE, opMode.statusLights?.currentPreset)
        } finally {
            lifecycle.stop()
        }
    }
}
