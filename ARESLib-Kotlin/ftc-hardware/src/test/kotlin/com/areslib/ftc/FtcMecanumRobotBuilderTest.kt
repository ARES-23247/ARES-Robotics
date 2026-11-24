package com.areslib.ftc

import com.areslib.ftc.drivetrain.FtcOdometrySource
import com.areslib.util.RobotClock
import com.qualcomm.hardware.rev.RevHubOrientationOnRobot
import com.qualcomm.robotcore.hardware.HardwareMap
import com.qualcomm.robotcore.hardware.DcMotorEx
import com.qualcomm.robotcore.hardware.IMU
import com.qualcomm.robotcore.hardware.VoltageSensor
import com.qualcomm.hardware.gobilda.GoBildaPinpointDriver
import com.qualcomm.hardware.limelightvision.Limelight3A
import org.firstinspires.ftc.robotcore.external.MockTelemetry
import org.firstinspires.ftc.robotcore.external.navigation.AngleUnit
import org.firstinspires.ftc.robotcore.external.navigation.AngularVelocity
import org.firstinspires.ftc.robotcore.external.navigation.YawPitchRollAngles
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FtcMecanumRobotBuilderTest {

    @Test
    fun `test ftcMecanumRobot builder with custom names`() {
        val fl = MockDcMotorEx()
        val fr = MockDcMotorEx()
        val rl = MockDcMotorEx()
        val rr = MockDcMotorEx()
        val pinpoint = GoBildaPinpointDriver()
        val limelight = Limelight3A()

        val hardwareMap = object : HardwareMap() {
            @Suppress("UNCHECKED_CAST")
            override fun <T> get(classOrType: Class<out T>, deviceName: String): T {
                return when (deviceName) {
                    "my_fl" -> fl as T
                    "my_fr" -> fr as T
                    "my_rl" -> rl as T
                    "my_rr" -> rr as T
                    "my_pinpoint" -> pinpoint as T
                    "my_limelight" -> limelight as T
                    else -> throw IllegalArgumentException("Unknown device name: $deviceName")
                }
            }

            @Suppress("UNCHECKED_CAST")
            override fun <T> getAll(classOrType: Class<out T>): List<T> {
                if (classOrType == VoltageSensor::class.java) {
                    val mockVoltageSensor = object : VoltageSensor {
                        override val voltage: Double = 12.5
                    }
                    return listOf(mockVoltageSensor as T)
                }
                return emptyList()
            }
        }

        val robot = ftcMecanumRobot(hardwareMap) {
            frontLeftMotorName = "my_fl"
            frontRightMotorName = "my_fr"
            rearLeftMotorName = "my_rl"
            rearRightMotorName = "my_rr"
            pinpointName = "my_pinpoint"
            limelightName = "my_limelight"
        }

        try {
            assertNotNull(robot)
            // Exercise the custom hardware names through one complete robot frame.
            robot.update()
        } finally {
            robot.close()
        }
        assertNotSame(robot, FtcBaseRobot.activeInstance)
    }

    @Test
    fun `fallback odometry survives over 100ms Pinpoint I2C stall without throwing non-finite encoder error`() {
        var nowMs = 10_000L
        RobotClock.useMockTime(nowMs)
        val fl = MockDcMotorEx()
        val fr = MockDcMotorEx()
        val rl = MockDcMotorEx()
        val rrDelegate = MockDcMotorEx()
        var stallOnNextRrRead = false
        val rr = object : DcMotorEx by rrDelegate {
            override val currentPosition: Int
                get() {
                    if (stallOnNextRrRead) {
                        stallOnNextRrRead = false
                        nowMs += 150L
                        RobotClock.useMockTime(nowMs)
                    }
                    return rrDelegate.currentPosition
                }
        }
        val pinpoint = GoBildaPinpointDriver()

        val hardwareMap = object : HardwareMap() {
            @Suppress("UNCHECKED_CAST")
            override fun <T> get(classOrType: Class<out T>, deviceName: String): T = when (deviceName) {
                "fl" -> fl as T
                "fr" -> fr as T
                "rl" -> rl as T
                "rr" -> rr as T
                "pinpoint" -> pinpoint as T
                else -> throw IllegalArgumentException("Unknown device name: $deviceName")
            }

            @Suppress("UNCHECKED_CAST")
            override fun <T> getAll(classOrType: Class<out T>): List<T> =
                if (classOrType == VoltageSensor::class.java) {
                    listOf(object : VoltageSensor { override val voltage: Double = 12.5 } as T)
                } else emptyList()
        }

        val robot = FtcMecanumRobot(
            hardwareMap = hardwareMap,
            pinpointName = "pinpoint",
            limelightName = null,
            imuName = null,
        )
        try {
            robot.update()
            nowMs += 20L
            RobotClock.useMockTime(nowMs)
            pinpoint.posX = Double.NaN
            stallOnNextRrRead = true
            robot.update()
            assertTrue(robot.store.state.drive.poseEstimator.estimatedPoseX.isFinite())
        } finally {
            robot.close()
            RobotClock.useSystemTime()
        }
    }

    @Test
    fun `brief pinpoint I2C glitch recovery preserves unbroken pinpoint heading without blind rebase`() {
        var nowMs = 20_000L
        RobotClock.useMockTime(nowMs)
        val fl = MockDcMotorEx()
        val fr = MockDcMotorEx()
        val rl = MockDcMotorEx()
        val rr = MockDcMotorEx()
        val pinpoint = GoBildaPinpointDriver()

        val hardwareMap = object : HardwareMap() {
            @Suppress("UNCHECKED_CAST")
            override fun <T> get(classOrType: Class<out T>, deviceName: String): T = when (deviceName) {
                "fl" -> fl as T
                "fr" -> fr as T
                "rl" -> rl as T
                "rr" -> rr as T
                "pinpoint" -> pinpoint as T
                else -> throw IllegalArgumentException("Unknown device name: $deviceName")
            }

            @Suppress("UNCHECKED_CAST")
            override fun <T> getAll(classOrType: Class<out T>): List<T> =
                if (classOrType == VoltageSensor::class.java) {
                    listOf(object : VoltageSensor { override val voltage: Double = 12.5 } as T)
                } else emptyList()
        }

        val robot = FtcMecanumRobot(
            hardwareMap = hardwareMap,
            pinpointName = "pinpoint",
            limelightName = null,
            imuName = null,
        )
        try {
            pinpoint.heading = 0.50
            robot.update()
            assertEquals(FtcOdometrySource.PINPOINT, robot.activeOdometrySource)

            // Simulate transient I2C glitch (NOT_READY all-zero placeholder) -> switches to DRIVETRAIN_FALLBACK
            nowMs += 20L
            RobotClock.useMockTime(nowMs)
            pinpoint.deviceStatusValue = GoBildaPinpointDriver.DeviceStatus.NOT_READY
            pinpoint.loopTimeMicros = 0
            pinpoint.heading = 0.0
            robot.update()
            assertEquals(FtcOdometrySource.DRIVETRAIN_FALLBACK, robot.activeOdometrySource)

            // Real robot rotated slightly (+0.08 rad ~4.6 deg) while Pinpoint was briefly unreadable;
            // Pinpoint never rebooted and returns READY with true gyro heading 0.58 rad (< 20 deg divergence).
            // FtcOdometrySourceArbiter requires 5 consecutive healthy samples before promoting back to PINPOINT.
            pinpoint.deviceStatusValue = GoBildaPinpointDriver.DeviceStatus.READY
            pinpoint.loopTimeMicros = 500
            pinpoint.heading = 0.58
            repeat(5) {
                nowMs += 20L
                RobotClock.useMockTime(nowMs)
                robot.update()
            }
            assertEquals(FtcOdometrySource.PINPOINT, robot.activeOdometrySource)
            assertEquals(
                0.58,
                robot.store.state.drive.poseEstimator.estimatedPoseHeading,
                1e-2,
                "Recovery from brief I2C glitch must keep Pinpoint's unbroken gyro heading instead of rebasing to stale fallback",
            )
        } finally {
            robot.close()
            RobotClock.useSystemTime()
        }
    }

    @Test
    fun `custom vertical IMU orientation passes through FtcMecanumRobot and telemetry publishes health banners`() {
        var nowMs = 30_000L
        RobotClock.useMockTime(nowMs)
        val fl = MockDcMotorEx()
        val fr = MockDcMotorEx()
        val rl = MockDcMotorEx()
        val rr = MockDcMotorEx()
        val pinpoint = GoBildaPinpointDriver()
        var capturedImuParams: IMU.Parameters? = null
        val imu = object : IMU {
            override fun initialize(parameters: IMU.Parameters): Boolean {
                capturedImuParams = parameters
                return true
            }
            override fun resetYaw() = Unit
            override fun getRobotYawPitchRollAngles(): YawPitchRollAngles =
                YawPitchRollAngles(AngleUnit.RADIANS, 0.0, 0.02, -0.01, 0L)
            override fun getRobotAngularVelocity(unit: AngleUnit): AngularVelocity =
                AngularVelocity(unit, 0f, 0f, 0f, 0L)
        }
        val telemetry = MockTelemetry()

        val hardwareMap = object : HardwareMap() {
            @Suppress("UNCHECKED_CAST")
            override fun <T> get(classOrType: Class<out T>, deviceName: String): T = when (deviceName) {
                "fl" -> fl as T
                "fr" -> fr as T
                "rl" -> rl as T
                "rr" -> rr as T
                "pinpoint" -> pinpoint as T
                "imu" -> imu as T
                else -> throw IllegalArgumentException("Unknown device name: $deviceName")
            }

            @Suppress("UNCHECKED_CAST")
            override fun <T> getAll(classOrType: Class<out T>): List<T> =
                if (classOrType == VoltageSensor::class.java) {
                    listOf(object : VoltageSensor { override val voltage: Double = 12.5 } as T)
                } else emptyList()
        }

        val robot = FtcMecanumRobot(
            hardwareMap = hardwareMap,
            localTelemetry = telemetry,
            pinpointName = "pinpoint",
            limelightName = null,
            imuName = "imu",
            imuLogoFacingDirection = RevHubOrientationOnRobot.LogoFacingDirection.RIGHT,
            imuUsbFacingDirection = RevHubOrientationOnRobot.UsbFacingDirection.UP,
        )
        try {
            // imuIO is lazily initialized on the first sensor read inside robot.update().
            robot.update()
            val orientation = capturedImuParams?.imuOrientationOnRobot as? RevHubOrientationOnRobot
            assertNotNull(orientation)
            assertEquals(RevHubOrientationOnRobot.LogoFacingDirection.RIGHT, orientation.logoFacingDirection)
            assertEquals(RevHubOrientationOnRobot.UsbFacingDirection.UP, orientation.usbFacingDirection)

            nowMs += 250L
            RobotClock.useMockTime(nowMs)
            robot.update()
            val dsText = robot.telemetryManager.customDriverStationText
            assertTrue(dsText.containsKey("Pinpoint I2C"), "Expected Pinpoint I2C banner in $dsText")
            assertTrue(dsText.containsKey("Hub IMU"), "Expected Hub IMU banner in $dsText")
            assertTrue(dsText["Motor Health"]?.startsWith("OK") == true, "Expected Motor Health OK banner in $dsText")
        } finally {
            robot.close()
            RobotClock.useSystemTime()
        }
    }

    @Test
    fun `motor drag monitor flags sustained high-current low-velocity motor and stays clean when balanced`() {
        val monitor = FtcMotorDragMonitor()
        // Balanced motors at 2.0 A / 1200 tps over 800 ms -> never flagged
        for (i in 0 until 40) {
            monitor.update(
                nowMs = 1_000L + i * 20L,
                flPower = 0.6, frPower = 0.6, rlPower = 0.6, rrPower = 0.6,
                flVel = 1200.0, frVel = 1190.0, rlVel = 1210.0, rrVel = 1200.0,
                flAmps = 2.0, frAmps = 2.1, rlAmps = 1.9, rrAmps = 2.0,
            )
        }
        assertNull(monitor.flaggedMotorName)
        assertTrue(monitor.formatStatus().startsWith("OK"))

        // Sustained binding on FR: 4.5 A vs 1.2 A peers and 350 tps vs 1400 tps peers for 700 ms
        for (i in 0 until 35) {
            monitor.update(
                nowMs = 2_000L + i * 20L,
                flPower = 0.7, frPower = 0.7, rlPower = 0.7, rrPower = 0.7,
                flVel = 1400.0, frVel = 350.0, rlVel = 1380.0, rrVel = 1410.0,
                flAmps = 1.2, frAmps = 4.5, rlAmps = 1.2, rrAmps = 1.3,
            )
        }
        assertEquals("fr", monitor.flaggedMotorName)
        assertTrue(monitor.formatStatus().contains("WARN: fr dragging"))
    }
}
