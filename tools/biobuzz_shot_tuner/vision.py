"""
Hybrid Vision & AI Shot Grading Layer:
  1. SimVisionAdapter: consumes `ARES/Calib/simObservation` from BiobuzzCalibSimServer for
     deterministic simulation-first closed-loop verification.
  2. LiveCameraVisionAdapter:
     - Camera 1 (Arducam B0495C AR0234 color global shutter): 60fps ring buffer, NT4-triggered
       shot clip slicing, local HSV ball-arc overlay renderer, Gemini Flash structured JSON
       multimodal grader (`google-genai`), and offline local-CV ROI fallback.
     - Camera 2 (Arducam B0497C 4K IMX678 STARVIS 2 overhead): 4-point field homography ->
       settled floor pollen ball centroids in ARES field (X, Y) meters.
"""
from __future__ import annotations

import asyncio
import collections
import json
import math
import os
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Optional, Protocol

from .nt4_client import AresNt4CalibClient
from .protocol import FloorBall, ShotEvent, ShotGrade

# Default UVC camera profiles matching Arducam B0495C (goal) & B0497C (overhead).
DEFAULT_GOAL_CAMERA_PROFILE = {
    "model": "Arducam B0495C (AR0234 Color Global Shutter)",
    "width": 1920,
    "height": 1200,
    "fps": 50,
    "manual_exposure": -7,
    "buffer_seconds": 3.0,
}

DEFAULT_OVERHEAD_CAMERA_PROFILE = {
    "model": "Arducam B0497C (4K IMX678 STARVIS 2)",
    "width": 3840,
    "height": 2160,
    "fps": 15,
    "autofocus": 0,
}

GEMINI_SHOT_GRADING_PROMPT = """You are grading an FTC BIOBUZZ robot shot into a Hive/Flower goal from a contact sheet of time-ordered frames with a blue->yellow->red tracked ball trail and green goal rim polygon.
Return ONLY a valid JSON object matching this exact schema:
{
  "outcome": "MAKE_CLEAN | MAKE_RIM | MISS_SHORT | MISS_LONG | MISS_LEFT | MISS_RIGHT | MISS_SHORT_LEFT | MISS_SHORT_RIGHT | MISS_LONG_LEFT | MISS_LONG_RIGHT | NO_BALL_SEEN | AMBIGUOUS",
  "radial_error_est_cm": <float, negative=short, positive=long, 0=center>,
  "lateral_error_est_cm": <float, positive=left from shooter view, negative=right, 0=center>,
  "confidence": <float 0.0..1.0>,
  "ball_entered_goal": <bool>,
  "notes": "<one short sentence>"
}
"""


class VisionAdapter(Protocol):
    async def wait_for_shot_grade(self, shot: ShotEvent, timeout_sec: float = 4.0) -> ShotGrade: ...
    def get_floor_balls(self) -> list[FloorBall]: ...
    def close(self) -> None: ...


class SimVisionAdapter:
    """Deterministic vision adapter reading ground-truth 3D plant grades & floor balls from NT4."""

    def __init__(self, nt4: AresNt4CalibClient) -> None:
        self.nt4 = nt4

    async def wait_for_shot_grade(self, shot: ShotEvent, timeout_sec: float = 4.0) -> ShotGrade:
        deadline = time.monotonic() + timeout_sec
        while time.monotonic() < deadline:
            obs = self.nt4.latest_sim_observation
            if obs and isinstance(obs.get("lastShot"), dict):
                ls = obs["lastShot"]
                if int(ls.get("shotSeq", 0)) == shot.shot_seq:
                    return ShotGrade(
                        outcome=str(ls.get("outcome", "AMBIGUOUS")),
                        ball_entered_goal=bool(ls.get("ballEnteredGoal", False)),
                        radial_error_cm=float(ls.get("radialErrorCm", 0.0)),
                        lateral_error_cm=float(ls.get("lateralErrorCm", 0.0)),
                        confidence=float(ls.get("confidence", 0.97)),
                        notes="3D aerodynamic-drag sim plant ground truth",
                        shot_seq=int(ls.get("shotSeq", shot.shot_seq)),
                    )
            await asyncio.sleep(0.02)
        return ShotGrade(
            outcome="NO_BALL_SEEN",
            ball_entered_goal=False,
            radial_error_cm=0.0,
            lateral_error_cm=0.0,
            confidence=0.0,
            notes="Timed out waiting for simulated shot impact",
            shot_seq=shot.shot_seq,
        )

    def get_floor_balls(self) -> list[FloorBall]:
        obs = self.nt4.latest_sim_observation
        if not obs or not isinstance(obs.get("floorBalls"), list):
            raise RuntimeError("Simulator floor observation unavailable")
        raw = obs.get("floorBalls") or []
        return [FloorBall(int(b["id"]), float(b["x"]), float(b["y"])) for b in raw]

    def close(self) -> None:
        pass


@dataclass
class GoalRoiCalibration:
    """Pixel polygon of the Hive/Flower opening in the tight Goal Camera frame."""

    goal_center_px: tuple[float, float]
    goal_radius_x_px: float
    goal_radius_y_px: float
    px_per_cm: float = 3.5
    # Unit direction of +range (further from robot) in image pixels.
    radial_axis_px: tuple[float, float] = (0.85, -0.52)
    lateral_axis_px: tuple[float, float] = (-0.52, -0.85)


def _validated_homography(matrix: Any) -> Any:
    import numpy as np

    h = np.asarray(matrix, dtype=np.float64)
    if h.shape != (3, 3) or not np.isfinite(h).all() or np.linalg.matrix_rank(h) != 3:
        raise ValueError("Expected a finite, nonsingular 3x3 overhead pixel-to-field matrix")
    # The projective denominator must keep one sign over the entire image.
    w, height = DEFAULT_OVERHEAD_CAMERA_PROFILE["width"], DEFAULT_OVERHEAD_CAMERA_PROFILE["height"]
    corners = np.array([[0, 0, 1], [w, 0, 1], [0, height, 1], [w, height, 1]])
    z = corners @ h[2]
    if not np.isfinite(z).all() or z.min() <= 0 <= z.max():
        raise ValueError("Overhead transform is undefined within the image")
    return h / h[2, 2]


def load_homography(path: Path) -> Any:
    if not path:
        raise ValueError("Live calibration requires an overhead homography")
    return _validated_homography(json.loads(path.read_text(encoding="utf-8")))


class LiveCameraVisionAdapter:
    """
    Production dual-USB-camera + Gemini Flash VLM + Offline Local-CV adapter.
    Requires `opencv-python` and `numpy` (and `google-genai` when `offline=False`).
    """

    def __init__(
        self,
        goal_cam_index: int = 0,
        overhead_cam_index: int = 1,
        output_dir: Path = Path("calib_clips"),
        goal_roi: Optional[GoalRoiCalibration] = None,
        overhead_homography: Optional[Any] = None,
        offline: bool = False,
        gemini_model: str = "gemini-2.5-flash",
    ) -> None:
        import cv2  # type: ignore
        import numpy as np  # type: ignore

        self._cv2 = cv2
        self._np = np
        self.output_dir = output_dir
        self.output_dir.mkdir(parents=True, exist_ok=True)
        self.goal_roi = goal_roi or GoalRoiCalibration((960.0, 420.0), 110.0, 65.0)
        self.overhead_homography = _validated_homography(overhead_homography)
        self.offline = offline
        self.gemini_model = gemini_model

        self._ring: collections.deque[tuple[float, Any]] = collections.deque(maxlen=180)
        self._ring_lock = threading.Lock()
        self._stop_evt = threading.Event()

        self._goal_cap = None
        self._overhead_cap = None
        self._capture_thread = None
        try:
            self._goal_cap = cv2.VideoCapture(goal_cam_index, cv2.CAP_DSHOW)
            self._goal_cap.set(cv2.CAP_PROP_FRAME_WIDTH, DEFAULT_GOAL_CAMERA_PROFILE["width"])
            self._goal_cap.set(cv2.CAP_PROP_FRAME_HEIGHT, DEFAULT_GOAL_CAMERA_PROFILE["height"])
            self._goal_cap.set(cv2.CAP_PROP_FPS, DEFAULT_GOAL_CAMERA_PROFILE["fps"])
            self._goal_cap.set(cv2.CAP_PROP_AUTO_EXPOSURE, 0.25)
            self._goal_cap.set(cv2.CAP_PROP_EXPOSURE, DEFAULT_GOAL_CAMERA_PROFILE["manual_exposure"])

            self._overhead_cap = cv2.VideoCapture(overhead_cam_index, cv2.CAP_DSHOW)
            self._overhead_cap.set(cv2.CAP_PROP_FRAME_WIDTH, DEFAULT_OVERHEAD_CAMERA_PROFILE["width"])
            self._overhead_cap.set(cv2.CAP_PROP_FRAME_HEIGHT, DEFAULT_OVERHEAD_CAMERA_PROFILE["height"])
            self._overhead_cap.set(cv2.CAP_PROP_AUTOFOCUS, 0)

            if not self._goal_cap.isOpened() or not self._overhead_cap.isOpened():
                raise RuntimeError("Both goal and overhead cameras must be available")
            for cap, profile in ((self._goal_cap, DEFAULT_GOAL_CAMERA_PROFILE),
                                 (self._overhead_cap, DEFAULT_OVERHEAD_CAMERA_PROFILE)):
                ok, frame = cap.read()
                if not ok or frame is None or frame.shape[:2] != (profile["height"], profile["width"]):
                    raise RuntimeError("Camera unavailable or frame size differs from the calibration profile")

            self._capture_thread = threading.Thread(target=self._goal_capture_loop, daemon=True)
            self._capture_thread.start()
        except BaseException:
            self.close()
            raise

    def _goal_capture_loop(self) -> None:
        while not self._stop_evt.is_set():
            ok, frame = self._goal_cap.read()
            if ok and frame is not None:
                with self._ring_lock:
                    self._ring.append((time.monotonic(), frame))
            else:
                time.sleep(0.005)

    async def wait_for_shot_grade(self, shot: ShotEvent, timeout_sec: float = 4.0) -> ShotGrade:
        fire_host_t = time.monotonic()
        # Wait for ball flight + bounce settling before slicing [fire - 0.2s, fire + 1.5s].
        await asyncio.sleep(min(1.5, max(0.5, timeout_sec * 0.4)))
        with self._ring_lock:
            clip = [
                (ts, f.copy())
                for ts, f in self._ring
                if (fire_host_t - 0.25) <= ts <= (fire_host_t + 1.55)
            ]
        if len(clip) < 4:
            raise RuntimeError("Insufficient goal camera frames to grade the shot")

        trail, sheet_path = self._render_annotated_contact_sheet(clip, shot.shot_seq)
        if not self.offline and os.environ.get("GEMINI_API_KEY"):
            try:
                grade = await asyncio.to_thread(self._grade_with_gemini, sheet_path, shot.shot_seq)
                if grade is not None:
                    return grade
            except Exception as exc:
                # Fall back cleanly to local CV if API call fails.
                fallback = self._grade_local_cv(trail, shot.shot_seq, str(sheet_path))
                return ShotGrade(
                    fallback.outcome,
                    fallback.ball_entered_goal,
                    fallback.radial_error_cm,
                    fallback.lateral_error_cm,
                    fallback.confidence,
                    f"Local-CV fallback (Gemini error: {exc})",
                    shot.shot_seq,
                    str(sheet_path),
                )
        return self._grade_local_cv(trail, shot.shot_seq, str(sheet_path))

    def _render_annotated_contact_sheet(
        self,
        clip: list[tuple[float, Any]],
        shot_seq: int,
    ) -> tuple[list[tuple[float, float]], Path]:
        cv2 = self._cv2
        np = self._np
        trail: list[tuple[float, float]] = []
        # Yellow pollen HSV mask (calibrated for FTC BIOBUZZ pollen).
        low_yellow = np.array([18, 100, 100], dtype=np.uint8)
        high_yellow = np.array([38, 255, 255], dtype=np.uint8)

        for _ts, frame in clip:
            hsv = cv2.cvtColor(frame, cv2.COLOR_BGR2HSV)
            mask = cv2.inRange(hsv, low_yellow, high_yellow)
            contours, _ = cv2.findContours(mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
            if contours:
                c = max(contours, key=cv2.contourArea)
                if cv2.contourArea(c) > 25.0:
                    m = cv2.moments(c)
                    if m["m00"] > 0:
                        trail.append((m["m10"] / m["m00"], m["m01"] / m["m00"]))

        # Sample 6 evenly spaced frames into a 3x2 contact sheet with arc trail + goal ellipse.
        indices = np.linspace(0, len(clip) - 1, 6, dtype=int)
        tiles = []
        gx, gy = int(self.goal_roi.goal_center_px[0]), int(self.goal_roi.goal_center_px[1])
        rx, ry = int(self.goal_roi.goal_radius_x_px), int(self.goal_roi.goal_radius_y_px)
        for idx in indices:
            img = clip[int(idx)][1].copy()
            cv2.ellipse(img, (gx, gy), (rx, ry), 0, 0, 360, (0, 255, 0), 3)
            for k, (px, py) in enumerate(trail):
                frac = k / max(1, len(trail) - 1)
                color = (int(255 * (1 - frac)), int(255 * (1 - abs(frac - 0.5) * 2)), int(255 * frac))
                cv2.circle(img, (int(px), int(py)), 6, color, -1)
            tiles.append(cv2.resize(img, (640, 400)))

        row1 = np.hstack(tiles[:3])
        row2 = np.hstack(tiles[3:6])
        sheet = np.vstack([row1, row2])
        sheet_path = self.output_dir / f"shot_{shot_seq:04d}_sheet.jpg"
        cv2.imwrite(str(sheet_path), sheet)
        return trail, sheet_path

    def _grade_with_gemini(self, sheet_path: Path, shot_seq: int) -> Optional[ShotGrade]:
        from google import genai  # type: ignore
        from google.genai import types  # type: ignore

        client = genai.Client()
        img_bytes = sheet_path.read_bytes()
        resp = client.models.generate_content(
            model=self.gemini_model,
            contents=[
                types.Part.from_bytes(data=img_bytes, mime_type="image/jpeg"),
                GEMINI_SHOT_GRADING_PROMPT,
            ],
            config=types.GenerateContentConfig(response_mime_type="application/json"),
        )
        data = json.loads(resp.text)
        return ShotGrade(
            outcome=str(data.get("outcome", "AMBIGUOUS")),
            ball_entered_goal=bool(data.get("ball_entered_goal", False)),
            radial_error_cm=float(data.get("radial_error_est_cm", 0.0)),
            lateral_error_cm=float(data.get("lateral_error_est_cm", 0.0)),
            confidence=float(data.get("confidence", 0.85)),
            notes=str(data.get("notes", "")),
            shot_seq=shot_seq,
            clip_path=str(sheet_path),
        )

    def _grade_local_cv(
        self,
        trail: list[tuple[float, float]],
        shot_seq: int,
        clip_path: str,
    ) -> ShotGrade:
        if len(trail) < 3:
            return ShotGrade("NO_BALL_SEEN", False, 0.0, 0.0, 0.2, "No yellow ball trail detected", shot_seq, clip_path)
        gx, gy = self.goal_roi.goal_center_px
        # Find closest descending point to goal ellipse plane.
        best_pt = min(trail, key=lambda p: math.hypot(p[0] - gx, p[1] - gy))
        dx = best_pt[0] - gx
        dy = best_pt[1] - gy
        norm_dist = math.hypot(dx / max(1.0, self.goal_roi.goal_radius_x_px), dy / max(1.0, self.goal_roi.goal_radius_y_px))
        rad_px = dx * self.goal_roi.radial_axis_px[0] + dy * self.goal_roi.radial_axis_px[1]
        lat_px = dx * self.goal_roi.lateral_axis_px[0] + dy * self.goal_roi.lateral_axis_px[1]
        rad_cm = rad_px / max(0.5, self.goal_roi.px_per_cm)
        lat_cm = lat_px / max(0.5, self.goal_roi.px_per_cm)
        if norm_dist <= 1.0:
            return ShotGrade("MAKE_CLEAN", True, rad_cm, lat_cm, 0.8, "Local-CV entry inside goal ROI", shot_seq, clip_path)
        tag = "MISS_SHORT" if rad_cm < -8.0 else ("MISS_LONG" if rad_cm > 8.0 else ("MISS_LEFT" if lat_cm > 0 else "MISS_RIGHT"))
        return ShotGrade(tag, False, rad_cm, lat_cm, 0.72, "Local-CV miss outside goal ROI", shot_seq, clip_path)

    def get_floor_balls(self) -> list[FloorBall]:
        ok, frame = self._overhead_cap.read()
        if not ok or frame is None or self.overhead_homography is None:
            raise RuntimeError("Overhead image or field calibration unavailable")
        profile = DEFAULT_OVERHEAD_CAMERA_PROFILE
        if frame.shape[:2] != (profile["height"], profile["width"]):
            raise RuntimeError("Overhead frame size no longer matches the calibration")
        cv2 = self._cv2
        np = self._np
        hsv = cv2.cvtColor(frame, cv2.COLOR_BGR2HSV)
        mask = cv2.inRange(hsv, np.array([18, 100, 100], np.uint8), np.array([38, 255, 255], np.uint8))
        contours, _ = cv2.findContours(mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        balls: list[FloorBall] = []
        bid = 1
        for c in contours:
            area = cv2.contourArea(c)
            if area < 40.0 or area > 4000.0:
                continue
            m = cv2.moments(c)
            if m["m00"] <= 0:
                continue
            pt = np.array([[[m["m10"] / m["m00"], m["m01"] / m["m00"]]]], dtype=np.float32)
            field_pt = cv2.perspectiveTransform(pt, self.overhead_homography)[0][0]
            fx, fy = float(field_pt[0]), float(field_pt[1])
            if not math.isfinite(fx) or not math.isfinite(fy):
                raise RuntimeError("Invalid floor coordinates from overhead transform")
            # Exclude central Hive and outer walls (keep only safely reachable floor balls).
            if abs(fx) <= 1.48 and abs(fy) <= 1.48 and not (abs(fx) < 0.75 and abs(fy) < 0.70):
                balls.append(FloorBall(bid, fx, fy))
                bid += 1
        return balls

    def close(self) -> None:
        self._stop_evt.set()
        if self._capture_thread is not None and self._capture_thread.is_alive():
            self._capture_thread.join(timeout=1.0)
        for cap in (self._goal_cap, self._overhead_cap):
            if cap is not None:
                cap.release()
