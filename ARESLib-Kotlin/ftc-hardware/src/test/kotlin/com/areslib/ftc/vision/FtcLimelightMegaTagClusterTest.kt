package com.areslib.ftc.vision

import com.areslib.Store
import com.areslib.hardware.vision.*
import com.areslib.reducer.rootReducer
import com.areslib.state.RobotState
import com.areslib.util.RobotClock
import com.qualcomm.hardware.limelightvision.*
import com.sun.management.ThreadMXBean
import org.firstinspires.ftc.robotcore.external.navigation.*
import java.lang.management.ManagementFactory
import kotlin.test.*

class FtcLimelightMegaTagClusterTest {
    private fun bioCluster(id: String, firstId: Int): AprilTagCluster = AprilTagCluster(
        id = id,
        members = listOf(-6.5, -2.75, 2.75, 6.5).mapIndexed { i, xIn ->
            AprilTagClusterMember(firstId + i, -xIn * 0.0254, -7.1874 * 0.0254, 5.622 * 0.0254)
        },
    )

    private val pipelines = listOf(
        AprilTagClusterPipeline(1, bioCluster("red-scoring", 30), 0.08255),
        AprilTagClusterPipeline(2, bioCluster("red-audience", 34), 0.08255),
        AprilTagClusterPipeline(3, bioCluster("blue-audience", 38), 0.08255),
        AprilTagClusterPipeline(4, bioCluster("blue-scoring", 42), 0.08255),
    )

    private class MockCamera : Limelight3A() {
        var connected = true
        var failResult = false
        val switchHistory = ArrayList<Int>()
        override fun isConnected() = connected
        override fun pipelineSwitch(index: Int): Boolean {
            switchHistory.add(index)
            return super.pipelineSwitch(index)
        }
        override fun getLatestResult(): LLResult? {
            if (failResult) error("limelight fault")
            return simulatedResult
        }
    }

    private fun fiducial(id: Int): LLResultTypes.FiducialResult =
        LLResultTypes.FiducialResult(id, 0.0, 0.0, Pose3D())

    private fun megaTagFrame(
        pipelineIndex: Int,
        tagIds: List<Int>,
        botposeMt1: Pose3D?,
        botposeMt2: Pose3D? = null,
        botposeTagCount: Int = tagIds.size,
        stampMs: Long = 1000L,
        latencyMs: Double = 15.0,
    ): LLResult = object : LLResult(controlHubTimestampMs = stampMs, captureLatency = latencyMs) {
        override fun isValid() = true
        override fun getPipelineIndex() = pipelineIndex
        override fun getFiducialResults() = tagIds.map { fiducial(it) }
        override fun getBotpose() = botposeMt1
        override fun getBotpose_MT2() = botposeMt2
        override fun getBotposeTagCount() = botposeTagCount
    }

    private fun poseMetersDegrees(
        x: Double,
        y: Double,
        z: Double,
        yawDeg: Double = 180.0,
        pitchDeg: Double = 0.0,
        rollDeg: Double = 0.0,
    ): Pose3D = Pose3D(
        Position(DistanceUnit.METER, x, y, z, 0),
        YawPitchRollAngles(AngleUnit.DEGREES, yawDeg, pitchDeg, rollDeg, 0),
    )

    @BeforeTest fun setClock() { RobotClock.useMockTime(1000L) }
    @AfterTest fun restoreClock() { RobotClock.useSystemTime() }

    @Test
    fun `config uploads all four cluster fmaps and solves MegaTag 1 target into Redux without EKF leak`() {
        val camera = MockCamera()
        val io = FtcLimelightIO(camera, sourceId = "ll-hive")
        io.configureMegaTagClusterPipelines(pipelines, uploadMaps = true, autoSwitch = true)

        assertEquals(setOf(1, 2, 3, 4), camera.uploadedFieldmaps.keys)
        for (p in pipelines) {
            val map = requireNotNull(camera.uploadedFieldmaps[p.pipelineIndex])
            assertTrue(map.isValid())
            assertEquals("ftc", map.getType())
            assertEquals(4, map.getNumberOfTags())
            assertEquals(p.cluster.members.map { it.tagId }, map.getFiducials().map { it.getId() })
            assertEquals(82.55, map.getFiducials().first().getSize(), 1e-12)
        }
        assertEquals(1, camera.activePipelineIndex)
        assertEquals(1, io.activeClusterPipelineIndex)

        // MegaTag 1 says camera is at (2.8, +0.25, -0.35) facing -X; MegaTag 2 deliberately carries bogus data.
        camera.simulatedResult = megaTagFrame(
            pipelineIndex = 1,
            tagIds = listOf(30, 31, 32, 33),
            botposeMt1 = poseMetersDegrees(2.8, 0.25, -0.35, yawDeg = 180.0),
            botposeMt2 = poseMetersDegrees(99.0, 99.0, 99.0, yawDeg = 0.0),
            botposeTagCount = 4,
            stampMs = 1000L,
            latencyMs = 18.0,
        )

        val store = Store(RobotState(), ::rootReducer)
        val initialEstimator = store.state.drive.poseEstimator
        val tracker = FtcVisionTracker(store, io, null)
        tracker.update(1000L)

        val target = store.state.vision.clusterTargets.single()
        assertEquals("red-scoring", target.clusterId)
        assertEquals("ll-hive", target.sourceId)
        assertEquals(-0.25, target.xMeters, 1e-10)
        assertEquals(-0.35, target.yMeters, 1e-10)
        assertEquals(2.8, target.zMeters, 1e-10)
        assertEquals(4, target.contributingTags)
        assertEquals(4, target.visibleTags)
        assertEquals(982L, target.timestampMs)
        assertTrue(tracker.visionInputs.measurements.isEmpty(), "Cluster camera must never publish EKF measurements")
        assertSame(initialEstimator, store.state.drive.poseEstimator)
        io.close()
    }

    @Test
    fun `explicit selectTargetCluster gates stale frames during async pipeline switch`() {
        val camera = MockCamera()
        val io = FtcLimelightIO(camera, sourceId = "ll-hive")
        io.configureMegaTagClusterPipelines(pipelines, uploadMaps = false, autoSwitch = false)
        val inputs = VisionIOInputs()

        assertTrue(io.selectTargetCluster("red-audience"))
        assertEquals(2, camera.activePipelineIndex)
        assertFalse(io.selectTargetCluster("unknown-cluster"))

        // Camera still reports old pipeline 1 frame while switch is in flight -> must fail closed.
        camera.simulatedResult = megaTagFrame(
            pipelineIndex = 1,
            tagIds = listOf(30, 31),
            botposeMt1 = poseMetersDegrees(2.5, 0.0, 0.0),
        )
        io.updateInputs(inputs)
        assertTrue(inputs.clusterTargets.isEmpty())
        assertTrue(inputs.measurements.isEmpty())

        // Camera finishes switching to pipeline 2 and sees tags 34, 35 -> accepted.
        camera.simulatedResult = megaTagFrame(
            pipelineIndex = 2,
            tagIds = listOf(34, 35),
            botposeMt1 = poseMetersDegrees(2.2, -0.15, -0.30),
        )
        io.updateInputs(inputs)
        val target = inputs.clusterTargets.single()
        assertEquals("red-audience", target.clusterId)
        assertEquals(0.15, target.xMeters, 1e-10)
        assertEquals(-0.30, target.yMeters, 1e-10)
        assertEquals(2.2, target.zMeters, 1e-10)
        assertEquals(2, target.contributingTags)
        io.close()
    }

    @Test
    fun `autoSwitch transitions to another visible cluster with cooldown and fails closed until camera switches`() {
        val camera = MockCamera()
        val io = FtcLimelightIO(camera, sourceId = "ll-hive")
        io.configureMegaTagClusterPipelines(pipelines, uploadMaps = false, autoSwitch = true)
        val inputs = VisionIOInputs()

        // Currently on slot 1 (red-scoring), but camera sees tags 38 & 39 (blue-audience, slot 3).
        camera.simulatedResult = megaTagFrame(
            pipelineIndex = 1,
            tagIds = listOf(38, 39),
            botposeMt1 = poseMetersDegrees(2.0, 0.0, 0.0),
        )
        io.updateInputs(inputs)
        assertEquals(3, camera.activePipelineIndex)
        assertTrue(inputs.clusterTargets.isEmpty(), "Must not publish stale slot 1 pose after requesting switch to slot 3")

        // Cooldown prevents immediate thrashing at +40ms if slot 4 flickers before slot 3 frame arrives.
        RobotClock.useMockTime(1040L)
        camera.simulatedResult = megaTagFrame(
            pipelineIndex = 1,
            tagIds = listOf(42, 43, 44),
            botposeMt1 = poseMetersDegrees(2.0, 0.0, 0.0),
            stampMs = 1040L,
        )
        io.updateInputs(inputs)
        assertEquals(3, camera.activePipelineIndex)

        // Slot 3 frame arrives -> accepted immediately.
        RobotClock.useMockTime(1060L)
        camera.simulatedResult = megaTagFrame(
            pipelineIndex = 3,
            tagIds = listOf(38, 39),
            botposeMt1 = poseMetersDegrees(2.4, 0.0, -0.25),
            stampMs = 1060L,
        )
        io.updateInputs(inputs)
        val target = inputs.clusterTargets.single()
        assertEquals("blue-audience", target.clusterId)
        assertEquals(2.4, target.zMeters, 1e-10)

        // After cooldown elapses (>= 100ms), if blue-audience disappears and blue-scoring appears, auto-switches to 4.
        RobotClock.useMockTime(1150L)
        camera.simulatedResult = megaTagFrame(
            pipelineIndex = 3,
            tagIds = listOf(42, 43),
            botposeMt1 = poseMetersDegrees(2.4, 0.0, -0.25),
            stampMs = 1150L,
        )
        io.updateInputs(inputs)
        assertEquals(4, camera.activePipelineIndex)
        assertTrue(inputs.clusterTargets.isEmpty())
        io.close()
    }

    @Test
    fun `autoSwitch switches away from an upside-down active cluster toward another visible cluster`() {
        val camera = MockCamera()
        val io = FtcLimelightIO(camera, sourceId = "ll-hive")
        val cameraPitchUp = Math.toRadians(25.0)
        io.configureMegaTagClusterPipelines(
            pipelines = pipelines,
            uploadMaps = false,
            autoSwitch = true,
            cameraPitchUpRadians = cameraPitchUp,
            minUprightAlignment = 0.35,
        )
        val inputs = VisionIOInputs()

        // Upright active cell (slot 1) with pitched camera (pitch = -25 deg in FLU) -> stays on slot 1.
        camera.simulatedResult = megaTagFrame(
            pipelineIndex = 1,
            tagIds = listOf(30, 31, 34, 35),
            botposeMt1 = poseMetersDegrees(2.2, 0.0, -0.5, yawDeg = 180.0, pitchDeg = -25.0, rollDeg = 0.0),
            botposeTagCount = 2,
            stampMs = 1000L,
        )
        io.updateInputs(inputs)
        val uprightTarget = inputs.clusterTargets.single().snapshot()
        assertEquals("red-scoring", uprightTarget.clusterId)
        assertTrue(uprightTarget.isUpright(cameraPitchUp, 0.35))
        assertEquals(1, camera.activePipelineIndex)

        // Active cell (slot 1) tips upside down (roll = 180 deg) while red-audience tags (34, 35) are visible ->
        // publishes the downward orientation and switches pipeline to slot 2.
        RobotClock.useMockTime(1120L)
        camera.simulatedResult = megaTagFrame(
            pipelineIndex = 1,
            tagIds = listOf(30, 31, 34, 35),
            botposeMt1 = poseMetersDegrees(2.2, 0.0, 0.2, yawDeg = 180.0, pitchDeg = 25.0, rollDeg = 180.0),
            botposeTagCount = 2,
            stampMs = 1120L,
        )
        io.updateInputs(inputs)
        val invertedTarget = inputs.clusterTargets.single().snapshot()
        assertFalse(invertedTarget.isUpright(cameraPitchUp, 0.35))
        assertEquals(2, camera.activePipelineIndex)
        io.close()
    }

    @Test
    fun `blind fallback toggles two alliance pipelines on empty timeout or upside-down cell with strict ID filters`() {
        val redOnlyPipelines = listOf(pipelines[0], pipelines[1])
        val camera = MockCamera()
        val io = FtcLimelightIO(camera, sourceId = "ll-hive")
        io.configureMegaTagClusterPipelines(
            pipelines = redOnlyPipelines,
            uploadMaps = false,
            autoSwitch = true,
            cameraPitchUpRadians = 0.0,
            minUprightAlignment = 0.35,
            blindToggleAfterEmptyMs = 200L,
        )
        val inputs = VisionIOInputs()
        assertEquals(1, camera.activePipelineIndex)

        // Strict ID filters: slot 1 sees zero tags at t=1000..1180 -> waits until 200ms threshold.
        camera.simulatedResult = megaTagFrame(1, emptyList(), null, stampMs = 1000L)
        io.updateInputs(inputs)
        assertEquals(1, camera.activePipelineIndex)

        RobotClock.useMockTime(1180L)
        camera.simulatedResult = megaTagFrame(1, emptyList(), null, stampMs = 1180L)
        io.updateInputs(inputs)
        assertEquals(1, camera.activePipelineIndex)

        // At t=1200 (>= 200ms empty) -> blind-toggles from slot 1 to slot 2!
        RobotClock.useMockTime(1200L)
        camera.simulatedResult = megaTagFrame(1, emptyList(), null, stampMs = 1200L)
        io.updateInputs(inputs)
        assertEquals(2, camera.activePipelineIndex)

        // Slot 2 sees upright red-audience tags -> locks onto slot 2 and stops toggling.
        RobotClock.useMockTime(1240L)
        camera.simulatedResult = megaTagFrame(
            pipelineIndex = 2,
            tagIds = listOf(34, 35),
            botposeMt1 = poseMetersDegrees(2.1, 0.0, -0.3, yawDeg = 180.0, pitchDeg = 0.0, rollDeg = 0.0),
            stampMs = 1240L,
        )
        io.updateInputs(inputs)
        assertEquals("red-audience", inputs.clusterTargets.single().clusterId)
        assertEquals(2, camera.activePipelineIndex)

        // Even 300ms later while upright tags remain visible on slot 2 -> stays locked on slot 2.
        RobotClock.useMockTime(1550L)
        camera.simulatedResult = megaTagFrame(
            pipelineIndex = 2,
            tagIds = listOf(34, 35),
            botposeMt1 = poseMetersDegrees(2.1, 0.0, -0.3, yawDeg = 180.0, pitchDeg = 0.0, rollDeg = 0.0),
            stampMs = 1550L,
        )
        io.updateInputs(inputs)
        assertEquals(2, camera.activePipelineIndex)

        // Slot 2 tips upside down (roll = 180 deg) with ONLY slot 2's own tags visible (hard ID filter) ->
        // blind-toggles back to slot 1!
        RobotClock.useMockTime(1600L)
        camera.simulatedResult = megaTagFrame(
            pipelineIndex = 2,
            tagIds = listOf(34, 35),
            botposeMt1 = poseMetersDegrees(2.1, 0.0, 0.2, yawDeg = 180.0, pitchDeg = 0.0, rollDeg = 180.0),
            stampMs = 1600L,
        )
        io.updateInputs(inputs)
        assertFalse(inputs.clusterTargets.single().snapshot().isUpright(0.0, 0.35))
        assertEquals(1, camera.activePipelineIndex)

        // Disabling blindToggleAfterEmptyMs (0L) prevents blind cycling on empty frames.
        io.configureMegaTagClusterPipelines(
            pipelines = redOnlyPipelines,
            uploadMaps = false,
            autoSwitch = true,
            blindToggleAfterEmptyMs = 0L,
        )
        RobotClock.useMockTime(2000L)
        camera.simulatedResult = megaTagFrame(1, emptyList(), null, stampMs = 2000L)
        io.updateInputs(inputs)
        RobotClock.useMockTime(2500L)
        camera.simulatedResult = megaTagFrame(1, emptyList(), null, stampMs = 2500L)
        io.updateInputs(inputs)
        assertEquals(1, camera.activePipelineIndex)
        io.close()
    }

    @Test
    fun `missing tags mismatched botposeTagCount invalid latency disconnect and close fail closed`() {
        val camera = MockCamera()
        val io = FtcLimelightIO(camera)
        io.configureMegaTagClusterPipelines(pipelines, uploadMaps = false, autoSwitch = false)
        val inputs = VisionIOInputs()

        // Valid baseline
        camera.simulatedResult = megaTagFrame(1, listOf(30, 31), poseMetersDegrees(2.5, 0.0, 0.0))
        io.updateInputs(inputs)
        assertEquals(1, inputs.clusterTargets.size)

        // Residual botpose with 0 matching tags -> rejected
        camera.simulatedResult = megaTagFrame(1, emptyList(), poseMetersDegrees(2.5, 0.0, 0.0), botposeTagCount = 0)
        io.updateInputs(inputs)
        assertTrue(inputs.clusterTargets.isEmpty())

        // Corrupted fmap reporting more tags than cluster has -> rejected
        camera.simulatedResult = megaTagFrame(1, listOf(30, 31), poseMetersDegrees(2.5, 0.0, 0.0), botposeTagCount = 5)
        io.updateInputs(inputs)
        assertTrue(inputs.clusterTargets.isEmpty())

        // Disconnect / exception / close
        camera.connected = false
        io.updateInputs(inputs)
        assertTrue(inputs.clusterTargets.isEmpty())
        camera.connected = true
        camera.failResult = true
        io.updateInputs(inputs)
        assertTrue(inputs.clusterTargets.isEmpty())
        camera.failResult = false

        io.close()
        assertEquals(-1, io.activeClusterPipelineIndex)
        assertFalse(io.selectTargetCluster("red-scoring"))
    }

    @Test
    fun `duplicate pipeline slots cluster IDs and member tags fail at configuration`() {
        val io = FtcLimelightIO(MockCamera())
        assertFailsWith<IllegalArgumentException> {
            io.configureMegaTagClusterPipelines(
                listOf(pipelines[0], AprilTagClusterPipeline(1, pipelines[1].cluster, 0.08255)),
                uploadMaps = false,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            io.configureMegaTagClusterPipelines(
                listOf(pipelines[0], AprilTagClusterPipeline(2, pipelines[0].cluster, 0.08255)),
                uploadMaps = false,
            )
        }
        io.close()
    }

    @Test
    fun `steady-state MegaTag cluster polling avoids per-frame heap allocations`() {
        val camera = MockCamera()
        val io = FtcLimelightIO(camera)
        io.configureMegaTagClusterPipelines(pipelines, uploadMaps = false, autoSwitch = true)
        val cachedFiducials = listOf(fiducial(30), fiducial(31), fiducial(32), fiducial(33))
        val cachedPose = poseMetersDegrees(2.5, 0.1, -0.25)
        camera.simulatedResult = object : LLResult(controlHubTimestampMs = 1000L, captureLatency = 10.0) {
            override fun isValid() = true
            override fun getPipelineIndex() = 1
            override fun getFiducialResults() = cachedFiducials
            override fun getBotpose() = cachedPose
            override fun getBotposeTagCount() = 4
        }
        val inputs = VisionIOInputs()
        repeat(20_000) { io.updateInputs(inputs) }
        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        bean.isThreadAllocatedMemoryEnabled = true
        val tid = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(tid)
        repeat(2_000) { io.updateInputs(inputs) }
        val allocated = bean.getThreadAllocatedBytes(tid) - before
        assertTrue(allocated <= 4096, "Expected zero steady-state allocations, saw $allocated bytes")
        io.close()
    }
}
