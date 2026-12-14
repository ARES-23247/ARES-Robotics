package com.areslib.ftc

import com.areslib.Store
import com.areslib.ftc.drivetrain.MecanumHardwareIO
import com.areslib.hardware.HardwareRegistry
import com.areslib.hardware.sensor.ImuInputs
import com.areslib.math.geometry.Pose2d
import com.areslib.math.geometry.Rotation2d
import com.areslib.util.RobotClock
import com.qualcomm.robotcore.hardware.DcMotorEx
import com.qualcomm.robotcore.hardware.HardwareMap
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class FtcMecanumFallbackCoordinatorTest {
    private class Encoder : DcMotorEx by MockDcMotorEx() {
        var ticks = 0
        override val currentPosition get() = ticks
    }

    @Test fun `stationary dropout and reacquisition preserve Redux heading with nonzero raw yaw`() {
        withFallback { sample ->
            for ((i, raw) in listOf(0.5, null, null, 0.5).withIndex()) {
                assertEquals(0.0, sample(1000L + i * 20, 0, raw), 1e-9)
            }
        }
    }

    @Test fun `wheel deltas bridge both transitions without replaying valid IMU motion`() {
        withFallback(1.0) { sample ->
            assertEquals(1.0, sample(1000, 0, 0.5), 1e-9)
            assertEquals(1.1, sample(1020, 50, 0.6), 1e-9)
            // +50 ticks per side with opposite signs, 1000 ticks per meter, radius 0.5 m.
            assertEquals(1.2, sample(1040, 100, null), 1e-9)
            assertEquals(1.3, sample(1060, 150, -2.0), 1e-9)
            assertEquals(1.4, sample(1080, 200, -1.9), 1e-9)
        }
    }

    private fun withFallback(start: Double = 0.0, run: ((Long, Int, Double?) -> Double) -> Unit) {
        val motors = List(4) { Encoder() }
        val map = object : HardwareMap() {
            @Suppress("UNCHECKED_CAST")
            override fun <T> get(classOrType: Class<out T>, deviceName: String): T =
                motors[listOf("fl", "fr", "rl", "rr").indexOf(deviceName)] as T
            override fun <T> getAll(classOrType: Class<out T>): List<T> = emptyList()
        }
        RobotClock.useMockTime(1000)
        try {
            MecanumHardwareIO(map, HardwareRegistry()).use { io ->
                val coordinator = FtcMecanumFallbackCoordinator(io, 0.5, 0.5, 1000.0)
                val imu = ImuInputs(headingRadians = 0.5, timestampMs = 1000)
                val pose = Pose2d(0.0, 0.0, Rotation2d(start))
                val store = Store()
                coordinator.prepare(pose, imu)
                run { time, turnTicks, raw ->
                    RobotClock.useMockTime(time)
                    motors.forEachIndexed { index, motor -> motor.ticks = if (index % 2 == 0) -turnTicks else turnTicks }
                    io.refresh()
                    imu.timestampMs = if (raw == null) 0 else time
                    if (raw != null) imu.headingRadians = raw
                    val update = coordinator.getPoseUpdate(time, pose, 1000.0, imu)
                    update.imuMeasurementsValid = raw != null
                    update.applyControlHubGyroCorrection = raw != null
                    store.dispatch(update)
                    if (start == 0.0) store.state.drive.poseEstimator.estimatedPoseHeading else update.headingRadians
                }
            }
        } finally {
            RobotClock.useSystemTime()
        }
    }
}
