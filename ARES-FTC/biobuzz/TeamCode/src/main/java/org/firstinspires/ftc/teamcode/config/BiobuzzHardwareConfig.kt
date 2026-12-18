// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.config

import com.areslib.control.ballistics.BiobuzzBallisticSolver
import com.areslib.control.turret.AxonTurretServoController
import com.areslib.ftc.hardware.FtcPrismDriverI2cIO
import org.firstinspires.ftc.teamcode.hardware.BiobuzzStatusLights
import org.firstinspires.ftc.teamcode.shooter.BiobuzzFlywheelController
import org.firstinspires.ftc.teamcode.shooter.BiobuzzShotTable
import org.firstinspires.ftc.teamcode.vision.BiobuzzAutoAimController

/**
 * Single physical-hardware calibration hub for the 2026-2027 BIOBUZZ robot.
 *
 * All OpModes (`ARESStarterTeleOp`, `ARESStarterAuto`, `BiobuzzBringupDiagnosticOpMode`) build
 * their turret, on-turret Limelight 3A, and closed-loop flywheel controllers from this object so
 * pit measurements only need to be entered once.
 *
 * ## Pit Bring-Up Checklist (before setting [allowPhysicalHardware] = true)
 * 1. **Pinpoint Odometry:** Configure `"pinpoint"` on I2C in the REV Hardware Client, then enter
 *    measured X/Y pod offsets (mm) and encoder directions in `.ares/tuning/simulation.arestuning`
 *    (verified using `BIOBUZZ Pit Bring-Up` -> Y to zero, push +1 m X / +1 m Y / rotate +90 deg CCW).
 * 2. **Axon Turret + goBILDA Overdrive + Analog Wire:** Verify `turretServoName` (`"turret_servo"`)
 *    and `turretAnalogName` (`"turret_analog"`). Jog turret with `BIOBUZZ Pit Bring-Up` to measure
 *    `turretCenterServoPosition`, `turretRadiansPerServoUnit`, `turretAnalogCenterVolts`,
 *    `turretRadiansPerVolt`, and wire-safe soft stops.
 * 3. **Limelight 3A MegaTag Pipelines:** Upload `docs/limelight-fmaps/biobuzz-*.fmap` to slots
 *    `1..4` (or keep `uploadMaps = true`), set Fiducial ID Filters per slot (`30-33`, `34-37`,
 *    `38-41`, `42-45`), and measure `cameraForwardOffsetMeters`, `cameraLeftOffsetMeters`,
 *    `cameraHeightMeters`, and `cameraPitchUpRadians`.
 * 4. **Flywheel Velocity & Shot Table:** Measure encoder `flywheelTicksPerRevolution` and tune
 *    `flywheelKsVolts`, `flywheelKvVoltsPerRpm`, `flywheelKpVoltsPerRpm`, and [shotTable].
 */
object BiobuzzHardwareConfig {
    /**
     * Explicit physical-hardware safety latch. Keep `false` until pit bring-up checks pass on a
     * restrained chassis; flip to `true` to run `ARESStarterTeleOp` and `ARESStarterAuto` on Android.
     * `BiobuzzBringupDiagnosticOpMode` runs on Android regardless (with deadman-gated bench safety).
     */
    @JvmField var allowPhysicalHardware: Boolean = false

    // --- Axon Positional-Servo Turret + goBILDA Turret/Overdrive + Analog Feedback Wire ---
    @JvmField var turretEnabled: Boolean = true
    @JvmField var turretServoName: String = "turret_servo"
    @JvmField var turretAnalogName: String = "turret_analog"
    @JvmField var turretCenterServoPosition: Double = 0.5
    /** Turret radians per `[0..1]` servo unit (measure with Axon programmer + goBILDA overdrive gear ratio). */
    @JvmField var turretRadiansPerServoUnit: Double = Math.toRadians(360.0)
    /** `+1.0` if increasing servo position rotates turret CCW (left); `-1.0` if CW (right). */
    @JvmField var turretServoDirection: Double = 1.0
    @JvmField var turretMinAngleRadians: Double = Math.toRadians(-165.0)
    @JvmField var turretMaxAngleRadians: Double = Math.toRadians(165.0)
    @JvmField var turretAnalogCenterVolts: Double = 1.65
    /** Turret radians per analog volt (positive magnitude; use [turretAnalogDirection] for sign). */
    @JvmField var turretRadiansPerVolt: Double = Math.toRadians(355.0) / 3.3
    /** `+1.0` if increasing analog voltage means CCW (left); `-1.0` if CW (right). */
    @JvmField var turretAnalogDirection: Double = 1.0
    @JvmField var turretAtPositionToleranceRadians: Double = Math.toRadians(3.0)
    @JvmField var turretMaxFireVelocityRadPerSec: Double = Math.toRadians(45.0)
    @JvmField var turretAnalogStaleTimeoutMs: Long = 100L
    @JvmField var turretPivotForwardMeters: Double = 0.0
    @JvmField var turretPivotLeftMeters: Double = 0.0

    // --- On-Turret Limelight 3A MegaTag 1 Cluster Pipelines ---
    @JvmField var useMegaTagClusterPipelines: Boolean = true
    @JvmField var cameraMountedOnTurret: Boolean = true
    /** Camera offsets relative to turret pivot when [cameraMountedOnTurret] is true (robot center otherwise). */
    @JvmField var cameraForwardOffsetMeters: Double = 0.0
    @JvmField var cameraLeftOffsetMeters: Double = 0.0
    @JvmField var cameraHeightMeters: Double = 0.36
    /** Upward tilt of the Limelight 3A optical axis (radians). Measure with a digital angle gauge during bring-up. */
    @JvmField var cameraPitchUpRadians: Double = 0.0
    @JvmField var cameraYawOffsetRadians: Double = 0.0
    @JvmField var minUprightAlignment: Double = BiobuzzAutoAimController.DEFAULT_MIN_UPRIGHT_ALIGNMENT
    @JvmField var minHiveOpeningHeightMeters: Double? = null
    /** Optional Hive-pivot sanity radius (e.g. `0.55 m`) once Pinpoint is zeroed on the physical field. */
    @JvmField var maxCameraDeviationFromHivePivotMeters: Double? = null
    /** Consecutive distinct camera frames required before Stage 2 camera fine-tune locks on (`2` prevents single-frame MegaTag glitches). */
    @JvmField var cameraConfirmFrames: Int = 2
    /** Max field-space jump (meters) between confirming frames for the same Hive cluster. */
    @JvmField var cameraConfirmGateMeters: Double = BiobuzzAutoAimController.DEFAULT_CAMERA_CONFIRM_GATE_METERS

    // --- Secondary Front Intake Limelight 3A (pollen ball homing for auto-calib & match intake) ---
    @JvmField var frontBallLimelightEnabled: Boolean = true
    @JvmField var frontBallLimelightName: String = "limelight_intake"
    @JvmField var frontBallLimelightPipelineIndex: Int = 0

    // --- Turret Tag Search Sweep (handles drifted odometry & tipped Hive cells) ---
    @JvmField var turretTagSearchEnabled: Boolean = true
    /** Delay (ms) on Stage 1 odometry before starting a bounded turret search sweep when no upright tags appear. */
    @JvmField var turretSearchStartDelayMs: Long = BiobuzzAutoAimController.DEFAULT_SEARCH_START_DELAY_MS
    /** Half-angle amplitude (radians) of the turret search sweep (`+/-35 deg` default). */
    @JvmField var turretSearchSweepAmplitudeRadians: Double = BiobuzzAutoAimController.DEFAULT_SEARCH_AMPLITUDE_RAD
    /** Sweep angular rate (rad/s) kept well below `maxTurretSlewRateForCameraRadPerSec` so tags lock cleanly mid-sweep. */
    @JvmField var turretSearchSweepRateRadPerSec: Double = BiobuzzAutoAimController.DEFAULT_SEARCH_SWEEP_RATE_RAD_PER_SEC
    /** Maximum active search duration (ms) before returning cleanly to Stage 1 odometry fallback (`0` = never time out). */
    @JvmField var turretSearchMaxDurationMs: Long = BiobuzzAutoAimController.DEFAULT_SEARCH_MAX_DURATION_MS

    // --- goBILDA Prism RGB Underbody / Lock-On Indicator Lights ---
    @JvmField var prismEnabled: Boolean = true
    /** HardwareMap name for the goBILDA Prism RGB LED Driver (SKU 3118-2855-0001) on I2C. */
    @JvmField var prismHardwareName: String = "prism"
    /** Default to I2C connector (7-bit address `0x38`); set `ConnectionMode.PWM` only if using a servo port. */
    @JvmField var prismConnectionMode: BiobuzzStatusLights.ConnectionMode = BiobuzzStatusLights.ConnectionMode.I2C
    /** 7-bit I2C address for the goBILDA Prism driver (default `0x38`). */
    @JvmField var prismI2cAddress: Int = FtcPrismDriverI2cIO.DEFAULT_I2C_ADDRESS

    // --- TeleOp Bumper-Flush Corner Wall Reset Geometry (half-field 1.8288 m minus robot half-extent 0.225 m) ---
    @JvmField var cornerResetCenterOffsetMeters: Double = 1.6038

    // --- Ballistic Launcher & Closed-Loop Flywheel Velocity Control ---
    @JvmField var nozzleForwardOffsetMeters: Double = BiobuzzBallisticSolver.DEFAULT_NOZZLE_FORWARD_METERS
    @JvmField var nozzleHeightMeters: Double = BiobuzzBallisticSolver.DEFAULT_NOZZLE_HEIGHT_METERS
    @JvmField var launchElevationDegrees: Double = BiobuzzBallisticSolver.DEFAULT_LAUNCH_ELEVATION_DEG
    @JvmField var maxLaunchSpeedMps: Double = BiobuzzBallisticSolver.DEFAULT_MAX_LAUNCH_SPEED_MPS
    /** Calibrated shoot-on-the-move time-of-flight lead multiplier (`1.0` = ideal vacuum ToF). */
    @JvmField var sotmLeadScale: Double = BiobuzzBallisticSolver.DEFAULT_SOTM_LEAD_SCALE
    /** Calibrated mechanical feeder release latency in seconds (measured via SOTM strafe calibration). */
    @JvmField var feederLaunchDelaySeconds: Double = BiobuzzBallisticSolver.DEFAULT_FEEDER_LAUNCH_DELAY_SECONDS
    @JvmField var flywheelEncoderTicksPerRev: Double = BiobuzzFlywheelController.DEFAULT_TICKS_PER_REV
    @JvmField var flywheelGearRatioMotorToWheel: Double = 1.0
    @JvmField var flywheelClosedLoopEnabled: Boolean = true
    /** Use [BiobuzzFlywheelController.SyncMode.INDEPENDENT_SHAFTS] for separate opposing wheels, or `MECHANICALLY_COUPLED` for a shared shaft/belt. */
    @JvmField var flywheelSyncMode: BiobuzzFlywheelController.SyncMode = BiobuzzFlywheelController.SyncMode.INDEPENDENT_SHAFTS
    /** Keep `1.0` for matched dual-wheel RPM; never vary this dynamically for trajectory adjustment. */
    @JvmField var flywheelSecondarySpeedRatio: Double = 1.0
    @JvmField var flywheelUseShotTableOverride: Boolean = false
    @JvmField var flywheelKsVolts: Double = BiobuzzFlywheelController.DEFAULT_KS_VOLTS
    @JvmField var flywheelKvVoltsPerRpm: Double = BiobuzzFlywheelController.DEFAULT_KV_VOLTS_PER_RPM
    @JvmField var flywheelKpVoltsPerRpm: Double = BiobuzzFlywheelController.DEFAULT_KP_VOLTS_PER_RPM
    @JvmField var flywheelKSyncVoltsPerRpm: Double = BiobuzzFlywheelController.DEFAULT_KSYNC_VOLTS_PER_RPM
    @JvmField var flywheelSpeedToleranceRpm: Double = BiobuzzFlywheelController.DEFAULT_SPEED_TOLERANCE_RPM
    @JvmField var flywheelMaxSyncErrorRpm: Double = BiobuzzFlywheelController.DEFAULT_MAX_SYNC_ERROR_RPM
    @JvmField var flywheelSyncFaultThresholdRpm: Double = BiobuzzFlywheelController.DEFAULT_SYNC_FAULT_THRESHOLD_RPM
    @JvmField var shotTable: BiobuzzShotTable = BiobuzzShotTable.defaultBallisticTable()

    fun createSolver(): BiobuzzBallisticSolver = BiobuzzBallisticSolver(
        nozzleForwardOffsetMeters = nozzleForwardOffsetMeters,
        nozzleHeightMeters = nozzleHeightMeters,
        launchElevationDegrees = launchElevationDegrees,
        maxLaunchSpeedMps = maxLaunchSpeedMps,
        sotmLeadScale = sotmLeadScale,
        feederLaunchDelaySeconds = feederLaunchDelaySeconds,
    )

    fun createTurretController(): AxonTurretServoController = AxonTurretServoController(
        centerServoPosition = turretCenterServoPosition,
        turretRadiansPerServoUnit = turretRadiansPerServoUnit,
        servoDirection = turretServoDirection,
        minTurretAngleRadians = turretMinAngleRadians,
        maxTurretAngleRadians = turretMaxAngleRadians,
        analogCenterVolts = turretAnalogCenterVolts,
        turretRadiansPerVolt = turretRadiansPerVolt,
        analogDirection = turretAnalogDirection,
        positionToleranceRadians = turretAtPositionToleranceRadians,
        maxFireVelocityRadPerSec = turretMaxFireVelocityRadPerSec,
        feedbackTimeoutMs = turretAnalogStaleTimeoutMs,
    )

    @JvmOverloads
    fun createAutoAimController(
        solver: BiobuzzBallisticSolver = createSolver(),
        turretCameraActive: Boolean = false,
    ): BiobuzzAutoAimController = BiobuzzAutoAimController(
        solver = solver,
        cameraForwardOffsetMeters = cameraForwardOffsetMeters,
        cameraLeftOffsetMeters = cameraLeftOffsetMeters,
        cameraHeightMeters = cameraHeightMeters,
        cameraPitchUpRadians = cameraPitchUpRadians,
        cameraYawOffsetRadians = cameraYawOffsetRadians,
        minUprightAlignment = minUprightAlignment,
        minHiveOpeningHeightMeters = minHiveOpeningHeightMeters,
        maxCameraDeviationFromHivePivotMeters = maxCameraDeviationFromHivePivotMeters,
        cameraMountedOnTurret = cameraMountedOnTurret && turretEnabled && turretCameraActive,
        turretPivotForwardMeters = turretPivotForwardMeters,
        turretPivotLeftMeters = turretPivotLeftMeters,
        cameraConfirmFrames = if (turretCameraActive) cameraConfirmFrames else 1,
        cameraConfirmGateMeters = cameraConfirmGateMeters,
        enableTurretTagSearch = turretCameraActive && turretTagSearchEnabled,
        searchStartDelayMs = turretSearchStartDelayMs,
        searchSweepAmplitudeRadians = turretSearchSweepAmplitudeRadians,
        searchSweepRateRadPerSec = turretSearchSweepRateRadPerSec,
        searchMaxDurationMs = turretSearchMaxDurationMs,
    )

    fun createFlywheelController(): BiobuzzFlywheelController = BiobuzzFlywheelController(
        shotTable = shotTable,
        encoderTicksPerRevolution = flywheelEncoderTicksPerRev,
        gearRatioMotorToWheel = flywheelGearRatioMotorToWheel,
        useClosedLoopVelocity = flywheelClosedLoopEnabled,
        syncMode = flywheelSyncMode,
        secondarySpeedRatio = flywheelSecondarySpeedRatio,
        kSVolts = flywheelKsVolts,
        kVVoltsPerRpm = flywheelKvVoltsPerRpm,
        kPVoltsPerRpm = flywheelKpVoltsPerRpm,
        kSyncVoltsPerRpm = flywheelKSyncVoltsPerRpm,
        speedToleranceRpm = flywheelSpeedToleranceRpm,
        maxSyncErrorRpm = flywheelMaxSyncErrorRpm,
        syncFaultThresholdRpm = flywheelSyncFaultThresholdRpm,
        useShotTableOverride = flywheelUseShotTableOverride,
    )
}
