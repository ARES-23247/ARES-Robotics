"""Python mirror of ARESLib ShotCalibProtocol (NT4 leased calibration wire contract)."""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from enum import IntEnum
from typing import Optional

VERSION: float = 1.0
DEFAULT_LEASE_TIMEOUT_MS: int = 250

# Canonical NT4 topics (leading slash stripped per ARES convention).
COMMAND_FRAME_TOPIC = "ARES/Calib/commandFrame"
STATUS_FRAME_TOPIC = "ARES/Calib/statusFrame"
SHOT_EVENT_TOPIC = "ARES/Calib/shotEvent"
BALL_SENSOR_TOPIC = "ARES/Calib/ballSensor"
HOPPER_HEALTH_TOPIC = "ARES/Calib/hopperHealth"
SIM_OBSERVATION_TOPIC = "ARES/Calib/simObservation"
SIM_CONTROL_TOPIC = "ARES/Calib/simControl"

COMMAND_VALUE_COUNT = 16
STATUS_VALUE_COUNT = 12
SHOT_EVENT_VALUE_COUNT = 16

TARGET_HIVE = 0
TARGET_FLOWER = 1

MAX_LINEAR_SPEED_MPS = 1.5
MIN_SAFE_RPM = 400.0
MAX_SAFE_RPM = 6000.0
MAX_YAW_OFFSET_RAD = math.radians(15.0)


class MissionType(IntEnum):
    IDLE_NEUTRAL = 0
    GO_TO_POSE = 1
    INTAKE_BALL_AT = 2
    FIRE_STATIONARY_SHOT = 3
    STRAFE_AND_SHOOT = 4
    PARK_SAFE = 5


class ReceiverStatus(IntEnum):
    WAITING_FOR_FRAME = 0
    WAITING_FOR_NEUTRAL = 1
    ARMED_NEUTRAL = 2
    ACTIVE = 3
    EXPIRED = 4
    INVALID_FRAME = 5
    OUT_OF_ORDER = 6


class MissionResult(IntEnum):
    NONE = 0
    SUCCEEDED = 1
    REJECTED_GEOFENCE = 2
    TIMEOUT = 3
    FAULT_SYNC = 4
    NO_BALL = 5
    ABORTED_LEASE = 6
    REJECTED_INVALID = 7
    CANCELLED = 8


def build_command_frame(
    session_id: int,
    sequence: int,
    client_time_ms: int,
    mission_id: int,
    mission_type: MissionType,
    params: tuple[float, ...] = (),
) -> list[float]:
    if len(params) > 10:
        raise ValueError(f"Expected at most 10 params, got {len(params)}")
    frame = [0.0] * COMMAND_VALUE_COUNT
    frame[0] = VERSION
    frame[1] = float(session_id)
    frame[2] = float(sequence)
    frame[3] = float(client_time_ms)
    frame[4] = float(mission_id)
    frame[5] = float(int(mission_type))
    for i, val in enumerate(params):
        if not math.isfinite(val):
            raise ValueError(f"Non-finite param[{i}]={val}")
        frame[6 + i] = float(val)
    return frame


@dataclass(frozen=True)
class RobotStatus:
    version: float
    session_id: int
    last_sequence: int
    receiver_status: ReceiverStatus
    fsm_state: MissionType
    active_mission_id: int
    completed_mission_id: int
    mission_result: MissionResult
    pose_x: float
    pose_y: float
    pose_heading_rad: float
    battery_v: float

    @classmethod
    def from_array(cls, arr: list[float]) -> Optional["RobotStatus"]:
        if (
            len(arr) != STATUS_VALUE_COUNT or arr[0] != VERSION
            or not all(math.isfinite(v) for v in arr)
            or not all(0 <= v < 2**53 and int(v) == v for v in arr[1:8])
        ):
            return None
        try:
            return cls(
                version=arr[0],
                session_id=int(arr[1]),
                last_sequence=int(arr[2]),
                receiver_status=ReceiverStatus(int(arr[3])),
                fsm_state=MissionType(int(arr[4])),
                active_mission_id=int(arr[5]),
                completed_mission_id=int(arr[6]),
                mission_result=MissionResult(int(arr[7])),
                pose_x=arr[8],
                pose_y=arr[9],
                pose_heading_rad=arr[10],
                battery_v=arr[11],
            )
        except ValueError:
            return None


@dataclass(frozen=True)
class ShotEvent:
    shot_seq: int
    fire_ts_ms: int
    target_type: int
    nozzle_dist_m: float
    target_rpm: float
    meas_rpm1: float
    meas_rpm2: float
    yaw_offset_rad: float
    turret_angle_rad: float
    pose_x: float
    pose_y: float
    pose_heading_rad: float
    vx_mps: float
    vy_mps: float
    sotm_lead_scale: float
    feeder_delay_sec: float

    @classmethod
    def from_array(cls, arr: list[float]) -> Optional["ShotEvent"]:
        if len(arr) < SHOT_EVENT_VALUE_COUNT:
            return None
        return cls(
            shot_seq=int(arr[0]),
            fire_ts_ms=int(arr[1]),
            target_type=int(arr[2]),
            nozzle_dist_m=arr[3],
            target_rpm=arr[4],
            meas_rpm1=arr[5],
            meas_rpm2=arr[6],
            yaw_offset_rad=arr[7],
            turret_angle_rad=arr[8],
            pose_x=arr[9],
            pose_y=arr[10],
            pose_heading_rad=arr[11],
            vx_mps=arr[12],
            vy_mps=arr[13],
            sotm_lead_scale=arr[14],
            feeder_delay_sec=arr[15],
        )


@dataclass(frozen=True)
class ShotGrade:
    outcome: str
    ball_entered_goal: bool
    radial_error_cm: float
    lateral_error_cm: float
    confidence: float
    notes: str = ""
    shot_seq: int = 0
    clip_path: Optional[str] = None


@dataclass(frozen=True)
class FloorBall:
    ball_id: int
    x: float
    y: float


@dataclass
class TrialRecord:
    phase: str
    anchor_index: int
    shot: ShotEvent
    grade: ShotGrade
    extra: dict = field(default_factory=dict)
