"""Loopback command/status packets with no camera, network or robot."""
import asyncio
import time
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, Mock, patch

from tools.biobuzz_shot_tuner.nt4_client import (
    AresNt4CalibClient, NT4_TYPE_DOUBLE_ARR, msgpack_pack, msgpack_unpack_stream,
)
from tools.biobuzz_shot_tuner.orchestrator import BiobuzzCalibOrchestrator
from tools.biobuzz_shot_tuner.protocol import (
    MissionResult, MissionType, ReceiverStatus, RobotStatus, STATUS_FRAME_TOPIC,
)


class Link:
    def __init__(self):
        self.client = AresNt4CalibClient()
        self.client._ws = self
        self.client._running = True
        self.client._topic_by_id[9] = STATUS_FRAME_TOPIC
        self.commands = []
        self.result = MissionResult.SUCCEEDED
        self.ack_neutral = True
        self.active = asyncio.Event()
        self.last_status = None
        self.completed = (0, 0)

    def receive(self, status):
        self.client._handle_binary(msgpack_pack([9, 0, NT4_TYPE_DOUBLE_ARR, status]))

    async def send(self, payload):
        frame = msgpack_unpack_stream(payload)[0][3]
        self.commands.append(frame)
        _, session, seq, _, mid, kind = frame[:6]
        if kind:
            self.active.set()
            if self.result is None:
                return
            self.completed = (mid, int(self.result))
        elif not self.ack_neutral:
            return
        code = ReceiverStatus.ACTIVE if kind else ReceiverStatus.ARMED_NEUTRAL
        self.last_status = [1, session, seq, int(code), 0, 0, *self.completed, -1.3, -1.0, 0, 12]
        self.receive(self.last_status)

    async def close(self):
        pass


class ControlTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.link = Link()
        self.client = self.link.client
        self.vision = Mock()
        self.vision.get_floor_balls.return_value = []
        self.runner = BiobuzzCalibOrchestrator(self.client, self.vision, Mock(), Path("."))
        self.addAsyncCleanup(self.client.close)

    def heartbeat(self):
        self.client.heartbeat_interval_sec = 0.005
        self.client._hb_task = asyncio.create_task(self.client._heartbeat_loop())

    def move(self, timeout=0.1):
        return self.runner.run_mission(MissionType.GO_TO_POSE, (-0.9, -1, 0, 0.5), timeout)

    async def test_timeout_neutralizes_next_packet_and_subsequent_heartbeat(self):
        self.link.result = None
        self.heartbeat()
        with self.assertRaises(TimeoutError):
            await self.move()
        self.assertTrue(self.link.active.is_set())
        await self.client._send_command_once()
        for frame in self.link.commands[-2:]:
            self.assertEqual(frame[4:], [0] * 12)

    async def test_task_cancellation_sends_neutral(self):
        self.link.result = None
        self.heartbeat()
        task = asyncio.create_task(self.move(1.0))
        await asyncio.wait_for(self.link.active.wait(), 1)
        task.cancel()
        with self.assertRaises(asyncio.CancelledError):
            await task
        self.assertEqual(self.link.commands[-1][4:], [0] * 12)

    async def test_heartbeat_drops_active_even_if_runner_is_delayed(self):
        await self.runner.wait_neutral_handshake()
        self.client.set_mission(1, MissionType.PARK_SAFE, (-1.3, -1, 0))
        self.client._ack_at -= 1
        await self.client._send_command_once()
        self.assertEqual(self.link.commands[-1][5], 0)

    async def test_duplicate_or_unsent_ack_cannot_refresh_status(self):
        await self.runner.wait_neutral_handshake()
        duplicate = self.link.last_status.copy()
        self.client._ack_at -= 1
        self.link.receive(duplicate)
        self.assertIsNone(self.client.fresh_status)
        duplicate[2] += 1
        self.link.receive(duplicate)
        self.assertIsNone(self.client.fresh_status)
        self.link.ack_neutral = False
        with self.assertRaises(TimeoutError):
            await self.runner.wait_neutral_handshake(0.025)

    async def test_cached_completion_and_foreign_session_cannot_complete_mission(self):
        await self.runner.wait_neutral_handshake()
        self.link.result = None
        self.heartbeat()
        task = asyncio.create_task(self.move())
        await asyncio.wait_for(self.link.active.wait(), 1)
        wrong = self.link.last_status.copy()
        wrong[1] = self.client.session_id - 1
        wrong[2:8] = [self.client._seq, 3, 0, 0, 1, 1]
        self.link.receive(wrong)
        old = wrong.copy()
        old[1] = self.client.session_id
        old[2] -= 1
        self.link.receive(old)
        with self.assertRaises(TimeoutError):
            await task
        self.assertEqual(self.link.commands[-1][5], 0)

    async def test_loss_of_feedback_aborts_before_mission_deadline(self):
        self.link.result = None
        self.heartbeat()
        task = asyncio.create_task(self.move(3))
        await asyncio.wait_for(self.link.active.wait(), 1)
        self.client._ack_at = time.monotonic() - 1
        with self.assertRaises((ConnectionError, RuntimeError)):
            await asyncio.wait_for(task, 0.5)
        self.assertEqual(self.link.commands[-1][5], 0)

    async def test_refill_requires_success_and_a_new_neutral_ack(self):
        self.runner.run_mission = AsyncMock(return_value=(MissionResult.REJECTED_GEOFENCE, None))
        with patch("builtins.input") as prompt:
            with self.assertRaises(RuntimeError):
                await self.runner.ensure_ball_available_and_reload()
            prompt.assert_not_called()
            self.assertEqual(self.runner._batch_dumps, 0)

        async def drop_neutral(*args, **kwargs):
            self.link.ack_neutral = False
            return MissionResult.SUCCEEDED, None

        self.runner.run_mission.side_effect = drop_neutral
        self.runner.auto_dump_batches = True
        self.client.send_sim_control = AsyncMock()
        with self.assertRaises(TimeoutError):
            await self.runner.ensure_ball_available_and_reload()
        self.client.send_sim_control.assert_not_awaited()
        self.assertEqual(self.runner._batch_dumps, 0)

    async def test_receiver_reset_after_park_blocks_refill_even_if_it_is_neutral(self):
        self.runner.run_mission = AsyncMock(return_value=(MissionResult.SUCCEEDED, None))
        with patch("builtins.input") as prompt, self.assertRaisesRegex(RuntimeError, "park confirmation"):
            await self.runner.ensure_ball_available_and_reload()
        prompt.assert_not_called()

    async def test_successful_park_acknowledges_neutral_before_refill(self):
        self.heartbeat()
        with patch("builtins.input") as prompt:
            self.assertTrue(await self.runner.ensure_ball_available_and_reload())
            prompt.assert_called_once()
        self.assertEqual(self.client.fresh_status.receiver_status, ReceiverStatus.ARMED_NEUTRAL)
        self.assertIn(MissionType.PARK_SAFE, [f[5] for f in self.link.commands])

    async def test_fault_status_aborts_batch_and_does_not_request_more_motion(self):
        self.link.result = MissionResult.CANCELLED
        self.heartbeat()
        with self.assertRaisesRegex(RuntimeError, "CANCELLED"):
            await self.move()
        self.assertEqual(self.link.commands[-1][5], 0)

    def test_status_must_match_wire_format(self):
        good = [1, 23, 2, 3, 0, 0, 1, 1, 0, 0, 0, 12]
        self.assertIsNotNone(RobotStatus.from_array(good))
        for index, value in ((0, 2), (1, 1.1), (2, -1), (7, 123), (9, float("nan"))):
            invalid = good.copy()
            invalid[index] = value
            self.assertIsNone(RobotStatus.from_array(invalid))
        self.assertIsNone(RobotStatus.from_array(good + [0]))
