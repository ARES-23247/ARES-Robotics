// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.hardware

import com.areslib.control.turret.AxonTurretServoController
import com.areslib.ftc.hardware.CachedServo
import com.qualcomm.robotcore.hardware.AnalogInput
import com.qualcomm.robotcore.hardware.HardwareMap
import com.qualcomm.robotcore.hardware.Servo
import org.firstinspires.ftc.teamcode.config.BiobuzzHardwareConfig

/**
 * FTC hardware adapter for the Axon positional-servo turret + goBILDA overdrive + analog position
 * feedback wire.
 *
 * Wraps the servo in [CachedServo] to eliminate redundant REV I2C writes, reads the `AnalogInput`
 * wire at most once per loop via [readFeedback], and fails closed (`isFeedbackHealthy == false`)
 * whenever the analog wire is absent, disconnected, out of range, or stale.
 */
class BiobuzzTurretHardware(
    val controller: AxonTurretServoController,
    private val servo: Servo?,
    private val analogInput: AnalogInput?,
) {
    /** True when the Axon servo was found in `hardwareMap`. */
    val hasServo: Boolean get() = servo != null

    /** True when the Axon analog feedback wire was found in `hardwareMap`. */
    val hasAnalogFeedback: Boolean get() = analogInput != null

    /**
     * True when both the servo and analog wire are wired and configured, enabling closed-feedback
     * turret aiming in TeleOp and Autonomous. When `false` (e.g. desktop simulation without an
     * analog turret mock), OpModes fall back cleanly to fixed-chassis aiming unless overridden.
     */
    val isReadyForControl: Boolean get() = servo != null && analogInput != null

    /** Most recent raw voltage read from the Axon analog wire (`NaN` if unread or absent). */
    var lastAnalogVolts: Double = Double.NaN
        private set

    /** True when the most recent [readFeedback] call decoded a valid, non-disconnected voltage. */
    var isFeedbackHealthy: Boolean = false
        private set

    /** Most recent servo position written via [commandServo] (`NaN` if no command sent yet). */
    var lastCommandedServoPosition: Double = Double.NaN
        private set

    /**
     * Reads the Axon analog feedback wire once for this loop and feeds the 32-sample capture-time
     * ring buffer in [controller]. Call once per loop before aiming or vision projection.
     */
    fun readFeedback(nowMs: Long): Boolean {
        val input = analogInput
        if (input == null) {
            lastAnalogVolts = Double.NaN
            isFeedbackHealthy = false
            return false
        }
        val volts = runCatching { input.voltage }.getOrElse { Double.NaN }
        lastAnalogVolts = volts
        isFeedbackHealthy = controller.updateFeedback(volts, nowMs)
        return isFeedbackHealthy
    }

    /** Writes a bounded `[0..1]` servo target through [CachedServo]. Ignores non-finite values. */
    fun commandServo(servoPosition: Double) {
        if (!servoPosition.isFinite()) return
        val clamped = servoPosition.coerceIn(0.0, 1.0)
        servo?.position = clamped
        lastCommandedServoPosition = clamped
    }

    /** Commands the turret to its configured center (`0 rad`) position (useful for bench bring-up). */
    fun commandCenter() {
        commandServo(controller.centerServoPosition)
    }

    /** Clears controller history and cached read state without violently snapping the servo. */
    fun reset() {
        controller.reset()
        lastAnalogVolts = Double.NaN
        isFeedbackHealthy = false
    }

    companion object {
        /**
         * Safely binds the Axon turret servo and analog input wire from [hardwareMap] using
         * [BiobuzzHardwareConfig]. Returns `null` when [BiobuzzHardwareConfig.turretEnabled] is
         * `false`. Missing devices do not throw at construction time so desktop simulation and
         * partial pit bring-up remain runnable; check [isReadyForControl] before turret control.
         */
        @JvmStatic
        @JvmOverloads
        fun attach(
            hardwareMap: HardwareMap,
            controller: AxonTurretServoController = BiobuzzHardwareConfig.createTurretController(),
            servoName: String = BiobuzzHardwareConfig.turretServoName,
            analogName: String = BiobuzzHardwareConfig.turretAnalogName,
            enabled: Boolean = BiobuzzHardwareConfig.turretEnabled,
        ): BiobuzzTurretHardware? {
            if (!enabled) return null
            val rawServo = runCatching { hardwareMap.get(Servo::class.java, servoName) }.getOrNull()
            val cachedServo = rawServo?.let { CachedServo(it, 1e-4) }
            val analog = runCatching { hardwareMap.get(AnalogInput::class.java, analogName) }.getOrNull()
            return BiobuzzTurretHardware(
                controller = controller,
                servo = cachedServo,
                analogInput = analog,
            )
        }
    }
}
