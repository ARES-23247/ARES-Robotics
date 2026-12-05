package org.firstinspires.ftc.teamcode.opmodes

import com.areslib.telemetry.ITelemetry
import com.areslib.util.RobotClock
import com.qualcomm.robotcore.hardware.DcMotor
import com.qualcomm.robotcore.hardware.DcMotorEx
import com.qualcomm.robotcore.hardware.DcMotorSimple
import com.qualcomm.robotcore.hardware.Gamepad
import com.qualcomm.robotcore.hardware.HardwareMap
import org.firstinspires.ftc.robotcore.external.Telemetry
import org.firstinspires.ftc.robotcore.external.navigation.CurrentUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doNothing
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.spy
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class ARESFlywheelTestOpModeTest {
    private class RecordingDashboardTelemetry : ITelemetry {
        val numbers = mutableMapOf<String, Double>()
        val booleans = mutableMapOf<String, Boolean>()
        val strings = mutableMapOf<String, String>()
        var flushCount = 0
        var closed = false

        override fun putNumber(key: String, value: Double) { numbers[key] = value }
        override fun putBoolean(key: String, value: Boolean) { booleans[key] = value }
        override fun putString(key: String, value: String) { strings[key] = value }
        override fun putDoubleArray(key: String, value: DoubleArray) {}
        override fun getNumber(key: String, defaultValue: Double): Double = numbers[key] ?: defaultValue
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = booleans[key] ?: defaultValue
        override fun getString(key: String, defaultValue: String): String = strings[key] ?: defaultValue
        override fun update() { flushCount++ }
        override fun close() { closed = true }
    }

    private data class OpModeFixture(
        val mode: ARESFlywheelTestOpMode,
        val front: DcMotorEx,
        val back: DcMotorEx,
        val dashboard: RecordingDashboardTelemetry,
    )

    @Before fun setFixedClock() = RobotClock.useMockTime(0L)
    @After fun restoreSystemClock() = RobotClock.useSystemTime()

    private fun fixture(): OpModeFixture {
        val dashboard = RecordingDashboardTelemetry()
        val mode = spy(ARESFlywheelTestOpMode()).apply {
            dashboardTelemetryFactory = { dashboard }
            hardwareMap = mock(HardwareMap::class.java)
            telemetry = mock(Telemetry::class.java)
            gamepad1 = Gamepad()
        }
        val front = mock(DcMotorEx::class.java)
        val back = mock(DcMotorEx::class.java)
        `when`(mode.hardwareMap.get(DcMotorEx::class.java, FlywheelTestConfig.FRONT_MOTOR_NAME)).thenReturn(front)
        `when`(mode.hardwareMap.get(DcMotorEx::class.java, FlywheelTestConfig.BACK_MOTOR_NAME)).thenReturn(back)
        `when`(front.getCurrent(CurrentUnit.AMPS)).thenReturn(2.4)
        `when`(back.getCurrent(CurrentUnit.AMPS)).thenReturn(2.6)
        doNothing().`when`(mode).waitForStart()
        doNothing().`when`(mode).sleep(FlywheelTestConfig.LOOP_SLEEP_MS)
        doReturn(false).`when`(mode).isStopRequested
        doReturn(false).`when`(mode).opModeIsActive()
        return OpModeFixture(mode, front, back, dashboard)
    }

    @Test fun `master follower link configures front forward and back reversed in closed loop float mode`() {
        val front = mock(DcMotorEx::class.java)
        val back = mock(DcMotorEx::class.java)
        val link = DualFlywheelMasterFollower(front, back)

        assertTrue(link.configure())
        assertTrue(link.configurationValid)

        verify(front).direction = DcMotorSimple.Direction.FORWARD
        verify(back).direction = DcMotorSimple.Direction.REVERSE
        verify(front).zeroPowerBehavior = DcMotor.ZeroPowerBehavior.FLOAT
        verify(back).zeroPowerBehavior = DcMotor.ZeroPowerBehavior.FLOAT
        verify(front).mode = DcMotor.RunMode.RUN_USING_ENCODER
        verify(back).mode = DcMotor.RunMode.RUN_USING_ENCODER

        link.setTargetRpm(3000.0)
        val expectedTicksPerSec = 3000.0 * FlywheelTestConfig.DEFAULT_TICKS_PER_REVOLUTION / 60.0
        verify(front).velocity = expectedTicksPerSec
        verify(back).velocity = expectedTicksPerSec
        assertEquals(3000.0, link.commandedRpm, 1e-6)
        assertEquals(expectedTicksPerSec, link.commandedTicksPerSec, 1e-6)
    }

    @Test fun `follower velocity write failure neutralizes front master immediately`() {
        val front = mock(DcMotorEx::class.java)
        val back = mock(DcMotorEx::class.java)
        val link = DualFlywheelMasterFollower(front, back)
        assertTrue(link.configure())

        val targetTicks = 4000.0 * FlywheelTestConfig.DEFAULT_TICKS_PER_REVOLUTION / 60.0
        val failure = IllegalStateException("follower bus error")
        doThrow(failure).`when`(back).velocity = targetTicks

        assertSame(failure, runCatching { link.setTargetRpm(4000.0) }.exceptionOrNull())
        verify(front).velocity = targetTicks
        val frontPowers = mockingDetails(front).invocations.filter { it.method.name == "setPower" }.map { it.arguments[0] }
        assertEquals(0.0, frontPowers.last())
    }

    @Test fun `refresh caches real speeds for both motors and checks individual readiness`() {
        val front = mock(DcMotorEx::class.java)
        val back = mock(DcMotorEx::class.java)
        val link = DualFlywheelMasterFollower(front, back, ticksPerRevolution = 28.0)
        assertTrue(link.configure())

        val frontTicks = 2480.0 * 28.0 / 60.0
        val backTicks = 2520.0 * 28.0 / 60.0
        `when`(front.velocity).thenReturn(frontTicks)
        `when`(back.velocity).thenReturn(backTicks)
        `when`(front.getCurrent(CurrentUnit.AMPS)).thenReturn(3.1)
        `when`(back.getCurrent(CurrentUnit.AMPS)).thenReturn(3.3)

        link.setTargetRpm(2500.0)
        link.refresh(nowMs = 0L)

        assertTrue(link.velocityValid)
        assertEquals(2480.0, link.frontSpeedRpm, 1e-6)
        assertEquals(2520.0, link.backSpeedRpm, 1e-6)
        assertEquals(2500.0, link.currentSpeedRpm, 1e-6)
        assertEquals(40.0, link.speedSpreadRpm, 1e-6)
        assertTrue(link.isAtSpeed())

        // If one motor lags outside tolerance, readiness must fail closed even if average is close.
        `when`(front.velocity).thenReturn(2700.0 * 28.0 / 60.0)
        `when`(back.velocity).thenReturn(2300.0 * 28.0 / 60.0)
        link.refresh(nowMs = 20L)
        assertEquals(2500.0, link.currentSpeedRpm, 1e-6)
        assertFalse(link.isAtSpeed(150.0))

        // Current polling is rate-limited to 100 ms so loop iterations avoid extra I2C reads.
        verify(front, times(1)).getCurrent(CurrentUnit.AMPS)
        verify(back, times(1)).getCurrent(CurrentUnit.AMPS)
        link.refresh(nowMs = 100L)
        verify(front, times(2)).getCurrent(CurrentUnit.AMPS)
        verify(back, times(2)).getCurrent(CurrentUnit.AMPS)
    }

    @Test fun `invalid encoder velocity or command fails closed`() {
        val front = mock(DcMotorEx::class.java)
        val back = mock(DcMotorEx::class.java)
        val link = DualFlywheelMasterFollower(front, back)
        assertTrue(link.configure())

        `when`(front.velocity).thenReturn(Double.NaN)
        `when`(back.velocity).thenReturn(1000.0)
        link.refresh(nowMs = 0L)
        assertFalse(link.velocityValid)
        assertEquals(0.0, link.currentSpeedRpm, 1e-6)
        assertFalse(link.isAtSpeed())

        link.setTargetRpm(Double.NaN)
        assertEquals(0.0, link.commandedRpm, 1e-6)
        link.setTargetRpm(-500.0)
        assertEquals(0.0, link.commandedRpm, 1e-6)
        verify(front, times(3)).power = 0.0
        verify(back, times(3)).power = 0.0
    }

    @Test fun `speed settings support presets fine and coarse steps edge detection and emergency stop`() {
        val settings = FlywheelSpeedSettings()
        assertFalse(settings.enabled)
        assertEquals(FlywheelSpeedPreset.MEDIUM, settings.selectedPreset)
        assertEquals(2500.0, settings.selectedRpm, 1e-6)

        // Press X to cycle MEDIUM -> HIGH (3500 RPM)
        settings.updateFromGamepad(a = false, b = false, x = true, dpadUp = false, dpadDown = false, leftBumper = false, rightBumper = false)
        assertEquals(FlywheelSpeedPreset.HIGH, settings.selectedPreset)
        assertEquals(3500.0, settings.selectedRpm, 1e-6)

        // Holding X does not cycle again
        settings.updateFromGamepad(a = false, b = false, x = true, dpadUp = false, dpadDown = false, leftBumper = false, rightBumper = false)
        assertEquals(FlywheelSpeedPreset.HIGH, settings.selectedPreset)

        // Fine step up +100 RPM -> CUSTOM 3600 RPM, and toggle ON with A
        settings.updateFromGamepad(a = true, b = false, x = false, dpadUp = true, dpadDown = false, leftBumper = false, rightBumper = false)
        assertNull(settings.selectedPreset)
        assertEquals("CUSTOM", settings.presetLabel)
        assertEquals(3600.0, settings.selectedRpm, 1e-6)
        assertTrue(settings.enabled)
        assertEquals(3600.0, settings.activeSetSpeedRpm, 1e-6)

        // Coarse step down -500 RPM -> 3100 RPM
        settings.updateFromGamepad(a = true, b = false, x = false, dpadUp = false, dpadDown = false, leftBumper = true, rightBumper = false)
        assertEquals(3100.0, settings.selectedRpm, 1e-6)
        assertTrue(settings.enabled)

        // B overrides A and stops immediately
        settings.updateFromGamepad(a = false, b = false, x = false, dpadUp = false, dpadDown = false, leftBumper = false, rightBumper = false)
        settings.updateFromGamepad(a = true, b = true, x = false, dpadUp = false, dpadDown = false, leftBumper = false, rightBumper = false)
        assertFalse(settings.enabled)
        assertEquals(0.0, settings.activeSetSpeedRpm, 1e-6)
    }

    @Test fun `opmode streams set speed and real speed to dashboard and neutralizes on stop`() {
        val (mode, front, back, dashboard) = fixture()
        val frontMeasuredRpm = 3480.0
        val backMeasuredRpm = 3520.0
        `when`(front.velocity).thenReturn(frontMeasuredRpm * 28.0 / 60.0)
        `when`(back.velocity).thenReturn(backMeasuredRpm * 28.0 / 60.0)

        var tick = 0
        var runningSnapshotSetSpeed = Double.NaN
        var runningSnapshotRealSpeed = Double.NaN
        var runningSnapshotFrontSpeed = Double.NaN
        var runningSnapshotBackSpeed = Double.NaN
        var runningSnapshotEnabled = false

        doAnswer {
            when (tick++) {
                0 -> {
                    RobotClock.useMockTime(0L)
                    // Select HIGH preset (3500 RPM) and turn flywheel ON
                    mode.gamepad1.x = true
                    mode.gamepad1.a = true
                    true
                }
                1 -> {
                    // Capture dashboard values published after tick 0 ran
                    runningSnapshotSetSpeed = dashboard.numbers[FlywheelTestConfig.Topics.SET_SPEED_RPM] ?: Double.NaN
                    runningSnapshotRealSpeed = dashboard.numbers[FlywheelTestConfig.Topics.CURRENT_SPEED_RPM] ?: Double.NaN
                    runningSnapshotFrontSpeed = dashboard.numbers[FlywheelTestConfig.Topics.FRONT_SPEED_RPM] ?: Double.NaN
                    runningSnapshotBackSpeed = dashboard.numbers[FlywheelTestConfig.Topics.BACK_SPEED_RPM] ?: Double.NaN
                    runningSnapshotEnabled = dashboard.booleans[FlywheelTestConfig.Topics.ENABLED] ?: false
                    RobotClock.useMockTime(100L)
                    mode.gamepad1.x = false
                    mode.gamepad1.a = false
                    true
                }
                else -> false
            }
        }.`when`(mode).opModeIsActive()

        mode.runOpMode()

        assertTrue(runningSnapshotEnabled)
        assertEquals(3500.0, runningSnapshotSetSpeed, 1e-6)
        assertEquals(3500.0, runningSnapshotRealSpeed, 1e-6)
        assertEquals(frontMeasuredRpm, runningSnapshotFrontSpeed, 1e-6)
        assertEquals(backMeasuredRpm, runningSnapshotBackSpeed, 1e-6)

        // All NT4 dashboard keys must be normalized without a leading slash
        assertTrue(dashboard.numbers.keys.none { it.startsWith("/") })
        assertTrue(dashboard.booleans.keys.none { it.startsWith("/") })
        assertTrue(dashboard.strings.keys.none { it.startsWith("/") })

        // Final shutdown publishes STOPPED and neutralizes both motors
        assertEquals("STOPPED", dashboard.strings[FlywheelTestConfig.Topics.STATUS])
        assertEquals(false, dashboard.booleans[FlywheelTestConfig.Topics.ENABLED])
        assertEquals(0.0, dashboard.numbers[FlywheelTestConfig.Topics.SET_SPEED_RPM] ?: Double.NaN, 1e-6)
        assertTrue(dashboard.closed)

        val frontPowers = mockingDetails(front).invocations.filter { it.method.name == "setPower" }.map { it.arguments[0] }
        val backPowers = mockingDetails(back).invocations.filter { it.method.name == "setPower" }.map { it.arguments[0] }
        assertEquals(0.0, frontPowers.last())
        assertEquals(0.0, backPowers.last())
    }

    @Test fun `missing back motor blocks active loop and still neutralizes front motor`() {
        val (mode, front, back, dashboard) = fixture()
        `when`(mode.hardwareMap.get(DcMotorEx::class.java, FlywheelTestConfig.BACK_MOTOR_NAME))
            .thenThrow(IllegalArgumentException("missing flywheelBack"))

        mode.runOpMode()

        verify(mode, never()).opModeIsActive()
        verify(front, times(1)).power = 0.0
        verify(back, never()).power = 0.0
        assertEquals("STOPPED", dashboard.strings[FlywheelTestConfig.Topics.STATUS])
        assertEquals(false, dashboard.booleans[FlywheelTestConfig.Topics.ENABLED])
    }
}
