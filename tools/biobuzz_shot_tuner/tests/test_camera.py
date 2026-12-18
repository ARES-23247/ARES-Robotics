import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from tools.biobuzz_shot_tuner.vision import LiveCameraVisionAdapter, load_homography

try:
    import cv2
    import numpy as np
except ImportError:
    cv2 = None


@unittest.skipUnless(cv2, "Live vision dependencies required")
class LiveVisionTest(unittest.TestCase):
    def test_transform_must_be_finite_invertible_and_defined_across_the_image(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "transform.json"
            for invalid in (None, [[1, 2]], np.zeros((3, 3)).tolist(),
                            [[1, 0, 0], [0, 1, 0], [1, 0, -1]],
                            [[1, 0, 0], [0, float("nan"), 0], [0, 0, 1]]):
                path.write_text(json.dumps(invalid), encoding="utf-8")
                with self.assertRaises(ValueError):
                    load_homography(path)
            path.write_text(json.dumps(np.eye(3).tolist()), encoding="utf-8")
            np.testing.assert_array_equal(load_homography(path), np.eye(3))

    def test_missing_camera_releases_both_captures(self):
        goal, overhead = Mock(), Mock()
        overhead.isOpened.return_value = False
        with tempfile.TemporaryDirectory() as folder, patch.object(
            cv2, "VideoCapture", side_effect=[goal, overhead]
        ):
            with self.assertRaises(RuntimeError):
                LiveCameraVisionAdapter(output_dir=Path(folder), overhead_homography=np.eye(3))
            goal.release.assert_called_once()
            overhead.release.assert_called_once()

    def test_no_frame_unconfigured_empty_and_mapped_scene_are_distinct(self):
        adapter = LiveCameraVisionAdapter.__new__(LiveCameraVisionAdapter)
        adapter._cv2, adapter._np = cv2, np
        adapter._overhead_cap = Mock()
        adapter.overhead_homography = None
        image = np.zeros((2160, 3840, 3), np.uint8)
        adapter._overhead_cap.read.return_value = (True, image)
        with self.assertRaises(RuntimeError):
            adapter.get_floor_balls()
        adapter.overhead_homography = np.diag([0.001, 0.001, 1.0])
        self.assertEqual(adapter.get_floor_balls(), [])
        cv2.circle(image, (1100, 900), 10, (0, 255, 255), -1)
        ball, = adapter.get_floor_balls()
        self.assertAlmostEqual(ball.x, 1.1, places=5)
        self.assertAlmostEqual(ball.y, 0.9, places=5)
        adapter._overhead_cap.read.return_value = (False, None)
        with self.assertRaises(RuntimeError):
            adapter.get_floor_balls()
