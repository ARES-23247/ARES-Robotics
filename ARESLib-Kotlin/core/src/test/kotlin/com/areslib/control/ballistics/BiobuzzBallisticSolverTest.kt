package com.areslib.control.ballistics

import com.areslib.hardware.vision.ClusterTargetSnapshot
import com.areslib.math.geometry.Pose2d
import com.areslib.math.geometry.Rotation2d
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BiobuzzBallisticSolverTest {
    private val solver = BiobuzzBallisticSolver()

    @Test
    fun `stationary hive and flower ballistic solutions round-trip through landing predictor`() {
        val robotPose = Pose2d(-2.10, 0.32385, Rotation2d.fromDegrees(0.0))
        val redHiveCellX = BiobuzzBallisticSolver.activeHiveCellCenterX(hivePivotX = 0.0, upwardCellIndex = 0)
        val redHiveCellY = 0.32385

        val solution = solver.solveShot(
            robotPose = robotPose,
            targetX = redHiveCellX,
            targetY = redHiveCellY,
            targetZ = BiobuzzBallisticSolver.HIVE_POLLEN_ENTRY_HEIGHT_METERS,
        )

        assertTrue(solution.isValid, "Hive shot from sweet spot should be valid")
        assertTrue(solution.isDescendingArc, "Hive entry must occur on descending arc")
        assertTrue(solution.verticalEntryVelocityMps < 0.0)
        assertTrue(solution.recommendedFlywheelVoltage in 8.0..12.0)

        val aimedPose = Pose2d(robotPose.x, robotPose.y, Rotation2d(solution.aimHeadingRadians))
        val landing = solver.predictLandingPoint(
            robotPose = aimedPose,
            flywheelVoltage = solution.recommendedFlywheelVoltage,
            targetHeightMeters = BiobuzzBallisticSolver.HIVE_POLLEN_ENTRY_HEIGHT_METERS,
        )
        assertTrue(landing.reachesTargetHeight)
        assertEquals(redHiveCellX, landing.landingX, 1e-3)
        assertEquals(redHiveCellY, landing.landingY, 1e-3)

        // Also test Flower shot at ~1.0 m standoff
        val flowerPose = Pose2d(0.72, 0.5941695, Rotation2d.fromDegrees(0.0))
        val flowerSolution = solver.solveShot(
            robotPose = flowerPose,
            targetX = 1.728216,
            targetY = 0.5941695,
            targetZ = BiobuzzBallisticSolver.FLOWER_POLLEN_ENTRY_HEIGHT_METERS,
        )
        assertTrue(flowerSolution.isValid)
        assertTrue(flowerSolution.recommendedFlywheelVoltage in 5.0..8.0)

        val flowerLanding = solver.predictLandingPoint(
            robotPose = Pose2d(flowerPose.x, flowerPose.y, Rotation2d(flowerSolution.aimHeadingRadians)),
            flywheelVoltage = flowerSolution.recommendedFlywheelVoltage,
            targetHeightMeters = BiobuzzBallisticSolver.FLOWER_POLLEN_ENTRY_HEIGHT_METERS,
        )
        assertTrue(flowerLanding.reachesTargetHeight)
        assertEquals(1.728216, flowerLanding.landingX, 1e-3)
        assertEquals(0.5941695, flowerLanding.landingY, 1e-3)
    }

    @Test
    fun `moving robot lead compensation hits stationary hive cell on the move`() {
        val robotPose = Pose2d(-2.05, -0.15, Rotation2d.fromDegrees(15.0))
        val targetX = BiobuzzBallisticSolver.activeHiveCellCenterX(0.0, upwardCellIndex = 0)
        val targetY = 0.32385
        val vxRobot = 0.25
        val vyRobot = 0.45

        val solution = solver.solveShot(
            robotPose = robotPose,
            targetX = targetX,
            targetY = targetY,
            targetZ = BiobuzzBallisticSolver.HIVE_POLLEN_ENTRY_HEIGHT_METERS,
            robotVxMps = vxRobot,
            robotVyMps = vyRobot,
        )

        assertTrue(solution.isValid)
        val aimedPose = Pose2d(robotPose.x, robotPose.y, Rotation2d(solution.aimHeadingRadians))
        val landing = solver.predictLandingPoint(
            robotPose = aimedPose,
            flywheelVoltage = solution.recommendedFlywheelVoltage,
            targetHeightMeters = BiobuzzBallisticSolver.HIVE_POLLEN_ENTRY_HEIGHT_METERS,
            robotVxMps = vxRobot,
            robotVyMps = vyRobot,
        )
        assertTrue(landing.reachesTargetHeight)
        assertTrue(abs(targetX - landing.landingX) < 0.015, "Expected X close to $targetX but got ${landing.landingX}")
        assertTrue(abs(targetY - landing.landingY) < 0.015, "Expected Y close to $targetY but got ${landing.landingY}")
    }

    @Test
    fun `cluster shot solver transforms optical coordinates and rejects stale observations`() {
        val robotPose = Pose2d(-1.80, 0.32385, Rotation2d.fromDegrees(0.0))
        val freshCluster = ClusterTargetSnapshot(
            clusterId = "red-scoring",
            sourceId = "limelight",
            timestampMs = 1000L,
            frameId = 42L,
            xMeters = -0.15, // 0.15m to the left of camera
            yMeters = -0.80,
            zMeters = 1.65,  // 1.65m in front of camera
            contributingTags = 3,
            visibleTags = 3,
            spreadMeters = 0.01,
        )

        val valid = solver.solveClusterShot(
            robotPose = robotPose,
            clusterTarget = freshCluster,
            nowMs = 1100L,
            maxAgeMs = 250L,
        )
        assertTrue(valid.isValid)
        assertTrue(valid.aimHeadingRadians > 0.0, "Target to the left (-xMeters in optical frame) requires positive CCW heading")

        val stale = solver.solveClusterShot(
            robotPose = robotPose,
            clusterTarget = freshCluster,
            nowMs = 1500L,
            maxAgeMs = 250L,
        )
        assertFalse(stale.isValid, "Stale cluster target must fail closed")
    }

    @Test
    fun `at-speed feeder interlock gates transfer voltage until flywheel and heading are ready`() {
        // Spinning up: measured 8.5V vs target 11.5V -> gated to 0.0V
        assertEquals(
            0.0,
            solver.gateFeederVoltage(
                requestedFeederVoltage = 12.0,
                targetFlywheelVoltage = 11.5,
                measuredFlywheelVoltage = 8.5,
            ),
            1e-9,
        )

        // At speed and aligned -> passes 12.0V
        assertEquals(
            12.0,
            solver.gateFeederVoltage(
                requestedFeederVoltage = 12.0,
                targetFlywheelVoltage = 11.5,
                measuredFlywheelVoltage = 11.2,
                headingErrorRadians = Math.toRadians(2.0),
            ),
            1e-9,
        )

        // At speed but heading misaligned by 15 deg -> gated to 0.0V
        assertEquals(
            0.0,
            solver.gateFeederVoltage(
                requestedFeederVoltage = 12.0,
                targetFlywheelVoltage = 11.5,
                measuredFlywheelVoltage = 11.5,
                headingErrorRadians = Math.toRadians(15.0),
            ),
            1e-9,
        )
    }

    @Test
    fun `field-half cell selector applies centerline hysteresis and projects pitched camera targets to field XY`() {
        assertEquals(0, BiobuzzBallisticSolver.hiveCellIndexForFieldHalf(-0.8))
        assertEquals(1, BiobuzzBallisticSolver.hiveCellIndexForFieldHalf(0.8))
        // Hysteresis holds previous half within +-0.10m band
        assertEquals(0, BiobuzzBallisticSolver.hiveCellIndexForFieldHalf(0.05, previousCellIndex = 0, halfHysteresisMeters = 0.10))
        assertEquals(1, BiobuzzBallisticSolver.hiveCellIndexForFieldHalf(0.15, previousCellIndex = 0, halfHysteresisMeters = 0.10))
        assertEquals(1, BiobuzzBallisticSolver.hiveCellIndexForFieldHalf(-0.05, previousCellIndex = 1, halfHysteresisMeters = 0.10))
        assertEquals(0, BiobuzzBallisticSolver.hiveCellIndexForFieldHalf(-0.15, previousCellIndex = 1, halfHysteresisMeters = 0.10))

        assertEquals(BiobuzzBallisticSolver.RED_HIVE_Y_METERS, BiobuzzBallisticSolver.hivePivotYMeters(true), 1e-12)
        assertEquals(BiobuzzBallisticSolver.BLUE_HIVE_Y_METERS, BiobuzzBallisticSolver.hivePivotYMeters(false), 1e-12)

        // Camera pitched up 30 deg looking straight along optical axis at 2.0m -> horizontal forward = 2*cos(30) = sqrt(3).
        val pitchUp = Math.toRadians(30.0)
        val snap = ClusterTargetSnapshot("red-scoring", "ll", 1000, 1000, 0.0, 0.0, 2.0, 4, 4, 0.0)
        val outXY = DoubleArray(2)
        assertTrue(
            BiobuzzBallisticSolver.clusterTargetToFieldXY(
                robotPose = Pose2d(-2.0, 0.3, Rotation2d(0.0)),
                clusterTarget = snap,
                cameraForwardOffsetMeters = 0.2,
                cameraPitchUpRadians = pitchUp,
                outXY = outXY,
            )
        )
        assertEquals(-2.0 + 0.2 + 2.0 * kotlin.math.cos(pitchUp), outXY[0], 1e-10)
        assertEquals(0.3, outXY[1], 1e-10)
    }

    @Test
    fun `sotm lead scale and feeder launch delay shift virtual target proportionally to robot velocity`() {
        val solver = BiobuzzBallisticSolver()
        val pose = Pose2d(-2.05, 0.32385, Rotation2d(0.0))
        val targetX = BiobuzzBallisticSolver.activeHiveCellCenterX(hivePivotX = 0.0, upwardCellIndex = 0)
        val targetY = BiobuzzBallisticSolver.RED_HIVE_Y_METERS

        val baseline = solver.solveShot(
            robotPose = pose,
            targetX = targetX,
            targetY = targetY,
            robotVxMps = 0.0,
            robotVyMps = 0.6,
            out = BiobuzzBallisticSolver.BallisticSolution(),
        )
        assertTrue(baseline.isValid)

        val scaled = solver.solveShot(
            robotPose = pose,
            targetX = targetX,
            targetY = targetY,
            robotVxMps = 0.0,
            robotVyMps = 0.6,
            out = BiobuzzBallisticSolver.BallisticSolution(),
            sotmLeadScale = 1.15,
            feederLaunchDelaySeconds = 0.12,
        )
        assertTrue(scaled.isValid)
        // Extra lead shifts virtualTargetY further negative when strafing +Y.
        assertTrue(scaled.virtualTargetY < baseline.virtualTargetY - 0.08)
        assertEquals(
            targetY - 0.6 * (scaled.timeOfFlightSeconds * 1.15 + 0.12),
            scaled.virtualTargetY,
            1e-9,
        )

        // Out-of-bounds SOTM lead parameters fail closed.
        val invalid = solver.solveShot(
            robotPose = pose,
            targetX = targetX,
            targetY = targetY,
            robotVyMps = 0.6,
            sotmLeadScale = -0.1,
            feederLaunchDelaySeconds = 0.0,
        )
        assertFalse(invalid.isValid)
    }
}
