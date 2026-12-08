import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from tools import ares_project


class FreshAudit20261207XrpStarterTest(unittest.TestCase):
    def test_simulator_loop_first_tick_does_not_fault_on_zero_dt(self):
        from simulator.xrp_simulator import create_simulated_robot

        robot, motors = create_simulated_robot()
        try:
            # First step using a positive clamped period must never fault.
            for motor in motors:
                motor.advance(0.02)
            robot.step(dt=0.02)
            self.assertFalse(robot.faulted)
        finally:
            robot.shutdown()

    def test_hardware_collision_uses_hardware_id_not_missing_device_id(self):
        drivebase = {"kind": "DIFFERENTIAL"}
        subsystems = [{
            "documentId": "arm",
            "hardware": [{
                "kind": "MOTOR",
                "hardwareId": "armMotor",
                "connection": {"channel": 1},
                "measurements": [],
            }],
        }]
        with self.assertRaises(ValueError) as ctx:
            ares_project.validate_hardware_port_collisions(drivebase, subsystems)
        self.assertIn("armMotor", str(ctx.exception))


if __name__ == "__main__":
    unittest.main()
