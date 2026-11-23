package com.areslib.ftc

import com.areslib.util.RobotClock
import com.qualcomm.robotcore.hardware.HardwareMap
import com.qualcomm.robotcore.hardware.DcMotorEx
import com.qualcomm.robotcore.hardware.VoltageSensor
import com.qualcomm.hardware.gobilda.GoBildaPinpointDriver
import com.qualcomm.hardware.limelightvision.Limelight3A
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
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
}
