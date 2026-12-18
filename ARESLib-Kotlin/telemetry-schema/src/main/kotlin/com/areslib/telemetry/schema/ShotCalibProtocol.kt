package com.areslib.telemetry.schema

/**
 * Stable wire constants for the ARES autonomous vision-guided shot calibration protocol.
 *
 * All topic keys omit leading slashes per ARES NT4 normalization rules. High-rate frames use
 * fixed-length packed `double[]` payloads so readers copy into preallocated buffers with zero GC.
 */
public object ShotCalibProtocol {
    public const val VERSION: Double = 1.0
    public const val DEFAULT_LEASE_TIMEOUT_MS: Long = 250L
    public const val MAX_SAFE_INTEGER_LONG: Long = DesktopDriveProtocol.MAX_SAFE_INTEGER_LONG
    public const val MAX_SAFE_INTEGER_DOUBLE: Double = DesktopDriveProtocol.MAX_SAFE_INTEGER_DOUBLE

    // Canonical NT4 topics (leading slash stripped).
    public const val COMMAND_FRAME_TOPIC: String = "ARES/Calib/commandFrame"
    public const val STATUS_FRAME_TOPIC: String = "ARES/Calib/statusFrame"
    public const val SHOT_EVENT_TOPIC: String = "ARES/Calib/shotEvent"
    public const val BALL_SENSOR_TOPIC: String = "ARES/Calib/ballSensor"
    public const val HOPPER_HEALTH_TOPIC: String = "ARES/Calib/hopperHealth"
    public const val SIM_OBSERVATION_TOPIC: String = "ARES/Calib/simObservation"

    // Command frame layout (double[16]).
    public const val COMMAND_VALUE_COUNT: Int = 16
    public const val CMD_VERSION_INDEX: Int = 0
    public const val CMD_SESSION_INDEX: Int = 1
    public const val CMD_SEQUENCE_INDEX: Int = 2
    public const val CMD_CLIENT_TIME_INDEX: Int = 3
    public const val CMD_MISSION_ID_INDEX: Int = 4
    public const val CMD_MISSION_TYPE_INDEX: Int = 5
    public const val CMD_PARAM_OFFSET: Int = 6
    public const val CMD_PARAM_COUNT: Int = 10

    // Status frame layout (double[12]).
    public const val STATUS_VALUE_COUNT: Int = 12
    public const val STATUS_VERSION_INDEX: Int = 0
    public const val STATUS_SESSION_INDEX: Int = 1
    public const val STATUS_LAST_SEQUENCE_INDEX: Int = 2
    public const val STATUS_RECEIVER_CODE_INDEX: Int = 3
    public const val STATUS_FSM_STATE_INDEX: Int = 4
    public const val STATUS_ACTIVE_MISSION_ID_INDEX: Int = 5
    public const val STATUS_COMPLETED_MISSION_ID_INDEX: Int = 6
    public const val STATUS_MISSION_RESULT_INDEX: Int = 7
    public const val STATUS_POSE_X_INDEX: Int = 8
    public const val STATUS_POSE_Y_INDEX: Int = 9
    public const val STATUS_POSE_HEADING_INDEX: Int = 10
    public const val STATUS_BATTERY_V_INDEX: Int = 11

    // Shot event frame layout (double[16]).
    public const val SHOT_EVENT_VALUE_COUNT: Int = 16
    public const val SHOT_SEQ_INDEX: Int = 0
    public const val SHOT_FIRE_TS_INDEX: Int = 1
    public const val SHOT_TARGET_TYPE_INDEX: Int = 2
    public const val SHOT_NOZZLE_DIST_INDEX: Int = 3
    public const val SHOT_TARGET_RPM_INDEX: Int = 4
    public const val SHOT_MEAS_RPM1_INDEX: Int = 5
    public const val SHOT_MEAS_RPM2_INDEX: Int = 6
    public const val SHOT_YAW_OFFSET_INDEX: Int = 7
    public const val SHOT_TURRET_ANGLE_INDEX: Int = 8
    public const val SHOT_POSE_X_INDEX: Int = 9
    public const val SHOT_POSE_Y_INDEX: Int = 10
    public const val SHOT_POSE_HEADING_INDEX: Int = 11
    public const val SHOT_VX_INDEX: Int = 12
    public const val SHOT_VY_INDEX: Int = 13
    public const val SHOT_SOTM_LEAD_SCALE_INDEX: Int = 14
    public const val SHOT_FEEDER_DELAY_INDEX: Int = 15

    // Front ball-sensor & hopper-health frame layouts (double[5]).
    public const val BALL_SENSOR_VALUE_COUNT: Int = 5
    public const val HOPPER_HEALTH_VALUE_COUNT: Int = 5

    // Hard safety clamps enforced by ShotCalibFrameGate before any mission reaches actuators.
    public const val MAX_LINEAR_SPEED_MPS: Double = 1.5
    public const val MIN_SAFE_RPM: Double = 400.0
    public const val MAX_SAFE_RPM: Double = 6000.0
    public const val MAX_YAW_OFFSET_RAD: Double = 0.2617993877991494 // 15 degrees
    public const val MIN_SOTM_LEAD_SCALE: Double = 0.0
    public const val MAX_SOTM_LEAD_SCALE: Double = 2.5
    public const val MAX_FEEDER_DELAY_SECONDS: Double = 0.5
    public const val MAX_MISSION_DURATION_SECONDS: Double = 20.0
    public const val MAX_FIELD_COORD_METERS: Double = 4.0

    public const val TARGET_HIVE: Int = 0
    public const val TARGET_FLOWER: Int = 1
}

/** High-level leased calibration missions accepted by the robot OpMode. */
public enum class ShotCalibMissionType(public val code: Int) {
    IDLE_NEUTRAL(0),
    GO_TO_POSE(1),
    INTAKE_BALL_AT(2),
    FIRE_STATIONARY_SHOT(3),
    STRAFE_AND_SHOOT(4),
    PARK_SAFE(5);

    public companion object {
        private val byCode: Array<ShotCalibMissionType> = entries.toTypedArray()

        public fun fromCode(code: Int): ShotCalibMissionType? =
            if (code in byCode.indices) byCode[code] else null
    }
}

/** Receiver lease/handshake state for [ShotCalibFrameGate]. */
public enum class ShotCalibReceiverStatus(public val code: Int) {
    WAITING_FOR_FRAME(0),
    WAITING_FOR_NEUTRAL(1),
    ARMED_NEUTRAL(2),
    ACTIVE(3),
    EXPIRED(4),
    INVALID_FRAME(5),
    OUT_OF_ORDER(6),
}

/** Terminal result code reported in `ARES/Calib/statusFrame` once a mission finishes or aborts. */
public enum class ShotCalibMissionResult(public val code: Int) {
    NONE(0),
    SUCCEEDED(1),
    REJECTED_GEOFENCE(2),
    TIMEOUT(3),
    FAULT_SYNC(4),
    NO_BALL(5),
    ABORTED_LEASE(6),
    REJECTED_INVALID(7),
    CANCELLED(8),
}
