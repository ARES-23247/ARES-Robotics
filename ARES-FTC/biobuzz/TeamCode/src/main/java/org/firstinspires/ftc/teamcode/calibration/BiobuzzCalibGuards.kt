// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.calibration

import kotlin.math.abs

/**
 * Hard robot-side field geofence & central Hive keep-out box enforced locally on the Control Hub.
 *
 * Rejects unsafe target poses/segments before motion begins and clamps velocities approaching any
 * perimeter wall or central Hive leg within [boundaryMarginMeters].
 */
class BiobuzzCalibGeofence(
    val minXMeters: Double = -1.52,
    val maxXMeters: Double = 1.52,
    val minYMeters: Double = -1.52,
    val maxYMeters: Double = 1.52,
    val hiveKeepOutHalfX: Double = 0.72,
    val hiveKeepOutHalfY: Double = 0.68,
    val boundaryMarginMeters: Double = 0.04,
) {
    fun isPointSafe(x: Double, y: Double): Boolean {
        if (!x.isFinite() || !y.isFinite()) return false
        if (
            x < minXMeters + boundaryMarginMeters ||
            x > maxXMeters - boundaryMarginMeters ||
            y < minYMeters + boundaryMarginMeters ||
            y > maxYMeters - boundaryMarginMeters
        ) {
            return false
        }
        if (abs(x) < hiveKeepOutHalfX && abs(y) < hiveKeepOutHalfY) return false
        return true
    }

    fun isSegmentSafe(x0: Double, y0: Double, x1: Double, y1: Double, samples: Int = 24): Boolean {
        if (!isPointSafe(x0, y0) || !isPointSafe(x1, y1)) return false
        for (i in 1 until samples) {
            val t = i.toDouble() / samples.toDouble()
            val x = x0 + (x1 - x0) * t
            val y = y0 + (y1 - y0) * t
            if (!isPointSafe(x, y)) return false
        }
        return true
    }

    /**
     * Clamps [vxIn]/[vyIn] into [outVxVy] so the robot cannot push past outer walls or into the
     * central Hive keep-out box. Returns `true` if any clamping occurred.
     */
    fun clampVelocity(x: Double, y: Double, vxIn: Double, vyIn: Double, outVxVy: DoubleArray): Boolean {
        var vx = if (vxIn.isFinite()) vxIn else 0.0
        var vy = if (vyIn.isFinite()) vyIn else 0.0
        var clamped = false

        if (x <= minXMeters + boundaryMarginMeters && vx < 0.0) { vx = 0.0; clamped = true }
        if (x >= maxXMeters - boundaryMarginMeters && vx > 0.0) { vx = 0.0; clamped = true }
        if (y <= minYMeters + boundaryMarginMeters && vy < 0.0) { vy = 0.0; clamped = true }
        if (y >= maxYMeters - boundaryMarginMeters && vy > 0.0) { vy = 0.0; clamped = true }

        // Prevent pushing into central Hive keep-out rectangle.
        val nearHiveX = abs(x) < hiveKeepOutHalfX + boundaryMarginMeters
        val nearHiveY = abs(y) < hiveKeepOutHalfY + boundaryMarginMeters
        if (nearHiveX && nearHiveY) {
            if (abs(x) >= hiveKeepOutHalfX && abs(y) < hiveKeepOutHalfY) {
                if ((x < 0.0 && vx > 0.0) || (x > 0.0 && vx < 0.0)) { vx = 0.0; clamped = true }
            } else if (abs(y) >= hiveKeepOutHalfY && abs(x) < hiveKeepOutHalfX) {
                if ((y < 0.0 && vy > 0.0) || (y > 0.0 && vy < 0.0)) { vy = 0.0; clamped = true }
            } else {
                // Corner approach: push away from center only.
                if (x * vx + y * vy < 0.0) { vx = 0.0; vy = 0.0; clamped = true }
            }
        }
        outVxVy[0] = vx
        outVxVy[1] = vy
        return clamped
    }
}

/**
 * Software-first shot-fired detector monitoring dual-flywheel RPM dip during a transfer feed pulse.
 *
 * Requires zero extra hopper sensors: detects a ball leaving the flywheels when average RPM drops
 * by at least [dipThresholdRpm] below the pre-feed baseline, or flags `NO_BALL` after [maxFeedPulseMs].
 */
class FlywheelShotDipDetector(
    val dipThresholdRpm: Double = 70.0,
    val maxFeedPulseMs: Long = 700L,
) {
    private var armed: Boolean = false
    private var baselineRpm: Double = 0.0
    private var startMs: Long = 0L
    var lastObservedDipRpm: Double = 0.0
        private set

    fun reset() {
        armed = false
        baselineRpm = 0.0
        startMs = 0L
        lastObservedDipRpm = 0.0
    }

    fun arm(currentAvgRpm: Double, nowMs: Long) {
        armed = true
        baselineRpm = currentAvgRpm
        startMs = nowMs
        lastObservedDipRpm = 0.0
    }

    enum class Status { IDLE, FEEDING, SHOT_DETECTED, TIMED_OUT_NO_BALL }

    fun update(currentAvgRpm: Double, nowMs: Long, externalShotConfirmed: Boolean = false): Status {
        if (!armed) return Status.IDLE
        if (currentAvgRpm > baselineRpm) {
            baselineRpm = currentAvgRpm
        }
        val dip = (baselineRpm - currentAvgRpm).coerceAtLeast(0.0)
        if (dip > lastObservedDipRpm) lastObservedDipRpm = dip
        if (externalShotConfirmed || dip >= dipThresholdRpm) {
            armed = false
            return Status.SHOT_DETECTED
        }
        if (nowMs - startMs >= maxFeedPulseMs) {
            armed = false
            return Status.TIMED_OUT_NO_BALL
        }
        return Status.FEEDING
    }
}
