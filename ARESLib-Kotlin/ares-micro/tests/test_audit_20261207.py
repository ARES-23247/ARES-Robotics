import json
import math
import unittest

from ares_micro.drivetrain import DifferentialDrivetrain, MecanumDrivetrain
from ares_micro.robot import XrpRobot


class _FlakyMotor:
    def __init__(self, positions):
        self._positions = list(positions)
        self._index = 0
        self.effort = 0.0

    def set_effort(self, effort):
        self.effort = float(effort)

    def get_position(self):
        val = self._positions[min(self._index, len(self._positions) - 1)]
        self._index += 1
        return val


class FreshAudit20261207MicroTest(unittest.TestCase):
    def _robot(self, left_motor, right_motor):
        return XrpRobot(
            project_id="audit-xrp",
            content_sha256="a" * 64,
            drivetrain_type="differential",
            motors=(left_motor, right_motor),
            battery_voltage_supplier=lambda: 6.0,
        )

    def test_start_teleop_while_faulted_disarms_telemetry_and_stops(self):
        left = _FlakyMotor([0.0, 0.0])
        right = _FlakyMotor([0.0, 0.0])
        robot = self._robot(left, right)
        robot.emergency_stop()
        robot.telemetry.armed = True
        robot.telemetry.last_command = "START_TELEOP"
        robot.step(0.02)
        self.assertTrue(robot.faulted)
        self.assertEqual(robot.mode, robot.STATE_DISABLED)
        self.assertFalse(robot.telemetry.armed)

    def test_transient_nan_encoder_recovers_on_init(self):
        left = _FlakyMotor([0.0, float("nan"), 0.5, 0.5, 0.6])
        right = _FlakyMotor([0.0, 0.0, 0.5, 0.5, 0.6])
        robot = self._robot(left, right)
        robot.step(0.02)
        self.assertFalse(robot.faulted)
        # Transient NaN faults the robot without poisoning last_left_pos.
        robot.step(0.02)
        self.assertTrue(robot.faulted)
        self.assertTrue(math.isfinite(robot.drivetrain.last_left_pos))
        # Explicit INIT recovers and re-syncs odometry baseline cleanly.
        robot.telemetry.last_command = "INIT"
        robot.step(0.02)
        self.assertFalse(robot.faulted)
        self.assertEqual(robot.mode, robot.STATE_INIT)
        robot.step(0.02)
        self.assertFalse(robot.faulted)

    def test_coalesced_init_and_start_teleop_preserve_fifo_order(self):
        left = _FlakyMotor([0.0] * 10)
        right = _FlakyMotor([0.0] * 10)
        robot = self._robot(left, right)
        robot.emergency_stop()
        init_frame = json.dumps({
            "protocol": "ares-xrp/1",
            "type": "control",
            "sessionId": "sess-1",
            "sequence": 1,
            "requestRevision": 1,
            "command": "INIT",
            "selectedOpMode": "",
            "armed": False,
        })
        teleop_frame = json.dumps({
            "protocol": "ares-xrp/1",
            "type": "control",
            "sessionId": "sess-1",
            "sequence": 2,
            "requestRevision": 2,
            "command": "START_TELEOP",
            "selectedOpMode": "",
            "armed": True,
            "driveFrame": [0.0, 0.0, 0.0],
        })
        robot.telemetry._recv_buffer.extend((init_frame + "\n" + teleop_frame + "\n").encode("utf-8"))
        robot.telemetry._process_buffer()
        robot.step(0.02)
        self.assertFalse(robot.faulted)
        self.assertEqual(robot.mode, robot.STATE_TELEOP)

    def test_mecanum_nan_encoder_does_not_poison_last_positions(self):
        motors = [_FlakyMotor([0.0, float("nan"), 1.0]) for _ in range(4)]
        drive = MecanumDrivetrain(*motors)
        drive.update_odometry(0.02)
        with self.assertRaises(ValueError):
            drive.update_odometry(0.02)
        self.assertTrue(all(math.isfinite(v) for v in drive.last_positions))
        drive.resync_odometry_baseline()
        self.assertTrue(all(math.isfinite(v) for v in drive.last_positions))


if __name__ == "__main__":
    unittest.main()
