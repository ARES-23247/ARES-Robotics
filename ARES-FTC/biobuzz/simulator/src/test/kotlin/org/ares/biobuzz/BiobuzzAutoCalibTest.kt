package org.ares.biobuzz

import com.areslib.telemetry.schema.ShotCalibMissionResult
import com.areslib.telemetry.schema.ShotCalibMissionType
import com.areslib.telemetry.schema.ShotCalibProtocol
import com.qualcomm.hardware.limelightvision.LLResult
import com.qualcomm.hardware.limelightvision.Limelight3A
import org.firstinspires.ftc.teamcode.calibration.BiobuzzAutoCalibController
import org.firstinspires.ftc.teamcode.calibration.BiobuzzCalibGeofence
import org.firstinspires.ftc.teamcode.calibration.CalibLoopInputs
import org.firstinspires.ftc.teamcode.vision.LimelightBallSensorIO
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BiobuzzAutoCalibTest {

    private fun cmd(
        session: Long,
        seq: Long,
        ts: Long,
        missionId: Long,
        type: ShotCalibMissionType,
        vararg params: Double,
    ): DoubleArray {
        val f = DoubleArray(ShotCalibProtocol.COMMAND_VALUE_COUNT)
        f[ShotCalibProtocol.CMD_VERSION_INDEX] = ShotCalibProtocol.VERSION
        f[ShotCalibProtocol.CMD_SESSION_INDEX] = session.toDouble()
        f[ShotCalibProtocol.CMD_SEQUENCE_INDEX] = seq.toDouble()
        f[ShotCalibProtocol.CMD_CLIENT_TIME_INDEX] = ts.toDouble()
        f[ShotCalibProtocol.CMD_MISSION_ID_INDEX] = missionId.toDouble()
        f[ShotCalibProtocol.CMD_MISSION_TYPE_INDEX] = type.code.toDouble()
        for (i in params.indices) f[ShotCalibProtocol.CMD_PARAM_OFFSET + i] = params[i]
        return f
    }

    @Test
    fun `lease expiry mid-strafe neutralizes all actuators within 250ms`() {
        val world = BiobuzzCalibSimWorld()
        world.setRobotPose(-1.30, -0.95, 0.0)
        var seq = 1L

        // Neutral handshake first.
        world.step(cmd(1L, seq++, world.nowMs, 0L, ShotCalibMissionType.IDLE_NEUTRAL))
        // Start a valid STRAFE_AND_SHOOT inside geofence.
        val strafe = cmd(
            1L, seq++, world.nowMs, 10L, ShotCalibMissionType.STRAFE_AND_SHOOT,
            -1.30, -0.95, -1.30, 0.95, 0.8, 0.0, 3500.0, 0.0, 1.0, 0.05,
        )
        // Keep refreshing for 10 ticks so robot spins up / accelerates.
        var lastOut = world.step(strafe)
        repeat(10) {
            val refresh = cmd(
                1L, seq++, world.nowMs, 10L, ShotCalibMissionType.STRAFE_AND_SHOOT,
                -1.30, -0.95, -1.30, 0.95, 0.8, 0.0, 3500.0, 0.0, 1.0, 0.05,
            )
            lastOut = world.step(refresh)
        }
        assertTrue(lastOut.flywheel1Voltage > 1.0, "Flywheel should be active during strafe mission")

        // Freeze command (simulate Python laptop process dying) -> must neutralize within 250ms (<= 14 ticks of 20ms).
        val staleFrame = cmd(
            1L, seq - 1, world.nowMs, 10L, ShotCalibMissionType.STRAFE_AND_SHOOT,
            -1.30, -0.95, -1.30, 0.95, 0.8, 0.0, 3500.0, 0.0, 1.0, 0.05,
        )
        repeat(14) {
            lastOut = world.step(staleFrame)
        }
        assertEquals(0.0, lastOut.cmdVxFieldMps, 1e-9)
        assertEquals(0.0, lastOut.cmdVyFieldMps, 1e-9)
        assertEquals(0.0, lastOut.cmdOmegaRadPerSec, 1e-9)
        assertEquals(0.0, lastOut.flywheel1Voltage, 1e-9)
        assertEquals(0.0, lastOut.flywheel2Voltage, 1e-9)
        assertEquals(0.0, lastOut.transferVoltage, 1e-9)
        assertEquals(0.0, lastOut.intakeVoltage, 1e-9)
        assertEquals(
            ShotCalibMissionResult.ABORTED_LEASE.code.toDouble(),
            lastOut.statusFrame[ShotCalibProtocol.STATUS_MISSION_RESULT_INDEX],
            1e-9,
        )
    }

    @Test
    fun `geofence rejects wall-breaching and Hive-colliding missions with zero motion`() {
        val geofence = BiobuzzCalibGeofence()
        assertFalse(geofence.isPointSafe(0.0, 0.0), "Center Hive footprint must be blocked")
        assertFalse(geofence.isPointSafe(-1.75, 0.0), "Outside perimeter wall margin must be blocked")
        assertFalse(geofence.isPointSafe(-1.50, 0.0), "Point inside wall boundary clamp margin must be rejected up front")
        assertTrue(geofence.isPointSafe(-1.46, -1.46), "Reachable corner inside boundary margin must be allowed")
        assertFalse(geofence.isSegmentSafe(-1.2, 0.0, 1.2, 0.0), "Segment cutting through Hive must be blocked")
        assertTrue(geofence.isSegmentSafe(-1.3, -1.0, -1.3, 1.0), "Clear Red-side strafe lane must be allowed")

        val world = BiobuzzCalibSimWorld()
        world.setRobotPose(-1.30, 0.0, 0.0)
        var seq = 1L
        world.step(cmd(2L, seq++, world.nowMs, 0L, ShotCalibMissionType.IDLE_NEUTRAL))
        val out = world.step(
            cmd(2L, seq++, world.nowMs, 1L, ShotCalibMissionType.GO_TO_POSE, 1.20, 0.0, 0.0, 1.0)
        )
        assertEquals(0.0, out.cmdVxFieldMps, 1e-9)
        assertEquals(0.0, out.cmdVyFieldMps, 1e-9)
        assertEquals(
            ShotCalibMissionResult.REJECTED_GEOFENCE.code.toDouble(),
            out.statusFrame[ShotCalibProtocol.STATUS_MISSION_RESULT_INDEX],
            1e-9,
        )
    }

    @Test
    fun `empty hopper reports NO_BALL cleanly and dual flywheel sync fault aborts safely`() {
        val world = BiobuzzCalibSimWorld(initialBatchSize = 0)
        world.setRobotPose(-1.40, -1.10, 0.0)
        var seq = 1L
        world.step(cmd(3L, seq++, world.nowMs, 0L, ShotCalibMissionType.IDLE_NEUTRAL))

        var result = ShotCalibMissionResult.NONE.code.toDouble()
        repeat(150) {
            val out = world.step(
                cmd(3L, seq++, world.nowMs, 2L, ShotCalibMissionType.FIRE_STATIONARY_SHOT, 0.0, 3600.0, 0.0, 6.0)
            )
            result = out.statusFrame[ShotCalibProtocol.STATUS_MISSION_RESULT_INDEX]
            if (result != ShotCalibMissionResult.NONE.code.toDouble()) return@repeat
        }
        assertEquals(ShotCalibMissionResult.NO_BALL.code.toDouble(), result, 1e-9)

        // Empty hopper during a fast 0.80 m/s short SOTM pass must also report NO_BALL (never TIMEOUT).
        world.setRobotPose(-1.40, -1.22, 0.0)
        var strafeResult = ShotCalibMissionResult.NONE.code.toDouble()
        repeat(250) {
            val out = world.step(
                cmd(
                    3L, seq++, world.nowMs, 99L, ShotCalibMissionType.STRAFE_AND_SHOOT,
                    -1.40, -1.22, -0.82, -1.46, 0.80, 0.0, 4550.0, 0.0, 1.0, 0.05,
                )
            )
            strafeResult = out.statusFrame[ShotCalibProtocol.STATUS_MISSION_RESULT_INDEX]
            if (out.statusFrame[ShotCalibProtocol.STATUS_COMPLETED_MISSION_ID_INDEX] == 99.0) return@repeat
        }
        assertEquals(ShotCalibMissionResult.NO_BALL.code.toDouble(), strafeResult, 1e-9)

        // Direct controller sync-fault test (motor 2 stalled at 0 RPM while motor 1 is at 3500 RPM).
        val ctrl = BiobuzzAutoCalibController()
        val inp = CalibLoopInputs().apply {
            nowMs = 1000L
            poseX = -1.40; poseY = -1.10; poseHeadingRad = 0.0
            flywheel1Rpm = 3500.0; flywheel2Rpm = 0.0
        }
        ctrl.update(cmd(4L, 1L, 1000L, 0L, ShotCalibMissionType.IDLE_NEUTRAL), inp)
        inp.nowMs = 1020L
        val faultOut = ctrl.update(
            cmd(4L, 2L, 1020L, 3L, ShotCalibMissionType.FIRE_STATIONARY_SHOT, 0.0, 3500.0, 0.0, 5.0),
            inp,
        )
        assertEquals(0.0, faultOut.flywheel1Voltage, 1e-9)
        assertEquals(0.0, faultOut.transferVoltage, 1e-9)
        assertEquals(
            ShotCalibMissionResult.FAULT_SYNC.code.toDouble(),
            faultOut.statusFrame[ShotCalibProtocol.STATUS_MISSION_RESULT_INDEX],
            1e-9,
        )
    }

    @Test
    fun `front Limelight 3A ball sensor negates tx to CCW-positive and rejects stale frames`() {
        val mockLl = Limelight3A()
        mockLl.simulatedResult = object : LLResult(controlHubTimestampMs = 2000L, ta = 4.2, tx = 12.0, ty = -8.0) {
            override fun isValid(): Boolean = true
        }
        val io = LimelightBallSensorIO(mockLl, pipelineIndex = 2)
        assertEquals(2, mockLl.activePipelineIndex)
        val r = io.read(nowMs = 2000L)
        assertTrue(r.isFresh(2000L))
        // Limelight +12 deg right == -12 deg CCW.
        assertEquals(-Math.toRadians(12.0), r.txRadians, 1e-9)
        assertEquals(4.2, r.areaPercent, 1e-9)
        assertFalse(r.isFresh(2500L), "Reading older than 200ms must be stale")
        io.close()
    }

    @Test
    fun `perturbed 3D plant detects directional short, long, left, right misses and makes`() {
        val world = BiobuzzCalibSimWorld(
            plant = PerturbedPlantConfig(speedNoiseStdFraction = 0.0, yawNoiseStdRad = 0.0),
        )
        val launchX = -1.40
        val launchY = -1.10
        val targetX = com.areslib.control.ballistics.BiobuzzBallisticSolver.activeHiveCellCenterX(0.0, 0)
        val targetY = com.areslib.control.ballistics.BiobuzzBallisticSolver.RED_HIVE_Y_METERS
        val nominalHeading = kotlin.math.atan2(targetY - launchY, targetX - launchX)

        val shortShot = world.simulate3DProjectile(
            1L, 1000L, 0, launchX, launchY, nominalHeading - world.plant.hiddenYawBiasRad,
            0.0, 0.0, 2600.0, 0.0, 1.0, 0.0, 1.5,
        )
        assertTrue(shortShot.outcome.contains("SHORT"), "Expected SHORT, got ${shortShot.outcome}")
        assertTrue(shortShot.radialErrorCm < -15.0)

        val longShot = world.simulate3DProjectile(
            2L, 1020L, 0, launchX, launchY, nominalHeading - world.plant.hiddenYawBiasRad,
            0.0, 0.0, 4800.0, 0.0, 1.0, 0.0, 1.5,
        )
        assertTrue(longShot.outcome.contains("LONG"), "Expected LONG, got ${longShot.outcome}")
        assertTrue(longShot.radialErrorCm > 15.0)

        val leftShot = world.simulate3DProjectile(
            3L, 1040L, 0, launchX, launchY, nominalHeading + Math.toRadians(10.0),
            0.0, 0.0, 4150.0, 0.0, 1.0, 0.0, 1.5,
        )
        assertTrue(leftShot.outcome.contains("LEFT"), "Expected LEFT, got ${leftShot.outcome}")
        assertTrue(leftShot.lateralErrorCm > 15.0)

        // With corrected yaw & calibrated RPM, ball enters Hive cleanly.
        val goodShot = world.simulate3DProjectile(
            4L, 1060L, 0, launchX, launchY, nominalHeading - world.plant.hiddenYawBiasRad,
            0.0, 0.0, 4300.0, 0.0, 1.0, 0.0, 1.5,
        )
        assertNotNull(goodShot)
        assertTrue(abs(goodShot.lateralErrorCm) < 5.0, "Corrected yaw should center laterally")
    }
}
