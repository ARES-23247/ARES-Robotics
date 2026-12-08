// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.hardware

import com.areslib.ftc.hardware.FtcPrismDriverI2cIO
import com.areslib.ftc.hardware.FtcPrismDriverIO
import com.areslib.hardware.actuator.PrismDriverIO
import com.areslib.hardware.actuator.PrismPwmPreset
import com.areslib.state.Alliance
import com.qualcomm.robotcore.hardware.HardwareMap
import org.firstinspires.ftc.teamcode.config.BiobuzzHardwareConfig

/**
 * Zero-GC goBILDA Prism RGB LED Driver (underbody / lock-on status indicator) controller for BIOBUZZ.
 *
 * Maps live aiming, camera lock, turret analog health, dual-flywheel sync, and odometry-reset
 * events onto unmistakable, gym-visible LED states:
 *
 * - **SOLID_WHITE (500 ms):** Odometry heading or corner-wall pose reset confirmed.
 * - **EMERGENCY_LIGHTS:** Fault — dual-flywheel sync stall (`hasSyncFault`) or disconnected/stale Axon analog wire while aiming.
 * - **SOLID_GREEN:** **LOCKED ON & READY TO FIRE** (Stage 2 camera locked + turret/chassis aimed + dual flywheels synced at speed).
 * - **PULSE_GREEN:** Camera locked on Hive; waiting for flywheels to reach synced RPM or Axon turret to settle.
 * - **SOLID_YELLOW:** Aiming on Pinpoint odometry only (camera not locked yet, confirming, or cell tipped).
 * - **SOLID_CYAN:** Passive cue (not holding aim) — an upright, alliance-matched Hive cell is in camera view.
 * - **SOLID_RED / SOLID_BLUE:** Idle alliance underbody glow.
 *
 * **PWM Hardware Safety Caution (goBILDA SKU 3118-2855-0001):**
 * When using [ConnectionMode.PWM] on a REV Control Hub / Expansion Hub servo port, **remove the
 * center red (5 V) wire** from the servo cable (connect signal + ground only). Both the REV Hub
 * and the Prism Driver source 5 V.
 */
class BiobuzzStatusLights(
    private val driver: PrismDriverIO?,
    val hardwareName: String = BiobuzzHardwareConfig.prismHardwareName,
) : AutoCloseable {
    enum class ConnectionMode {
        /** Standard REV servo port (500-2500 us PWM). Remove the red 5 V wire! */
        PWM,
        /** Direct I2C connection via [FtcPrismDriverI2cIO]. */
        I2C,
    }

    enum class StatusState(val preset: PrismPwmPreset) {
        IDLE_RED(PrismPwmPreset.SOLID_RED),
        IDLE_BLUE(PrismPwmPreset.SOLID_BLUE),
        HIVE_VISIBLE_PASSIVE(PrismPwmPreset.SOLID_CYAN),
        AIMING_ODOMETRY_ONLY(PrismPwmPreset.SOLID_YELLOW),
        SEARCHING_FOR_HIVE(PrismPwmPreset.PULSE_YELLOW),
        CAMERA_LOCKED_SPINNING_UP(PrismPwmPreset.PULSE_GREEN),
        LOCKED_READY_TO_FIRE(PrismPwmPreset.SOLID_GREEN),
        ODOMETRY_RESET_CONFIRM(PrismPwmPreset.SOLID_WHITE),
        FAULT_SYNC_OR_SENSOR(PrismPwmPreset.EMERGENCY_LIGHTS),
    }

    /** True when a Prism driver was attached to hardware (or simulator double). */
    val isConnected: Boolean get() = driver != null

    /** Most recent semantic status rendered to the underbody LEDs. */
    var currentState: StatusState = StatusState.IDLE_RED
        private set

    /** Most recent preset sent to the Prism driver. */
    var currentPreset: PrismPwmPreset = PrismPwmPreset.SOLID_RED
        private set

    private var resetFlashUntilMs: Long = Long.MIN_VALUE

    /** Triggers a brief white confirmation flash (default 500 ms) after a driver odometry reset. */
    fun triggerResetConfirmation(nowMs: Long, durationMs: Long = RESET_FLASH_DURATION_MS) {
        resetFlashUntilMs = nowMs + durationMs.coerceAtLeast(100L)
    }

    /**
     * Evaluates priority order and updates the Prism LED strip only when the preset changes.
     * Returns the selected [PrismPwmPreset].
     */
    fun update(
        nowMs: Long,
        alliance: Alliance,
        isAiming: Boolean,
        isCameraLocked: Boolean,
        isReadyToFire: Boolean,
        isHiveVisiblePassive: Boolean,
        hasFault: Boolean,
        isSearching: Boolean = false,
    ): PrismPwmPreset {
        val nextState = when {
            nowMs < resetFlashUntilMs -> StatusState.ODOMETRY_RESET_CONFIRM
            hasFault -> StatusState.FAULT_SYNC_OR_SENSOR
            isAiming && isCameraLocked && isReadyToFire -> StatusState.LOCKED_READY_TO_FIRE
            isAiming && isCameraLocked -> StatusState.CAMERA_LOCKED_SPINNING_UP
            isAiming && isSearching -> StatusState.SEARCHING_FOR_HIVE
            isAiming -> StatusState.AIMING_ODOMETRY_ONLY
            isHiveVisiblePassive -> StatusState.HIVE_VISIBLE_PASSIVE
            alliance == Alliance.BLUE -> StatusState.IDLE_BLUE
            else -> StatusState.IDLE_RED
        }
        currentState = nextState
        applyPreset(nextState.preset)
        return nextState.preset
    }

    /** Directly applies a specific preset (used by Pit Bring-Up diagnostics). */
    fun setPreset(preset: PrismPwmPreset) {
        applyPreset(preset)
    }

    /** Resets flash state and sets the safe default preset on stop. */
    fun safeStop() {
        resetFlashUntilMs = Long.MIN_VALUE
        driver?.safe()
        currentPreset = PrismPwmPreset.SOLID_RED
        currentState = StatusState.IDLE_RED
    }

    override fun close() {
        safeStop()
        (driver as? AutoCloseable)?.close()
    }

    private fun applyPreset(preset: PrismPwmPreset) {
        if (preset == currentPreset && driver != null && driver.currentPulseWidthUs == preset.pulseWidthUs) {
            return
        }
        currentPreset = preset
        driver?.setPreset(preset)
    }

    companion object {
        const val RESET_FLASH_DURATION_MS: Long = 500L

        /**
         * Safely binds a goBILDA Prism RGB LED Driver from [hardwareMap]. Returns a no-op
         * [BiobuzzStatusLights] (`isConnected == false`) if disabled or absent so OpModes never
         * fail startup when LEDs are unplugged.
         */
        @JvmStatic
        @JvmOverloads
        fun attach(
            hardwareMap: HardwareMap,
            name: String = BiobuzzHardwareConfig.prismHardwareName,
            mode: ConnectionMode = BiobuzzHardwareConfig.prismConnectionMode,
            i2cAddress: Int = BiobuzzHardwareConfig.prismI2cAddress,
            enabled: Boolean = BiobuzzHardwareConfig.prismEnabled,
        ): BiobuzzStatusLights {
            if (!enabled) return BiobuzzStatusLights(driver = null, hardwareName = name)
            val io: PrismDriverIO? = runCatching {
                when (mode) {
                    ConnectionMode.I2C -> FtcPrismDriverI2cIO(hardwareMap, name, i2cAddress)
                    ConnectionMode.PWM -> FtcPrismDriverIO(hardwareMap, name)
                }
            }.getOrNull()
            return BiobuzzStatusLights(driver = io, hardwareName = name)
        }
    }
}
