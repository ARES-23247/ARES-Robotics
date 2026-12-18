// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.vision

import com.areslib.hardware.vision.AprilTagCluster
import com.areslib.hardware.vision.AprilTagClusterFmap
import com.areslib.hardware.vision.AprilTagClusterMember
import com.areslib.hardware.vision.AprilTagClusterPipeline
import com.areslib.state.Alliance

/** FIRST SDK 12.0.0 AprilTagGameDatabase.getBioBuzzTagLibrary geometry, converted inches -> meters.
 * IDs identify RED SCORING (30..33), RED AUDIENCE (34..37), BLUE AUDIENCE (38..41), BLUE SCORING (42..45).
 * SDK member positions describe tag centers relative to the cell opening in the raw tag object frame.
 * Negating those positions gives the tag-to-opening offsets consumed by Limelight optical poses.
 * No absolute field coordinates are assigned to these moving targets.
 *
 * Also exposes [pipelines] and [fmapJsonByClusterId] for Limelight 3A multi-pipeline MegaTag 1
 * joint multi-tag PnP solving (one Hive-cell-local `.fmap` per pipeline slot `1..4`, leaving
 * slot `0` available for a static field map).
 */
object BiobuzzTagClusters {
    const val TAG_SIZE_MILLIMETERS = 82.55
    const val TAG_SIZE_METERS = TAG_SIZE_MILLIMETERS / 1000.0
    const val TAG_FAMILY = AprilTagClusterFmap.DEFAULT_TAG_FAMILY

    const val PIPELINE_RED_SCORING = 1
    const val PIPELINE_RED_AUDIENCE = 2
    const val PIPELINE_BLUE_AUDIENCE = 3
    const val PIPELINE_BLUE_SCORING = 4

    val redScoring: AprilTagCluster = cluster("red-scoring", 30)
    val redAudience: AprilTagCluster = cluster("red-audience", 34)
    val blueAudience: AprilTagCluster = cluster("blue-audience", 38)
    val blueScoring: AprilTagCluster = cluster("blue-scoring", 42)

    val clusters: List<AprilTagCluster> = listOf(
        redScoring,
        redAudience,
        blueAudience,
        blueScoring,
    )

    /** Multi-pipeline MegaTag 1 definitions (slots 1..4) for all four official Hive cells. */
    val pipelines: List<AprilTagClusterPipeline> = listOf(
        AprilTagClusterPipeline(PIPELINE_RED_SCORING, redScoring, TAG_SIZE_METERS, TAG_FAMILY),
        AprilTagClusterPipeline(PIPELINE_RED_AUDIENCE, redAudience, TAG_SIZE_METERS, TAG_FAMILY),
        AprilTagClusterPipeline(PIPELINE_BLUE_AUDIENCE, blueAudience, TAG_SIZE_METERS, TAG_FAMILY),
        AprilTagClusterPipeline(PIPELINE_BLUE_SCORING, blueScoring, TAG_SIZE_METERS, TAG_FAMILY),
    )

    /** Returns the two Hive cell MegaTag 1 pipelines for the selected alliance. */
    @JvmStatic
    fun pipelinesForAlliance(isRed: Boolean): List<AprilTagClusterPipeline> =
        if (isRed) listOf(pipelines[0], pipelines[1]) else listOf(pipelines[2], pipelines[3])

    /** Returns the two Hive cell MegaTag 1 pipelines for [alliance]. */
    @JvmStatic
    fun pipelinesForAlliance(alliance: Alliance): List<AprilTagClusterPipeline> =
        pipelinesForAlliance(alliance == Alliance.RED)

    /** Generates Limelight `.fmap` JSON strings keyed by cluster ID (`red-scoring`, etc.). */
    @JvmStatic
    fun fmapJsonByClusterId(): Map<String, String> =
        pipelines.associate { pipeline ->
            pipeline.cluster.id to AprilTagClusterFmap.encodeLimelightFmap(pipeline)
        }

    /** Generates one cluster's Limelight `.fmap` JSON string by [clusterId]. */
    @JvmStatic
    fun fmapJson(clusterId: String): String {
        val pipeline = pipelines.firstOrNull { it.cluster.id == clusterId }
            ?: throw IllegalArgumentException("Unknown BIOBUZZ cluster ID: $clusterId")
        return AprilTagClusterFmap.encodeLimelightFmap(pipeline)
    }

    private fun cluster(id: String, first: Int): AprilTagCluster = AprilTagCluster(id,
        listOf(-6.5, -2.75, 2.75, 6.5).mapIndexed { i, x ->
            AprilTagClusterMember(first + i, -x * 0.0254, -7.1874 * 0.0254, 5.622 * 0.0254)
        })
}
