package com.areslib.hardware.vision

import com.areslib.state.RobotFieldAprilTag
import com.google.gson.GsonBuilder
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Immutable configuration binding one rigid moving [AprilTagCluster] to a dedicated Limelight
 * pipeline slot (`0..9`) whose cluster-local `.fmap` places the shared aiming point at `(0, 0, 0)`.
 *
 * Each moving rigid body (such as each individual BioBuzz Hive cell) must occupy its own pipeline
 * slot so Limelight's onboard MegaTag 1 joint PnP solver never combines tags from two independently
 * tilting structures into one rigid solve.
 */
data class AprilTagClusterPipeline(
    val pipelineIndex: Int,
    val cluster: AprilTagCluster,
    val tagSizeMeters: Double,
    val family: String = AprilTagClusterFmap.DEFAULT_TAG_FAMILY,
) {
    init {
        require(pipelineIndex in 0..9) { "Limelight pipeline index must be in 0..9, got $pipelineIndex" }
        require(tagSizeMeters.isFinite() && tagSizeMeters > 0.0) {
            "AprilTag physical size must be finite and positive, got $tagSizeMeters"
        }
        require(family.isNotBlank()) { "AprilTag family is required" }
        require((tagSizeMeters * MILLIMETERS_PER_METER).isFinite()) {
            "AprilTag size is not representable in millimeters"
        }
    }

    /** Physical tag side length in millimeters for Limelight `.fmap` and `LLFieldMap.Fiducial`. */
    val tagSizeMillimeters: Double
        get() = tagSizeMeters * MILLIMETERS_PER_METER

    private companion object {
        const val MILLIMETERS_PER_METER = 1000.0
    }
}

/**
 * Cluster-local Limelight `.fmap` generator and allocation-free MegaTag 1 pose converter.
 *
 * ## Coordinate frames
 *
 * 1. **Tag optical object frame** (used by [AprilTagClusterMember]):
 *    `+X` right when facing the tag, `+Y` down, `+Z` into the tag. Each member's
 *    `(offsetX, offsetY, offsetZ)` points from the tag center to the shared aiming point.
 * 2. **Cluster-local Limelight `.fmap` frame** (origin `(0, 0, 0)` at the shared aiming point):
 *    right-handed WPILib/Limelight map space where `+X` points out of the printed tag face toward
 *    a viewer, `+Y` points to the viewer's right, and `+Z` points up.
 *    A member with optical tag-to-opening vector `(ox, oy, oz)` sits at `(+oz, -ox, +oy)` with
 *    identity orientation (`roll = pitch = yaw = 0`), facing `+X`.
 * 3. **Limelight MegaTag 1 `getBotpose()`**:
 *    returns the camera/robot pose `(x, y, z, roll, pitch, yaw)` in the cluster-local `.fmap` frame
 *    using `Rz(yaw) * Ry(pitch) * Rx(roll)`. Inverting that rigid transform places the aiming point
 *    `(0, 0, 0)` into robot/camera FLU (`+X` forward, `+Y` left, `+Z` up) via `-R^T * p`, which is
 *    then mapped to [ClusterTargetMeasurement] optical coordinates (`+X` right, `+Y` down,
 *    `+Z` forward): `xMeters = -pLeft`, `yMeters = -pUp`, `zMeters = pForward`.
 *
 * If Camera-to-Robot offsets are left at zero in the Limelight UI, the resulting target is in raw
 * camera optical space (identical to [AprilTagClusterTracker]). If Camera-to-Robot offsets are
 * configured on the Limelight, the resulting target is already expressed relative to robot center
 * and downstream controllers must not apply the camera mount offset a second time.
 */
object AprilTagClusterFmap {
    const val DEFAULT_TAG_FAMILY: String = "apriltag3_36h11_classic"
    const val DEFAULT_MAP_TYPE: String = "ftc"
    private const val MILLIMETERS_PER_METER: Double = 1000.0
    private val gson = GsonBuilder().setPrettyPrinting().create()

    /**
     * Converts [cluster] members into Limelight `.fmap` tags in the cluster-local frame whose
     * origin `(0, 0, 0)` is the shared aiming point.
     */
    @JvmStatic
    @JvmOverloads
    fun toLocalTags(
        cluster: AprilTagCluster,
        tagSizeMeters: Double,
        family: String = DEFAULT_TAG_FAMILY,
    ): List<RobotFieldAprilTag> {
        require(tagSizeMeters.isFinite() && tagSizeMeters > 0.0) {
            "AprilTag physical size must be finite and positive"
        }
        require(family.isNotBlank()) { "AprilTag family is required" }
        return cluster.members.sortedBy(AprilTagClusterMember::tagId).map { member ->
            RobotFieldAprilTag(
                id = member.tagId,
                name = "${cluster.id}-tag-${member.tagId}",
                family = family.trim(),
                sizeMeters = tagSizeMeters,
                x = member.offsetZ,
                y = -member.offsetX,
                z = member.offsetY,
                roll = 0.0,
                pitch = 0.0,
                yaw = 0.0,
                editorId = "apriltag-${member.tagId}",
            )
        }
    }

    /**
     * Returns the row-major 4x4 homogeneous transform matrix for one [member] in the cluster-local
     * Limelight `.fmap` frame (origin at the shared aiming point, tag facing `+X`).
     */
    @JvmStatic
    fun memberTransformMatrix(member: AprilTagClusterMember): List<Double> = listOf(
        1.0, 0.0, 0.0, member.offsetZ,
        0.0, 1.0, 0.0, -member.offsetX,
        0.0, 0.0, 1.0, member.offsetY,
        0.0, 0.0, 0.0, 1.0,
    )

    /** Encodes a pipeline's cluster-local `.fmap` JSON ready for Limelight Web UI or REST upload. */
    @JvmStatic
    @JvmOverloads
    fun encodeLimelightFmap(
        pipeline: AprilTagClusterPipeline,
        type: String = DEFAULT_MAP_TYPE,
    ): String = encodeLimelightFmap(
        cluster = pipeline.cluster,
        tagSizeMeters = pipeline.tagSizeMeters,
        family = pipeline.family,
        type = type,
    )

    /** Encodes one [cluster] into a standalone Limelight `.fmap` JSON string. */
    @JvmStatic
    @JvmOverloads
    fun encodeLimelightFmap(
        cluster: AprilTagCluster,
        tagSizeMeters: Double,
        family: String = DEFAULT_TAG_FAMILY,
        type: String = DEFAULT_MAP_TYPE,
    ): String {
        require(type == "ftc" || type == "frc") { "Limelight fmap type must be 'ftc' or 'frc', got '$type'" }
        require(tagSizeMeters.isFinite() && tagSizeMeters > 0.0) {
            "AprilTag physical size must be finite and positive"
        }
        require(family.isNotBlank()) { "AprilTag family is required" }
        val sizeMm = tagSizeMeters * MILLIMETERS_PER_METER
        require(sizeMm.isFinite()) { "AprilTag size is not representable in millimeters" }
        val trimmedFamily = family.trim()
        val fiducials = cluster.members.sortedBy(AprilTagClusterMember::tagId).map { member ->
            ClusterLimelightFiducial(
                id = member.tagId,
                family = trimmedFamily,
                size = sizeMm,
                transform = memberTransformMatrix(member),
                unique = 1,
            )
        }
        return gson.toJson(ClusterLimelightFmap(type = type, fiducials = fiducials))
    }

    /**
     * Allocation-free conversion of a MegaTag 1 `getBotpose()` in the cluster-local `.fmap` frame
     * into [ClusterTargetMeasurement] optical coordinates (`+X` right, `+Y` down, `+Z` forward).
     *
     * Returns `false` without mutating [out] when any input is non-finite, the aiming point lies
     * behind/too close to the camera (`zMeters <= 0.05`), or range exceeds [maxRangeMeters].
     */
    @JvmStatic
    fun clusterLocalPoseToCameraOptical(
        xMeters: Double,
        yMeters: Double,
        zMeters: Double,
        rollRadians: Double,
        pitchRadians: Double,
        yawRadians: Double,
        maxRangeMeters: Double,
        out: ClusterTargetMeasurement,
    ): Boolean {
        if (!xMeters.isFinite() || !yMeters.isFinite() || !zMeters.isFinite() ||
            !rollRadians.isFinite() || !pitchRadians.isFinite() || !yawRadians.isFinite() ||
            !maxRangeMeters.isFinite() || maxRangeMeters <= 0.05
        ) {
            return false
        }

        val cr = cos(rollRadians)
        val sr = sin(rollRadians)
        val cp = cos(pitchRadians)
        val sp = sin(pitchRadians)
        val cy = cos(yawRadians)
        val sy = sin(yawRadians)

        // Columns of R = Rz(yaw) * Ry(pitch) * Rx(roll)
        val r00 = cy * cp
        val r10 = sy * cp
        val r20 = -sp

        val r01 = cy * sp * sr - sy * cr
        val r11 = sy * sp * sr + cy * cr
        val r21 = cp * sr

        val r02 = cy * sp * cr + sy * sr
        val r12 = sy * sp * cr - cy * sr
        val r22 = cp * cr

        // Origin (0, 0, 0) in robot/camera FLU (+X forward, +Y left, +Z up): p_flu = -R^T * p_map
        val pForward = -(r00 * xMeters + r10 * yMeters + r20 * zMeters)
        val pLeft = -(r01 * xMeters + r11 * yMeters + r21 * zMeters)
        val pUp = -(r02 * xMeters + r12 * yMeters + r22 * zMeters)

        // Map FLU -> optical (+X right, +Y down, +Z forward)
        val opticalX = -pLeft
        val opticalY = -pUp
        val opticalZ = pForward
        val range = hypot(hypot(opticalX, opticalY), opticalZ)
        if (!range.isFinite() || opticalZ <= 0.05 || range > maxRangeMeters) {
            return false
        }

        out.xMeters = opticalX
        out.yMeters = opticalY
        out.zMeters = opticalZ
        // Cluster-local +Z (0, 0, 1) in camera FLU is row 2 of R: (r20, r21, r22).
        // Map FLU -> optical (+X right = -L, +Y down = -U, +Z forward = +F): (-r21, -r22, r20).
        out.upX = -r21
        out.upY = -r22
        out.upZ = r20
        return true
    }
}

private data class ClusterLimelightFiducial(
    val id: Int,
    val family: String,
    val size: Double,
    val transform: List<Double>,
    val unique: Int,
)

private data class ClusterLimelightFmap(
    val type: String,
    val fiducials: List<ClusterLimelightFiducial>,
)
