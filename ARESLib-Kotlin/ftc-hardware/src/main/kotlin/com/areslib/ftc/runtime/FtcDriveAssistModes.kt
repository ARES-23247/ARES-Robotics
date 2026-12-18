package com.areslib.ftc.runtime

import com.areslib.state.RobotState

/**
 * OpMode-scoped drive-assist policy shared by generated FTC projects.
 *
 * Mutable switches belong to the lifecycle host, while the observed robot state remains immutable.
 * Position hold fails closed whenever estimator motion feedback is invalid, missing, rewound, or
 * older than the reviewed drivetrain freshness contract.
 */
class FtcDriveAssistModes {
    @Volatile
    var headingLockEnabled: Boolean = true

    @Volatile
    var positionHoldEnabled: Boolean = false

    /** Linear/angular multiplier applied to scheme-authored TeleOp drive commands in `[0.1, 1.0]`. */
    @Volatile
    var driveSpeedScale: Double = 1.0

    /** Multiplier used when `drivetrain.slowMode.enable` / `toggle` activates precision driving. */
    @Volatile
    var slowModeScale: Double = DEFAULT_SLOW_MODE_SCALE

    fun effectiveDriveSpeedScale(): Double {
        val raw = driveSpeedScale
        return if (raw.isFinite()) raw.coerceIn(MIN_DRIVE_SPEED_SCALE, 1.0) else 1.0
    }

    fun isSlowModeEnabled(): Boolean = effectiveDriveSpeedScale() < 0.999

    fun setSlowMode(enabled: Boolean) {
        driveSpeedScale = if (enabled) {
            val configured = slowModeScale
            if (configured.isFinite()) configured.coerceIn(MIN_DRIVE_SPEED_SCALE, 1.0) else DEFAULT_SLOW_MODE_SCALE
        } else {
            1.0
        }
    }

    fun toggleSlowMode() {
        setSlowMode(!isSlowModeEnabled())
    }

    fun positionHoldAllowed(
        state: RobotState,
        nowMs: Long,
        staleFeedbackTimeoutMs: Long,
    ): Boolean {
        require(staleFeedbackTimeoutMs >= 0L) { "Feedback freshness timeout must be non-negative" }
        if (!positionHoldEnabled || !state.drive.measuredMotionValid) return false
        val observationMs = state.drive.poseEstimator.lastObservationTimestampMs
        if (observationMs < 0L || nowMs < observationMs) return false
        return nowMs - observationMs <= staleFeedbackTimeoutMs
    }

    companion object {
        const val DEFAULT_SLOW_MODE_SCALE: Double = 0.4
        const val MIN_DRIVE_SPEED_SCALE: Double = 0.1
    }
}
