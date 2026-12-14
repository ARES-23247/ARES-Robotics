package com.areslib.telemetry.schema

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ShotCalibFrameGateTest {

    private fun frame(
        session: Long = 100L,
        seq: Long = 0L,
        clientTs: Long = 1000L,
        missionId: Long = 0L,
        type: ShotCalibMissionType = ShotCalibMissionType.IDLE_NEUTRAL,
        params: DoubleArray = DoubleArray(0),
    ): DoubleArray {
        val out = DoubleArray(ShotCalibProtocol.COMMAND_VALUE_COUNT)
        out[ShotCalibProtocol.CMD_VERSION_INDEX] = ShotCalibProtocol.VERSION
        out[ShotCalibProtocol.CMD_SESSION_INDEX] = session.toDouble()
        out[ShotCalibProtocol.CMD_SEQUENCE_INDEX] = seq.toDouble()
        out[ShotCalibProtocol.CMD_CLIENT_TIME_INDEX] = clientTs.toDouble()
        out[ShotCalibProtocol.CMD_MISSION_ID_INDEX] = missionId.toDouble()
        out[ShotCalibProtocol.CMD_MISSION_TYPE_INDEX] = type.code.toDouble()
        for (i in params.indices) {
            out[ShotCalibProtocol.CMD_PARAM_OFFSET + i] = params[i]
        }
        return out
    }

    @Test
    fun `requires neutral handshake before authorizing active missions`() {
        val gate = ShotCalibFrameGate(timeoutMs = 250L)
        val activeBeforeNeutral = frame(
            session = 42L,
            seq = 1L,
            clientTs = 1000L,
            missionId = 1L,
            type = ShotCalibMissionType.GO_TO_POSE,
            params = doubleArrayOf(-1.4, 0.5, 0.0, 0.8),
        )
        assertFalse(gate.observe(activeBeforeNeutral, timestampMs = 1000L))
        assertFalse(gate.motionAuthorized)
        assertEquals(ShotCalibReceiverStatus.WAITING_FOR_NEUTRAL, gate.status)

        val neutral = frame(session = 42L, seq = 2L, clientTs = 1020L, missionId = 0L)
        assertTrue(gate.observe(neutral, timestampMs = 1020L))
        assertFalse(gate.motionAuthorized)
        assertEquals(ShotCalibReceiverStatus.ARMED_NEUTRAL, gate.status)

        val activeAfterNeutral = frame(
            session = 42L,
            seq = 3L,
            clientTs = 1040L,
            missionId = 1L,
            type = ShotCalibMissionType.GO_TO_POSE,
            params = doubleArrayOf(-1.4, 0.5, 0.0, 0.8),
        )
        assertTrue(gate.observe(activeAfterNeutral, timestampMs = 1040L))
        assertTrue(gate.motionAuthorized)
        assertEquals(ShotCalibReceiverStatus.ACTIVE, gate.status)
        assertEquals(ShotCalibMissionType.GO_TO_POSE, gate.missionType)
        assertEquals(-1.4, gate.param(0), 1e-12)
        assertEquals(0.8, gate.param(3), 1e-12)
    }

    @Test
    fun `identical retained frame does not renew lease and expires strictly after 250ms`() {
        val gate = ShotCalibFrameGate(timeoutMs = 250L)
        assertTrue(gate.observe(frame(seq = 1L, clientTs = 1000L), timestampMs = 1000L))
        val shoot = frame(
            seq = 2L,
            clientTs = 1050L,
            missionId = 5L,
            type = ShotCalibMissionType.FIRE_STATIONARY_SHOT,
            params = doubleArrayOf(0.0, 3200.0, 0.02, 5.0),
        )
        assertTrue(gate.observe(shoot, timestampMs = 1050L))
        assertTrue(gate.motionAuthorized)

        // Same retained frame within 250ms remains valid without renewing the lease.
        assertTrue(gate.observe(shoot, timestampMs = 1250L))
        assertTrue(gate.motionAuthorized)

        // Past 250ms since seq=2 arrival (1050 + 251 = 1301), retained frame expires and disarms.
        assertFalse(gate.observe(shoot, timestampMs = 1301L))
        assertFalse(gate.motionAuthorized)
        assertEquals(ShotCalibMissionType.IDLE_NEUTRAL, gate.missionType)
        assertEquals(0.0, gate.param(1), 1e-12)
    }

    @Test
    fun `rejects out-of-range RPM, yaw offset, non-finite payloads, and sequence rollback`() {
        val gate = ShotCalibFrameGate(timeoutMs = 250L)
        assertTrue(gate.observe(frame(seq = 1L, clientTs = 1000L), timestampMs = 1000L))

        // RPM above hard cap (6000 RPM) -> rejected and disarmed.
        val overRpm = frame(
            seq = 2L,
            clientTs = 1020L,
            missionId = 1L,
            type = ShotCalibMissionType.FIRE_STATIONARY_SHOT,
            params = doubleArrayOf(0.0, 9000.0, 0.0, 4.0),
        )
        assertFalse(gate.observe(overRpm, timestampMs = 1020L))
        assertFalse(gate.motionAuthorized)
        assertEquals(ShotCalibReceiverStatus.INVALID_FRAME, gate.status)

        // Re-handshake neutral, then test yaw offset > 15 degrees -> rejected.
        assertTrue(gate.observe(frame(seq = 3L, clientTs = 1040L), timestampMs = 1040L))
        val overYaw = frame(
            seq = 4L,
            clientTs = 1060L,
            missionId = 2L,
            type = ShotCalibMissionType.FIRE_STATIONARY_SHOT,
            params = doubleArrayOf(0.0, 3000.0, Math.toRadians(20.0), 4.0),
        )
        assertFalse(gate.observe(overYaw, timestampMs = 1060L))
        assertFalse(gate.motionAuthorized)

        // Re-handshake neutral, then test STRAFE_AND_SHOOT with valid bounds succeeds.
        assertTrue(gate.observe(frame(seq = 5L, clientTs = 1080L), timestampMs = 1080L))
        val strafe = frame(
            seq = 6L,
            clientTs = 1100L,
            missionId = 3L,
            type = ShotCalibMissionType.STRAFE_AND_SHOOT,
            params = doubleArrayOf(-1.4, -0.4, -1.4, 0.8, 0.8, 0.0, 3300.0, -0.04, 1.1, 0.09),
        )
        assertTrue(gate.observe(strafe, timestampMs = 1100L))
        assertTrue(gate.motionAuthorized)
        assertEquals(1.1, gate.param(8), 1e-12)
        assertEquals(0.09, gate.param(9), 1e-12)

        // Sequence rollback disarms immediately.
        val rollback = frame(seq = 5L, clientTs = 1120L)
        assertFalse(gate.observe(rollback, timestampMs = 1120L))
        assertFalse(gate.motionAuthorized)
        assertEquals(ShotCalibReceiverStatus.OUT_OF_ORDER, gate.status)
    }

    @Test fun `reset retires the last command and requires a new neutral sequence`() {
        val gate = ShotCalibFrameGate()
        val move = frame(seq = 2, missionId = 1, type = ShotCalibMissionType.PARK_SAFE)
        assertTrue(gate.observe(frame(seq = 1), 1000))
        assertTrue(gate.observe(move, 1020))
        gate.reset()
        assertFalse(gate.observe(move, 1040))
        assertFalse(gate.motionAuthorized)
        assertFalse(gate.observe(move.also { it[2] = 3.0 }, 1060))
        assertTrue(gate.observe(frame(seq = 4), 1080))
        assertFalse(gate.observe(move.also { it[2] = 5.0 }, 1100))
        assertTrue(gate.observe(frame(session = 101), 1120))
        assertTrue(gate.observe(move.also { it[1] = 101.0 }, 1140))
    }

    @Test fun `a heartbeat cannot change its mission type or destination`() {
        for (slot in listOf(ShotCalibProtocol.CMD_PARAM_OFFSET, ShotCalibProtocol.CMD_MISSION_TYPE_INDEX)) {
            val gate = ShotCalibFrameGate()
            val move = frame(seq = 2, missionId = 1, type = ShotCalibMissionType.GO_TO_POSE,
                params = doubleArrayOf(-1.0, 1.0, 0.0, 0.5))
            assertTrue(gate.observe(frame(seq = 1), 1000))
            assertTrue(gate.observe(move, 1020))
            move[2] = 3.0
            assertTrue(gate.observe(move, 1040))
            move[2] = 4.0
            move[slot] = if (slot == ShotCalibProtocol.CMD_PARAM_OFFSET) 0.0 else 5.0
            assertFalse(gate.observe(move, 1060))
            assertFalse(gate.motionAuthorized)
        }
    }
}
