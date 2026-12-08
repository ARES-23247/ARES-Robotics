package org.firstinspires.ftc.teamcode

import org.firstinspires.ftc.teamcode.vision.BiobuzzTagClusters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Deterministic JVM contract tests for BioBuzz vision tag cluster geometry. */
class BiobuzzTagClustersTest {
    @Test
    fun `declares four clusters covering unique tag IDs 30 through 45`() {
        assertEquals(4, BiobuzzTagClusters.clusters.size)
        assertEquals(
            listOf("red-scoring", "red-audience", "blue-audience", "blue-scoring"),
            BiobuzzTagClusters.clusters.map { it.id },
        )
        assertEquals(82.55, BiobuzzTagClusters.TAG_SIZE_MILLIMETERS, 1e-9)

        val allIds = BiobuzzTagClusters.clusters.flatMap { cluster -> cluster.members.map { it.tagId } }
        assertEquals(16, allIds.size)
        assertEquals((30..45).toList(), allIds)
    }

    @Test
    fun `cluster member offsets preserve inches-to-meters negation and left-right symmetry`() {
        val expectedX = listOf(6.5, 2.75, -2.75, -6.5).map { it * 0.0254 }
        val expectedY = -7.1874 * 0.0254
        val expectedZ = 5.622 * 0.0254

        for (cluster in BiobuzzTagClusters.clusters) {
            assertEquals(4, cluster.members.size)
            cluster.members.forEachIndexed { index, member ->
                assertEquals(expectedX[index], member.offsetX, 1e-9)
                assertEquals(expectedY, member.offsetY, 1e-9)
                assertEquals(expectedZ, member.offsetZ, 1e-9)
            }
            assertTrue(
                "Outer tags must be symmetric across X=0",
                abs(cluster.members[0].offsetX + cluster.members[3].offsetX) < 1e-9,
            )
            assertTrue(
                "Inner tags must be symmetric across X=0",
                abs(cluster.members[1].offsetX + cluster.members[2].offsetX) < 1e-9,
            )
        }
    }
}
