package com.areslib.control.turret

import com.areslib.math.wrapAngle
import kotlin.math.abs

/**
 * Zero-GC positional-servo turret controller for an Axon servo (e.g., with a goBILDA turret and
 * overdrive kit) paired with its analog absolute position feedback wire (`0..3.3 V`).
 *
 * Unlike a DC motor turret, an Axon in positional mode runs its own internal closed-loop PID;
 * this controller maps desired turret angles (CCW-positive radians relative to robot `+X` forward)
 * directly to normalized servo targets `[0.0..1.0]` with wire-safe soft stops, decodes real-time
 * analog voltage feedback, maintains a 32-sample capture-time angle ring buffer for latency-free
 * on-turret camera projection, and gates firing until the turret is close to position.
 */
class AxonTurretServoController @JvmOverloads constructor(
    /** Servo command (`0..1`) that points the turret straight forward (`0 rad`). */
    val centerServoPosition: Double = DEFAULT_CENTER_SERVO_POSITION,
    /** Effective turret travel in radians across the full `0.0..1.0` servo span (including overdrive gear ratio). */
    val turretRadiansPerServoUnit: Double = DEFAULT_TURRET_RADIANS_PER_SERVO_UNIT,
    /** `+1.0` if increasing servo position rotates turret CCW (left); `-1.0` if CW (right). */
    val servoDirection: Double = 1.0,
    /** Wire-safe clockwise soft limit in radians (negative). */
    val minTurretAngleRadians: Double = DEFAULT_MIN_TURRET_ANGLE_RAD,
    /** Wire-safe counter-clockwise soft limit in radians (positive). */
    val maxTurretAngleRadians: Double = DEFAULT_MAX_TURRET_ANGLE_RAD,
    /** Lower servo command clamp `[0..1]`. */
    val minServoPosition: Double = DEFAULT_MIN_SERVO_POSITION,
    /** Upper servo command clamp `[0..1]`. */
    val maxServoPosition: Double = DEFAULT_MAX_SERVO_POSITION,
    /** Axon analog wire voltage (`V`) when the turret points straight forward (`0 rad`). */
    val analogCenterVolts: Double = DEFAULT_ANALOG_CENTER_VOLTS,
    /** Turret radians per volt on the Axon analog wire (including overdrive gear ratio). */
    val turretRadiansPerVolt: Double = DEFAULT_TURRET_RADIANS_PER_VOLT,
    /** `+1.0` if increasing analog voltage means CCW (left); `-1.0` if CW (right). */
    val analogDirection: Double = 1.0,
    /** Voltages outside `[minValidAnalogVolts, maxValidAnalogVolts]` fail closed as wire faults. */
    val minValidAnalogVolts: Double = DEFAULT_MIN_VALID_ANALOG_VOLTS,
    val maxValidAnalogVolts: Double = DEFAULT_MAX_VALID_ANALOG_VOLTS,
    /** Angular tolerance (radians) for reporting the turret is close enough to fire. */
    val positionToleranceRadians: Double = DEFAULT_POSITION_TOLERANCE_RAD,
    /** Maximum turret slew speed (rad/s) allowed while firing. */
    val maxFireVelocityRadPerSec: Double = DEFAULT_MAX_FIRE_VELOCITY_RAD_PER_SEC,
    /** Minimum angle change (radians) required to update the servo output, preventing jitter buzz. */
    val commandDeadbandRadians: Double = DEFAULT_COMMAND_DEADBAND_RAD,
    /** Maximum age (ms) of analog feedback before failing closed. */
    val feedbackTimeoutMs: Long = DEFAULT_FEEDBACK_TIMEOUT_MS,
) {
    init {
        require(centerServoPosition.isFinite() && centerServoPosition in 0.0..1.0)
        require(turretRadiansPerServoUnit.isFinite() && turretRadiansPerServoUnit > 0.1)
        require(servoDirection == 1.0 || servoDirection == -1.0) { "servoDirection must be +1.0 or -1.0" }
        require(minTurretAngleRadians.isFinite() && maxTurretAngleRadians.isFinite() && minTurretAngleRadians < maxTurretAngleRadians)
        require(minServoPosition.isFinite() && maxServoPosition.isFinite() && minServoPosition in 0.0..1.0 && maxServoPosition in minServoPosition..1.0)
        require(analogCenterVolts.isFinite() && analogCenterVolts >= 0.0)
        require(turretRadiansPerVolt.isFinite() && turretRadiansPerVolt > 0.05)
        require(analogDirection == 1.0 || analogDirection == -1.0) { "analogDirection must be +1.0 or -1.0" }
        require(minValidAnalogVolts.isFinite() && maxValidAnalogVolts.isFinite() && minValidAnalogVolts < maxValidAnalogVolts)
        require(positionToleranceRadians.isFinite() && positionToleranceRadians > 0.0)
        require(maxFireVelocityRadPerSec.isFinite() && maxFireVelocityRadPerSec > 0.0)
        require(commandDeadbandRadians.isFinite() && commandDeadbandRadians >= 0.0)
        require(feedbackTimeoutMs > 0L)
    }

    /** Preallocated command buffer for zero-GC control loops. */
    class TurretCommand {
        var desiredAngleRadians: Double = 0.0
        var targetAngleRadians: Double = 0.0
        var servoPosition: Double = DEFAULT_CENTER_SERVO_POSITION
        var measuredAngleRadians: Double = 0.0
        var angleErrorRadians: Double = 0.0
        var measuredVelocityRadPerSec: Double = 0.0
        var isWithinLimits: Boolean = false
        var isFeedbackValid: Boolean = false
        var isAtPosition: Boolean = false

        fun clear(centerServoPos: Double = DEFAULT_CENTER_SERVO_POSITION) {
            desiredAngleRadians = 0.0
            targetAngleRadians = 0.0
            servoPosition = centerServoPos
            measuredAngleRadians = 0.0
            angleErrorRadians = 0.0
            measuredVelocityRadPerSec = 0.0
            isWithinLimits = false
            isFeedbackValid = false
            isAtPosition = false
        }
    }

    /** Preallocated command container reused across periodic loops. */
    val reusableCommand: TurretCommand = TurretCommand().apply { servoPosition = centerServoPosition }

    var measuredAngleRadians: Double = 0.0
        private set
    var measuredVelocityRadPerSec: Double = 0.0
        private set
    var lastAnalogVolts: Double = Double.NaN
        private set
    var lastFeedbackTimestampMs: Long = Long.MIN_VALUE
        private set
    var hasValidFeedback: Boolean = false
        private set

    private var hasLastCommand = false
    private var lastIssuedAngleRadians = 0.0
    private var lastIssuedServoPosition = centerServoPosition

    private val historyTimestampsMs = LongArray(HISTORY_CAPACITY)
    private val historyAnglesRad = DoubleArray(HISTORY_CAPACITY)
    private var historyHead = 0
    private var historyCount = 0

    /** Clears feedback history, velocity state, and command deadband state between OpModes. */
    fun reset() {
        measuredAngleRadians = 0.0
        measuredVelocityRadPerSec = 0.0
        lastAnalogVolts = Double.NaN
        lastFeedbackTimestampMs = Long.MIN_VALUE
        hasValidFeedback = false
        hasLastCommand = false
        lastIssuedAngleRadians = 0.0
        lastIssuedServoPosition = centerServoPosition
        historyHead = 0
        historyCount = 0
        reusableCommand.clear(centerServoPosition)
    }

    /**
     * Ingests one cached reading from the Axon servo's analog feedback wire (`AnalogInput.getVoltage()`).
     * Returns `true` if the reading is finite and within `[minValidAnalogVolts, maxValidAnalogVolts]`;
     * otherwise fails closed (`hasValidFeedback = false`).
     */
    fun updateFeedback(analogVolts: Double, nowMs: Long): Boolean {
        lastAnalogVolts = analogVolts
        if (!analogVolts.isFinite() || analogVolts < minValidAnalogVolts || analogVolts > maxValidAnalogVolts || nowMs < 0L) {
            hasValidFeedback = false
            measuredVelocityRadPerSec = 0.0
            return false
        }
        val angleRad = (analogVolts - analogCenterVolts) * analogDirection * turretRadiansPerVolt
        if (!angleRad.isFinite()) {
            hasValidFeedback = false
            measuredVelocityRadPerSec = 0.0
            return false
        }
        if (hasValidFeedback && lastFeedbackTimestampMs != Long.MIN_VALUE && nowMs > lastFeedbackTimestampMs) {
            val dtMs = nowMs - lastFeedbackTimestampMs
            if (dtMs in 1L..feedbackTimeoutMs) {
                val rawVel = (angleRad - measuredAngleRadians) / (dtMs / 1000.0)
                measuredVelocityRadPerSec = if (measuredVelocityRadPerSec.isFinite()) {
                    VELOCITY_SMOOTHING_ALPHA * rawVel + (1.0 - VELOCITY_SMOOTHING_ALPHA) * measuredVelocityRadPerSec
                } else {
                    rawVel
                }
            } else {
                measuredVelocityRadPerSec = 0.0
            }
        } else {
            measuredVelocityRadPerSec = 0.0
        }
        measuredAngleRadians = angleRad
        lastFeedbackTimestampMs = nowMs
        hasValidFeedback = true
        recordHistory(nowMs, angleRad)
        return true
    }

    /** Returns `true` when analog feedback is valid and no older than [maxAgeMs]. */
    @JvmOverloads
    fun isFeedbackFresh(nowMs: Long, maxAgeMs: Long = feedbackTimeoutMs): Boolean =
        hasValidFeedback &&
            lastFeedbackTimestampMs != Long.MIN_VALUE &&
            nowMs >= lastFeedbackTimestampMs &&
            nowMs - lastFeedbackTimestampMs <= maxAgeMs

    /**
     * Looks up the measured turret angle (radians) at a past capture [timestampMs] using linear
     * interpolation over the 32-sample ring buffer. Falls back to the closest available sample
     * (or `0.0` if no valid feedback has been recorded yet).
     */
    fun angleAtTimestamp(timestampMs: Long): Double {
        if (historyCount == 0) return measuredAngleRadians
        if (historyCount == 1) return historyAnglesRad[(historyHead - 1 + HISTORY_CAPACITY) % HISTORY_CAPACITY]

        val oldestIdx = (historyHead - historyCount + HISTORY_CAPACITY) % HISTORY_CAPACITY
        val newestIdx = (historyHead - 1 + HISTORY_CAPACITY) % HISTORY_CAPACITY
        if (timestampMs <= historyTimestampsMs[oldestIdx]) return historyAnglesRad[oldestIdx]
        if (timestampMs >= historyTimestampsMs[newestIdx]) return historyAnglesRad[newestIdx]

        var prevIdx = oldestIdx
        for (step in 1 until historyCount) {
            val currIdx = (oldestIdx + step) % HISTORY_CAPACITY
            val tCurr = historyTimestampsMs[currIdx]
            if (tCurr >= timestampMs) {
                val tPrev = historyTimestampsMs[prevIdx]
                val span = tCurr - tPrev
                if (span <= 0L) return historyAnglesRad[currIdx]
                val frac = (timestampMs - tPrev).toDouble() / span.toDouble()
                return historyAnglesRad[prevIdx] + frac * (historyAnglesRad[currIdx] - historyAnglesRad[prevIdx])
            }
            prevIdx = currIdx
        }
        return historyAnglesRad[newestIdx]
    }

    /**
     * Converts a desired **field-space** aim heading (CCW-positive radians) and the robot's current
     * field heading into a direct Axon servo position command `[0.0..1.0]` (no external PID).
     */
    @JvmOverloads
    fun commandFieldHeading(
        desiredFieldHeadingRadians: Double,
        robotHeadingRadians: Double,
        nowMs: Long,
        out: TurretCommand = reusableCommand,
    ): TurretCommand {
        if (!desiredFieldHeadingRadians.isFinite() || !robotHeadingRadians.isFinite()) {
            out.clear(centerServoPosition)
            out.servoPosition = lastIssuedServoPosition
            return out
        }
        val robotRelativeAngle = wrapAngle(desiredFieldHeadingRadians - robotHeadingRadians)
        return commandTurretAngle(robotRelativeAngle, nowMs, out)
    }

    /**
     * Converts a desired **robot-relative** turret angle (CCW-positive radians; `0` = robot forward)
     * into a clamped Axon servo position `[0.0..1.0]` and evaluates close-to-position readiness.
     */
    @JvmOverloads
    fun commandTurretAngle(
        desiredTurretAngleRadians: Double,
        nowMs: Long,
        out: TurretCommand = reusableCommand,
    ): TurretCommand {
        if (!desiredTurretAngleRadians.isFinite()) {
            out.clear(centerServoPosition)
            out.servoPosition = lastIssuedServoPosition
            return out
        }
        val wrapped = wrapAngle(desiredTurretAngleRadians)
        val withinLimits = wrapped in minTurretAngleRadians..maxTurretAngleRadians
        val clamped = wrapped.coerceIn(minTurretAngleRadians, maxTurretAngleRadians)

        val servoPos: Double
        val effectiveTarget: Double
        if (hasLastCommand && abs(clamped - lastIssuedAngleRadians) < commandDeadbandRadians &&
            clamped > minTurretAngleRadians && clamped < maxTurretAngleRadians
        ) {
            servoPos = lastIssuedServoPosition
            effectiveTarget = lastIssuedAngleRadians
        } else {
            servoPos = angleToServoPosition(clamped)
            effectiveTarget = clamped
            lastIssuedAngleRadians = clamped
            lastIssuedServoPosition = servoPos
            hasLastCommand = true
        }

        val feedbackFresh = isFeedbackFresh(nowMs)
        val error = if (feedbackFresh) effectiveTarget - measuredAngleRadians else Double.NaN
        val atPosition = feedbackFresh &&
            withinLimits &&
            abs(error) <= positionToleranceRadians &&
            abs(measuredVelocityRadPerSec) <= maxFireVelocityRadPerSec

        out.desiredAngleRadians = wrapped
        out.targetAngleRadians = effectiveTarget
        out.servoPosition = servoPos
        out.measuredAngleRadians = measuredAngleRadians
        out.angleErrorRadians = if (error.isFinite()) error else 0.0
        out.measuredVelocityRadPerSec = measuredVelocityRadPerSec
        out.isWithinLimits = withinLimits
        out.isFeedbackValid = feedbackFresh
        out.isAtPosition = atPosition
        return out
    }

    /** Pure angle (radians, robot-relative CCW-positive) -> Axon servo command `[minServoPosition..maxServoPosition]`. */
    fun angleToServoPosition(turretAngleRadians: Double): Double {
        if (!turretAngleRadians.isFinite()) return centerServoPosition
        val clamped = turretAngleRadians.coerceIn(minTurretAngleRadians, maxTurretAngleRadians)
        return (centerServoPosition + servoDirection * (clamped / turretRadiansPerServoUnit))
            .coerceIn(minServoPosition, maxServoPosition)
    }

    private fun recordHistory(timestampMs: Long, angleRad: Double) {
        if (historyCount > 0) {
            val prevIdx = (historyHead - 1 + HISTORY_CAPACITY) % HISTORY_CAPACITY
            if (timestampMs < historyTimestampsMs[prevIdx]) {
                // Clock reset (e.g., mock clock in tests) -> restart monotonic history.
                historyHead = 0
                historyCount = 0
            } else if (timestampMs == historyTimestampsMs[prevIdx]) {
                historyAnglesRad[prevIdx] = angleRad
                return
            }
        }
        historyTimestampsMs[historyHead] = timestampMs
        historyAnglesRad[historyHead] = angleRad
        historyHead = (historyHead + 1) % HISTORY_CAPACITY
        if (historyCount < HISTORY_CAPACITY) historyCount++
    }

    companion object {
        const val DEFAULT_CENTER_SERVO_POSITION: Double = 0.5
        const val DEFAULT_TURRET_RADIANS_PER_SERVO_UNIT: Double = Math.PI * 2.0 // 360 deg nominal
        const val DEFAULT_MIN_TURRET_ANGLE_RAD: Double = -2.8797932657906435 // -165 deg
        const val DEFAULT_MAX_TURRET_ANGLE_RAD: Double = 2.8797932657906435 // +165 deg
        const val DEFAULT_MIN_SERVO_POSITION: Double = 0.02
        const val DEFAULT_MAX_SERVO_POSITION: Double = 0.98
        const val DEFAULT_ANALOG_CENTER_VOLTS: Double = 1.65
        const val DEFAULT_TURRET_RADIANS_PER_VOLT: Double = (355.0 * Math.PI / 180.0) / 3.3
        const val DEFAULT_MIN_VALID_ANALOG_VOLTS: Double = 0.05
        const val DEFAULT_MAX_VALID_ANALOG_VOLTS: Double = 3.25
        const val DEFAULT_POSITION_TOLERANCE_RAD: Double = 0.06981317007977318 // 4 deg
        const val DEFAULT_MAX_FIRE_VELOCITY_RAD_PER_SEC: Double = 1.2
        const val DEFAULT_COMMAND_DEADBAND_RAD: Double = 0.008 // ~0.46 deg
        const val DEFAULT_FEEDBACK_TIMEOUT_MS: Long = 150L

        private const val HISTORY_CAPACITY = 32
        private const val VELOCITY_SMOOTHING_ALPHA = 0.35
    }
}
