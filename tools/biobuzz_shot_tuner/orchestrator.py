"""Autonomous BIOBUZZ calibration orchestrator (sim-first & real-field modes)."""
from __future__ import annotations

import argparse
import asyncio
import math
import time
from pathlib import Path
from typing import Optional

from .exporter import export_calibration_session
from .nt4_client import AresNt4CalibClient
from .optimizer import BiobuzzShotOptimizer
from .protocol import (
    MissionResult,
    MissionType,
    ReceiverStatus,
    RobotStatus,
    ShotGrade,
    ShotEvent,
    TARGET_HIVE,
    TrialRecord,
)
from .vision import LiveCameraVisionAdapter, SimVisionAdapter, VisionAdapter, load_homography


class BiobuzzCalibOrchestrator:
    """Drives the full autonomous batch loop: neutral handshake -> shoot -> intake -> park/refill -> verify."""

    def __init__(
        self,
        nt4: AresNt4CalibClient,
        vision: VisionAdapter,
        optimizer: BiobuzzShotOptimizer,
        output_dir: Path,
        auto_dump_batches: bool = False,
        verify_stationary_shots: int = 8,
        verify_sotm_shots: int = 8,
    ) -> None:
        self.nt4 = nt4
        self.vision = vision
        self.optimizer = optimizer
        self.output_dir = output_dir
        self.auto_dump_batches = auto_dump_batches
        self.verify_stationary_shots = verify_stationary_shots
        self.verify_sotm_shots = verify_sotm_shots

        self._mission_id: int = 0
        self._batch_dumps: int = 0
        self.trials: list[TrialRecord] = []

    async def wait_neutral_handshake(self, timeout_sec: float = 8.0) -> RobotStatus:
        first_seq = await self.nt4.request_neutral()
        return await self._await_neutral(first_seq, timeout_sec)

    async def _await_neutral(self, first_seq: int, timeout_sec: float = 1.0) -> RobotStatus:
        deadline = time.monotonic() + timeout_sec
        while time.monotonic() < deadline:
            st = self.nt4.fresh_status
            if (st and st.session_id == self.nt4.session_id and st.last_sequence >= first_seq
                    and st.receiver_status == ReceiverStatus.ARMED_NEUTRAL
                    and st.fsm_state == MissionType.IDLE_NEUTRAL and st.active_mission_id == 0):
                return st
            await asyncio.sleep(0.01)
        raise TimeoutError("No fresh neutral acknowledgement from the robot")

    async def run_mission(
        self,
        mission_type: MissionType,
        params: tuple[float, ...],
        timeout_sec: float = 15.0,
    ) -> tuple[MissionResult, Optional[ShotEvent]]:
        if not math.isfinite(timeout_sec) or timeout_sec <= 0:
            raise ValueError("Mission timeout must be finite and positive")
        await self.wait_neutral_handshake(timeout_sec=1.0)
        self._mission_id += 1
        mid = self._mission_id
        session = self.nt4.session_id
        prev_shot_seq = self.nt4.latest_shot_event.shot_seq if self.nt4.latest_shot_event else 0
        deadline = time.monotonic() + timeout_sec
        first_seq = self.nt4.set_mission(mid, mission_type, params, deadline=deadline)
        try:
            while time.monotonic() < deadline:
                st = self.nt4.fresh_status
                if not st or st.session_id != session:
                    raise ConnectionError("Lost fresh calibration status. Batch stopped.")
                if st.last_sequence >= first_seq:
                    if st.receiver_status != ReceiverStatus.ACTIVE:
                        raise RuntimeError(f"Mission {mid} disarmed ({st.receiver_status.name})")
                    if (st.completed_mission_id == mid and st.mission_result != MissionResult.NONE
                            and st.active_mission_id == 0 and st.fsm_state == MissionType.IDLE_NEUTRAL):
                        result = st.mission_result
                        break
                    if st.active_mission_id != mid or st.fsm_state != mission_type:
                        raise RuntimeError("Unexpected mission acknowledgement")
                await asyncio.sleep(0.01)
            else:
                raise TimeoutError(f"Mission {mid} timed out. Batch stopped.")
        finally:
            neutral_seq = await self.nt4.request_neutral()
        stopped = await self._await_neutral(neutral_seq)
        if (stopped.session_id != session or stopped.completed_mission_id != mid
                or stopped.mission_result != result):
            raise RuntimeError("Mission result changed before neutral acknowledgement")
        expected_empty = (result == MissionResult.NO_BALL and mission_type in (
            MissionType.FIRE_STATIONARY_SHOT, MissionType.STRAFE_AND_SHOOT
        ))
        if result != MissionResult.SUCCEEDED and not expected_empty:
            raise RuntimeError(f"Mission {mid} failed ({result.name})")
        shot = self.nt4.latest_shot_event
        emitted = shot if shot is not None and shot.shot_seq > prev_shot_seq else None
        return result, emitted

    async def _park(self) -> None:
        session = self.nt4.session_id
        result, _ = await self.run_mission(MissionType.PARK_SAFE, (-1.35, -1.10, 0.0), timeout_sec=10.0)
        if result != MissionResult.SUCCEEDED:
            raise RuntimeError(f"Parking failed ({result.name}). Refill blocked.")
        stopped = await self.wait_neutral_handshake(timeout_sec=1.0)
        if (stopped.session_id != session or stopped.completed_mission_id != self._mission_id
                or stopped.mission_result != MissionResult.SUCCEEDED):
            raise RuntimeError("Lost park confirmation. Refill blocked.")

    async def ensure_ball_available_and_reload(self) -> bool:
        """
        Attempts autonomous floor pickup via Overhead Cam + front Limelight 3A homing.
        If no floor balls remain, parks safely (`PARK_SAFE`), disarms, and triggers batch refill.
        """
        st = await self.wait_neutral_handshake(timeout_sec=1.0)
        rx, ry = st.pose_x, st.pose_y

        balls = self.vision.get_floor_balls()
        if balls:
            # Pick up to 3 closest reachable balls so we amortize travel.
            balls_sorted = sorted(balls, key=lambda b: math.hypot(b.x - rx, b.y - ry))
            collected = 0
            for ball in balls_sorted[:3]:
                approach_heading = math.atan2(ball.y - ry, ball.x - rx)
                res, _ = await self.run_mission(
                    MissionType.INTAKE_BALL_AT,
                    (ball.x, ball.y, approach_heading, 6.0),
                    timeout_sec=8.0,
                )
                if res == MissionResult.SUCCEEDED:
                    collected += 1
                    st2 = self.nt4.latest_status
                    if st2:
                        rx, ry = st2.pose_x, st2.pose_y
            if collected > 0:
                return True

        # Floor + hopper both empty -> park safely & request Hive dump!
        await self._park()
        self._batch_dumps += 1
        if self.auto_dump_batches:
            print(f"[BATCH #{self._batch_dumps}] Park and neutral confirmed. Requesting simulated refill...", flush=True)
            await self.nt4.send_sim_control(f"DUMP_BATCH_{self._batch_dumps}")
            await asyncio.sleep(0.15)
            return True
        print(
            f"[BATCH {self._batch_dumps}] Floor & hopper empty — park and neutral acknowledged. "
            "Dump Hive/Flower back onto field and press Enter to resume..."
        )
        await asyncio.to_thread(input)
        return True

    async def execute_stationary_shot(
        self,
        pose_x: float,
        pose_y: float,
        target_type: int,
        target_rpm: float,
        yaw_offset_rad: float,
    ) -> tuple[ShotEvent, ShotGrade]:
        for _attempt in range(3):
            res_drive, _ = await self.run_mission(
                MissionType.GO_TO_POSE,
                (pose_x, pose_y, 0.0, 1.1),
                timeout_sec=10.0,
            )
            if res_drive != MissionResult.SUCCEEDED:
                raise RuntimeError(f"Drive failed ({res_drive.name})")
            res_shot, shot_evt = await self.run_mission(
                MissionType.FIRE_STATIONARY_SHOT,
                (float(target_type), target_rpm, yaw_offset_rad, 6.0),
                timeout_sec=8.0,
            )
            if res_shot == MissionResult.NO_BALL:
                await self.ensure_ball_available_and_reload()
                continue
            if res_shot == MissionResult.SUCCEEDED and shot_evt is not None:
                grade = await self.vision.wait_for_shot_grade(shot_evt, timeout_sec=4.0)
                if grade.outcome == "NO_BALL_SEEN":
                    await self.ensure_ball_available_and_reload()
                    continue
                return shot_evt, grade
            raise RuntimeError("No matching shot event. Batch stopped.")
        raise RuntimeError("Shot retries exhausted. Batch stopped.")

    async def execute_sotm_pass(self, spec: dict) -> tuple[ShotEvent, ShotGrade]:
        for _attempt in range(3):
            res, shot_evt = await self.run_mission(
                MissionType.STRAFE_AND_SHOOT,
                (
                    spec["start_x"],
                    spec["start_y"],
                    spec["end_x"],
                    spec["end_y"],
                    spec["strafe_speed_mps"],
                    float(spec["target_type"]),
                    spec["target_rpm"],
                    spec["yaw_offset_rad"],
                    spec["sotm_lead_scale"],
                    spec["feeder_delay_sec"],
                ),
                timeout_sec=14.0,
            )
            if res == MissionResult.NO_BALL:
                await self.ensure_ball_available_and_reload()
                continue
            if res == MissionResult.SUCCEEDED and shot_evt is not None:
                grade = await self.vision.wait_for_shot_grade(shot_evt, timeout_sec=4.0)
                if grade.outcome == "NO_BALL_SEEN":
                    await self.ensure_ball_available_and_reload()
                    continue
                return shot_evt, grade
            raise RuntimeError("No matching shot event. Batch stopped.")
        raise RuntimeError("Shot retries exhausted. Batch stopped.")

    async def run_full_calibration(self) -> dict:
        await self.wait_neutral_handshake()

        # --- Phase 1: Stationary Global Alignment + Distance Anchor Sweep ---
        while True:
            nxt = self.optimizer.next_stationary_anchor()
            if nxt is None:
                break
            idx, anchor = nxt
            rpm = self.optimizer.recommend_rpm(anchor)
            yaw = self.optimizer.model.camera_yaw_offset_rad
            outcome = await self.execute_stationary_shot(
                anchor.robot_x, anchor.robot_y, anchor.target_type, rpm, yaw
            )
            shot_evt, grade = outcome
            self.optimizer.update_stationary(anchor, shot_evt, grade)
            self.trials.append(TrialRecord("stationary_train", idx, shot_evt, grade))
            print(
                f"[STAT #{len(self.trials):02d}] a={idx} d={shot_evt.nozzle_dist_m:.2f}m "
                f"rpm={shot_evt.target_rpm:.0f} yaw={math.degrees(shot_evt.yaw_offset_rad):+.2f}deg "
                f"-> {grade.outcome} (rad={grade.radial_error_cm:+.1f}cm lat={grade.lateral_error_cm:+.1f}cm)",
                flush=True,
            )

        # --- Phase 2: Shoot-on-the-Move (SOTM) Symmetric Strafe Passes ---
        while not self.optimizer.is_sotm_done():
            spec = self.optimizer.next_sotm_pass()
            outcome = await self.execute_sotm_pass(spec)
            shot_evt, grade = outcome
            self.optimizer.update_sotm(shot_evt, grade)
            self.trials.append(TrialRecord("sotm_train", -1, shot_evt, grade, {"direction": spec["direction"]}))
            print(
                f"[SOTM #{len(self.trials):02d}] dir={spec['direction']:+d} v=({shot_evt.vx_mps:+.2f},{shot_evt.vy_mps:+.2f}) "
                f"del={shot_evt.feeder_delay_sec:.3f}s scale={shot_evt.sotm_lead_scale:.2f} "
                f"-> {grade.outcome} (rad={grade.radial_error_cm:+.1f}cm lat={grade.lateral_error_cm:+.1f}cm)",
                flush=True,
            )

        # --- Phase 3: Held-Out Verification (Stationary & SOTM Make Rates) ---
        stat_makes = 0
        stat_total = 0
        for i in range(self.verify_stationary_shots):
            anchor = self.optimizer.model.hive_anchors[i % len(self.optimizer.model.hive_anchors)]
            rpm = self.optimizer.recommend_rpm(anchor)
            yaw = self.optimizer.model.camera_yaw_offset_rad
            outcome = await self.execute_stationary_shot(anchor.robot_x, anchor.robot_y, TARGET_HIVE, rpm, yaw)
            shot_evt, grade = outcome
            stat_total += 1
            if grade.ball_entered_goal:
                stat_makes += 1
            self.trials.append(TrialRecord("stationary_verify", i, shot_evt, grade))

        sotm_makes = 0
        sotm_total = 0
        for i in range(self.verify_sotm_shots):
            spec = self.optimizer.next_sotm_pass()
            outcome = await self.execute_sotm_pass(spec)
            shot_evt, grade = outcome
            sotm_total += 1
            if grade.ball_entered_goal:
                sotm_makes += 1
            self.trials.append(TrialRecord("sotm_verify", i, shot_evt, grade))

        # Park safely and disarm at end of session.
        await self._park()

        metrics = {
            "stationaryTrainShots": sum(1 for t in self.trials if t.phase == "stationary_train"),
            "sotmTrainShots": sum(1 for t in self.trials if t.phase == "sotm_train"),
            "stationaryVerifyMakes": stat_makes,
            "stationaryVerifyTotal": stat_total,
            "stationaryVerifyRate": round(stat_makes / max(1, stat_total), 4),
            "sotmVerifyMakes": sotm_makes,
            "sotmVerifyTotal": sotm_total,
            "sotmVerifyRate": round(sotm_makes / max(1, sotm_total), 4),
            "batchDumps": self._batch_dumps,
            "cameraYawOffsetDeg": round(math.degrees(self.optimizer.model.camera_yaw_offset_rad), 3),
            "rpmScalePrior": round(self.optimizer.model.rpm_scale, 4),
            "sotmLeadScale": round(self.optimizer.model.sotm_lead_scale, 4),
            "feederLaunchDelaySeconds": round(self.optimizer.model.feeder_launch_delay_sec, 4),
        }
        exports = export_calibration_session(self.output_dir, self.optimizer, self.trials, metrics)
        metrics["exports"] = {k: str(v) for k, v in exports.items()}
        return metrics


async def main_async(args: argparse.Namespace) -> dict:
    nt4 = AresNt4CalibClient(host=args.host, port=args.port, heartbeat_hz=50.0)
    vision: VisionAdapter = (
        SimVisionAdapter(nt4)
        if args.mode == "sim"
        else LiveCameraVisionAdapter(
            goal_cam_index=args.goal_cam,
            overhead_cam_index=args.overhead_cam,
            output_dir=Path(args.output) / "clips",
            offline=args.offline,
            overhead_homography=load_homography(args.overhead_homography),
        )
    )
    try:
        optimizer = BiobuzzShotOptimizer(makes_to_lock=args.makes_to_lock, sotm_pairs=args.sotm_pairs)
        orchestrator = BiobuzzCalibOrchestrator(
            nt4=nt4,
            vision=vision,
            optimizer=optimizer,
            output_dir=Path(args.output),
            auto_dump_batches=args.mode == "sim",
            verify_stationary_shots=args.verify_stationary,
            verify_sotm_shots=args.verify_sotm,
        )
        await nt4.connect()
        return await orchestrator.run_full_calibration()
    finally:
        try:
            await nt4.close()
        finally:
            vision.close()


def main() -> None:
    parser = argparse.ArgumentParser(description="FTC BIOBUZZ Autonomous Vision-Guided Shot Auto-Calibrator")
    parser.add_argument("--mode", choices=["sim", "live"], default="sim")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=5810)
    parser.add_argument("--goal-cam", type=int, default=0)
    parser.add_argument("--overhead-cam", type=int, default=1)
    parser.add_argument("--overhead-homography", type=Path, help="Live 3x3 pixel-to-field matrix JSON (meters)")
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--auto-dump", action="store_true")
    parser.add_argument("--makes-to-lock", type=int, default=2)
    parser.add_argument("--sotm-pairs", type=int, default=4)
    parser.add_argument("--verify-stationary", type=int, default=8)
    parser.add_argument("--verify-sotm", type=int, default=8)
    parser.add_argument("--output", default="calib_session_out")
    args = parser.parse_args()
    if args.mode == "live" and not args.overhead_homography:
        parser.error("--overhead-homography is required in live mode")
    if args.mode == "live" and args.auto_dump:
        parser.error("--auto-dump is simulator only")
    result = asyncio.run(main_async(args))
    import json
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
