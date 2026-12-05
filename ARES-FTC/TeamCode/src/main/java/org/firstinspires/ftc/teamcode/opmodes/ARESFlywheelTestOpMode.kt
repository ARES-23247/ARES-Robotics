package org.firstinspires.ftc.teamcode.opmodes

import com.areslib.ftc.photon.AresFtcRuntimeOptions
import com.areslib.ftc.photon.AresFtcRuntimeOptionsProvider
import com.areslib.telemetry.ITelemetry
import com.areslib.telemetry.NT4Telemetry
import com.areslib.util.RobotClock
import com.qualcomm.robotcore.eventloop.opmode.LinearOpMode
import com.qualcomm.robotcore.eventloop.opmode.TeleOp
import com.qualcomm.robotcore.hardware.DcMotor
import com.qualcomm.robotcore.hardware.DcMotorEx
import com.qualcomm.robotcore.hardware.DcMotorSimple
import org.firstinspires.ftc.robotcore.external.navigation.CurrentUnit
import org.firstinspires.ftc.teamcode.config.AresRuntimePolicy
import kotlin.math.abs
import kotlin.math.round

/** Closed-loop RPM speed presets selectable during dual-flywheel testing. */
enum class FlywheelSpeedPreset(
    val label: String,
    val rpm: Double,
) {
    LOW("LOW", 1500.0),
    MEDIUM("MEDIUM", 2500.0),
    HIGH("HIGH", 3500.0),
    MAX("MAX", 4500.0),
    ;

    fun next(): FlywheelSpeedPreset = entries[(ordinal + 1) % entries.size]
}

/** Hardware identity and closed-loop scaling constants for the two-motor FTC flywheel test rig. */
object FlywheelTestConfig {
    /** HardwareMap name for the front (master) flywheel motor. */
    const val FRONT_MOTOR_NAME = "flywheelFront"

    /** HardwareMap name for the back (follower) flywheel motor. */
    const val BACK_MOTOR_NAME = "flywheelBack"

    val FRONT_DIRECTION = DcMotorSimple.Direction.FORWARD
    val BACK_DIRECTION = DcMotorSimple.Direction.FORWARD

    /**
     * Encoder ticks per flywheel shaft revolution.
     * Common FTC values:
     * - 28.0: bare 6000 RPM motor (goBILDA 5202/5203 1:1, REV HD Hex 1:1)
     * - 103.8: goBILDA 1620 RPM
     * - 145.1: goBILDA 1150 RPM
     */
    const val DEFAULT_TICKS_PER_REVOLUTION = 28.0
    const val DEFAULT_MAX_RPM = 6000.0
    const val FINE_RPM_STEP = 100.0
    const val COARSE_RPM_STEP = 500.0
    const val READY_TOLERANCE_RPM = 150.0
    const val CURRENT_POLL_PERIOD_MS = 100L
    const val DRIVER_STATION_TELEMETRY_PERIOD_MS = 100L
    const val LOOP_SLEEP_MS = 20L

    /** NT4 dashboard topic keys (normalized without a leading slash). */
    object Topics {
        const val STATUS = "FlywheelTest/Status"
        const val ENABLED = "FlywheelTest/Enabled"
        const val PRESET = "FlywheelTest/Preset"
        const val SELECTED_SPEED_RPM = "FlywheelTest/SelectedSpeedRpm"
        const val SET_SPEED_RPM = "FlywheelTest/SetSpeedRpm"
        const val CURRENT_SPEED_RPM = "FlywheelTest/CurrentSpeedRpm"
        const val FRONT_SPEED_RPM = "FlywheelTest/FrontSpeedRpm"
        const val BACK_SPEED_RPM = "FlywheelTest/BackSpeedRpm"
        const val SPEED_ERROR_RPM = "FlywheelTest/SpeedErrorRpm"
        const val SPEED_SPREAD_RPM = "FlywheelTest/SpeedSpreadRpm"
        const val AT_SPEED = "FlywheelTest/AtSpeed"
        const val VELOCITY_VALID = "FlywheelTest/VelocityValid"
        const val SET_VELOCITY_TICKS_PER_SEC = "FlywheelTest/SetVelocityTicksPerSec"
        const val CURRENT_VELOCITY_TICKS_PER_SEC = "FlywheelTest/CurrentVelocityTicksPerSec"
        const val FRONT_VELOCITY_TICKS_PER_SEC = "FlywheelTest/FrontVelocityTicksPerSec"
        const val BACK_VELOCITY_TICKS_PER_SEC = "FlywheelTest/BackVelocityTicksPerSec"
        const val FRONT_CURRENT_AMPS = "FlywheelTest/FrontCurrentAmps"
        const val BACK_CURRENT_AMPS = "FlywheelTest/BackCurrentAmps"
    }
}

/**
 * Closed-loop software master-follower link for a dual-motor FTC flywheel:
 * - **Front motor** (`FORWARD`) acts as the master.
 * - **Back motor** (`FORWARD`) follows every closed-loop velocity command issued to the master.
 *
 * Both motors run in [DcMotor.RunMode.RUN_USING_ENCODER] with [DcMotor.ZeroPowerBehavior.FLOAT].
 * All encoder/current reads are cached once per loop in [refresh]; all writes route exclusively
 * through this link so master and follower stay paired and coast safely on stop.
 */
class DualFlywheelMasterFollower(
    private val frontMaster: DcMotorEx,
    private val backFollower: DcMotorEx,
    val ticksPerRevolution: Double = FlywheelTestConfig.DEFAULT_TICKS_PER_REVOLUTION,
    val maxRpm: Double = FlywheelTestConfig.DEFAULT_MAX_RPM,
) {
    init {
        require(ticksPerRevolution.isFinite() && ticksPerRevolution > 0.0) {
            "ticksPerRevolution must be finite and positive"
        }
        require(maxRpm.isFinite() && maxRpm > 0.0) {
            "maxRpm must be finite and positive"
        }
    }

    var configurationValid: Boolean = false
        private set

    var commandedRpm: Double = 0.0
        private set

    var commandedTicksPerSec: Double = 0.0
        private set

    var velocityValid: Boolean = false
        private set

    var frontVelocityTicksPerSec: Double = 0.0
        private set

    var backVelocityTicksPerSec: Double = 0.0
        private set

    var currentVelocityTicksPerSec: Double = 0.0
        private set

    var frontSpeedRpm: Double = 0.0
        private set

    var backSpeedRpm: Double = 0.0
        private set

    var currentSpeedRpm: Double = 0.0
        private set

    var speedSpreadRpm: Double = Double.NaN
        private set

    var frontCurrentAmps: Double = Double.NaN
        private set

    var backCurrentAmps: Double = Double.NaN
        private set

    private var lastCurrentPollMs: Long = 0L
    private var hasCurrentPoll: Boolean = false

    /**
     * Initializes both motors for closed-loop velocity (`RUN_USING_ENCODER`) in coast (`FLOAT`)
     * mode with the configured front master and back follower directions.
     */
    fun configure(): Boolean {
        val ok = runCatching {
            neutralizeOutputsThrowing()
            frontMaster.direction = FlywheelTestConfig.FRONT_DIRECTION
            backFollower.direction = FlywheelTestConfig.BACK_DIRECTION
            frontMaster.zeroPowerBehavior = DcMotor.ZeroPowerBehavior.FLOAT
            backFollower.zeroPowerBehavior = DcMotor.ZeroPowerBehavior.FLOAT
            frontMaster.mode = DcMotor.RunMode.RUN_USING_ENCODER
            backFollower.mode = DcMotor.RunMode.RUN_USING_ENCODER
        }.isSuccess
        configurationValid = ok
        if (!ok) {
            neutralizeSafely()
        }
        return ok
    }

    /** Reads encoder velocity (every loop) and motor current (rate-limited) into cached fields. */
    fun refresh(nowMs: Long = RobotClock.currentTimeMillis()) {
        val frontVel = readFiniteVelocity(frontMaster)
        val backVel = readFiniteVelocity(backFollower)
        if (frontVel.isFinite() && backVel.isFinite()) {
            frontVelocityTicksPerSec = frontVel
            backVelocityTicksPerSec = backVel
            currentVelocityTicksPerSec = (frontVel + backVel) * 0.5
            frontSpeedRpm = ticksPerSecToRpm(frontVel)
            backSpeedRpm = ticksPerSecToRpm(backVel)
            currentSpeedRpm = (frontSpeedRpm + backSpeedRpm) * 0.5
            speedSpreadRpm = abs(frontSpeedRpm - backSpeedRpm)
            velocityValid = true
        } else {
            frontVelocityTicksPerSec = 0.0
            backVelocityTicksPerSec = 0.0
            currentVelocityTicksPerSec = 0.0
            frontSpeedRpm = 0.0
            backSpeedRpm = 0.0
            currentSpeedRpm = 0.0
            speedSpreadRpm = Double.NaN
            velocityValid = false
        }

        val elapsed = nowMs - lastCurrentPollMs
        if (!hasCurrentPoll || nowMs < lastCurrentPollMs || elapsed < 0L || elapsed >= FlywheelTestConfig.CURRENT_POLL_PERIOD_MS) {
            frontCurrentAmps = readFiniteCurrentAmps(frontMaster)
            backCurrentAmps = readFiniteCurrentAmps(backFollower)
            lastCurrentPollMs = nowMs
            hasCurrentPoll = true
        }
    }

    /**
     * Commands a closed-loop target RPM on the front master and mirrors the exact velocity setpoint
     * onto the reversed back follower. Invalid or non-positive targets coast both motors to zero.
     */
    fun setTargetRpm(rpm: Double) {
        if (!configurationValid || !rpm.isFinite() || rpm <= 0.0) {
            stop()
            return
        }
        val clampedRpm = rpm.coerceIn(0.0, maxRpm)
        val targetTicksPerSec = rpmToTicksPerSec(clampedRpm)
        commandedRpm = clampedRpm
        commandedTicksPerSec = targetTicksPerSec
        writeMasterFollowerVelocity(targetTicksPerSec)
    }

    /** Coasts both master and follower to neutral (`0.0` power); attempts both even if one fails. */
    fun stop() {
        commandedRpm = 0.0
        commandedTicksPerSec = 0.0
        neutralizeOutputsThrowing()
    }

    /** Best-effort neutralization for `finally` cleanup; never skips the follower if master fails. */
    fun neutralizeSafely() {
        commandedRpm = 0.0
        commandedTicksPerSec = 0.0
        runCatching { frontMaster.power = 0.0 }
        runCatching { backFollower.power = 0.0 }
    }

    /**
     * True only when configuration and velocity feedback are valid, a nonzero target is active,
     * and both the front master and back follower are individually within [toleranceRpm].
     */
    fun isAtSpeed(toleranceRpm: Double = FlywheelTestConfig.READY_TOLERANCE_RPM): Boolean {
        if (!configurationValid || !velocityValid) return false
        if (!toleranceRpm.isFinite() || toleranceRpm <= 0.0) return false
        if (commandedRpm <= 0.0) return false
        return abs(frontSpeedRpm - commandedRpm) <= toleranceRpm &&
            abs(backSpeedRpm - commandedRpm) <= toleranceRpm
    }

    fun rpmToTicksPerSec(rpm: Double): Double = rpm * ticksPerRevolution / 60.0

    fun ticksPerSecToRpm(ticksPerSec: Double): Double = ticksPerSec * 60.0 / ticksPerRevolution

    private fun writeMasterFollowerVelocity(ticksPerSec: Double) {
        frontMaster.velocity = ticksPerSec
        try {
            backFollower.velocity = ticksPerSec
        } catch (error: Throwable) {
            runCatching { frontMaster.power = 0.0 }
            throw error
        }
    }

    private fun neutralizeOutputsThrowing() {
        var primaryFailure: Throwable? = null
        try {
            frontMaster.power = 0.0
        } catch (error: Throwable) {
            primaryFailure = error
        }
        try {
            backFollower.power = 0.0
        } catch (error: Throwable) {
            val existing = primaryFailure
            if (existing == null) primaryFailure = error else existing.addSuppressed(error)
        }
        primaryFailure?.let { throw it }
    }

    private fun readFiniteVelocity(motor: DcMotorEx): Double = try {
        val value = motor.velocity
        if (value.isFinite()) value else Double.NaN
    } catch (_: Throwable) {
        Double.NaN
    }

    private fun readFiniteCurrentAmps(motor: DcMotorEx): Double = try {
        val value = motor.getCurrent(CurrentUnit.AMPS)
        if (value.isFinite() && value >= 0.0) value else Double.NaN
    } catch (_: Throwable) {
        Double.NaN
    }
}

/**
 * Stateful, zero-allocation closed-loop RPM speed setting manager with edge-triggered gamepad controls:
 * - `A`: Toggle flywheel ON / OFF
 * - `B`: Emergency / immediate STOP (always overrides `A`)
 * - `X`: Cycle speed preset (`LOW` -> `MEDIUM` -> `HIGH` -> `MAX`)
 * - `D-Pad Up / Down`: Fine adjust speed (`+/-100 RPM`)
 * - `RB / LB`: Coarse adjust speed (`+/-500 RPM`)
 */
class FlywheelSpeedSettings(
    val maxRpm: Double = FlywheelTestConfig.DEFAULT_MAX_RPM,
    initialPreset: FlywheelSpeedPreset = FlywheelSpeedPreset.MEDIUM,
) {
    var enabled: Boolean = false
        private set

    var selectedPreset: FlywheelSpeedPreset? = initialPreset
        private set

    var selectedRpm: Double = initialPreset.rpm.coerceIn(0.0, maxRpm)
        private set

    val presetLabel: String
        get() = selectedPreset?.label ?: "CUSTOM"

    val activeSetSpeedRpm: Double
        get() = if (enabled) selectedRpm else 0.0

    private var prevA = false
    private var prevB = false
    private var prevX = false
    private var prevDpadUp = false
    private var prevDpadDown = false
    private var prevLeftBumper = false
    private var prevRightBumper = false

    fun updateFromGamepad(
        a: Boolean,
        b: Boolean,
        x: Boolean,
        dpadUp: Boolean,
        dpadDown: Boolean,
        leftBumper: Boolean,
        rightBumper: Boolean,
    ) {
        val aPressed = a && !prevA
        val xPressed = x && !prevX
        val upPressed = dpadUp && !prevDpadUp
        val downPressed = dpadDown && !prevDpadDown
        val lbPressed = leftBumper && !prevLeftBumper
        val rbPressed = rightBumper && !prevRightBumper

        prevA = a
        prevB = b
        prevX = x
        prevDpadUp = dpadUp
        prevDpadDown = dpadDown
        prevLeftBumper = leftBumper
        prevRightBumper = rightBumper

        if (xPressed) {
            val nextPreset = (selectedPreset ?: FlywheelSpeedPreset.MAX).next()
            applyPreset(nextPreset)
        }
        if (upPressed) adjustRpm(FlywheelTestConfig.FINE_RPM_STEP)
        if (downPressed) adjustRpm(-FlywheelTestConfig.FINE_RPM_STEP)
        if (rbPressed) adjustRpm(FlywheelTestConfig.COARSE_RPM_STEP)
        if (lbPressed) adjustRpm(-FlywheelTestConfig.COARSE_RPM_STEP)

        if (b) {
            enabled = false
        } else if (aPressed) {
            enabled = !enabled
        }
    }

    fun applyPreset(preset: FlywheelSpeedPreset) {
        selectedPreset = preset
        selectedRpm = preset.rpm.coerceIn(0.0, maxRpm)
    }

    fun disable() {
        enabled = false
    }

    private fun adjustRpm(deltaRpm: Double) {
        selectedRpm = (selectedRpm + deltaRpm).coerceIn(0.0, maxRpm)
        selectedPreset = FlywheelSpeedPreset.entries.firstOrNull { abs(it.rpm - selectedRpm) < 1e-6 }
    }
}

/**
 * Publishes closed-loop set speed, current real speed (average + front master + back reversed follower),
 * speed error/spread, presets, and motor health to an NT4 dashboard sink ([ITelemetry]).
 */
internal fun publishFlywheelDashboardValues(
    dashboard: ITelemetry,
    status: String,
    settings: FlywheelSpeedSettings,
    link: DualFlywheelMasterFollower?,
) {
    val setRpm = link?.commandedRpm ?: 0.0
    val currentRpm = link?.currentSpeedRpm ?: 0.0
    val frontRpm = link?.frontSpeedRpm ?: 0.0
    val backRpm = link?.backSpeedRpm ?: 0.0
    val velocityValid = link?.velocityValid ?: false
    val setTicks = link?.commandedTicksPerSec ?: 0.0
    val currentTicks = link?.currentVelocityTicksPerSec ?: 0.0
    val frontTicks = link?.frontVelocityTicksPerSec ?: 0.0
    val backTicks = link?.backVelocityTicksPerSec ?: 0.0
    val spreadRpm = link?.speedSpreadRpm ?: Double.NaN
    val atSpeed = link?.isAtSpeed() ?: false
    val frontAmps = link?.frontCurrentAmps ?: Double.NaN
    val backAmps = link?.backCurrentAmps ?: Double.NaN

    dashboard.putString(FlywheelTestConfig.Topics.STATUS, status)
    dashboard.putBoolean(FlywheelTestConfig.Topics.ENABLED, settings.enabled && link?.configurationValid == true)
    dashboard.putString(FlywheelTestConfig.Topics.PRESET, settings.presetLabel)
    dashboard.putNumber(FlywheelTestConfig.Topics.SELECTED_SPEED_RPM, settings.selectedRpm)
    dashboard.putNumber(FlywheelTestConfig.Topics.SET_SPEED_RPM, setRpm)
    dashboard.putNumber(FlywheelTestConfig.Topics.CURRENT_SPEED_RPM, currentRpm)
    dashboard.putNumber(FlywheelTestConfig.Topics.FRONT_SPEED_RPM, frontRpm)
    dashboard.putNumber(FlywheelTestConfig.Topics.BACK_SPEED_RPM, backRpm)
    dashboard.putNumber(FlywheelTestConfig.Topics.SPEED_ERROR_RPM, setRpm - currentRpm)
    dashboard.putNumber(FlywheelTestConfig.Topics.SPEED_SPREAD_RPM, spreadRpm)
    dashboard.putBoolean(FlywheelTestConfig.Topics.AT_SPEED, atSpeed)
    dashboard.putBoolean(FlywheelTestConfig.Topics.VELOCITY_VALID, velocityValid)
    dashboard.putNumber(FlywheelTestConfig.Topics.SET_VELOCITY_TICKS_PER_SEC, setTicks)
    dashboard.putNumber(FlywheelTestConfig.Topics.CURRENT_VELOCITY_TICKS_PER_SEC, currentTicks)
    dashboard.putNumber(FlywheelTestConfig.Topics.FRONT_VELOCITY_TICKS_PER_SEC, frontTicks)
    dashboard.putNumber(FlywheelTestConfig.Topics.BACK_VELOCITY_TICKS_PER_SEC, backTicks)
    dashboard.putNumber(FlywheelTestConfig.Topics.FRONT_CURRENT_AMPS, frontAmps)
    dashboard.putNumber(FlywheelTestConfig.Topics.BACK_CURRENT_AMPS, backAmps)
    dashboard.update()
}

/**
 * Closed-loop dual-flywheel FTC bench and robot test OpMode.
 *
 * Links a front master motor (`flywheelFront`, `FORWARD`) to a back follower motor
 * (`flywheelBack`, `FORWARD`) in `RUN_USING_ENCODER` velocity control, provides preset + fine/coarse
 * RPM speed settings on `gamepad1`, and streams both **set speed** and **current real speed** to
 * the ARES Robotics Studio NT4 dashboard (`FlywheelTest/...`) as well as the FTC Driver Station.
 *
 * Any missing or failed motor configuration blocks motion fail-closed, and [finally] always
 * neutralizes every discovered motor independently.
 */
@TeleOp(name = "ARES Flywheel Test", group = "ARES")
class ARESFlywheelTestOpMode : LinearOpMode(), AresFtcRuntimeOptionsProvider {
    override val aresFtcRuntimeOptions: AresFtcRuntimeOptions
        get() = AresRuntimePolicy.options

    /** Test seam so unit tests can verify NT4 dashboard values without binding TCP port 5810. */
    internal var dashboardTelemetryFactory: () -> ITelemetry = { NT4Telemetry() }

    override fun runOpMode() {
        val settings = FlywheelSpeedSettings()
        val dashboard = runCatching { dashboardTelemetryFactory() }.getOrNull()
        var frontMotor: DcMotorEx? = null
        var backMotor: DcMotorEx? = null
        var flywheelLink: DualFlywheelMasterFollower? = null

        try {
            addTelemetryLine("Status", "Initializing closed-loop dual flywheel (front master + back follower)...")
            frontMotor = runCatching {
                hardwareMap.get(DcMotorEx::class.java, FlywheelTestConfig.FRONT_MOTOR_NAME)
            }.getOrNull()
            backMotor = runCatching {
                hardwareMap.get(DcMotorEx::class.java, FlywheelTestConfig.BACK_MOTOR_NAME)
            }.getOrNull()

            val configured = if (frontMotor != null && backMotor != null) {
                DualFlywheelMasterFollower(frontMotor, backMotor).also { flywheelLink = it }.configure()
            } else {
                false
            }

            val initStatus = when {
                frontMotor == null || backMotor == null -> "MISSING_HARDWARE"
                !configured -> "CONFIG_FAILED"
                else -> "READY"
            }

            reportInitTelemetry(frontMotor, backMotor, configured, settings)
            dashboard?.let { publishFlywheelDashboardValues(it, initStatus, settings, flywheelLink) }

            waitForStart()
            val link = flywheelLink
            if (!configured || link == null || isStopRequested) {
                addTelemetryLine(
                    "Motion blocked",
                    "Both '${FlywheelTestConfig.FRONT_MOTOR_NAME}' and '${FlywheelTestConfig.BACK_MOTOR_NAME}' must configure cleanly and Stop must be clear.",
                )
                telemetry.update()
                dashboard?.let { publishFlywheelDashboardValues(it, initStatus, settings, link) }
                return
            }

            var lastDriverStationMs = 0L
            var hasDriverStationTime = false

            while (opModeIsActive()) {
                val nowMs = RobotClock.currentTimeMillis()
                link.refresh(nowMs)

                settings.updateFromGamepad(
                    a = gamepad1.a,
                    b = gamepad1.b,
                    x = gamepad1.x,
                    dpadUp = gamepad1.dpad_up,
                    dpadDown = gamepad1.dpad_down,
                    leftBumper = gamepad1.left_bumper,
                    rightBumper = gamepad1.right_bumper,
                )

                if (!link.configurationValid) {
                    settings.disable()
                    link.neutralizeSafely()
                } else if (!settings.enabled) {
                    link.stop()
                } else {
                    link.setTargetRpm(settings.selectedRpm)
                }

                val status = when {
                    !link.configurationValid -> "CONFIG_FAILED"
                    settings.enabled -> "RUNNING"
                    else -> "READY"
                }

                dashboard?.let { publishFlywheelDashboardValues(it, status, settings, link) }

                val elapsed = nowMs - lastDriverStationMs
                if (!hasDriverStationTime || nowMs < lastDriverStationMs || elapsed < 0L ||
                    elapsed >= FlywheelTestConfig.DRIVER_STATION_TELEMETRY_PERIOD_MS
                ) {
                    lastDriverStationMs = nowMs
                    hasDriverStationTime = true
                    reportActiveTelemetry(status, settings, link)
                }

                sleep(FlywheelTestConfig.LOOP_SLEEP_MS)
            }
        } finally {
            settings.disable()
            val link = flywheelLink
            if (link != null) {
                link.neutralizeSafely()
            } else {
                runCatching { frontMotor?.power = 0.0 }
                runCatching { backMotor?.power = 0.0 }
            }
            dashboard?.let {
                runCatching { publishFlywheelDashboardValues(it, "STOPPED", settings, link) }
                runCatching { it.close() }
            }
        }
    }

    private fun reportInitTelemetry(
        frontMotor: DcMotorEx?,
        backMotor: DcMotorEx?,
        configured: Boolean,
        settings: FlywheelSpeedSettings,
    ) {
        addTelemetryLine(
            "Front Master [${FlywheelTestConfig.FRONT_MOTOR_NAME}]",
            when {
                frontMotor == null -> "MISSING - MOTION BLOCKED"
                !configured -> "CONFIG FAILED - MOTION BLOCKED"
                else -> "FOUND (${FlywheelTestConfig.FRONT_DIRECTION}, RUN_USING_ENCODER)"
            },
        )
        addTelemetryLine(
            "Back Follower [${FlywheelTestConfig.BACK_MOTOR_NAME}]",
            when {
                backMotor == null -> "MISSING - MOTION BLOCKED"
                !configured -> "CONFIG FAILED - MOTION BLOCKED"
                else -> "FOUND (${FlywheelTestConfig.BACK_DIRECTION}, follows Front)"
            },
        )
        addTelemetryLine("Selected Speed", "${settings.presetLabel} (${formatOneDecimal(settings.selectedRpm)} RPM)")
        addTelemetryLine(
            "Status",
            if (configured) "Ready. Keep clear of wheels, press Play, then A to spin."
            else "Fix missing hardware or motor configuration before pressing Play.",
        )
        telemetry.update()
    }

    private fun reportActiveTelemetry(
        status: String,
        settings: FlywheelSpeedSettings,
        link: DualFlywheelMasterFollower,
    ) {
        addTelemetryLine("Status", "$status | Closed-Loop Velocity (RUN_USING_ENCODER)")
        addTelemetryLine(
            "Master -> Follower",
            "${FlywheelTestConfig.FRONT_MOTOR_NAME} (${FlywheelTestConfig.FRONT_DIRECTION}) -> ${FlywheelTestConfig.BACK_MOTOR_NAME} (${FlywheelTestConfig.BACK_DIRECTION})",
        )
        addTelemetryLine("Preset / Selected", "${settings.presetLabel} (${formatOneDecimal(settings.selectedRpm)} RPM)")
        addTelemetryLine("Set Speed (RPM)", formatOneDecimal(link.commandedRpm))
        addTelemetryLine("Current Real Speed (RPM)", formatOneDecimal(link.currentSpeedRpm))
        addTelemetryLine("Front Master Real (RPM)", formatOneDecimal(link.frontSpeedRpm))
        addTelemetryLine("Back Follower Real (RPM)", formatOneDecimal(link.backSpeedRpm))
        addTelemetryLine("Speed Error (RPM)", formatOneDecimal(link.commandedRpm - link.currentSpeedRpm))
        addTelemetryLine("Motor Spread (RPM)", if (link.speedSpreadRpm.isFinite()) formatOneDecimal(link.speedSpreadRpm) else "INVALID")
        addTelemetryLine("At Speed", link.isAtSpeed())
        addTelemetryLine(
            "Current (A)",
            "F=${formatCurrent(link.frontCurrentAmps)}  B=${formatCurrent(link.backCurrentAmps)}",
        )
        addTelemetryLine("Controls", "A:On/Off B:Stop X:Preset DPadU/D:+-100 LB/RB:+-500")
        telemetry.update()
    }

    /** Routes through `Telemetry.addData(String, Any?)` so literal strings are never format-parsed. */
    private fun addTelemetryLine(caption: String, value: Any) {
        telemetry.addData(caption, value)
    }

    private fun formatOneDecimal(value: Double): String {
        if (!value.isFinite()) return "INVALID"
        val tenths = round(value * 10.0).toLong()
        val sign = if (tenths < 0L) "-" else ""
        val absTenths = abs(tenths)
        return "$sign${absTenths / 10}.${absTenths % 10}"
    }

    private fun formatCurrent(amps: Double): String = if (amps.isFinite()) formatOneDecimal(amps) else "N/A"
}
