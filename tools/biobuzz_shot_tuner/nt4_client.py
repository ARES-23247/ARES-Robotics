"""Pure-Python NT4 4.1 WebSocket + MessagePack client for ARES NT4Server (:5810)."""
from __future__ import annotations

import asyncio
import json
import secrets
import struct
import time
from typing import Any, Callable, Optional

import websockets

from .protocol import (
    BALL_SENSOR_TOPIC,
    COMMAND_FRAME_TOPIC,
    DEFAULT_LEASE_TIMEOUT_MS,
    ReceiverStatus,
    HOPPER_HEALTH_TOPIC,
    MissionType,
    RobotStatus,
    SHOT_EVENT_TOPIC,
    SIM_CONTROL_TOPIC,
    SIM_OBSERVATION_TOPIC,
    STATUS_FRAME_TOPIC,
    ShotEvent,
    build_command_frame,
)

# NT4 type IDs matching ARESLib NT4Server.kt
NT4_TYPE_BOOL = 0
NT4_TYPE_DOUBLE = 1
NT4_TYPE_INT = 2
NT4_TYPE_FLOAT = 3
NT4_TYPE_STRING = 4
NT4_TYPE_BOOL_ARR = 16
NT4_TYPE_DOUBLE_ARR = 17
NT4_TYPE_INT_ARR = 18
NT4_TYPE_FLOAT_ARR = 19
NT4_TYPE_STRING_ARR = 20


def msgpack_pack(value: Any) -> bytes:
    """Compact RFC-compliant MessagePack encoder covering all NT4 wire types."""
    if value is None:
        return b"\xc0"
    if isinstance(value, bool):
        return b"\xc3" if value else b"\xc2"
    if isinstance(value, int):
        if 0 <= value <= 0x7F:
            return bytes([value])
        if -32 <= value < 0:
            return struct.pack(">b", value)
        if 0 <= value <= 0xFF:
            return b"\xcc" + struct.pack(">B", value)
        if 0 <= value <= 0xFFFF:
            return b"\xcd" + struct.pack(">H", value)
        if 0 <= value <= 0xFFFFFFFF:
            return b"\xce" + struct.pack(">I", value)
        if 0 <= value <= 0xFFFFFFFFFFFFFFFF:
            return b"\xcf" + struct.pack(">Q", value)
        if -128 <= value <= 127:
            return b"\xd0" + struct.pack(">b", value)
        if -32768 <= value <= 32767:
            return b"\xd1" + struct.pack(">h", value)
        if -2147483648 <= value <= 2147483647:
            return b"\xd2" + struct.pack(">i", value)
        return b"\xd3" + struct.pack(">q", value)
    if isinstance(value, float):
        return b"\xcb" + struct.pack(">d", value)
    if isinstance(value, str):
        raw = value.encode("utf-8")
        n = len(raw)
        if n <= 31:
            return bytes([0xA0 | n]) + raw
        if n <= 0xFF:
            return b"\xd9" + struct.pack(">B", n) + raw
        if n <= 0xFFFF:
            return b"\xda" + struct.pack(">H", n) + raw
        return b"\xdb" + struct.pack(">I", n) + raw
    if isinstance(value, (list, tuple)):
        n = len(value)
        if n <= 15:
            header = bytes([0x90 | n])
        elif n <= 0xFFFF:
            header = b"\xdc" + struct.pack(">H", n)
        else:
            header = b"\xdd" + struct.pack(">I", n)
        return header + b"".join(msgpack_pack(item) for item in value)
    raise TypeError(f"Unsupported MessagePack type: {type(value)!r}")


def msgpack_unpack_stream(buf: bytes) -> list[Any]:
    """Decodes one or more consecutive MessagePack objects from a binary WebSocket frame."""
    out: list[Any] = []
    pos = 0
    end = len(buf)

    def read_one() -> Any:
        nonlocal pos
        if pos >= end:
            raise ValueError("Unexpected EOF in MessagePack stream")
        b = buf[pos]
        pos += 1
        if b <= 0x7F:
            return b
        if b >= 0xE0:
            return b - 256
        if 0x90 <= b <= 0x9F:
            return [read_one() for _ in range(b & 0x0F)]
        if 0xA0 <= b <= 0xBF:
            n = b & 0x1F
            s = buf[pos : pos + n].decode("utf-8")
            pos += n
            return s
        if b == 0xC0:
            return None
        if b == 0xC2:
            return False
        if b == 0xC3:
            return True
        if b == 0xCA:
            v = struct.unpack_from(">f", buf, pos)[0]
            pos += 4
            return float(v)
        if b == 0xCB:
            v = struct.unpack_from(">d", buf, pos)[0]
            pos += 8
            return float(v)
        if b == 0xCC:
            v = buf[pos]
            pos += 1
            return v
        if b == 0xCD:
            v = struct.unpack_from(">H", buf, pos)[0]
            pos += 2
            return v
        if b == 0xCE:
            v = struct.unpack_from(">I", buf, pos)[0]
            pos += 4
            return v
        if b == 0xCF:
            v = struct.unpack_from(">Q", buf, pos)[0]
            pos += 8
            return v
        if b == 0xD0:
            v = struct.unpack_from(">b", buf, pos)[0]
            pos += 1
            return v
        if b == 0xD1:
            v = struct.unpack_from(">h", buf, pos)[0]
            pos += 2
            return v
        if b == 0xD2:
            v = struct.unpack_from(">i", buf, pos)[0]
            pos += 4
            return v
        if b == 0xD3:
            v = struct.unpack_from(">q", buf, pos)[0]
            pos += 8
            return v
        if b == 0xD9:
            n = buf[pos]
            pos += 1
            s = buf[pos : pos + n].decode("utf-8")
            pos += n
            return s
        if b == 0xDA:
            n = struct.unpack_from(">H", buf, pos)[0]
            pos += 2
            s = buf[pos : pos + n].decode("utf-8")
            pos += n
            return s
        if b == 0xDB:
            n = struct.unpack_from(">I", buf, pos)[0]
            pos += 4
            s = buf[pos : pos + n].decode("utf-8")
            pos += n
            return s
        if b == 0xC4:
            n = buf[pos]
            pos += 1
            v = buf[pos : pos + n]
            pos += n
            return v
        if b == 0xC5:
            n = struct.unpack_from(">H", buf, pos)[0]
            pos += 2
            v = buf[pos : pos + n]
            pos += n
            return v
        if b == 0xC6:
            n = struct.unpack_from(">I", buf, pos)[0]
            pos += 4
            v = buf[pos : pos + n]
            pos += n
            return v
        if b == 0xDC:
            n = struct.unpack_from(">H", buf, pos)[0]
            pos += 2
            return [read_one() for _ in range(n)]
        if b == 0xDD:
            n = struct.unpack_from(">I", buf, pos)[0]
            pos += 4
            return [read_one() for _ in range(n)]
        raise ValueError(f"Unsupported MessagePack prefix byte: 0x{b:02x}")

    while pos < end:
        out.append(read_one())
    return out


class AresNt4CalibClient:
    """Asyncio NT4 4.1 client maintaining a 20 Hz leased calibration heartbeat."""

    def __init__(self, host: str = "127.0.0.1", port: int = 5810, heartbeat_hz: float = 20.0) -> None:
        self.host = host
        self.port = port
        self.heartbeat_interval_sec = 1.0 / heartbeat_hz
        self._ws: Any = None
        self._recv_task: Optional[asyncio.Task] = None
        self._hb_task: Optional[asyncio.Task] = None
        self._topic_by_id: dict[int, str] = {}
        self._values: dict[str, Any] = {}

        self.session_id = secrets.randbelow(2**53 - 1) + 1
        self._sent_at: dict[int, float] = {}
        self._ack_at = float("-inf")
        self._mission_deadline = float("inf")
        self._seq: int = 0
        self._active_mission_id: int = 0
        self._active_mission_type: MissionType = MissionType.IDLE_NEUTRAL
        self._active_params: tuple[float, ...] = ()
        self._cmd_pubuid: int = 1
        self._ctrl_pubuid: int = 2
        self._running: bool = False

        self.latest_status: Optional[RobotStatus] = None
        self.latest_shot_event: Optional[ShotEvent] = None
        self.latest_sim_observation: Optional[dict] = None
        self._on_shot_callbacks: list[Callable[[ShotEvent], None]] = []

    def on_shot_event(self, cb: Callable[[ShotEvent], None]) -> None:
        self._on_shot_callbacks.append(cb)

    @property
    def fresh_status(self) -> Optional[RobotStatus]:
        # Use the time the acknowledged command was sent. Delayed or duplicate
        # telemetry cannot make the round trip look younger than it is.
        status = self.latest_status
        if (self._running and status and status.session_id == self.session_id
                and 0 <= time.monotonic() - self._ack_at < DEFAULT_LEASE_TIMEOUT_MS / 1000):
            return status
        return None

    async def connect(self) -> None:
        if self._ws is not None:
            raise RuntimeError("Already connected")
        self.session_id = secrets.randbelow(2**53 - 1) + 1
        self._seq = 0
        self._sent_at.clear()
        self._topic_by_id.clear()
        self._values.clear()
        self.latest_status = None
        self.latest_shot_event = None
        self.latest_sim_observation = None
        self._ack_at = float("-inf")
        self.set_mission(0, MissionType.IDLE_NEUTRAL)
        uri = f"ws://{self.host}:{self.port}/nt/biobuzz-shot-tuner"
        self._ws = await websockets.connect(
            uri,
            subprotocols=["v4.1.networktables.first.wpi.edu"],
            max_size=4 * 1024 * 1024,
            proxy=None,
        )
        self._running = True
        init_msgs = [
            {
                "method": "publish",
                "params": {
                    "name": COMMAND_FRAME_TOPIC,
                    "pubuid": self._cmd_pubuid,
                    "type": "double[]",
                    "properties": {},
                },
            },
            {
                "method": "publish",
                "params": {
                    "name": SIM_CONTROL_TOPIC,
                    "pubuid": self._ctrl_pubuid,
                    "type": "string",
                    "properties": {},
                },
            },
            {
                "method": "subscribe",
                "params": {
                    "topics": ["ARES/Calib/"],
                    "subuid": 1,
                    "options": {"prefix": True, "periodic": 0.02},
                },
            },
        ]
        await self._ws.send(json.dumps(init_msgs))
        self._recv_task = asyncio.create_task(self._recv_loop())
        self._hb_task = asyncio.create_task(self._heartbeat_loop())

    async def close(self) -> None:
        self._running = False
        # Publish one final explicit IDLE_NEUTRAL before closing cleanly.
        self.set_mission(0, MissionType.IDLE_NEUTRAL, ())
        if self._ws is not None:
            try:
                await self.request_neutral()
            except Exception:
                pass
        tasks = [task for task in (self._hb_task, self._recv_task) if task is not None]
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        self._hb_task = self._recv_task = None
        if self._ws is not None:
            await self._ws.close()
            self._ws = None

    def set_mission(
        self,
        mission_id: int,
        mission_type: MissionType,
        params: tuple[float, ...] = (),
        *,
        deadline: float = float("inf"),
    ) -> int:
        """Select the next heartbeat and return the first possible acknowledgement."""
        self._mission_deadline = deadline
        self._active_mission_id = mission_id
        self._active_mission_type = mission_type
        self._active_params = params
        return self._seq + 1

    async def request_neutral(self) -> int:
        first_seq = self.set_mission(0, MissionType.IDLE_NEUTRAL)
        if self._ws is not None:
            # Do not wait for the next periodic tick, including on task cancellation.
            await asyncio.wait_for(self._send_command_once(), DEFAULT_LEASE_TIMEOUT_MS / 1000)
        return first_seq

    async def send_sim_control(self, token: str) -> None:
        if self._ws is None:
            return
        payload = msgpack_pack([self._ctrl_pubuid, 0, NT4_TYPE_STRING, token])
        await self._ws.send(payload)

    async def _send_command_once(self) -> None:
        if self._ws is None:
            return
        now = time.monotonic()
        if self._active_mission_type != MissionType.IDLE_NEUTRAL and (
            self.fresh_status is None or now >= self._mission_deadline
        ):
            self.set_mission(0, MissionType.IDLE_NEUTRAL)
        self._seq += 1
        self._sent_at[self._seq] = now
        self._sent_at.pop(self._seq - 64, None)
        now_ms = int(now * 1000)
        frame = build_command_frame(
            session_id=self.session_id,
            sequence=self._seq,
            client_time_ms=now_ms,
            mission_id=self._active_mission_id,
            mission_type=self._active_mission_type,
            params=self._active_params,
        )
        # timestampUs = 0 uses server receivedAtUs in ARES NT4Server (avoids clock-skew drops).
        payload = msgpack_pack([self._cmd_pubuid, 0, NT4_TYPE_DOUBLE_ARR, frame])
        await self._ws.send(payload)

    async def _heartbeat_loop(self) -> None:
        while self._running:
            try:
                await self._send_command_once()
            except Exception:
                self.set_mission(0, MissionType.IDLE_NEUTRAL)
                self._running = False
                break
            await asyncio.sleep(self.heartbeat_interval_sec)

    async def _recv_loop(self) -> None:
        assert self._ws is not None
        try:
            async for message in self._ws:
                if isinstance(message, str):
                    self._handle_text(message)
                elif isinstance(message, (bytes, bytearray)):
                    self._handle_binary(bytes(message))
        except websockets.ConnectionClosed:
            pass
        finally:
            self.set_mission(0, MissionType.IDLE_NEUTRAL)
            self._running = False

    def _handle_text(self, text: str) -> None:
        try:
            items = json.loads(text)
        except json.JSONDecodeError:
            return
        if not isinstance(items, list):
            return
        for msg in items:
            if not isinstance(msg, dict):
                continue
            if msg.get("method") == "announce":
                params = msg.get("params", {})
                tid = params.get("id")
                name = str(params.get("name", "")).lstrip("/")
                if isinstance(tid, int) and name:
                    self._topic_by_id[tid] = name

    def _handle_binary(self, data: bytes) -> None:
        for item in msgpack_unpack_stream(data):
            if not isinstance(item, list) or len(item) != 4:
                continue
            tid, _ts, _dtype, val = item
            if not isinstance(tid, int) or tid < 0:
                continue
            topic = self._topic_by_id.get(tid)
            if not topic:
                continue
            self._values[topic] = val
            if topic == STATUS_FRAME_TOPIC and isinstance(val, list):
                parsed = RobotStatus.from_array([float(x) for x in val])
                if not parsed or parsed.session_id != self.session_id:
                    continue
                sent = self._sent_at.get(parsed.last_sequence)
                if sent is None:
                    continue
                if self.latest_status and parsed.last_sequence <= self.latest_status.last_sequence:
                    # A receiver can expire the last accepted sequence without advancing it.
                    if (parsed.last_sequence == self.latest_status.last_sequence
                            and parsed.receiver_status not in (ReceiverStatus.ACTIVE, ReceiverStatus.ARMED_NEUTRAL)):
                        self.set_mission(0, MissionType.IDLE_NEUTRAL)
                        self._ack_at = float("-inf")
                    continue
                self.latest_status = parsed
                self._ack_at = sent
            elif topic == SHOT_EVENT_TOPIC and isinstance(val, list):
                parsed_shot = ShotEvent.from_array([float(x) for x in val])
                if parsed_shot is not None:
                    prev_seq = self.latest_shot_event.shot_seq if self.latest_shot_event else 0
                    if parsed_shot.shot_seq > prev_seq:
                        self.latest_shot_event = parsed_shot
                        for cb in self._on_shot_callbacks:
                            cb(parsed_shot)
            elif topic == SIM_OBSERVATION_TOPIC and isinstance(val, str):
                try:
                    self.latest_sim_observation = json.loads(val)
                except json.JSONDecodeError:
                    pass
            elif topic in (BALL_SENSOR_TOPIC, HOPPER_HEALTH_TOPIC):
                pass
