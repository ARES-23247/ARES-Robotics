"""Physics-prior Stationary + Shoot-on-the-Move (SOTM) optimizer for FTC BIOBUZZ."""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from typing import Optional

from .protocol import MAX_SAFE_RPM, MAX_YAW_OFFSET_RAD, MIN_SAFE_RPM, ShotEvent, ShotGrade, TARGET_FLOWER, TARGET_HIVE

# Canonical BIOBUZZ physics constants matching BiobuzzBallisticSolver.kt
NOZZLE_FORWARD_M = 0.28
NOZZLE_HEIGHT_M = 0.36
LAUNCH_ELEVATION_RAD = math.radians(60.0)
MAX_LAUNCH_SPEED_MPS = 5.8
MAX_FLYWHEEL_RPM = 4200.0
GRAVITY_MPS2 = 9.81
HIVE_ENTRY_Z = 1.46 + 0.07112 / 2.0
FLOWER_ENTRY_Z = 0.5461 + 0.07112 / 2.0


def ballistic_prior_rpm(nozzle_distance_m: float, target_type: int = TARGET_HIVE) -> float:
    """Closed-form descending-arc vacuum prior RPM from BiobuzzBallisticSolver physics."""
    target_z = FLOWER_ENTRY_Z if target_type == TARGET_FLOWER else HIVE_ENTRY_Z
    delta_z = target_z - NOZZLE_HEIGHT_M
    drop = nozzle_distance_m * math.tan(LAUNCH_ELEVATION_RAD) - delta_z
    if drop <= 1e-4:
        return MAX_FLYWHEEL_RPM
    tof = math.sqrt(2.0 * drop / GRAVITY_MPS2)
    req_speed = (nozzle_distance_m / tof) / math.cos(LAUNCH_ELEVATION_RAD)
    rpm = MAX_FLYWHEEL_RPM * (req_speed / MAX_LAUNCH_SPEED_MPS)
    return max(MIN_SAFE_RPM, min(MAX_SAFE_RPM, rpm))


@dataclass
class AnchorState:
    target_type: int
    robot_x: float
    robot_y: float
    nozzle_distance_m: float
    delta_rpm: float = 0.0
    rpm_step: float = 140.0
    rpm_low_short: Optional[float] = None
    err_at_low_cm: Optional[float] = None
    rpm_high_long: Optional[float] = None
    err_at_high_cm: Optional[float] = None
    last_radial_sign: int = 0
    consecutive_makes: int = 0
    attempts: int = 0
    makes: int = 0
    converged: bool = False


@dataclass
class CalibrationModel:
    camera_yaw_offset_rad: float = 0.0
    rpm_scale: float = 1.0
    sotm_lead_scale: float = 1.0
    feeder_launch_delay_sec: float = 0.0
    hive_anchors: list[AnchorState] = field(default_factory=list)
    flower_anchors: list[AnchorState] = field(default_factory=list)


class BiobuzzShotOptimizer:
    """
    Multi-stage directional physics-prior optimizer:
      - Stage 1A: Mid-range global alignment -> zero `camera_yaw_offset_rad` and fit global `rpm_scale`.
      - Stage 1B: Stationary anchor sweep -> refine `delta_rpm` at each Hive (and optional Flower) anchor.
      - Stage 2A: Symmetric ±strafe passes -> fit `feeder_launch_delay_sec` and `sotm_lead_scale`.
    """

    def __init__(
        self,
        hive_anchors: Optional[list[tuple[float, float]]] = None,
        flower_anchors: Optional[list[tuple[float, float]]] = None,
        makes_to_lock: int = 2,
        max_attempts_per_anchor: int = 9,
        sotm_pairs: int = 4,
    ) -> None:
        self.makes_to_lock = makes_to_lock
        self.max_attempts_per_anchor = max_attempts_per_anchor
        self.sotm_pairs = sotm_pairs

        # Red-side Hive active cell (-0.33875, 0.32385). Pick poses strictly inside [-1.48, 1.48]
        # reachable geofence spanning the robust descending-arc envelope (~1.59..1.83m),
        # well clear of the ~1.45m minimum-apex cliff so speed scatter never drops below the Hive rim.
        hive_coords = hive_anchors or [
            (-1.40, -1.22),  # dist ~1.87m center (~1.59m nozzle)
            (-1.14, -1.42),  # dist ~1.92m center (~1.64m nozzle)
            (-1.38, -1.38),  # dist ~2.00m center (~1.72m nozzle)
            (-1.46, -1.46),  # dist ~2.11m center (~1.83m nozzle)
        ]
        self.hive_target = (-0.39116 * math.cos(math.pi / 6.0), 0.32385)
        self.model = CalibrationModel(
            hive_anchors=[
                AnchorState(
                    target_type=TARGET_HIVE,
                    robot_x=rx,
                    robot_y=ry,
                    nozzle_distance_m=max(
                        0.4,
                        math.hypot(self.hive_target[0] - rx, self.hive_target[1] - ry) - NOZZLE_FORWARD_M,
                    ),
                )
                for rx, ry in hive_coords
            ],
            flower_anchors=[
                AnchorState(
                    target_type=TARGET_FLOWER,
                    robot_x=rx,
                    robot_y=ry,
                    nozzle_distance_m=max(0.4, math.hypot(fx - rx, fy - ry) - NOZZLE_FORWARD_M),
                )
                for (rx, ry, fx, fy) in (flower_anchors or [])
            ],
        )

        self.global_aligned: bool = False
        self.global_shots: int = 0
        self.sotm_shots_completed: int = 0
        self.sotm_recent_makes: int = 0
        self.sotm_recent_total: int = 0
        self._last_strafe_dir: int = 1
        self._yaw_step_rad: float = math.radians(2.2)
        self._scale_step: float = 0.06
        self._delay_step_sec: float = 0.045

    def recommend_rpm(self, anchor: AnchorState) -> float:
        prior = ballistic_prior_rpm(anchor.nozzle_distance_m, anchor.target_type)
        rpm = prior * self.model.rpm_scale + anchor.delta_rpm
        return max(MIN_SAFE_RPM, min(MAX_SAFE_RPM, rpm))

    def recommend_rpm_for_distance(self, nozzle_distance_m: float, target_type: int = TARGET_HIVE) -> float:
        anchors = self.model.hive_anchors if target_type == TARGET_HIVE else self.model.flower_anchors
        if not anchors:
            return max(
                MIN_SAFE_RPM,
                min(MAX_SAFE_RPM, ballistic_prior_rpm(nozzle_distance_m, target_type) * self.model.rpm_scale),
            )
        ordered = sorted(anchors, key=lambda a: a.nozzle_distance_m)
        if nozzle_distance_m <= ordered[0].nozzle_distance_m:
            return self.recommend_rpm(ordered[0])
        if nozzle_distance_m >= ordered[-1].nozzle_distance_m:
            return self.recommend_rpm(ordered[-1])
        for i in range(1, len(ordered)):
            lo, hi = ordered[i - 1], ordered[i]
            if nozzle_distance_m <= hi.nozzle_distance_m:
                span = max(1e-6, hi.nozzle_distance_m - lo.nozzle_distance_m)
                alpha = (nozzle_distance_m - lo.nozzle_distance_m) / span
                return self.recommend_rpm(lo) * (1.0 - alpha) + self.recommend_rpm(hi) * alpha
        return self.recommend_rpm(ordered[-1])

    def next_stationary_anchor(self) -> Optional[tuple[int, AnchorState]]:
        for idx, anchor in enumerate(self.model.hive_anchors):
            if not anchor.converged and anchor.attempts < self.max_attempts_per_anchor:
                return idx, anchor
        for idx, anchor in enumerate(self.model.flower_anchors):
            if not anchor.converged and anchor.attempts < self.max_attempts_per_anchor:
                return len(self.model.hive_anchors) + idx, anchor
        return None

    def is_sotm_done(self) -> bool:
        return self.sotm_shots_completed >= self.sotm_pairs * 2

    def next_sotm_pass(self) -> dict:
        """
        Generates alternating perpendicular tangent strafe passes at constant ~1.52 m nozzle
        distance to the Red Hive cell (-0.339, 0.324), strictly inside the safe geofence.
        """
        direction = self._last_strafe_dir
        self._last_strafe_dir *= -1
        # Equal-radius tangent to circle around Red Hive (-0.339, 0.324) strictly inside [-1.48, 1.48]:
        # both endpoints sit at ~1.85-1.87m center (~1.57-1.59m nozzle) distance, clear of the apex cliff.
        p_a = (-1.40, -1.22)
        p_b = (-0.82, -1.46)
        start, end = (p_a, p_b) if direction > 0 else (p_b, p_a)
        mid_x = 0.5 * (start[0] + end[0])
        mid_y = 0.5 * (start[1] + end[1])
        mid_nozzle_dist = math.hypot(self.hive_target[0] - mid_x, self.hive_target[1] - mid_y) - NOZZLE_FORWARD_M
        speed = 0.65 if self.sotm_shots_completed < 4 else 0.80
        return {
            "start_x": start[0],
            "start_y": start[1],
            "end_x": end[0],
            "end_y": end[1],
            "strafe_speed_mps": speed,
            "target_type": TARGET_HIVE,
            "target_rpm": self.recommend_rpm_for_distance(mid_nozzle_dist, TARGET_HIVE),
            "yaw_offset_rad": self.model.camera_yaw_offset_rad,
            "sotm_lead_scale": self.model.sotm_lead_scale,
            "feeder_delay_sec": self.model.feeder_launch_delay_sec,
            "direction": direction,
        }

    def update_stationary(self, anchor: AnchorState, shot: ShotEvent, grade: ShotGrade) -> None:
        """
        Updates yaw bias, global RPM scale, and per-anchor residual RPM using bracketed
        secant/bisection (eliminating overshoot oscillations around the true optimum).
        """
        if grade.outcome in ("NO_BALL_SEEN", "AMBIGUOUS") or grade.confidence < 0.5:
            return

        anchor.attempts += 1
        if grade.ball_entered_goal:
            anchor.makes += 1
            anchor.consecutive_makes += 1
        else:
            anchor.consecutive_makes = 0

        # 1. Lateral yaw bias update (positive lateral_error_cm = missed LEFT -> decrease yaw offset).
        lat_cm = grade.lateral_error_cm
        if abs(lat_cm) > 3.5 or "LEFT" in grade.outcome or "RIGHT" in grade.outcome:
            dist_cm = max(80.0, shot.nozzle_dist_m * 100.0)
            if abs(lat_cm) > 0.5:
                delta_yaw = -0.60 * math.atan2(lat_cm, dist_cm)
            else:
                sign = 1.0 if "LEFT" in grade.outcome else -1.0
                delta_yaw = -sign * self._yaw_step_rad
                self._yaw_step_rad = max(math.radians(0.4), self._yaw_step_rad * 0.75)
            self.model.camera_yaw_offset_rad = max(
                -MAX_YAW_OFFSET_RAD,
                min(MAX_YAW_OFFSET_RAD, self.model.camera_yaw_offset_rad + delta_yaw),
            )

        # 2. Radial RPM update with tight SHORT/LONG bracketing + secant interpolation + make centering.
        rad_cm = grade.radial_error_cm
        tried_rpm = shot.target_rpm
        if not grade.ball_entered_goal and (rad_cm < -4.0 or "SHORT" in grade.outcome):
            if anchor.rpm_low_short is None or tried_rpm > anchor.rpm_low_short:
                anchor.rpm_low_short = tried_rpm
                anchor.err_at_low_cm = rad_cm if abs(rad_cm) > 0.5 else -18.0
        elif not grade.ball_entered_goal and (rad_cm > 4.0 or "LONG" in grade.outcome):
            if anchor.rpm_high_long is None or tried_rpm < anchor.rpm_high_long:
                anchor.rpm_high_long = tried_rpm
                anchor.err_at_high_cm = rad_cm if abs(rad_cm) > 0.5 else 18.0

        if not grade.ball_entered_goal or abs(rad_cm) > 2.5:
            prior = ballistic_prior_rpm(anchor.nozzle_distance_m, anchor.target_type)
            if (
                not grade.ball_entered_goal
                and anchor.rpm_low_short is not None
                and anchor.rpm_high_long is not None
                and anchor.rpm_high_long > anchor.rpm_low_short + 5.0
            ):
                # Bracketed secant estimate clamped strictly inside [25%, 75%] of the bracket.
                lo, hi = anchor.rpm_low_short, anchor.rpm_high_long
                e_lo = anchor.err_at_low_cm if anchor.err_at_low_cm is not None else -15.0
                e_hi = anchor.err_at_high_cm if anchor.err_at_high_cm is not None else 15.0
                if e_hi > e_lo + 1e-3:
                    frac = (-e_lo) / (e_hi - e_lo)
                    frac = max(0.25, min(0.75, frac))
                else:
                    frac = 0.5
                next_rpm = lo + frac * (hi - lo)
                rpm_delta = next_rpm - tried_rpm
            else:
                # Realistic ~4.2 RPM/cm BIOBUZZ range sensitivity (gentle damping on makes to center inside +/-13cm Hive).
                rpm_per_cm = 4.2
                gain = 0.45 if grade.ball_entered_goal else 0.78
                if abs(rad_cm) > 1.0:
                    rpm_delta = max(-420.0, min(420.0, -gain * rad_cm * rpm_per_cm))
                else:
                    rad_sign = -1 if "SHORT" in grade.outcome else (1 if "LONG" in grade.outcome else 0)
                    if rad_sign != 0 and anchor.last_radial_sign != 0 and rad_sign != anchor.last_radial_sign:
                        anchor.rpm_step = max(25.0, anchor.rpm_step * 0.55)
                    anchor.last_radial_sign = rad_sign
                    rpm_delta = -rad_sign * anchor.rpm_step

            if not self.global_aligned and self.global_shots < 4:
                scale_delta = max(-0.22, min(0.22, rpm_delta / max(500.0, prior)))
                self.model.rpm_scale = max(0.70, min(1.40, self.model.rpm_scale + scale_delta))
                self.global_shots += 1
                if grade.ball_entered_goal:
                    self.global_aligned = True
            else:
                self.global_aligned = True
                target_new_rpm = max(MIN_SAFE_RPM, min(MAX_SAFE_RPM, tried_rpm + rpm_delta))
                anchor.delta_rpm = max(-900.0, min(900.0, target_new_rpm - prior * self.model.rpm_scale))

        # Only lock an anchor once we hit clean makes well centered inside the +/-13cm Hive opening.
        if grade.ball_entered_goal and abs(rad_cm) > 6.5:
            anchor.consecutive_makes = min(anchor.consecutive_makes, 1)
        if anchor.consecutive_makes >= self.makes_to_lock:
            anchor.converged = True
            self._reanchor_global_rpm_scale()

    def _reanchor_global_rpm_scale(self) -> None:
        """
        Refines the physics-prior `rpm_scale` from all converged anchors while preserving
        each converged anchor's exact locked RPM, so later distance anchors start centered
        on the true empirical drag+slip curve instead of approaching from the short edge.
        """
        all_anchors = self.model.hive_anchors + self.model.flower_anchors
        converged = [a for a in all_anchors if a.converged]
        if not converged:
            return
        locked_rpms = {id(a): self.recommend_rpm(a) for a in converged}
        ratios = [
            locked_rpms[id(a)] / max(500.0, ballistic_prior_rpm(a.nozzle_distance_m, a.target_type))
            for a in converged
        ]
        new_scale = max(0.70, min(1.40, sum(ratios) / len(ratios)))
        self.model.rpm_scale = new_scale
        for a in converged:
            prior = ballistic_prior_rpm(a.nozzle_distance_m, a.target_type)
            a.delta_rpm = max(-900.0, min(900.0, locked_rpms[id(a)] - prior * new_scale))

    def update_sotm(self, shot: ShotEvent, grade: ShotGrade) -> None:
        """Updates `feeder_launch_delay_sec` and `sotm_lead_scale` from a moving strafe shot."""
        if grade.outcome in ("NO_BALL_SEEN", "AMBIGUOUS") or grade.confidence < 0.5:
            return

        self.sotm_shots_completed += 1
        self.sotm_recent_total += 1
        if grade.ball_entered_goal:
            self.sotm_recent_makes += 1

        # Project robot velocity onto the left-perpendicular axis of the shooter->target line.
        los_x = self.hive_target[0] - shot.pose_x
        los_y = self.hive_target[1] - shot.pose_y
        los_d = max(1e-6, math.hypot(los_x, los_y))
        lx = -los_y / los_d
        ly = los_x / los_d
        v_left = shot.vx_mps * lx + shot.vy_mps * ly

        if abs(v_left) < 0.15:
            return

        # Positive lateral_error_cm means the ball landed to the LEFT of the goal.
        # If robot moved LEFT (v_left > 0) and ball landed LEFT (lat_err > 0), we UNDER-led!
        # Equivalent lead-time shortfall: dt_err = (lat_err_m) / v_left.
        lat_m = grade.lateral_error_cm / 100.0
        if abs(lat_m) > 0.025:
            dt_err = (lat_m / v_left)
            # Apply damped update primarily into feeder_launch_delay_sec (and modest scale trim).
            delay_step = max(-0.08, min(0.08, 0.72 * dt_err))
            self.model.feeder_launch_delay_sec = max(
                0.0,
                min(0.45, self.model.feeder_launch_delay_sec + delay_step),
            )
            # If delay hits bounds or residual persists, adjust sotm_lead_scale gently.
            if abs(dt_err) > 0.04 and self.sotm_shots_completed >= 2:
                self.model.sotm_lead_scale = max(
                    0.75,
                    min(1.35, self.model.sotm_lead_scale + max(-0.06, min(0.06, 0.18 * dt_err))),
                )

    def build_shot_table_points(self, target_type: int = TARGET_HIVE) -> list[dict]:
        anchors = self.model.hive_anchors if target_type == TARGET_HIVE else self.model.flower_anchors
        points = []
        for a in sorted(anchors, key=lambda x: x.nozzle_distance_m):
            rpm = self.recommend_rpm(a)
            nominal_v = min(12.0, max(1.0, 0.45 + (11.55 / 5600.0) * rpm))
            points.append(
                {
                    "distanceMeters": round(a.nozzle_distance_m, 4),
                    "targetRpm": round(rpm, 1),
                    "nominalVoltage": round(nominal_v, 3),
                    "makes": a.makes,
                    "attempts": a.attempts,
                    "converged": a.converged,
                }
            )
        return points
