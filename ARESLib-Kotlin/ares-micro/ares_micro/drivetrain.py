"""
ARES Micro - Drivetrain Subsystem for XRP MicroPython
Controls motors for two-wheel differential and four-wheel expansion mecanum XRP drivetrains.
Integrates with wheel encoders and SparkFun OTOS sensor.
"""

import math
from .kinematics import DifferentialDriveKinematics, MecanumKinematics, wrap_angle, arc_chord_scale

def _stop_motors(motors):
    failure = None
    for motor in motors:
        if motor is not None:
            try:
                motor.set_effort(0.0)
            except Exception as error:
                failure = error
    if failure is not None:
        raise failure

class DifferentialDrivetrain:
    """
    Standard XRP 2-wheel Differential Drivetrain.
    Controls Left & Right motors and tracks dead-reckoned odometry.
    """
    def __init__(self, left_motor=None, right_motor=None, drivetrain_io=None,
                 track_width=0.155, wheel_radius=0.030, max_speed=0.85, otos=None,
                 heading_supplier=None):
        self.left_motor = left_motor if left_motor is not None else getattr(drivetrain_io, "left_motor", None)
        self.right_motor = right_motor if right_motor is not None else getattr(drivetrain_io, "right_motor", None)
        self.drivetrain_io = drivetrain_io
        self.track_width = track_width
        self.wheel_radius = wheel_radius
        self.max_speed = float(max_speed)
        self.otos = otos
        self.heading_supplier = heading_supplier
        self.kinematics = DifferentialDriveKinematics(track_width)

        # Odometry pose (m, m, rad)
        self.x = 0.0
        self.y = 0.0
        self.heading = 0.0
        self.vx = 0.0
        self.vy = 0.0
        self.omega = 0.0

        self.last_left_pos = 0.0
        self.last_right_pos = 0.0
        self._heading_offset = 0.0
        self._motors = (self.left_motor, self.right_motor)

    def set_powers(self, left_power, right_power):
        """Sets motor powers in [-1.0, 1.0]."""
        if not math.isfinite(left_power) or not math.isfinite(right_power):
            left_power = right_power = 0.0
        lp = max(-1.0, min(1.0, float(left_power)))
        rp = max(-1.0, min(1.0, float(right_power)))
        if self.drivetrain_io:
            self.drivetrain_io.set_effort(lp, rp)
            return
        if self.left_motor:
            self.left_motor.set_effort(lp)
        if self.right_motor:
            self.right_motor.set_effort(rp)

    def drive(self, vx_mps, omega_rad_per_sec):
        """Drives robot with linear velocity (m/s) and angular rate (rad/s)."""
        left_mps, right_mps = self.kinematics.to_wheel_speeds(vx_mps, omega_rad_per_sec)
        if (not math.isfinite(left_mps) or not math.isfinite(right_mps)
                or not math.isfinite(self.max_speed) or self.max_speed <= 0.0):
            self.stop()
            return
        denominator = max(self.max_speed, abs(left_mps), abs(right_mps))
        lp = left_mps / denominator
        rp = right_mps / denominator
        self.set_powers(lp, rp)

    def stop(self):
        if self.left_motor is not None and self.right_motor is not None:
            # XRPLib exposes these motors; its combined set_effort stops at the
            # first exception. Stop each independently during emergency cleanup.
            _stop_motors(self._motors)
        elif self.drivetrain_io:
            self.drivetrain_io.set_effort(0.0, 0.0)

    def has_output(self):
        return self.drivetrain_io is not None or (
            self.left_motor is not None and self.right_motor is not None
        )

    def _read_encoder_distances(self):
        if self.drivetrain_io and hasattr(self.drivetrain_io, "get_left_encoder_position"):
            # XRPLib exposes drivetrain distances in centimeters.
            return (
                float(self.drivetrain_io.get_left_encoder_position()) / 100.0,
                float(self.drivetrain_io.get_right_encoder_position()) / 100.0,
            )
        return (
            self._get_motor_distance(self.left_motor),
            self._get_motor_distance(self.right_motor),
        )

    def update_odometry(self, dt=0.02):
        """Updates pose using OTOS (if attached) or wheel encoder integration."""
        if self.otos:
            x, y, h, vx, vy, omega = self.otos.update()
            self.x = x
            self.y = y
            self.heading = h
            self.vx = vx
            self.vy = vy
            self.omega = omega
            return

        # Encoder-based odometry integration fallback
        cur_left, cur_right = self._read_encoder_distances()
        if not (math.isfinite(cur_left) and math.isfinite(cur_right)):
            raise ValueError("Non-finite differential encoder reading")
        raw_heading = float(self.heading_supplier()) if self.heading_supplier else None
        if raw_heading is not None and not math.isfinite(raw_heading):
            raise ValueError("Non-finite differential heading reading")
        d_left = cur_left - self.last_left_pos
        d_right = cur_right - self.last_right_pos
        d_center = (d_left + d_right) / 2.0
        wheel_d_theta = (d_right - d_left) / self.track_width
        next_heading = (
            wrap_angle(raw_heading + self._heading_offset)
            if raw_heading is not None
            else wrap_angle(self.heading + wheel_d_theta)
        )
        self.last_left_pos = cur_left
        self.last_right_pos = cur_right
        d_theta = wrap_angle(next_heading - self.heading)

        # Exact constant-curvature integration of the encoder arc length.
        mid_heading = self.heading + (d_theta / 2.0)
        chord = d_center * arc_chord_scale(d_theta)
        self.x += chord * math.cos(mid_heading)
        self.y += chord * math.sin(mid_heading)
        self.heading = next_heading

        if dt > 0:
            self.vx = d_center / dt
            self.vy = 0.0
            self.omega = d_theta / dt

    def resync_odometry_baseline(self):
        if self.otos:
            return
        cur_left, cur_right = self._read_encoder_distances()
        if not (math.isfinite(cur_left) and math.isfinite(cur_right)):
            raise ValueError("Non-finite differential encoder baseline")
        self.last_left_pos = cur_left
        self.last_right_pos = cur_right
        if self.heading_supplier:
            raw_heading = float(self.heading_supplier())
            if not math.isfinite(raw_heading):
                raise ValueError("Non-finite differential heading baseline")
            self._heading_offset = wrap_angle(self.heading - raw_heading)

    def reset_pose(self, x=0.0, y=0.0, heading_rad=0.0):
        self.x = float(x)
        self.y = float(y)
        self.heading = wrap_angle(float(heading_rad))
        if self.otos:
            self.otos.set_pose(self.x, self.y, self.heading)
            return
        self.last_left_pos, self.last_right_pos = self._read_encoder_distances()
        if self.heading_supplier:
            self._heading_offset = wrap_angle(self.heading - float(self.heading_supplier()))

    def _get_motor_distance(self, motor):
        if motor and hasattr(motor, "get_position"):
            return float(motor.get_position()) * (2.0 * math.pi * self.wheel_radius)
        return 0.0


class MecanumDrivetrain:
    """
    4-Wheel Mecanum Drivetrain for XRP.
    """
    def __init__(self, fl_motor=None, fr_motor=None, bl_motor=None, br_motor=None,
                 track_width=0.155, wheel_base=0.140, wheel_radius=0.030,
                 max_speed=0.85, otos=None, heading_supplier=None):
        self.fl = fl_motor
        self.fr = fr_motor
        self.bl = bl_motor
        self.br = br_motor
        self.otos = otos
        self.heading_supplier = heading_supplier
        self.wheel_radius = float(wheel_radius)
        self.max_speed = float(max_speed)
        self.kinematics = MecanumKinematics(track_width, wheel_base)

        self.x = 0.0
        self.y = 0.0
        self.heading = 0.0
        self.vx = 0.0
        self.vy = 0.0
        self.omega = 0.0
        self.last_positions = [0.0, 0.0, 0.0, 0.0]
        self._heading_offset = 0.0
        self._motors = (self.fl, self.fr, self.bl, self.br)

    def set_powers(self, fl_p, fr_p, bl_p, br_p):
        if not (math.isfinite(fl_p) and math.isfinite(fr_p) and math.isfinite(bl_p) and math.isfinite(br_p)):
            fl_p = fr_p = bl_p = br_p = 0.0
        if self.fl:
            self.fl.set_effort(max(-1.0, min(1.0, fl_p)))
        if self.fr:
            self.fr.set_effort(max(-1.0, min(1.0, fr_p)))
        if self.bl:
            self.bl.set_effort(max(-1.0, min(1.0, bl_p)))
        if self.br:
            self.br.set_effort(max(-1.0, min(1.0, br_p)))

    def drive(self, vx_mps, vy_mps, omega_rad_per_sec):
        fl, fr, bl, br = self.kinematics.to_wheel_speeds(vx_mps, vy_mps, omega_rad_per_sec)
        if (not (math.isfinite(fl) and math.isfinite(fr) and math.isfinite(bl) and math.isfinite(br))
                or not math.isfinite(self.max_speed) or self.max_speed <= 0.0):
            self.stop()
            return
        denominator = max(self.max_speed, abs(fl), abs(fr), abs(bl), abs(br))
        fl_p = fl / denominator
        fr_p = fr / denominator
        bl_p = bl / denominator
        br_p = br / denominator
        self.set_powers(fl_p, fr_p, bl_p, br_p)

    def stop(self):
        _stop_motors(self._motors)

    def has_output(self):
        return all(motor is not None for motor in self._motors)

    def update_odometry(self, dt=0.02):
        if self.otos:
            x, y, h, vx, vy, omega = self.otos.update()
            self.x = x
            self.y = y
            self.heading = h
            self.vx = vx
            self.vy = vy
            self.omega = omega
            return
        fl = self._get_motor_distance(self.fl)
        fr = self._get_motor_distance(self.fr)
        bl = self._get_motor_distance(self.bl)
        br = self._get_motor_distance(self.br)
        if not (math.isfinite(fl) and math.isfinite(fr) and math.isfinite(bl) and math.isfinite(br)):
            raise ValueError("Non-finite mecanum encoder reading")
        raw_heading = float(self.heading_supplier()) if self.heading_supplier else None
        if raw_heading is not None and not math.isfinite(raw_heading):
            raise ValueError("Non-finite mecanum heading reading")
        previous = self.last_positions
        dx_robot, dy_robot, wheel_d_heading = self.kinematics.to_chassis_speeds(
            fl - previous[0], fr - previous[1], bl - previous[2], br - previous[3])
        next_heading = (
            wrap_angle(raw_heading + self._heading_offset)
            if raw_heading is not None
            else wrap_angle(self.heading + wheel_d_heading)
        )
        previous[0] = fl
        previous[1] = fr
        previous[2] = bl
        previous[3] = br
        d_heading = wrap_angle(next_heading - self.heading)
        mid_heading = self.heading + d_heading / 2.0
        chord_scale = arc_chord_scale(d_heading)
        cos_heading = math.cos(mid_heading) * chord_scale
        sin_heading = math.sin(mid_heading) * chord_scale
        self.x += dx_robot * cos_heading - dy_robot * sin_heading
        self.y += dx_robot * sin_heading + dy_robot * cos_heading
        self.heading = next_heading
        if dt > 0:
            self.vx = dx_robot / dt
            self.vy = dy_robot / dt
            self.omega = d_heading / dt

    def resync_odometry_baseline(self):
        if self.otos:
            return
        positions = [self._get_motor_distance(motor) for motor in self._motors]
        if not all(math.isfinite(pos) for pos in positions):
            raise ValueError("Non-finite mecanum encoder baseline")
        self.last_positions = positions
        if self.heading_supplier:
            raw_heading = float(self.heading_supplier())
            if not math.isfinite(raw_heading):
                raise ValueError("Non-finite mecanum heading baseline")
            self._heading_offset = wrap_angle(self.heading - raw_heading)

    def reset_pose(self, x=0.0, y=0.0, heading_rad=0.0):
        self.x = float(x)
        self.y = float(y)
        self.heading = wrap_angle(float(heading_rad))
        if self.otos:
            self.otos.set_pose(self.x, self.y, self.heading)
            return
        self.last_positions = [self._get_motor_distance(motor) for motor in self._motors]
        if self.heading_supplier:
            self._heading_offset = wrap_angle(self.heading - float(self.heading_supplier()))

    def _get_motor_distance(self, motor):
        if motor and hasattr(motor, "get_position"):
            return float(motor.get_position()) * (2.0 * math.pi * self.wheel_radius)
        return 0.0
