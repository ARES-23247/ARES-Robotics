// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.calibration

import com.areslib.action.RobotAction
import com.areslib.state.DriveState
import kotlin.math.cos
import kotlin.math.sin

internal fun CalibLoopInputs.readDrive(drive: DriveState, timestampMs: Long) {
    val estimator = drive.poseEstimator
    val pose = estimator.estimatedPose
    nowMs = timestampMs
    poseX = pose.x
    poseY = pose.y
    poseHeadingRad = pose.heading.radians
    motionTimestampMs = estimator.lastObservationTimestampMs
    motionValid = drive.measuredMotionValid && drive.measuredAngularVelocityRadiansPerSecond.isFinite()
    vxFieldMps = drive.measuredFieldXVelocityMetersPerSecond
    vyFieldMps = drive.measuredFieldYVelocityMetersPerSecond
}

/** The FTC mecanum writer consumes chassis forward/left velocities in m/s. */
internal fun RobotAction.JoystickDriveIntent.setCalibrationDrive(inputs: CalibLoopInputs, out: CalibLoopOutputs) {
    val valid = inputs.hasFreshFeedback() && out.cmdVxFieldMps.isFinite() &&
        out.cmdVyFieldMps.isFinite() && out.cmdOmegaRadPerSec.isFinite()
    if (valid) {
        val c = cos(inputs.poseHeadingRad)
        val s = sin(inputs.poseHeadingRad)
        targetXVelocity = c * out.cmdVxFieldMps + s * out.cmdVyFieldMps
        targetYVelocity = -s * out.cmdVxFieldMps + c * out.cmdVyFieldMps
        targetAngularVelocity = out.cmdOmegaRadPerSec
    } else {
        targetXVelocity = 0.0
        targetYVelocity = 0.0
        targetAngularVelocity = 0.0
    }
    timestampMs = inputs.nowMs
    isFieldCentric = false
    fromHeadingHold = false
    isXLock = false
}
