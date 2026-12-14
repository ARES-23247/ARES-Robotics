package org.ares.biobuzz

import org.firstinspires.ftc.teamcode.vision.selectBestCluster
import com.areslib.action.RobotAction
import com.areslib.control.ballistics.BiobuzzBallisticSolver
import com.areslib.control.turret.AxonTurretServoController
import com.areslib.ftc.FtcBaseRobot
import com.areslib.hardware.vision.ClusterTargetSnapshot
import com.areslib.math.estimation.PoseEstimatorSnapshot
import com.areslib.networktables.NT4Instance
import com.areslib.sim.model.MecanumRobotDouble
import com.areslib.sim.opmode.SimOpModeRunner
import com.areslib.state.Alliance
import com.areslib.state.AprilTagMapCodec
import com.areslib.state.DriveState
import com.areslib.state.RobotState
import com.areslib.state.VisionState
import com.areslib.util.RobotClock
import com.qualcomm.hardware.limelightvision.LLResult
import com.qualcomm.hardware.limelightvision.LLResultTypes
import com.qualcomm.robotcore.hardware.DcMotorEx
import org.firstinspires.ftc.robotcore.external.navigation.*
import org.firstinspires.ftc.teamcode.opmodes.ARESStarterTeleOp
import org.firstinspires.ftc.teamcode.vision.BiobuzzAutoAimController
import org.firstinspires.ftc.teamcode.vision.BiobuzzTagClusters
import org.junit.After
import org.junit.Test
import java.io.File
import kotlin.test.*

class BiobuzzClusterRuntimeTest {
    @After fun cleanup() { NT4Instance.defaultInstance.closeServer(); RobotClock.useSystemTime() }

    @Test fun `official clusters preserve cell identity when individual tags disappear`() {
        assertEquals(82.55, BiobuzzTagClusters.TAG_SIZE_MILLIMETERS)
        assertEquals((30..45).toList(), BiobuzzTagClusters.clusters.flatMap { it.members.map { m -> m.tagId } })
        assertEquals(listOf("red-scoring", "red-audience", "blue-audience", "blue-scoring"),
            BiobuzzTagClusters.clusters.map { it.id })
        // Reference SDK member positions are in inches in the raw tag plane. These check the
        // sign, origin offset, and physical size independently of the generic geometry fixtures.
        val first = BiobuzzTagClusters.clusters.first().members.first()
        assertEquals(.1651, first.offsetX, 1e-12)
        assertEquals(-.18255996, first.offsetY, 1e-12)
        assertEquals(.1427988, first.offsetZ, 1e-12)
    }

    @Test fun `generated BioBuzz robot accepts moving target feedback while mechanisms run and stops safely`() {
        RobotClock.useMockTime(1000)
        val hardware = MecanumRobotDouble()
        val opMode = ARESStarterTeleOp()
        val lifecycle = requireNotNull(SimOpModeRunner.createOpModeInstance(opMode, null))
        try {
            lifecycle.initialize(hardware.hardwareMap)
            val robot = requireNotNull(FtcBaseRobot.activeInstance)
            assertNotNull(robot.limelightIO, "Generated descriptor must construct the targeting camera")
            fun sample(visible: List<Int>, pointX: Double) {
                RobotClock.useMockTime(RobotClock.currentTimeMillis() + 20)
                hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
                val tags = visible.map { index ->
                    val x = listOf(-6.5, -2.75, 2.75, 6.5)[index] * .0254
                    object : LLResultTypes.FiducialResult(30 + index, 0.0, 0.0, Pose3D()) {
                        override fun getTargetPoseCameraSpace() = Pose3D(
                            Position(DistanceUnit.METER, pointX + x, .18255996, 3.0 - .1427988, 0),
                            YawPitchRollAngles(AngleUnit.RADIANS, 0.0, 0.0, 0.0, 0))
                    }
                }
                hardware.limelight.setLatestResult(object : LLResult() {
                    override fun isValid() = true
                    override fun getFiducialResults() = tags
                    // A bad field map must not be able to pull the estimator to this moving target.
                    override fun getBotpose() = Pose3D(Position(DistanceUnit.METER, 1.5, 1.5, 0.0, 0),
                        YawPitchRollAngles(AngleUnit.RADIANS, 1.0, 0.0, 0.0, 0))
                })
                lifecycle.tick()
            }
            sample(listOf(0, 1, 2, 3), 0.0)
            assertEquals("red-scoring", robot.store.state.vision.clusterTargets.single().clusterId)
            val estimatorX = robot.store.state.drive.poseEstimator.estimatedPose.x
            lifecycle.start()
            opMode.gamepad1.a = true
            opMode.gamepad1.b = true
            repeat(8) { sample(listOf(it % 4), .1 * it) }
            val target = robot.store.state.vision.clusterTargets.single()
            assertEquals(.7, target.xMeters, 1e-10)
            assertEquals(1, target.contributingTags)
            assertEquals(estimatorX, robot.store.state.drive.poseEstimator.estimatedPose.x, 1e-9)
            val intake = hardware.hardwareMap.get(DcMotorEx::class.java, "intake")
            val flywheel = hardware.hardwareMap.get(DcMotorEx::class.java, "flywheel")
            assertTrue(intake.power > 0.0)
            assertTrue(flywheel.power > 0.0)
            sample(emptyList(), 0.0)
            assertTrue(robot.store.state.vision.clusterTargets.isEmpty())
            lifecycle.stop()
            assertEquals(0.0, intake.power)
            assertEquals(0.0, flywheel.power)
            assertEquals(0.0, hardware.fl.power)
        } finally {
            lifecycle.stop()
        }
    }

    @Test fun `auto-aim controller solves live cluster and flower shots and gates feeder until ready`() {
        RobotClock.useMockTime(2000)
        val hardware = MecanumRobotDouble()
        val opMode = ARESStarterTeleOp()
        val lifecycle = requireNotNull(SimOpModeRunner.createOpModeInstance(opMode, null))
        try {
            lifecycle.initialize(hardware.hardwareMap)
            val robot = requireNotNull(FtcBaseRobot.activeInstance)
            robot.store.dispatch(RobotAction.SetAlliance(Alliance.RED))
            lifecycle.start()
            RobotClock.useMockTime(2020)
            hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
            val tag = object : LLResultTypes.FiducialResult(30, 0.0, 0.0, Pose3D()) {
                override fun getTargetPoseCameraSpace() = Pose3D(
                    Position(DistanceUnit.METER, -0.10 + (-6.5 * 0.0254), .18255996, 1.75 - .1427988, 0),
                    YawPitchRollAngles(AngleUnit.RADIANS, 0.0, 0.0, 0.0, 0)
                )
            }
            hardware.limelight.setLatestResult(object : LLResult() {
                override fun isValid() = true
                override fun getFiducialResults() = listOf(tag)
            })
            opMode.gamepad1.left_bumper = true
            // Tick 1 ingests the vision frame into Redux during updateRobot(); tick 2 runs everyLoop() with it.
            lifecycle.tick()
            RobotClock.useMockTime(2040)
            hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
            lifecycle.tick()
            val flywheel = hardware.hardwareMap.get(DcMotorEx::class.java, "flywheel")
            assertTrue(flywheel.power > 0.85, "Auto-aim to cluster at 1.75m must spin flywheel into Hive voltage window")
            val gatedWhileSpinningUp = opMode.autoAim.gateFeederVoltage(12.0, 11.5, 0.0, 0.0)
            assertEquals(0.0, gatedWhileSpinningUp, 1e-9)
            val passedWhenAtSpeed = opMode.autoAim.gateFeederVoltage(12.0, 11.5, 11.3, 0.0)
            assertEquals(12.0, passedWhenAtSpeed, 1e-9)
        } finally {
            lifecycle.stop()
        }
    }

    @Test fun `checked-in BioBuzz Limelight fmap files match generated cluster maps`() {
        val fmapDir = listOf(
            File("docs/limelight-fmaps"),
            File("../docs/limelight-fmaps"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate docs/limelight-fmaps directory from ${File(".").absolutePath}")

        val expectedFiles = mapOf(
            "red-scoring" to "biobuzz-red-scoring-p1.fmap",
            "red-audience" to "biobuzz-red-audience-p2.fmap",
            "blue-audience" to "biobuzz-blue-audience-p3.fmap",
            "blue-scoring" to "biobuzz-blue-scoring-p4.fmap",
        )
        val generated = BiobuzzTagClusters.fmapJsonByClusterId()
        assertEquals(expectedFiles.keys, generated.keys)
        for ((clusterId, filename) in expectedFiles) {
            val file = File(fmapDir, filename)
            assertTrue(file.isFile, "Missing fmap file ${file.absolutePath}")
            val actual = file.readText().replace("\r\n", "\n").trim()
            val expected = generated.getValue(clusterId).replace("\r\n", "\n").trim()
            assertEquals(expected, actual, "Checked-in fmap $filename drifted from BiobuzzTagClusters")
            val decoded = AprilTagMapCodec.decodeLimelightFmap(actual)
            assertEquals(4, decoded.tags.size)
        }
    }

    @Test fun `MegaTag cluster pipeline mode uploads fmaps auto-switches cells and drives auto-aim safely`() {
        RobotClock.useMockTime(3000)
        val hardware = MecanumRobotDouble()
        val opMode = ARESStarterTeleOp().apply { useMegaTagClusterPipelines = true }
        val lifecycle = requireNotNull(SimOpModeRunner.createOpModeInstance(opMode, null))
        try {
            lifecycle.initialize(hardware.hardwareMap)
            val robot = requireNotNull(FtcBaseRobot.activeInstance)
            robot.store.dispatch(RobotAction.SetAlliance(Alliance.RED))
            assertEquals(setOf(1, 2, 3, 4), hardware.limelight.uploadedFieldmaps.keys)
            assertEquals(BiobuzzTagClusters.PIPELINE_RED_SCORING, hardware.limelight.activePipelineIndex)
            val initialEstimatorX = robot.store.state.drive.poseEstimator.estimatedPose.x

            lifecycle.start()
            // Frame 1: camera is still on pipeline 1, but red-audience tags 34..37 appear -> triggers auto-switch to 2.
            RobotClock.useMockTime(3020)
            hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
            val redAudienceTags = (34..37).map { id -> LLResultTypes.FiducialResult(id, 0.0, 0.0, Pose3D()) }
            hardware.limelight.setLatestResult(object : LLResult(controlHubTimestampMs = 3020, captureLatency = 10.0) {
                override fun isValid() = true
                override fun getPipelineIndex() = BiobuzzTagClusters.PIPELINE_RED_SCORING
                override fun getFiducialResults() = redAudienceTags
                override fun getBotpose() = Pose3D(
                    Position(DistanceUnit.METER, 1.85, 0.08, -0.30, 0),
                    YawPitchRollAngles(AngleUnit.DEGREES, 180.0, 0.0, 0.0, 0),
                )
                override fun getBotposeTagCount() = 4
            })
            lifecycle.tick()
            assertEquals(BiobuzzTagClusters.PIPELINE_RED_AUDIENCE, hardware.limelight.activePipelineIndex)
            assertTrue(robot.store.state.vision.clusterTargets.isEmpty(), "Stale pipeline frame must fail closed")

            // Frame 2: camera now reports pipeline 2 with MegaTag 1 pose -> accepted and drives Hive auto-aim.
            fun pushPipeline2Frame(stampMs: Long) {
                RobotClock.useMockTime(stampMs)
                hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
                hardware.limelight.setLatestResult(object : LLResult(controlHubTimestampMs = stampMs, captureLatency = 10.0) {
                    override fun isValid() = true
                    override fun getPipelineIndex() = BiobuzzTagClusters.PIPELINE_RED_AUDIENCE
                    override fun getFiducialResults() = redAudienceTags
                    override fun getBotpose() = Pose3D(
                        Position(DistanceUnit.METER, 1.85, 0.08, -0.30, 0),
                        YawPitchRollAngles(AngleUnit.DEGREES, 180.0, 0.0, 0.0, 0),
                    )
                    override fun getBotposeTagCount() = 4
                })
            }
            opMode.gamepad1.left_bumper = true
            // Tick 1 ingests the pipeline-2 MegaTag 1 target into Redux; tick 2 consumes it in everyLoop().
            pushPipeline2Frame(3040)
            lifecycle.tick()
            pushPipeline2Frame(3060)
            lifecycle.tick()

            val target = robot.store.state.vision.clusterTargets.single()
            assertEquals("red-audience", target.clusterId)
            assertEquals(4, target.contributingTags)
            assertEquals(-0.08, target.xMeters, 1e-10)
            assertEquals(-0.30, target.yMeters, 1e-10)
            assertEquals(1.85, target.zMeters, 1e-10)
            assertEquals(initialEstimatorX, robot.store.state.drive.poseEstimator.estimatedPose.x, 1e-9)

            val flywheel = hardware.hardwareMap.get(DcMotorEx::class.java, "flywheel")
            assertTrue(flywheel.power > 0.85, "MegaTag cluster auto-aim must spin flywheel into Hive voltage window")

            lifecycle.stop()
            assertEquals(0.0, flywheel.power)
        } finally {
            lifecycle.stop()
        }
    }

    @Test fun `BiobuzzAutoAimController rejects upside-down and low Hive cells in favor of upward cell`() {
        val pitchUp = Math.toRadians(25.0)
        val controller = BiobuzzAutoAimController(
            cameraHeightMeters = 0.35,
            cameraPitchUpRadians = pitchUp,
            minUprightAlignment = BiobuzzAutoAimController.DEFAULT_MIN_UPRIGHT_ALIGNMENT,
            minHiveOpeningHeightMeters = BiobuzzAutoAimController.DEFAULT_MIN_UPWARD_HIVE_HEIGHT_METERS,
        )
        val nowMs = 5000L
        // Upside-down cell with MORE tags (4) and closer range must still be rejected.
        val upsideDownRed = ClusterTargetSnapshot(
            clusterId = "red-scoring", sourceId = "ll", timestampMs = nowMs, frameId = nowMs,
            xMeters = 0.0, yMeters = 0.0, zMeters = 1.6,
            contributingTags = 4, visibleTags = 4, spreadMeters = 0.0,
            upX = 0.0, upY = kotlin.math.cos(pitchUp), upZ = -kotlin.math.sin(pitchUp),
        )
        // Upright cell whose target height is below the 1.25 m upward-cell threshold (0.35 + 0.42 = 0.77 m) -> rejected.
        val lowUprightRed = ClusterTargetSnapshot(
            clusterId = "red-scoring", sourceId = "ll", timestampMs = nowMs, frameId = nowMs,
            xMeters = 0.0, yMeters = 0.35, zMeters = 1.75,
            contributingTags = 3, visibleTags = 3, spreadMeters = 0.0,
            upX = 0.0, upY = -kotlin.math.cos(pitchUp), upZ = kotlin.math.sin(pitchUp),
        )
        // True upward cell: upright AND high (0.35 + (-(-0.45)*cos(25) + 1.85*sin(25)) ~ 1.54 m >= 1.25 m) -> selected.
        val upwardRed = ClusterTargetSnapshot(
            clusterId = "red-audience", sourceId = "ll", timestampMs = nowMs, frameId = nowMs,
            xMeters = 0.05, yMeters = -0.45, zMeters = 1.85,
            contributingTags = 2, visibleTags = 2, spreadMeters = 0.0,
            upX = 0.0, upY = -kotlin.math.cos(pitchUp), upZ = kotlin.math.sin(pitchUp),
        )

        val chosen = controller.selectBestCluster(
            clusters = listOf(upsideDownRed, lowUprightRed, upwardRed),
            nowMs = nowMs,
            preferRedAlliance = true,
            maxAgeMs = 250L,
        )
        assertEquals("red-audience", chosen?.clusterId)

        // When only the upside-down cell is visible, selectBestCluster returns null.
        val none = controller.selectBestCluster(
            clusters = listOf(upsideDownRed),
            nowMs = nowMs,
            preferRedAlliance = true,
            maxAgeMs = 250L,
        )
        assertNull(none)
    }

    @Test fun `odometry field-half aiming respects alliance color and camera fine-tunes with sanity gating`() {
        val controller = BiobuzzAutoAimController(
            maxCameraDeviationFromHivePivotMeters = BiobuzzAutoAimController.DEFAULT_MAX_CAMERA_DEVIATION_METERS,
        )
        val nowMs = 6000L

        fun stateAt(
            x: Double,
            y: Double,
            headingRad: Double,
            alliance: Alliance,
            clusters: List<ClusterTargetSnapshot> = emptyList(),
        ): RobotState = RobotState(
            drive = DriveState(
                alliance = alliance,
                poseEstimator = PoseEstimatorSnapshot(
                    estimatedPoseX = x,
                    estimatedPoseY = y,
                    estimatedPoseHeading = headingRad,
                ),
            ),
            vision = VisionState(clusterTargets = clusters),
        )

        // Stage 1: Red alliance on -X half at (-1.7, +1.4) (~1.74m from Red -X cell) with no tags ->
        // aims at Red Hive -X cell (-0.33875, +0.32385).
        val redNegHalf = controller.solveHiveShot(stateAt(-1.7, 1.4, Math.PI, Alliance.RED), nowMs)
        assertTrue(redNegHalf.isValid)
        assertEquals(BiobuzzAutoAimController.AimSource.ODOMETRY_FIELD_HALF, controller.lastAimSource)
        assertEquals(0, controller.lastSelectedCellIndex)
        assertEquals(BiobuzzBallisticSolver.activeHiveCellCenterX(0.0, 0), controller.lastTargetX, 1e-10)
        assertEquals(BiobuzzBallisticSolver.RED_HIVE_Y_METERS, controller.lastTargetY, 1e-10)
        assertEquals(0.0, controller.lastCameraCorrectionMeters, 1e-12)

        // Centerline hysteresis: x = +0.05 stays on cell 0; x = +1.7 switches to +X cell 1.
        controller.solveHiveShot(stateAt(0.05, 1.5, 0.0, Alliance.RED), nowMs)
        assertEquals(0, controller.lastSelectedCellIndex)
        val redPosHalf = controller.solveHiveShot(stateAt(1.7, 1.4, 0.0, Alliance.RED), nowMs)
        assertTrue(redPosHalf.isValid)
        assertEquals(1, controller.lastSelectedCellIndex)
        assertEquals(BiobuzzBallisticSolver.activeHiveCellCenterX(0.0, 1), controller.lastTargetX, 1e-10)

        // Alliance isolation: Blue robot sitting on the Red (+Y) side of the field still aims at Blue Hive (-Y)
        // and ignores Red camera clusters.
        controller.reset()
        val redCluster = ClusterTargetSnapshot(
            "red-scoring", "ll", nowMs, nowMs, 0.0, -0.3, 1.7, 4, 4, 0.0,
        )
        val blueOnRedSide = controller.solveHiveShot(
            stateAt(-1.7, 1.0, 0.0, Alliance.BLUE, listOf(redCluster)),
            nowMs,
        )
        assertTrue(blueOnRedSide.isValid)
        assertEquals(BiobuzzAutoAimController.AimSource.ODOMETRY_FIELD_HALF, controller.lastAimSource)
        assertEquals(BiobuzzBallisticSolver.BLUE_HIVE_Y_METERS, controller.lastTargetY, 1e-10)

        // Stage 2: Camera fine-tune on top of drifted Pinpoint odometry.
        // Robot at (-1.7, +1.4, heading = 0): odom target is (-0.33875, +0.32385).
        // Camera sees upright red-scoring opening shifted +0.15 m in X and +0.05 m in Y ->
        // (-0.18875, +0.37385), which in camera optical (+X right = -dy, +Z forward = +dx) is (+1.02615, -0.3, 1.51125).
        controller.reset()
        val fineTuneCluster = ClusterTargetSnapshot(
            "red-scoring", "ll", nowMs, nowMs,
            xMeters = 1.02615, yMeters = -0.3, zMeters = 1.51125,
            contributingTags = 4, visibleTags = 4, spreadMeters = 0.01,
        )
        val fineTuned = controller.solveHiveShot(
            stateAt(-1.7, 1.4, 0.0, Alliance.RED, listOf(fineTuneCluster)),
            nowMs,
        )
        assertTrue(fineTuned.isValid)
        assertEquals(BiobuzzAutoAimController.AimSource.CAMERA_FINE_TUNED, controller.lastAimSource)
        assertEquals(-1.7 + 1.51125, controller.lastTargetX, 1e-9)
        assertEquals(1.4 - 1.02615, controller.lastTargetY, 1e-9)
        assertTrue(controller.lastCameraCorrectionMeters in 0.14..0.18)

        // Sanity gate: wild PnP flip placing target > 3m away from Hive pivot is rejected -> falls back to odometry.
        val wildGlitch = ClusterTargetSnapshot(
            "red-scoring", "ll", nowMs, nowMs,
            xMeters = 0.0, yMeters = -0.3, zMeters = 5.0,
            contributingTags = 1, visibleTags = 1, spreadMeters = 0.0,
        )
        val guarded = controller.solveHiveShot(
            stateAt(-1.7, 1.4, 0.0, Alliance.RED, listOf(wildGlitch)),
            nowMs,
        )
        assertTrue(guarded.isValid)
        assertEquals(BiobuzzAutoAimController.AimSource.ODOMETRY_FIELD_HALF, controller.lastAimSource)
        assertEquals(BiobuzzBallisticSolver.activeHiveCellCenterX(0.0, 0), controller.lastTargetX, 1e-10)
    }

    @Test fun `two-cell alliance MegaTag mode blind-toggles between Red slots under strict ID filters`() {
        RobotClock.useMockTime(4000)
        val hardware = MecanumRobotDouble()
        val opMode = ARESStarterTeleOp().apply {
            useMegaTagClusterPipelines = true
            megaTagAllianceFilter = Alliance.RED
        }
        val lifecycle = requireNotNull(SimOpModeRunner.createOpModeInstance(opMode, null))
        try {
            lifecycle.initialize(hardware.hardwareMap)
            val robot = requireNotNull(FtcBaseRobot.activeInstance)
            // Only the two Red Hive slots (1 & 2) are uploaded.
            assertEquals(setOf(1, 2), hardware.limelight.uploadedFieldmaps.keys)
            assertEquals(BiobuzzTagClusters.PIPELINE_RED_SCORING, hardware.limelight.activePipelineIndex)

            lifecycle.start()
            // Strict ID filter on slot 1 sees 0 tags for 220 ms -> blind-toggles to slot 2 (red-audience).
            for (t in listOf(4020L, 4120L, 4240L)) {
                RobotClock.useMockTime(t)
                hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
                hardware.limelight.setLatestResult(object : LLResult(controlHubTimestampMs = t, captureLatency = 10.0) {
                    override fun isValid() = true
                    override fun getPipelineIndex() = BiobuzzTagClusters.PIPELINE_RED_SCORING
                    override fun getFiducialResults() = emptyList<LLResultTypes.FiducialResult>()
                })
                lifecycle.tick()
            }
            assertEquals(BiobuzzTagClusters.PIPELINE_RED_AUDIENCE, hardware.limelight.activePipelineIndex)

            // Slot 2 responds with upright red-audience tags -> locks in and aims cleanly.
            val redAudienceTags = (34..37).map { id -> LLResultTypes.FiducialResult(id, 0.0, 0.0, Pose3D()) }
            for (t in listOf(4280L, 4300L)) {
                RobotClock.useMockTime(t)
                hardware.updateSensors(.02, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
                hardware.limelight.setLatestResult(object : LLResult(controlHubTimestampMs = t, captureLatency = 10.0) {
                    override fun isValid() = true
                    override fun getPipelineIndex() = BiobuzzTagClusters.PIPELINE_RED_AUDIENCE
                    override fun getFiducialResults() = redAudienceTags
                    override fun getBotpose() = Pose3D(
                        Position(DistanceUnit.METER, 1.85, 0.05, -0.30, 0),
                        YawPitchRollAngles(AngleUnit.DEGREES, 180.0, 0.0, 0.0, 0),
                    )
                    override fun getBotposeTagCount() = 4
                })
                opMode.gamepad1.left_bumper = true
                lifecycle.tick()
            }
            assertEquals("red-audience", robot.store.state.vision.clusterTargets.single().clusterId)
            assertEquals(BiobuzzAutoAimController.AimSource.CAMERA_FINE_TUNED, opMode.autoAim.lastAimSource)
            assertEquals(BiobuzzTagClusters.PIPELINE_RED_AUDIENCE, hardware.limelight.activePipelineIndex)
        } finally {
            lifecycle.stop()
        }
    }

    @Test fun `turret mode with on-turret Limelight and Axon analog wire aims independently of chassis heading and gates feeder`() {
        val turret = AxonTurretServoController(
            centerServoPosition = 0.5,
            turretRadiansPerServoUnit = Math.toRadians(360.0),
            analogCenterVolts = 1.65,
            turretRadiansPerVolt = Math.toRadians(355.0) / 3.3,
            positionToleranceRadians = Math.toRadians(4.0),
        )
        val controller = BiobuzzAutoAimController(
            cameraForwardOffsetMeters = 0.12,
            cameraLeftOffsetMeters = 0.0,
            cameraHeightMeters = 0.40,
            cameraPitchUpRadians = Math.toRadians(25.0),
            cameraMountedOnTurret = true,
            cameraTargetSmoothingAlpha = 1.0,
            maxCameraDeviationFromHivePivotMeters = BiobuzzAutoAimController.DEFAULT_MAX_CAMERA_DEVIATION_METERS,
        )
        fun voltsFor(angleRad: Double) = turret.analogCenterVolts + angleRad / turret.turretRadiansPerVolt
        fun stateAt(
            x: Double,
            y: Double,
            headingRad: Double,
            clusters: List<ClusterTargetSnapshot> = emptyList(),
        ): RobotState = RobotState(
            drive = DriveState(
                alliance = Alliance.RED,
                poseEstimator = PoseEstimatorSnapshot(x, y, headingRad),
            ),
            vision = VisionState(clusterTargets = clusters),
        )

        // Robot at (-1.7, +1.4) facing NORTH (+90 deg) while Red Hive -X cell is to its RIGHT-REAR.
        val robotX = -1.7
        val robotY = 1.4
        val robotHeading = Math.PI / 2.0
        val odomTargetX = BiobuzzBallisticSolver.activeHiveCellCenterX(0.0, 0)
        val odomTargetY = BiobuzzBallisticSolver.RED_HIVE_Y_METERS
        val expectedFieldAim = kotlin.math.atan2(odomTargetY - robotY, odomTargetX - robotX)
        val expectedTurretAngle = com.areslib.math.wrapAngle(expectedFieldAim - robotHeading)

        // Stage 1: turret is still at 0 rad (1.65 V) -> commands Axon servo directly, feeder gated OFF!
        assertTrue(turret.updateFeedback(voltsFor(0.0), 5000L))
        val cmdSlewing = controller.solveTurretHiveShot(
            state = stateAt(robotX, robotY, robotHeading),
            turret = turret,
            nowMs = 5000L,
        )
        assertEquals(BiobuzzAutoAimController.AimSource.ODOMETRY_FIELD_HALF, controller.lastAimSource)
        assertTrue(cmdSlewing.isWithinLimits)
        assertEquals(expectedTurretAngle, cmdSlewing.targetAngleRadians, 1e-6)
        assertEquals(turret.angleToServoPosition(expectedTurretAngle), cmdSlewing.servoPosition, 1e-12)
        assertFalse(cmdSlewing.isAtPosition)
        assertEquals(0.0, controller.gateTurretFeederVoltage(12.0, 11.4, 11.4, cmdSlewing), 1e-12)

        // Turret settles onto expectedTurretAngle -> analog wire confirms close to position -> feeder UNLOCKS!
        var t = 5020L
        repeat(10) {
            assertTrue(turret.updateFeedback(voltsFor(expectedTurretAngle), t))
            t += 20L
        }
        val settledTime = t - 20L
        val cmdSettled = controller.solveTurretHiveShot(
            state = stateAt(robotX, robotY, robotHeading),
            turret = turret,
            nowMs = settledTime,
        )
        assertTrue(cmdSettled.isAtPosition)
        assertEquals(12.0, controller.gateTurretFeederVoltage(12.0, 11.4, 11.3, cmdSettled), 1e-12)

        // Stage 2: On-turret Limelight sees upright red-scoring opening 1.70 m straight along optical axis
        // (horizontal forward from lens = 1.70 * cos(25 deg) + 0.12 pivot offset = 1.66 m -> shifted slightly from odom).
        val pitchUp = Math.toRadians(25.0)
        val onTurretCluster = ClusterTargetSnapshot(
            clusterId = "red-scoring", sourceId = "ll",
            timestampMs = settledTime - 20L, frameId = settledTime,
            xMeters = -0.06, yMeters = 0.0, zMeters = 1.70,
            contributingTags = 4, visibleTags = 4, spreadMeters = 0.01,
            upX = 0.0, upY = -kotlin.math.cos(pitchUp), upZ = kotlin.math.sin(pitchUp),
        )
        val cmdRefined = controller.solveTurretHiveShot(
            state = stateAt(robotX, robotY, robotHeading, listOf(onTurretCluster)),
            turret = turret,
            nowMs = settledTime,
        )
        assertEquals(BiobuzzAutoAimController.AimSource.CAMERA_FINE_TUNED, controller.lastAimSource)
        assertTrue(cmdRefined.isWithinLimits)
        assertTrue(controller.lastCameraCorrectionMeters > 0.03)

        // Analog feedback wire unplugged (0.0 V) -> skips on-turret camera projection, falls back to Stage 1,
        // and locks out the feeder safely.
        assertFalse(turret.updateFeedback(0.0, settledTime + 20L))
        val cmdFault = controller.solveTurretHiveShot(
            state = stateAt(robotX, robotY, robotHeading, listOf(onTurretCluster)),
            turret = turret,
            nowMs = settledTime + 20L,
        )
        assertEquals(BiobuzzAutoAimController.AimSource.ODOMETRY_FIELD_HALF, controller.lastAimSource)
        assertFalse(cmdFault.isFeedbackValid)
        assertFalse(cmdFault.isAtPosition)
        assertEquals(0.0, controller.gateTurretFeederVoltage(12.0, 11.4, 11.4, cmdFault), 1e-12)
    }
}
