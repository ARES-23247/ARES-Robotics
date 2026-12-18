"""Unit tests for NT4 MessagePack codec, protocol frames, optimizer, and Kotlin exporter."""
from __future__ import annotations

import math
import tempfile
import unittest
from pathlib import Path

from tools.biobuzz_shot_tuner.exporter import export_calibration_session
from tools.biobuzz_shot_tuner.nt4_client import msgpack_pack, msgpack_unpack_stream
from tools.biobuzz_shot_tuner.optimizer import BiobuzzShotOptimizer, ballistic_prior_rpm
from tools.biobuzz_shot_tuner.protocol import (
    COMMAND_VALUE_COUNT,
    MissionType,
    ShotEvent,
    ShotGrade,
    TARGET_HIVE,
    TrialRecord,
    build_command_frame,
)


class BiobuzzShotTunerUnitTest(unittest.TestCase):
    def test_msgpack_roundtrip_nt4_double_array_and_string(self) -> None:
        cmd = build_command_frame(123, 7, 4500, 2, MissionType.GO_TO_POSE, (-1.3, -1.0, 0.25, 0.9))
        self.assertEqual(len(cmd), COMMAND_VALUE_COUNT)
        packed = msgpack_pack([1, 0, 17, cmd]) + msgpack_pack([2, 0, 4, "DUMP_BATCH_1"])
        unpacked = msgpack_unpack_stream(packed)
        self.assertEqual(len(unpacked), 2)
        self.assertEqual(unpacked[0][0], 1)
        self.assertEqual(unpacked[0][2], 17)
        for a, b in zip(cmd, unpacked[0][3]):
            self.assertAlmostEqual(a, b, places=12)
        self.assertEqual(unpacked[1], [2, 0, 4, "DUMP_BATCH_1"])

    def test_optimizer_directional_stationary_and_sotm_updates(self) -> None:
        opt = BiobuzzShotOptimizer()
        anchor = opt.model.hive_anchors[0]
        r0 = opt.recommend_rpm(anchor)
        self.assertGreater(r0, 2500.0)
        self.assertGreater(ballistic_prior_rpm(1.6, TARGET_HIVE), ballistic_prior_rpm(1.4, TARGET_HIVE))

        # Missed SHORT + LEFT -> RPM must increase and yaw offset must decrease (turn right).
        shot = ShotEvent(
            shot_seq=1,
            fire_ts_ms=1000,
            target_type=TARGET_HIVE,
            nozzle_dist_m=anchor.nozzle_distance_m,
            target_rpm=r0,
            meas_rpm1=r0,
            meas_rpm2=r0,
            yaw_offset_rad=0.0,
            turret_angle_rad=0.0,
            pose_x=anchor.robot_x,
            pose_y=anchor.robot_y,
            pose_heading_rad=0.0,
            vx_mps=0.0,
            vy_mps=0.0,
            sotm_lead_scale=1.0,
            feeder_delay_sec=0.0,
        )
        grade = ShotGrade("MISS_SHORT_LEFT", False, radial_error_cm=-22.0, lateral_error_cm=15.0, confidence=0.95)
        opt.update_stationary(anchor, shot, grade)
        self.assertGreater(opt.recommend_rpm(anchor), r0 + 50.0)
        self.assertLess(opt.model.camera_yaw_offset_rad, -math.radians(1.5))

        # Bracketed SHORT + LONG should interpolate smoothly inside the bracket without oscillating.
        opt.global_aligned = True
        short_shot = ShotEvent(
            10, 1100, TARGET_HIVE, anchor.nozzle_distance_m, 4450.0, 4450.0, 4450.0,
            0.0, 0.0, anchor.robot_x, anchor.robot_y, 0.0, 0.0, 0.0, 1.0, 0.0,
        )
        long_shot = ShotEvent(
            11, 1200, TARGET_HIVE, anchor.nozzle_distance_m, 4750.0, 4750.0, 4750.0,
            0.0, 0.0, anchor.robot_x, anchor.robot_y, 0.0, 0.0, 0.0, 1.0, 0.0,
        )
        opt.update_stationary(anchor, short_shot, ShotGrade("MISS_SHORT", False, -25.0, 0.0, 0.95))
        opt.update_stationary(anchor, long_shot, ShotGrade("MISS_LONG", False, 25.0, 0.0, 0.95))
        mid = opt.recommend_rpm(anchor)
        self.assertGreater(mid, 4520.0)
        self.assertLess(mid, 4680.0)

        # SOTM under-leading while strafing left -> feeder_launch_delay_sec must increase.
        moving_shot = ShotEvent(
            shot_seq=2,
            fire_ts_ms=2000,
            target_type=TARGET_HIVE,
            nozzle_dist_m=1.5,
            target_rpm=3800.0,
            meas_rpm1=3800.0,
            meas_rpm2=3800.0,
            yaw_offset_rad=opt.model.camera_yaw_offset_rad,
            turret_angle_rad=0.0,
            pose_x=-1.42,
            pose_y=-1.0,
            pose_heading_rad=0.0,
            vx_mps=0.0,
            vy_mps=0.8,
            sotm_lead_scale=1.0,
            feeder_delay_sec=0.0,
        )
        # At (-1.42, -1.0) aiming at (-0.339, 0.324), +Y motion has positive left component.
        # Landing LEFT (+10 cm) when moving left => under-led => delay increases.
        sotm_grade = ShotGrade("MISS_LEFT", False, radial_error_cm=0.0, lateral_error_cm=10.0, confidence=0.95)
        opt.update_sotm(moving_shot, sotm_grade)
        self.assertGreater(opt.model.feeder_launch_delay_sec, 0.03)

        with tempfile.TemporaryDirectory() as tmp:
            exports = export_calibration_session(
                Path(tmp), opt, [TrialRecord("stationary_train", 0, shot, grade)], {"ok": True}
            )
            kt_text = exports["kotlin_export"].read_text(encoding="utf-8")
            self.assertIn("object BiobuzzCalibrationExport", kt_text)
            self.assertIn("FEEDER_LAUNCH_DELAY_SECONDS", kt_text)
            self.assertIn("BiobuzzShotPoint(", kt_text)


if __name__ == "__main__":
    unittest.main()
