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
    ShotEvent,
    TARGET_HIVE,
    TrialRecord,
)
from .vision import LiveCameraVisionAdapter, SimVisionAdapter, VisionAdapter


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

    async def wait_neutral_handshake(self, timeout_sec: float = 8.0) -> None:
        self.nt4.set_mission(0, MissionType.IDLE_NEUTRAL, ())
        deadline = time.monotonic() + timeout_sec
        while time.monotonic() < deadline:
            st = self.nt4.latest_status
            if (
                st is not None
                and st.session_id == self.nt4.session_id
                and st.receiver_status == ReceiverStatus.ARMED_NEUTRAL
            ):
                return
            await asyncio.sleep(0.02)
        raise TimeoutError("Timed out waiting for robot ARMED_NEUTRAL handshake over NT4")

    async def run_mission(
        self,
        mission_type: MissionType,
        params: tuple[float, ...],
        timeout_sec: float = 15.0,
    ) -> tuple[MissionResult, Optional[ShotEvent]]:
        self._mission_id += 1
        mid = self._mission_id
        prev_shot_seq = self.nt4.latest_shot_event.shot_seq if self.nt4.latest_shot_event else 0
        self.nt4.set_mission(mid, mission_type, params)

        deadline = time.monotonic() + timeout_sec
        while time.monotonic() < deadline:
            st = self.nt4.latest_status
            if st is not None and st.completed_mission_id == mid and st.mission_result != MissionResult.NONE:
                shot = self.nt4.latest_shot_event
                emitted = shot if (shot is not None and shot.shot_seq > prev_shot_seq) else None
                if st.mission_result == MissionResult.ABORTED_LEASE:
                    await self.wait_neutral_handshake()
                return st.mission_result, emitted
            await asyncio.sleep(0.01)
        return MissionResult.TIMEOUT, None

    async def ensure_ball_available_and_reload(self) -> bool:
        """
        Attempts autonomous floor pickup via Overhead Cam + front Limelight 3A homing.
        If no floor balls remain, parks safely (`PARK_SAFE`), disarms, and triggers batch refill.
        """
        st = self.nt4.latest_status
        rx = st.pose_x if st else -1.35
        ry = st.pose_y if st else -1.05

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
        await self.run_mission(MissionType.PARK_SAFE, (-1.35, -1.10, 0.0), timeout_sec=10.0)
        self.nt4.set_mission(0, MissionType.IDLE_NEUTRAL, ())
        await asyncio.sleep(0.1)
        self._batch_dumps += 1
        if self.auto_dump_batches:
            print(f"[BATCH #{self._batch_dumps}] Parked safely & auto-dumping Hive batch...", flush=True)
            await self.nt4.send_sim_control(f"DUMP_BATCH_{self._batch_dumps}")
            await asyncio.sleep(0.15)
            return True
        print(
            f"[BATCH {self._batch_dumps}] Floor & hopper empty — robot parked safely. "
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
    ) -> Optional[tuple[ShotEvent, object]]:
        for _attempt in range(3):
            res_drive, _ = await self.run_mission(
                MissionType.GO_TO_POSE,
                (pose_x, pose_y, 0.0, 1.1),
                timeout_sec=10.0,
            )
            if res_drive != MissionResult.SUCCEEDED:
                return None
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
            return None
        return None

    async def execute_sotm_pass(self, spec: dict) -> Optional[tuple[ShotEvent, object]]:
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
            return None
        return None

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
            if outcome is None:
                break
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
            if outcome is None:
                print("[SOTM] mission returned None — exiting SOTM train", flush=True)
                break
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
            if outcome is not None:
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
            if outcome is not None:
                shot_evt, grade = outcome
                sotm_total += 1
                if grade.ball_entered_goal:
                    sotm_makes += 1
                self.trials.append(TrialRecord("sotm_verify", i, shot_evt, grade))

        # Park safely and disarm at end of session.
        await self.run_mission(MissionType.PARK_SAFE, (-1.35, -1.10, 0.0), timeout_sec=10.0)
        self.nt4.set_mission(0, MissionType.IDLE_NEUTRAL, ())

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
    await nt4.connect()
    vision: VisionAdapter = (
        SimVisionAdapter(nt4)
        if args.mode == "sim"
        else LiveCameraVisionAdapter(
            goal_cam_index=args.goal_cam,
            overhead_cam_index=args.overhead_cam,
            output_dir=Path(args.output) / "clips",
            offline=args.offline,
        )
    )
    optimizer = BiobuzzShotOptimizer(makes_to_lock=args.makes_to_lock, sotm_pairs=args.sotm_pairs)
    orchestrator = BiobuzzCalibOrchestrator(
        nt4=nt4,
        vision=vision,
        optimizer=optimizer,
        output_dir=Path(args.output),
        auto_dump_batches=(args.mode == "sim" or args.auto_dump),
        verify_stationary_shots=args.verify_stationary,
        verify_sotm_shots=args.verify_sotm,
    )
    try:
        return await orchestrator.run_full_calibration()
    finally:
        vision.close()
        await nt4.close()


def main() -> None:
    parser = argparse.ArgumentParser(description="FTC BIOBUZZ Autonomous Vision-Guided Shot Auto-Calibrator")
    parser.add_argument("--mode", choices=["sim", "live"], default="sim")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=5810)
    parser.add_argument("--goal-cam", type=int, default=0)
    parser.add_argument("--overhead-cam", type=int, default=1)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--auto-dump", action="store_true")
    parser.add_argument("--makes-to-lock", type=int, default=2)
    parser.add_argument("--sotm-pairs", type=int, default=4)
    parser.add_argument("--verify-stationary", type=int, default=8)
    parser.add_argument("--verify-sotm", type=int, default=8)
    parser.add_argument("--output", default="calib_session_out")
    args = parser.parse_args()
    result = asyncio.run(main_async(args))
    import json
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
