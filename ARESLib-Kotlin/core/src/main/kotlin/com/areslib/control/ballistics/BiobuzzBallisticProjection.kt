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

    fun predictLandingPointFromSpeed(
        robotPose: Pose2d,
        launchSpeedMps: Double,
        targetHeightMeters: Double,
        robotVxMps: Double,
        robotVyMps: Double,
        nozzleForwardOffsetMeters: Double,
        nozzleHeightMeters: Double,
        cosElevation: Double,
        sinElevation: Double,
        gravityMps2: Double,
        out: BiobuzzBallisticSolver.LandingPrediction,
    ): BiobuzzBallisticSolver.LandingPrediction {
        out.clear()
        if (!robotPose.x.isFinite() || !robotPose.y.isFinite() || !robotPose.heading.radians.isFinite() ||
            !launchSpeedMps.isFinite() || launchSpeedMps <= 0.05 ||
            !targetHeightMeters.isFinite() || !robotVxMps.isFinite() || !robotVyMps.isFinite()
        ) {
            return out
        }

        val heading = robotPose.heading.radians
        val cosH = cos(heading)
        val sinH = sin(heading)
        val startX = robotPose.x + nozzleForwardOffsetMeters * cosH
        val startY = robotPose.y + nozzleForwardOffsetMeters * sinH
        val horizSpeed = launchSpeedMps * cosElevation
        val vx = horizSpeed * cosH + robotVxMps
        val vy = horizSpeed * sinH + robotVyMps
        val vz0 = launchSpeedMps * sinElevation

        val apexHeight = nozzleHeightMeters + (vz0 * vz0) / (2.0 * gravityMps2)
        out.apexHeightMeters = apexHeight
        out.targetZ = targetHeightMeters

        val deltaZ = targetHeightMeters - nozzleHeightMeters
        val discriminant = vz0 * vz0 - 2.0 * gravityMps2 * deltaZ
        if (discriminant <= 0.0) {
            return out
        }

        val tof = (vz0 + kotlin.math.sqrt(discriminant)) / gravityMps2
        if (tof <= 0.0) {
            return out
        }

        out.reachesTargetHeight = true
        out.timeOfFlightSeconds = tof
        out.landingX = startX + vx * tof
        out.landingY = startY + vy * tof
        out.verticalImpactVelocityMps = vz0 - gravityMps2 * tof
        return out
    }
}
