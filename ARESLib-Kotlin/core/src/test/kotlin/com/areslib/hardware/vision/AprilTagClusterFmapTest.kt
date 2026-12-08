package com.areslib.hardware.vision

import com.areslib.state.AprilTagMapCodec
import com.areslib.state.AprilTagMapFormat
import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.test.*

class AprilTagClusterFmapTest {
    private val biobuzzRedScoring = AprilTagCluster(
        id = "red-scoring",
        members = listOf(-6.5, -2.75, 2.75, 6.5).mapIndexed { i, xIn ->
            AprilTagClusterMember(30 + i, -xIn * 0.0254, -7.1874 * 0.0254, 5.622 * 0.0254)
        },
    )

    @Test
    fun `cluster fmap encodes valid Limelight JSON and round-trips through AprilTagMapCodec`() {
        val pipeline = AprilTagClusterPipeline(
            pipelineIndex = 1,
            cluster = biobuzzRedScoring,
            tagSizeMeters = 0.08255,
        )
        val json = AprilTagClusterFmap.encodeLimelightFmap(pipeline)
        assertTrue(json.contains("\"type\": \"ftc\""))

        val decoded = AprilTagMapCodec.decodeLimelightFmap(json)
        assertEquals(AprilTagMapFormat.LIMELIGHT_FMAP, decoded.format)
        assertEquals(listOf(30, 31, 32, 33), decoded.tags.map { it.id })

        val expectedY = listOf(-0.1651, -0.06985, 0.06985, 0.1651)
        for (i in decoded.tags.indices) {
            val tag = decoded.tags[i]
            assertEquals("apriltag3_36h11_classic", tag.family)
            assertEquals(0.08255, tag.sizeMeters!!, 1e-12)
            assertEquals(0.1427988, tag.x, 1e-12)
            assertEquals(expectedY[i], tag.y, 1e-12)
            assertEquals(-0.18255996, tag.z, 1e-12)
            assertEquals(0.0, tag.roll, 1e-12)
            assertEquals(0.0, tag.pitch, 1e-12)
            assertEquals(0.0, tag.yaw, 1e-12)
        }
    }

    @Test
    fun `cluster-local MegaTag pose inversion matches expected optical camera coordinates across 3D poses`() {
        val out = ClusterTargetMeasurement()

        // Straight ahead: camera at (3, 0, 0) facing -X (yaw = pi) -> aiming point at (0, 0, 3) optical.
        assertTrue(
            AprilTagClusterFmap.clusterLocalPoseToCameraOptical(
                xMeters = 3.0, yMeters = 0.0, zMeters = 0.0,
                rollRadians = 0.0, pitchRadians = 0.0, yawRadians = Math.PI,
                maxRangeMeters = 8.0, out = out,
            )
        )
        assertEquals(0.0, out.xMeters, 1e-12)
        assertEquals(0.0, out.yMeters, 1e-12)
        assertEquals(3.0, out.zMeters, 1e-12)

        // Camera shifted +0.5 m in +Y_map (to viewer's right), below opening by 0.4 m (z = -0.4):
        // Opening is 0.5 m to camera's LEFT (xMeters = -0.5) and 0.4 m ABOVE (yMeters = -0.4).
        assertTrue(
            AprilTagClusterFmap.clusterLocalPoseToCameraOptical(
                xMeters = 2.5, yMeters = 0.5, zMeters = -0.4,
                rollRadians = 0.0, pitchRadians = 0.0, yawRadians = Math.PI,
                maxRangeMeters = 8.0, out = out,
            )
        )
        assertEquals(-0.5, out.xMeters, 1e-12)
        assertEquals(-0.4, out.yMeters, 1e-12)
        assertEquals(2.5, out.zMeters, 1e-12)
        val snap = out.snapshot()
        assertTrue(snap.bearingRadians > 0.0, "Target to camera left must have positive bearing")
        assertTrue(snap.elevationRadians > 0.0, "Target above camera must have positive elevation")

        // Camera yawed +15 deg CCW (left) from straight-on: opening appears 15 deg to camera's RIGHT.
        val yawRad = Math.PI + Math.toRadians(15.0)
        assertTrue(
            AprilTagClusterFmap.clusterLocalPoseToCameraOptical(
                xMeters = 3.0, yMeters = 0.0, zMeters = 0.0,
                rollRadians = 0.0, pitchRadians = 0.0, yawRadians = yawRad,
                maxRangeMeters = 8.0, out = out,
            )
        )
        assertEquals(-Math.toRadians(15.0), atan2(-out.xMeters, out.zMeters), 1e-12)
        assertEquals(3.0, hypot(out.xMeters, out.zMeters), 1e-12)

        // Camera pitched nose-UP (-20 deg about FLU +Y left): horizontal target appears 20 deg DOWN.
        assertTrue(
            AprilTagClusterFmap.clusterLocalPoseToCameraOptical(
                xMeters = 3.0, yMeters = 0.0, zMeters = 0.0,
                rollRadians = 0.0, pitchRadians = Math.toRadians(-20.0), yawRadians = Math.PI,
                maxRangeMeters = 8.0, out = out,
            )
        )
        assertEquals(-Math.toRadians(20.0), atan2(-out.yMeters, hypot(out.xMeters, out.zMeters)), 1e-12)
    }

    @Test
    fun `MegaTag cluster pose inversion matches AprilTagClusterTracker reconstruction for coupled 3D rotations`() {
        // Construct a known 3D camera pose (p_map, R_map_camFlu) in the cluster-local frame,
        // project each cluster tag into optical camera space, run AprilTagClusterTracker,
        // and verify AprilTagClusterFmap.clusterLocalPoseToCameraOptical produces the exact same point.
        val cases = listOf(
            // Upright cells with coupled 3D roll/pitch/yaw
            doubleArrayOf(2.4, -0.35, -0.55, Math.toRadians(6.0), Math.toRadians(-14.0), Math.PI - Math.toRadians(18.0)),
            doubleArrayOf(3.1, 0.72, -0.22, Math.toRadians(-9.0), Math.toRadians(-8.0), Math.PI + Math.toRadians(23.0)),
            doubleArrayOf(1.6, 0.15, 0.30, Math.toRadians(4.0), Math.toRadians(11.0), Math.PI - Math.toRadians(7.0)),
            // Upside-down cell (camera inverted relative to cell frame: roll ~ 180 deg)
            doubleArrayOf(2.2, 0.20, 0.35, Math.PI - Math.toRadians(8.0), Math.toRadians(12.0), Math.PI + Math.toRadians(15.0)),
        )
        val tracker = AprilTagClusterTracker(biobuzzRedScoring)
        val trackerOut = ClusterTargetMeasurement()
        val fmapOut = ClusterTargetMeasurement()

        for (c in cases) {
            val px = c[0]; val py = c[1]; val pz = c[2]
            val roll = c[3]; val pitch = c[4]; val yaw = c[5]
            assertTrue(
                AprilTagClusterFmap.clusterLocalPoseToCameraOptical(px, py, pz, roll, pitch, yaw, 8.0, fmapOut)
            )

            // R_map_camFlu = Rz(yaw) * Ry(pitch) * Rx(roll)
            val rMapCamFlu = eulerMatrix(roll, pitch, yaw)
            // Change of basis: optical (+X right, +Y down, +Z forward) -> FLU (+X fwd, +Y left, +Z up)
            // v_flu = [v_opt.z, -v_opt.x, -v_opt.y] => R_flu_opt = [[0,0,1],[-1,0,0],[0,-1,0]]
            val rFluOpt = arrayOf(
                doubleArrayOf(0.0, 0.0, 1.0),
                doubleArrayOf(-1.0, 0.0, 0.0),
                doubleArrayOf(0.0, -1.0, 0.0),
            )
            // Tag optical object frame -> map frame: v_map = [-v_tagOpt.z, +v_tagOpt.x, -v_tagOpt.y]
            val rMapTagOpt = arrayOf(
                doubleArrayOf(0.0, 0.0, -1.0),
                doubleArrayOf(1.0, 0.0, 0.0),
                doubleArrayOf(0.0, -1.0, 0.0),
            )
            // R_camOpt_tagOpt = (R_map_camFlu * R_flu_opt)^T * R_map_tagOpt
            val rMapCamOpt = matMul(rMapCamFlu, rFluOpt)
            val rCamOptTagOpt = matMul(transpose(rMapCamOpt), rMapTagOpt)
            val (tRoll, tPitch, tYaw) = matrixToEuler(rCamOptTagOpt)

            tracker.beginFrame()
            for (member in biobuzzRedScoring.members) {
                val tagMapX = member.offsetZ
                val tagMapY = -member.offsetX
                val tagMapZ = member.offsetY
                val dx = tagMapX - px
                val dy = tagMapY - py
                val dz = tagMapZ - pz
                // p_tag_in_camOpt = R_map_camOpt^T * (p_tag_map - p_cam_map)
                val tx = rMapCamOpt[0][0] * dx + rMapCamOpt[1][0] * dy + rMapCamOpt[2][0] * dz
                val ty = rMapCamOpt[0][1] * dx + rMapCamOpt[1][1] * dy + rMapCamOpt[2][1] * dz
                val tz = rMapCamOpt[0][2] * dx + rMapCamOpt[1][2] * dy + rMapCamOpt[2][2] * dz
                tracker.addTag(member.tagId, tx, ty, tz, tRoll, tPitch, tYaw)
            }
            assertTrue(tracker.finishFrame(trackerOut, "ll", 1000, 1000))
            assertEquals(trackerOut.xMeters, fmapOut.xMeters, 1e-10)
            assertEquals(trackerOut.yMeters, fmapOut.yMeters, 1e-10)
            assertEquals(trackerOut.zMeters, fmapOut.zMeters, 1e-10)
            assertEquals(trackerOut.upX, fmapOut.upX, 1e-10)
            assertEquals(trackerOut.upY, fmapOut.upY, 1e-10)
            assertEquals(trackerOut.upZ, fmapOut.upZ, 1e-10)
        }
    }

    @Test
    fun `upright alignment and target height helpers compensate for upward camera pitch and reject downward cells`() {
        val out = ClusterTargetMeasurement()
        val cameraPitchUp = Math.toRadians(30.0)
        val cameraHeight = 0.35

        // Upright vertical cell viewed by a camera pitched nose-UP 30 deg (pitch = -30 deg in FLU).
        assertTrue(
            AprilTagClusterFmap.clusterLocalPoseToCameraOptical(
                xMeters = 2.0, yMeters = 0.0, zMeters = -1.11,
                rollRadians = 0.0, pitchRadians = -cameraPitchUp, yawRadians = Math.PI,
                maxRangeMeters = 8.0, out = out,
            )
        )
        val uprightSnap = out.snapshot()
        assertEquals(1.0, uprightSnap.uprightAlignment(cameraPitchUp), 1e-12)
        assertTrue(uprightSnap.isUpright(cameraPitchUp, minAlignment = 0.5))
        assertEquals(cameraHeight + 1.11, uprightSnap.targetHeightMeters(cameraHeight, cameraPitchUp), 1e-12)

        // Upside-down cell (roll = 180 deg) viewed by the same 30 deg upward-pitched camera.
        // In cell-local frame where +Z points DOWN in world, a camera pitched nose-up in world
        // has pitch = +30 deg in the inverted cell's FLU frame.
        assertTrue(
            AprilTagClusterFmap.clusterLocalPoseToCameraOptical(
                xMeters = 2.0, yMeters = 0.0, zMeters = 0.30,
                rollRadians = Math.PI, pitchRadians = cameraPitchUp, yawRadians = Math.PI,
                maxRangeMeters = 8.0, out = out,
            )
        )
        val invertedSnap = out.snapshot()
        assertEquals(-1.0, invertedSnap.uprightAlignment(cameraPitchUp), 1e-12)
        assertFalse(invertedSnap.isUpright(cameraPitchUp, minAlignment = 0.0))
        assertFalse(invertedSnap.isUpright(cameraPitchUp, minAlignment = 0.35))

        // Mid-tip 75 deg roll from upright: alignment = cos(75 deg) ~ 0.2588.
        val midTip = ClusterTargetSnapshot(
            "red-scoring", "ll", 1000, 1000, 0.0, -0.5, 2.0, 2, 2, 0.01,
            upX = sin(Math.toRadians(75.0)), upY = -cos(Math.toRadians(75.0)), upZ = 0.0,
        )
        assertTrue(midTip.isUpright(0.0, minAlignment = 0.0))
        assertFalse(midTip.isUpright(0.0, minAlignment = 0.35))

        // Zero vector (legacy/unoriented) and NaN fail closed.
        val unoriented = ClusterTargetSnapshot("c", "ll", 1000, 1000, 0.0, 0.0, 2.0, 1, 1, 0.0, 0.0, 0.0, 0.0)
        assertTrue(unoriented.uprightAlignment(0.0).isNaN())
        assertFalse(unoriented.isUpright(0.0, 0.0))
    }

    @Test
    fun `invalid inputs and out-of-range poses fail closed without mutating output`() {
        val out = ClusterTargetMeasurement().apply {
            xMeters = 1.0; yMeters = 2.0; zMeters = 3.0
        }
        // Target behind camera (camera at +3 facing +X away from origin)
        assertFalse(AprilTagClusterFmap.clusterLocalPoseToCameraOptical(3.0, 0.0, 0.0, 0.0, 0.0, 0.0, 8.0, out))
        // Exceeds max range
        assertFalse(AprilTagClusterFmap.clusterLocalPoseToCameraOptical(9.0, 0.0, 0.0, 0.0, 0.0, Math.PI, 8.0, out))
        // Non-finite
        assertFalse(AprilTagClusterFmap.clusterLocalPoseToCameraOptical(Double.NaN, 0.0, 0.0, 0.0, 0.0, Math.PI, 8.0, out))
        assertEquals(1.0, out.xMeters)
        assertEquals(2.0, out.yMeters)
        assertEquals(3.0, out.zMeters)

        assertFailsWith<IllegalArgumentException> { AprilTagClusterPipeline(-1, biobuzzRedScoring, 0.08255) }
        assertFailsWith<IllegalArgumentException> { AprilTagClusterPipeline(10, biobuzzRedScoring, 0.08255) }
        assertFailsWith<IllegalArgumentException> { AprilTagClusterPipeline(1, biobuzzRedScoring, 0.0) }
        assertFailsWith<IllegalArgumentException> { AprilTagClusterFmap.encodeLimelightFmap(biobuzzRedScoring, 0.08255, type = "invalid") }
    }

    @Test
    fun `clusterLocalPoseToCameraOptical allocates zero heap bytes in steady state`() {
        val out = ClusterTargetMeasurement()
        repeat(50_000) {
            check(AprilTagClusterFmap.clusterLocalPoseToCameraOptical(2.8, 0.3, -0.4, 0.05, -0.1, Math.PI, 8.0, out))
        }
        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        bean.isThreadAllocatedMemoryEnabled = true
        val tid = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(tid)
        repeat(10_000) {
            check(AprilTagClusterFmap.clusterLocalPoseToCameraOptical(2.8, 0.3, -0.4, 0.05, -0.1, Math.PI, 8.0, out))
        }
        val allocated = bean.getThreadAllocatedBytes(tid) - before
        assertTrue(allocated <= 256, "Expected zero steady-state allocations, saw $allocated bytes")
    }

    private fun eulerMatrix(roll: Double, pitch: Double, yaw: Double): Array<DoubleArray> {
        val cr = cos(roll); val sr = sin(roll)
        val cp = cos(pitch); val sp = sin(pitch)
        val cy = cos(yaw); val sy = sin(yaw)
        return arrayOf(
            doubleArrayOf(cy * cp, cy * sp * sr - sy * cr, cy * sp * cr + sy * sr),
            doubleArrayOf(sy * cp, sy * sp * sr + cy * cr, sy * sp * cr - cy * sr),
            doubleArrayOf(-sp, cp * sr, cp * cr),
        )
    }

    private fun matrixToEuler(m: Array<DoubleArray>): Triple<Double, Double, Double> {
        val horiz = hypot(m[0][0], m[1][0])
        val pitch = atan2(-m[2][0], horiz)
        val roll = atan2(m[2][1], m[2][2])
        val yaw = atan2(m[1][0], m[0][0])
        return Triple(roll, pitch, yaw)
    }

    private fun transpose(m: Array<DoubleArray>): Array<DoubleArray> = Array(3) { r -> DoubleArray(3) { c -> m[c][r] } }

    private fun matMul(a: Array<DoubleArray>, b: Array<DoubleArray>): Array<DoubleArray> =
        Array(3) { r -> DoubleArray(3) { c -> a[r][0] * b[0][c] + a[r][1] * b[1][c] + a[r][2] * b[2][c] } }
}
