package com.areslib.telemetry.schema

import kotlin.math.abs

/**
 * Zero-GC fail-closed receiver gate for `ARES/Calib/commandFrame`.
 *
 * Enforces the same security and liveness invariants as [DesktopDriveFrameGate]:
 * - A new session or expired lease must publish an exact [ShotCalibMissionType.IDLE_NEUTRAL] frame
 *   (all parameter slots zero) before any later sequence may authorize an active mission.
 * - Re-reading an identical retained frame never renews the receiver-time lease.
 * - Non-finite values, out-of-range RPM/velocity/yaw/SOTM parameters, sequence/clock rollback,
 *   or payload mutation at the same sequence immediately disarm back to neutral.
 */
public class ShotCalibFrameGate(
    public val timeoutMs: Long = ShotCalibProtocol.DEFAULT_LEASE_TIMEOUT_MS,
) {
    private var hasSession: Boolean = false
    private var sessionNonce: Long = 0L
    private var highestMissionId = 0L
    private var lastSequence: Long = -1L
    private var lastClientTimeMs: Long = -1L
    private var lastLeaseRenewalMs: Long = 0L
    private var neutralHandshakeComplete: Boolean = false
    private val lastRawBits: LongArray = LongArray(ShotCalibProtocol.COMMAND_VALUE_COUNT)
    private val activeParams: DoubleArray = DoubleArray(ShotCalibProtocol.CMD_PARAM_COUNT)

    public var missionId: Long = 0L
        private set
    public var missionType: ShotCalibMissionType = ShotCalibMissionType.IDLE_NEUTRAL
        private set
    public var motionAuthorized: Boolean = false
        private set
    public var status: ShotCalibReceiverStatus = ShotCalibReceiverStatus.WAITING_FOR_FRAME
        private set
    public val activeSessionId: Long
        get() = if (hasSession) sessionNonce else 0L
    public val acceptedSequence: Long
        get() = if (lastSequence >= 0L) lastSequence else 0L

    init {
        require(timeoutMs > 0L) { "timeoutMs must be positive" }
    }

    /** Revoke control across OpMode stops. Keep sequence history to reject retained frames. */
    public fun reset() {
        disarm(ShotCalibReceiverStatus.WAITING_FOR_NEUTRAL)
        missionId = 0L
        lastLeaseRenewalMs = 0L
    }

    /** Reads parameter slot `0..9` of the currently authorized mission (0.0 when disarmed). */
    public fun param(index: Int): Double {
        require(index in 0 until ShotCalibProtocol.CMD_PARAM_COUNT)
        return if (motionAuthorized) activeParams[index] else 0.0
    }

    /** Validates and observes one atomic calibration frame using receiver time for freshness. */
    public fun observe(
        encodedFrame: DoubleArray?,
        timestampMs: Long,
        maxLinearSpeedMps: Double = ShotCalibProtocol.MAX_LINEAR_SPEED_MPS,
    ): Boolean {
        if (timestampMs < 0L || timestampMs < lastLeaseRenewalMs) {
            return reject(ShotCalibReceiverStatus.OUT_OF_ORDER)
        }
        if (neutralHandshakeComplete && !isFresh(timestampMs)) {
            disarm(ShotCalibReceiverStatus.EXPIRED)
        }
        if (
            encodedFrame == null ||
            encodedFrame.size != ShotCalibProtocol.COMMAND_VALUE_COUNT ||
            !maxLinearSpeedMps.isFinite() || maxLinearSpeedMps <= 0.0
        ) {
            return reject(ShotCalibReceiverStatus.INVALID_FRAME)
        }

        val session = exactInteger(encodedFrame[ShotCalibProtocol.CMD_SESSION_INDEX], positive = true)
        val sequence = exactInteger(encodedFrame[ShotCalibProtocol.CMD_SEQUENCE_INDEX], positive = false)
        val clientTime = exactInteger(encodedFrame[ShotCalibProtocol.CMD_CLIENT_TIME_INDEX], positive = false)
        val parsedMissionId = exactInteger(encodedFrame[ShotCalibProtocol.CMD_MISSION_ID_INDEX], positive = false)
        val parsedTypeCode = exactInteger(encodedFrame[ShotCalibProtocol.CMD_MISSION_TYPE_INDEX], positive = false)
        val parsedType = if (parsedTypeCode in 0L..Int.MAX_VALUE.toLong()) {
            ShotCalibMissionType.fromCode(parsedTypeCode.toInt())
        } else {
            null
        }
        val speedCap = minOf(maxLinearSpeedMps, ShotCalibProtocol.MAX_LINEAR_SPEED_MPS)

        if (
            encodedFrame[ShotCalibProtocol.CMD_VERSION_INDEX] != ShotCalibProtocol.VERSION ||
            session < 0L || sequence < 0L || clientTime < 0L || parsedMissionId < 0L ||
            parsedType == null || !validateParams(parsedType, encodedFrame, speedCap)
        ) {
            return reject(ShotCalibReceiverStatus.INVALID_FRAME)
        }

        if (!hasSession || session != sessionNonce) {
            disarm(ShotCalibReceiverStatus.WAITING_FOR_NEUTRAL)
            hasSession = true
            highestMissionId = 0L
            sessionNonce = session
            lastSequence = -1L
            lastClientTimeMs = -1L
        }
        if (sequence < lastSequence || clientTime < lastClientTimeMs) {
            return reject(ShotCalibReceiverStatus.OUT_OF_ORDER)
        }
        if (sequence == lastSequence) {
            return if (neutralHandshakeComplete && sameRawFrame(encodedFrame) && isFresh(timestampMs)) {
                true
            } else {
                reject(ShotCalibReceiverStatus.OUT_OF_ORDER)
            }
        }

        lastSequence = sequence
        lastClientTimeMs = clientTime
        recordRawFrame(encodedFrame)

        if (parsedType == ShotCalibMissionType.IDLE_NEUTRAL) {
            neutralHandshakeComplete = true
            lastLeaseRenewalMs = timestampMs
            missionId = parsedMissionId
            missionType = ShotCalibMissionType.IDLE_NEUTRAL
            activeParams.fill(0.0)
            motionAuthorized = false
            status = ShotCalibReceiverStatus.ARMED_NEUTRAL
            return true
        }

        if (!neutralHandshakeComplete) {
            disarm(ShotCalibReceiverStatus.WAITING_FOR_NEUTRAL)
            return false
        }

        // An ID belongs to exactly one immutable mission in a session. Only a
        // byte-identical payload may renew it. A neutral or fault retires the ID.
        if (parsedMissionId <= 0L || parsedMissionId < highestMissionId) {
            return reject(ShotCalibReceiverStatus.OUT_OF_ORDER)
        }
        if (parsedMissionId == highestMissionId) {
            if (!motionAuthorized || parsedType != missionType) {
                return reject(ShotCalibReceiverStatus.INVALID_FRAME)
            }
            for (i in activeParams.indices) {
                if (activeParams[i] != encodedFrame[ShotCalibProtocol.CMD_PARAM_OFFSET + i]) {
                    return reject(ShotCalibReceiverStatus.INVALID_FRAME)
                }
            }
        }
        highestMissionId = parsedMissionId
        lastLeaseRenewalMs = timestampMs
        missionId = parsedMissionId
        missionType = parsedType
        for (i in 0 until ShotCalibProtocol.CMD_PARAM_COUNT) {
            activeParams[i] = encodedFrame[ShotCalibProtocol.CMD_PARAM_OFFSET + i]
        }
        motionAuthorized = true
        status = ShotCalibReceiverStatus.ACTIVE
        return true
    }

    private fun validateParams(
        type: ShotCalibMissionType,
        frame: DoubleArray,
        maxSpeedMps: Double,
    ): Boolean {
        val o = ShotCalibProtocol.CMD_PARAM_OFFSET
        for (i in 0 until ShotCalibProtocol.CMD_PARAM_COUNT) {
            if (!frame[o + i].isFinite()) return false
        }
        return when (type) {
            ShotCalibMissionType.IDLE_NEUTRAL -> {
                for (i in 0 until ShotCalibProtocol.CMD_PARAM_COUNT) {
                    if (frame[o + i] != 0.0) return false
                }
                true
            }
            ShotCalibMissionType.GO_TO_POSE -> {
                inField(frame[o], frame[o + 1]) &&
                    frame[o + 3] > 0.0 && frame[o + 3] <= maxSpeedMps
            }
            ShotCalibMissionType.INTAKE_BALL_AT -> {
                inField(frame[o], frame[o + 1]) &&
                    frame[o + 3] > 0.0 && frame[o + 3] <= ShotCalibProtocol.MAX_MISSION_DURATION_SECONDS
            }
            ShotCalibMissionType.FIRE_STATIONARY_SHOT -> {
                validTargetType(frame[o]) &&
                    frame[o + 1] in ShotCalibProtocol.MIN_SAFE_RPM..ShotCalibProtocol.MAX_SAFE_RPM &&
                    abs(frame[o + 2]) <= ShotCalibProtocol.MAX_YAW_OFFSET_RAD &&
                    frame[o + 3] > 0.0 && frame[o + 3] <= ShotCalibProtocol.MAX_MISSION_DURATION_SECONDS
            }
            ShotCalibMissionType.STRAFE_AND_SHOOT -> {
                inField(frame[o], frame[o + 1]) &&
                    inField(frame[o + 2], frame[o + 3]) &&
                    frame[o + 4] > 0.0 && frame[o + 4] <= maxSpeedMps &&
                    validTargetType(frame[o + 5]) &&
                    frame[o + 6] in ShotCalibProtocol.MIN_SAFE_RPM..ShotCalibProtocol.MAX_SAFE_RPM &&
                    abs(frame[o + 7]) <= ShotCalibProtocol.MAX_YAW_OFFSET_RAD &&
                    frame[o + 8] in ShotCalibProtocol.MIN_SOTM_LEAD_SCALE..ShotCalibProtocol.MAX_SOTM_LEAD_SCALE &&
                    frame[o + 9] in 0.0..ShotCalibProtocol.MAX_FEEDER_DELAY_SECONDS
            }
            ShotCalibMissionType.PARK_SAFE -> inField(frame[o], frame[o + 1])
        }
    }

    private fun inField(x: Double, y: Double): Boolean =
        abs(x) <= ShotCalibProtocol.MAX_FIELD_COORD_METERS &&
            abs(y) <= ShotCalibProtocol.MAX_FIELD_COORD_METERS

    private fun validTargetType(raw: Double): Boolean =
        raw == ShotCalibProtocol.TARGET_HIVE.toDouble() ||
            raw == ShotCalibProtocol.TARGET_FLOWER.toDouble()

    private fun isFresh(timestampMs: Long): Boolean {
        val elapsed = timestampMs - lastLeaseRenewalMs
        return elapsed in 0L..timeoutMs
    }

    private fun reject(newStatus: ShotCalibReceiverStatus): Boolean {
        disarm(newStatus)
        return false
    }

    private fun disarm(newStatus: ShotCalibReceiverStatus) {
        motionAuthorized = false
        neutralHandshakeComplete = false
        missionType = ShotCalibMissionType.IDLE_NEUTRAL
        activeParams.fill(0.0)
        status = newStatus
    }

    private fun sameRawFrame(encodedFrame: DoubleArray): Boolean {
        for (i in 0 until ShotCalibProtocol.COMMAND_VALUE_COUNT) {
            if (encodedFrame[i].toRawBits() != lastRawBits[i]) return false
        }
        return true
    }

    private fun recordRawFrame(encodedFrame: DoubleArray) {
        for (i in 0 until ShotCalibProtocol.COMMAND_VALUE_COUNT) {
            lastRawBits[i] = encodedFrame[i].toRawBits()
        }
    }

    private fun exactInteger(value: Double, positive: Boolean): Long {
        if (!value.isFinite()) return -1L
        val minValue = if (positive) 1.0 else 0.0
        if (value < minValue || value > ShotCalibProtocol.MAX_SAFE_INTEGER_DOUBLE) return -1L
        val asLong = value.toLong()
        return if (asLong.toDouble() == value) asLong else -1L
    }
}
