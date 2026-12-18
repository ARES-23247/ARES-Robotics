// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.vision

import com.areslib.control.ballistics.BiobuzzBallisticSolver
import com.areslib.control.turret.AxonTurretServoController
import com.areslib.hardware.vision.ClusterTargetSnapshot
import com.areslib.math.geometry.Pose2d
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.firstinspires.ftc.teamcode.vision.BiobuzzAutoAimController.CameraRejectionReason

/** Distinct observations and smoothing state for one camera lock. */
internal class BiobuzzCameraTracking(
    private val cameraConfirmFrames: Int,
    private val cameraConfirmGateMeters: Double,
) {
    var cameraConfirmStreak: Int = 0
        private set
    var hasSmoothedCameraTarget = false
    var smoothedCameraX = 0.0
        private set
    var smoothedCameraY = 0.0
        private set
    private var cameraConfirmed = false
    var confirmClusterId: String? = null
        private set
    private var confirmX = 0.0
    private var confirmY = 0.0
    private var lastConfirmTimestampMs = Long.MIN_VALUE

    fun clearCameraConfirmation() {
        hasSmoothedCameraTarget = false
        smoothedCameraX = 0.0
        smoothedCameraY = 0.0
        cameraConfirmed = false
        cameraConfirmStreak = 0
        confirmClusterId = null
        confirmX = 0.0
        confirmY = 0.0
        lastConfirmTimestampMs = Long.MIN_VALUE
    }

    fun smooth(rawCamX: Double, rawCamY: Double, cameraTargetSmoothingAlpha: Double) {
        val camX: Double
        val camY: Double
        if (hasSmoothedCameraTarget && cameraTargetSmoothingAlpha < 1.0) {
            camX = smoothedCameraX + cameraTargetSmoothingAlpha * (rawCamX - smoothedCameraX)
            camY = smoothedCameraY + cameraTargetSmoothingAlpha * (rawCamY - smoothedCameraY)
        } else {
            camX = rawCamX
            camY = rawCamY
        }
        smoothedCameraX = camX
        smoothedCameraY = camY
        hasSmoothedCameraTarget = true
    }

    fun advanceCameraConfirmation(
        clusterId: String,
        timestampMs: Long,
        rawCamX: Double,
        rawCamY: Double,
    ): Boolean {
        if (cameraConfirmFrames <= 1) {
            confirmClusterId = clusterId
            confirmX = rawCamX
            confirmY = rawCamY
            lastConfirmTimestampMs = timestampMs
            cameraConfirmStreak = 1
            cameraConfirmed = true
            return true
        }
        // Switching to a different cell (e.g., after a Hive tip) requires fresh confirmation.
        if (confirmClusterId != clusterId) {
            confirmClusterId = clusterId
            confirmX = rawCamX
            confirmY = rawCamY
            lastConfirmTimestampMs = timestampMs
            cameraConfirmStreak = 1
            cameraConfirmed = false
            hasSmoothedCameraTarget = false
            return false
        }
        // Re-polling the exact same camera frame does not advance confirmation, but keeps an
        // already-confirmed lock smoothly active until the next camera frame arrives.
        if (timestampMs == lastConfirmTimestampMs) {
            return cameraConfirmed
        }
        val jump = hypot(rawCamX - confirmX, rawCamY - confirmY)
        confirmX = rawCamX
        confirmY = rawCamY
        lastConfirmTimestampMs = timestampMs
        if (jump > cameraConfirmGateMeters) {
            cameraConfirmStreak = 1
            cameraConfirmed = false
            hasSmoothedCameraTarget = false
            return false
        }
        if (cameraConfirmStreak < cameraConfirmFrames) {
            cameraConfirmStreak++
        }
        if (cameraConfirmStreak >= cameraConfirmFrames) {
            cameraConfirmed = true
        }
        return cameraConfirmed
    }
}

internal fun BiobuzzAutoAimController.projectCluster(
    robotPose: Pose2d,
    cluster: ClusterTargetSnapshot,
    turret: AxonTurretServoController?,
    cameraFieldXY: DoubleArray,
): Boolean {
    val effectiveCamFwd: Double
    val effectiveCamLeft: Double
    val effectiveCamYaw: Double
    if (cameraMountedOnTurret && turret != null) {
        val captureTurretAngle = turret.angleAtTimestamp(cluster.timestampMs)
        val ct = cos(captureTurretAngle)
        val st = sin(captureTurretAngle)
        effectiveCamFwd = turretPivotForwardMeters +
            cameraForwardOffsetMeters * ct - cameraLeftOffsetMeters * st
        effectiveCamLeft = turretPivotLeftMeters +
            cameraForwardOffsetMeters * st + cameraLeftOffsetMeters * ct
        effectiveCamYaw = captureTurretAngle + cameraYawOffsetRadians
    } else {
        effectiveCamFwd = cameraForwardOffsetMeters
        effectiveCamLeft = cameraLeftOffsetMeters
        effectiveCamYaw = cameraYawOffsetRadians
    }

    return BiobuzzBallisticSolver.clusterTargetToFieldXY(
            robotPose = robotPose,
            clusterTarget = cluster,
            cameraForwardOffsetMeters = effectiveCamFwd,
            cameraLeftOffsetMeters = effectiveCamLeft,
            cameraPitchUpRadians = cameraPitchUpRadians,
            cameraYawOffsetRadians = effectiveCamYaw,
            outXY = cameraFieldXY,
    )
}

internal fun BiobuzzAutoAimController.diagnoseNearestClusterRejection(
    nearest: ClusterTargetSnapshot?,
    nowMs: Long,
    preferRedAlliance: Boolean,
    maxAgeMs: Long,
): CameraRejectionReason {
    if (nearest == null) return CameraRejectionReason.NO_CLUSTER_VISIBLE
    if (!nearest.isFresh(nowMs, maxAgeMs)) return CameraRejectionReason.STALE_FRAME
    val isRedCluster = nearest.clusterId.startsWith("red-")
    if (isRedCluster != preferRedAlliance) return CameraRejectionReason.WRONG_ALLIANCE
    if (!nearest.isUpright(cameraPitchUpRadians, minUprightAlignment)) {
        return CameraRejectionReason.CELL_UPSIDE_DOWN
    }
    val minHeight = minHiveOpeningHeightMeters
    if (minHeight != null) {
        val h = nearest.targetHeightMeters(cameraHeightMeters, cameraPitchUpRadians)
        if (!h.isFinite() || h < minHeight) return CameraRejectionReason.BELOW_MIN_HEIGHT
    }
    return CameraRejectionReason.NO_CLUSTER_VISIBLE
}

internal fun BiobuzzAutoAimController.turretPivotFieldPose(robotPose: Pose2d): Pose2d {
    if (turretPivotForwardMeters == 0.0 && turretPivotLeftMeters == 0.0) return robotPose
    val c = robotPose.heading.cos
    val s = robotPose.heading.sin
    return Pose2d(
        robotPose.x + turretPivotForwardMeters * c - turretPivotLeftMeters * s,
        robotPose.y + turretPivotForwardMeters * s + turretPivotLeftMeters * c,
        robotPose.heading,
    )
}

internal fun BiobuzzAutoAimController.selectBestCluster(
    clusters: List<ClusterTargetSnapshot>,
    nowMs: Long,
    preferRedAlliance: Boolean?,
    maxAgeMs: Long,
): ClusterTargetSnapshot? {
    var best: ClusterTargetSnapshot? = null
    val minHeight = minHiveOpeningHeightMeters
    for (i in clusters.indices) {
        val c = clusters[i]
        if (!c.isFresh(nowMs, maxAgeMs)) continue
        if (!c.isUpright(cameraPitchUpRadians, minUprightAlignment)) continue
        if (minHeight != null) {
            val h = c.targetHeightMeters(cameraHeightMeters, cameraPitchUpRadians)
            if (!h.isFinite() || h < minHeight) continue
        }
        if (preferRedAlliance != null) {
            val isRedCluster = c.clusterId.startsWith("red-")
            if (isRedCluster != preferRedAlliance) continue
        }
        if (best == null || c.contributingTags > best.contributingTags ||
            (c.contributingTags == best.contributingTags && c.rangeMeters < best.rangeMeters)
        ) {
            best = c
        }
    }
    return best
}
