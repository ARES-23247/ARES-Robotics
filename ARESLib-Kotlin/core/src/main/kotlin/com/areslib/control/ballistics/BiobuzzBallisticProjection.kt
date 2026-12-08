package com.areslib.control.ballistics

import com.areslib.hardware.vision.ClusterTargetSnapshot
import com.areslib.math.geometry.Pose2d
import kotlin.math.cos
import kotlin.math.sin

/**
 * Cohesive field-geometry and camera-optical projection helpers backing [BiobuzzBallisticSolver].
 */
internal object BiobuzzBallisticProjection {
    fun hiveCellIndexForFieldHalf(
        robotX: Double,
        previousCellIndex: Int,
        halfHysteresisMeters: Double,
    ): Int {
        if (!robotX.isFinite()) return if (previousCellIndex in 0..1) previousCellIndex else 0
        val band = if (halfHysteresisMeters.isFinite() && halfHysteresisMeters > 0.0) halfHysteresisMeters else 0.0
        if (previousCellIndex == 0 && robotX <= band) return 0
        if (previousCellIndex == 1 && robotX >= -band) return 1
        return if (robotX < 0.0) 0 else 1
    }

    fun clusterTargetToFieldXY(
        robotPose: Pose2d,
        clusterTarget: ClusterTargetSnapshot,
        cameraForwardOffsetMeters: Double,
        cameraLeftOffsetMeters: Double,
        cameraPitchUpRadians: Double,
        cameraYawOffsetRadians: Double,
        outXY: DoubleArray,
    ): Boolean {
        if (outXY.size < 2 ||
            !robotPose.x.isFinite() || !robotPose.y.isFinite() || !robotPose.heading.radians.isFinite() ||
            !clusterTarget.xMeters.isFinite() || !clusterTarget.yMeters.isFinite() || !clusterTarget.zMeters.isFinite() ||
            !cameraForwardOffsetMeters.isFinite() || !cameraLeftOffsetMeters.isFinite() ||
            !cameraPitchUpRadians.isFinite() || !cameraYawOffsetRadians.isFinite()
        ) {
            return false
        }
        val cosPitch = cos(cameraPitchUpRadians)
        val sinPitch = sin(cameraPitchUpRadians)
        val camForward = clusterTarget.zMeters * cosPitch + clusterTarget.yMeters * sinPitch
        val camLeft = -clusterTarget.xMeters
        val cosCam = cos(cameraYawOffsetRadians)
        val sinCam = sin(cameraYawOffsetRadians)
        val robotForward = cameraForwardOffsetMeters + camForward * cosCam - camLeft * sinCam
        val robotLeft = cameraLeftOffsetMeters + camForward * sinCam + camLeft * cosCam
        val cosRobot = robotPose.heading.cos
        val sinRobot = robotPose.heading.sin
        val fieldX = robotPose.x + robotForward * cosRobot - robotLeft * sinRobot
        val fieldY = robotPose.y + robotForward * sinRobot + robotLeft * cosRobot
        if (!fieldX.isFinite() || !fieldY.isFinite()) return false
        outXY[0] = fieldX
        outXY[1] = fieldY
        return true
    }
}
