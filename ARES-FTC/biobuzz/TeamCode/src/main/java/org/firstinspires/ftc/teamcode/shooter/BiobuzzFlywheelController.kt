// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.shooter

import com.areslib.control.ballistics.BiobuzzBallisticSolver
import kotlin.math.abs

/**
 * Calibration entry mapping horizontal nozzle-to-target distance (meters) to target flywheel speed
 * (RPM) and nominal 12 V command voltage.
 */
data class BiobuzzShotPoint(
    val distanceMeters: Double,
    val targetRpm: Double,
    val nominalVoltage: Double,
) {
    init {
        require(distanceMeters.isFinite() && distanceMeters > 0.0) { "distanceMeters must be > 0, got $distanceMeters" }
        require(targetRpm.isFinite() && targetRpm > 0.0) { "targetRpm must be > 0, got $targetRpm" }
        require(nominalVoltage.isFinite() && nominalVoltage in 0.0..12.0) {
            "nominalVoltage must be in 0..12, got $nominalVoltage"
        }
    }
}

/**
 * Zero-GC piecewise-linear distance-to-RPM / voltage shot lookup table for BIOBUZZ Hive and Flower
 * shots.
 *
 * Pre-populated from the canonical BIOBUZZ ballistic physics (`60 deg` elevation, `5.8 m/s` at
 * `12 V`). On the real robot, measure 3-5 shooting distances on the field and replace the points
 * in [org.firstinspires.ftc.teamcode.config.BiobuzzHardwareConfig] without touching aiming code.
 */
class BiobuzzShotTable(
    hivePoints: List<BiobuzzShotPoint>,
    flowerPoints: List<BiobuzzShotPoint>,
) {
    private val hiveDistances: DoubleArray
    private val hiveRpms: DoubleArray
    private val hiveVoltages: DoubleArray

    private val flowerDistances: DoubleArray
    private val flowerRpms: DoubleArray
    private val flowerVoltages: DoubleArray

    init {
        require(hivePoints.isNotEmpty()) { "hivePoints must not be empty" }
        require(flowerPoints.isNotEmpty()) { "flowerPoints must not be empty" }
        val sortedHive = hivePoints.sortedBy { it.distanceMeters }
        val sortedFlower = flowerPoints.sortedBy { it.distanceMeters }
        hiveDistances = DoubleArray(sortedHive.size) { sortedHive[it].distanceMeters }
        hiveRpms = DoubleArray(sortedHive.size) { sortedHive[it].targetRpm }
        hiveVoltages = DoubleArray(sortedHive.size) { sortedHive[it].nominalVoltage }

        flowerDistances = DoubleArray(sortedFlower.size) { sortedFlower[it].distanceMeters }
        flowerRpms = DoubleArray(sortedFlower.size) { sortedFlower[it].targetRpm }
        flowerVoltages = DoubleArray(sortedFlower.size) { sortedFlower[it].nominalVoltage }
    }

    /** Preallocated lookup output buffer for zero-GC control loops. */
    val reusableLookup: ShotLookup = ShotLookup()

    class ShotLookup {
        var distanceMeters: Double = 0.0
        var targetRpm: Double = 0.0
        var nominalVoltage: Double = 0.0
        var clampedToTableBounds: Boolean = false
    }

    @JvmOverloads
    fun lookupHive(
        horizontalNozzleDistanceMeters: Double,
        out: ShotLookup = reusableLookup,
    ): ShotLookup = interpolate(
        distance = horizontalNozzleDistanceMeters,
        distances = hiveDistances,
        rpms = hiveRpms,
        voltages = hiveVoltages,
        out = out,
    )

    @JvmOverloads
    fun lookupFlower(
        horizontalNozzleDistanceMeters: Double,
        out: ShotLookup = reusableLookup,
    ): ShotLookup = interpolate(
        distance = horizontalNozzleDistanceMeters,
        distances = flowerDistances,
        rpms = flowerRpms,
        voltages = flowerVoltages,
        out = out,
    )

    private fun interpolate(
        distance: Double,
        distances: DoubleArray,
        rpms: DoubleArray,
        voltages: DoubleArray,
        out: ShotLookup,
    ): ShotLookup {
        out.distanceMeters = distance
        val last = distances.size - 1
        if (!distance.isFinite() || distance <= distances[0]) {
            out.targetRpm = rpms[0]
            out.nominalVoltage = voltages[0]
            out.clampedToTableBounds = true
            return out
        }
        if (distance >= distances[last]) {
            out.targetRpm = rpms[last]
            out.nominalVoltage = voltages[last]
            out.clampedToTableBounds = true
            return out
        }
        var upper = 1
        while (upper < last && distances[upper] < distance) {
            upper++
        }
        val lower = upper - 1
        val span = distances[upper] - distances[lower]
        val alpha = if (span > 1e-9) (distance - distances[lower]) / span else 0.0
        out.targetRpm = rpms[lower] + alpha * (rpms[upper] - rpms[lower])
        out.nominalVoltage = voltages[lower] + alpha * (voltages[upper] - voltages[lower])
        out.clampedToTableBounds = false
        return out
    }

    companion object {
        /**
         * Default shot table derived directly from [BiobuzzBallisticSolver] (`60 deg` elevation,
         * `5.8 m/s` at `12 V`, assuming [maxFlywheelRpmAt12V] nominal wheel speed at 12 V).
         */
        @JvmStatic
        @JvmOverloads
        fun defaultBallisticTable(
            solver: BiobuzzBallisticSolver = BiobuzzBallisticSolver(),
            maxFlywheelRpmAt12V: Double = DEFAULT_MAX_FLYWHEEL_RPM_AT_12V,
        ): BiobuzzShotTable {
            val hivePoints = buildList {
                val sampleDistances = doubleArrayOf(1.32, 1.45, 1.60, 1.75, 1.90)
                for (d in sampleDistances) {
                    val v = requiredVoltageForNozzleDistance(
                        solver = solver,
                        nozzleDistanceMeters = d,
                        targetZMeters = BiobuzzBallisticSolver.HIVE_POLLEN_ENTRY_HEIGHT_METERS,
                    )
                    add(BiobuzzShotPoint(d, maxFlywheelRpmAt12V * (v / 12.0), v))
                }
            }
            val flowerPoints = buildList {
                val sampleDistances = doubleArrayOf(0.55, 0.85, 1.15, 1.45, 1.80)
                for (d in sampleDistances) {
                    val v = requiredVoltageForNozzleDistance(
                        solver = solver,
                        nozzleDistanceMeters = d,
                        targetZMeters = BiobuzzBallisticSolver.FLOWER_POLLEN_ENTRY_HEIGHT_METERS,
                    )
                    add(BiobuzzShotPoint(d, maxFlywheelRpmAt12V * (v / 12.0), v))
                }
            }
            return BiobuzzShotTable(hivePoints = hivePoints, flowerPoints = flowerPoints)
        }

        private fun requiredVoltageForNozzleDistance(
            solver: BiobuzzBallisticSolver,
            nozzleDistanceMeters: Double,
            targetZMeters: Double,
        ): Double {
            val centerDistance = nozzleDistanceMeters + solver.nozzleForwardOffsetMeters
            val sol = solver.solveShot(
                robotPose = com.areslib.math.geometry.Pose2d(0.0, 0.0, com.areslib.math.geometry.Rotation2d(0.0)),
                targetX = centerDistance,
                targetY = 0.0,
                targetZ = targetZMeters,
            )
            return if (sol.isValid) sol.recommendedFlywheelVoltage.coerceIn(0.0, 12.0) else 12.0
        }

        /** Nominal goBILDA 6000 RPM Yellow Jacket (1:1) loaded flywheel baseline at 12 V. */
        const val DEFAULT_MAX_FLYWHEEL_RPM_AT_12V: Double = 4800.0
    }
}

/**
 * Zero-GC closed-loop dual-flywheel velocity, synchronization, and battery voltage compensation
 * controller.
 *
 * Supports two independent flywheel motors (`flywheel` + `flywheel2`):
 * - [SyncMode.INDEPENDENT_SHAFTS] (default): Each motor runs its own closed-loop RPM controller
 *   with shared battery-voltage compensation plus a gentle cross-coupling recovery trim
 *   ([kSyncVoltsPerRpm]) so both wheels spin up and recover in lockstep. The feeder only unlocks
 *   when **both** wheels are within [speedToleranceRpm] AND their wheel-to-wheel speed difference
 *   is within [maxSyncErrorRpm].
 * - [SyncMode.MECHANICALLY_COUPLED]: Computes a single shared closed-loop voltage from the average
 *   of both encoders so the two motors never fight on a shared shaft/belt, while monitoring encoder
 *   divergence for [DualFlywheelCommand.hasSyncFault].
 */
class BiobuzzFlywheelController @JvmOverloads constructor(
    val shotTable: BiobuzzShotTable = BiobuzzShotTable.defaultBallisticTable(),
    val encoderTicksPerRevolution: Double = DEFAULT_TICKS_PER_REV,
    val gearRatioMotorToWheel: Double = 1.0,
    val useClosedLoopVelocity: Boolean = true,
    val syncMode: SyncMode = SyncMode.INDEPENDENT_SHAFTS,
    /** Secondary wheel target speed ratio (`1.0` = matched RPM; keep `1.0` for left/right pairs). */
    val secondarySpeedRatio: Double = 1.0,
    val kSVolts: Double = DEFAULT_KS_VOLTS,
    val kVVoltsPerRpm: Double = DEFAULT_KV_VOLTS_PER_RPM,
    val kPVoltsPerRpm: Double = DEFAULT_KP_VOLTS_PER_RPM,
    /** Cross-coupling trim (V/RPM) nudging the lagging wheel up and leading wheel down in independent mode. */
    val kSyncVoltsPerRpm: Double = DEFAULT_KSYNC_VOLTS_PER_RPM,
    val speedToleranceRpm: Double = DEFAULT_SPEED_TOLERANCE_RPM,
    /** Maximum allowed speed difference (`|rpm1 - rpm2 / secondarySpeedRatio|`) before blocking feeder. */
    val maxSyncErrorRpm: Double = DEFAULT_MAX_SYNC_ERROR_RPM,
    /** Divergence threshold (RPM) that flags [DualFlywheelCommand.hasSyncFault] (stalled motor / loose coupler). */
    val syncFaultThresholdRpm: Double = DEFAULT_SYNC_FAULT_THRESHOLD_RPM,
    val voltageToleranceVolts: Double = DEFAULT_VOLTAGE_TOLERANCE_VOLTS,
    val nominalBatteryVoltage: Double = NOMINAL_BATTERY_VOLTAGE,
    val minSafeBatteryVoltage: Double = MIN_BATTERY_COMP_VOLTAGE,
    val maxSafeBatteryVoltage: Double = MAX_BATTERY_COMP_VOLTAGE,
    val useShotTableOverride: Boolean = false,
) {
    enum class SyncMode {
        /** Two independent wheel shafts (e.g., opposing left/right or top/bottom wheels). */
        INDEPENDENT_SHAFTS,
        /** Two motors driving one shared shaft, belt, or gearbox. */
        MECHANICALLY_COUPLED,
    }

    init {
        require(encoderTicksPerRevolution.isFinite() && encoderTicksPerRevolution > 0.0)
        require(gearRatioMotorToWheel.isFinite() && gearRatioMotorToWheel > 0.0)
        require(secondarySpeedRatio.isFinite() && secondarySpeedRatio > 0.1)
        require(kSVolts.isFinite() && kSVolts >= 0.0)
        require(kVVoltsPerRpm.isFinite() && kVVoltsPerRpm >= 0.0)
        require(kPVoltsPerRpm.isFinite() && kPVoltsPerRpm >= 0.0)
        require(kSyncVoltsPerRpm.isFinite() && kSyncVoltsPerRpm >= 0.0)
        require(speedToleranceRpm.isFinite() && speedToleranceRpm > 0.0)
        require(maxSyncErrorRpm.isFinite() && maxSyncErrorRpm > 0.0)
        require(syncFaultThresholdRpm.isFinite() && syncFaultThresholdRpm >= maxSyncErrorRpm)
        require(voltageToleranceVolts.isFinite() && voltageToleranceVolts >= 0.0)
        require(nominalBatteryVoltage.isFinite() && nominalBatteryVoltage > 0.0)
    }

    /** Preallocated single-motor command buffer (kept for single-motor callers/tests). */
    val reusableCommand: FlywheelCommand = FlywheelCommand()

    /** Preallocated dual-motor command buffer for zero-GC control loops. */
    val reusableDualCommand: DualFlywheelCommand = DualFlywheelCommand()

    class FlywheelCommand {
        var commandedVoltage: Double = 0.0
        var targetRpm: Double = 0.0
        var measuredRpm: Double = 0.0
        var rpmError: Double = 0.0
        var batteryCompensationScale: Double = 1.0
        var usedClosedLoopEncoder: Boolean = false
        var isAtSpeed: Boolean = false

        fun clear() {
            commandedVoltage = 0.0
            targetRpm = 0.0
            measuredRpm = 0.0
            rpmError = 0.0
            batteryCompensationScale = 1.0
            usedClosedLoopEncoder = false
            isAtSpeed = false
        }
    }

    class DualFlywheelCommand {
        var primaryVoltage: Double = 0.0
        var secondaryVoltage: Double = 0.0
        var primaryTargetRpm: Double = 0.0
        var secondaryTargetRpm: Double = 0.0
        var primaryMeasuredRpm: Double = 0.0
        var secondaryMeasuredRpm: Double = 0.0
        /** Signed normalized wheel mismatch: `primaryMeasuredRpm - secondaryMeasuredRpm / secondarySpeedRatio`. */
        var syncErrorRpm: Double = 0.0
        var batteryCompensationScale: Double = 1.0
        var usedClosedLoopEncoder: Boolean = false
        var primaryAtSpeed: Boolean = false
        var secondaryAtSpeed: Boolean = false
        var isSynced: Boolean = false
        var hasSyncFault: Boolean = false
        /** True only when both wheels are at speed, synced within tolerance, and fault-free. */
        var isReadyToFire: Boolean = false

        fun clear() {
            primaryVoltage = 0.0
            secondaryVoltage = 0.0
            primaryTargetRpm = 0.0
            secondaryTargetRpm = 0.0
            primaryMeasuredRpm = 0.0
            secondaryMeasuredRpm = 0.0
            syncErrorRpm = 0.0
            batteryCompensationScale = 1.0
            usedClosedLoopEncoder = false
            primaryAtSpeed = false
            secondaryAtSpeed = false
            isSynced = false
            hasSyncFault = false
            isReadyToFire = false
        }
    }

    /** Converts FTC `DcMotorEx.getVelocity()` (ticks/s) to flywheel wheel RPM. */
    fun ticksPerSecondToRpm(ticksPerSecond: Double): Double {
        if (!ticksPerSecond.isFinite()) return 0.0
        return (ticksPerSecond / encoderTicksPerRevolution) * 60.0 / gearRatioMotorToWheel
    }

    /** Converts flywheel wheel RPM to motor encoder ticks/s. */
    fun rpmToTicksPerSecond(rpm: Double): Double {
        if (!rpm.isFinite()) return 0.0
        return (rpm * gearRatioMotorToWheel / 60.0) * encoderTicksPerRevolution
    }

    /**
     * Computes synced dual-motor battery-compensated commands for a solved ballistic shot.
     */
    @JvmOverloads
    fun computeDualForShot(
        solution: BiobuzzBallisticSolver.BallisticSolution,
        targetFlower: Boolean,
        primaryMeasuredTicksPerSec: Double,
        secondaryMeasuredTicksPerSec: Double,
        primaryAppliedVoltage: Double,
        secondaryAppliedVoltage: Double,
        batteryVoltage: Double = nominalBatteryVoltage,
        encoderFeedbackAvailable: Boolean = abs(primaryMeasuredTicksPerSec) > 1.0 || abs(secondaryMeasuredTicksPerSec) > 1.0,
        out: DualFlywheelCommand = reusableDualCommand,
    ): DualFlywheelCommand {
        if (!solution.isValid) {
            out.clear()
            return out
        }
        val lookup = if (targetFlower) {
            shotTable.lookupFlower(solution.horizontalNozzleDistanceMeters)
        } else {
            shotTable.lookupHive(solution.horizontalNozzleDistanceMeters)
        }
        val nominalVoltage = if (useShotTableOverride) lookup.nominalVoltage else solution.recommendedFlywheelVoltage
        val targetRpm = if (useShotTableOverride) {
            lookup.targetRpm
        } else {
            BiobuzzShotTable.DEFAULT_MAX_FLYWHEEL_RPM_AT_12V * (nominalVoltage / 12.0).coerceIn(0.0, 1.0)
        }
        return computeDualForTarget(
            targetRpm = targetRpm,
            nominalVoltage = nominalVoltage,
            primaryMeasuredTicksPerSec = primaryMeasuredTicksPerSec,
            secondaryMeasuredTicksPerSec = secondaryMeasuredTicksPerSec,
            primaryAppliedVoltage = primaryAppliedVoltage,
            secondaryAppliedVoltage = secondaryAppliedVoltage,
            batteryVoltage = batteryVoltage,
            encoderFeedbackAvailable = encoderFeedbackAvailable,
            out = out,
        )
    }

    /**
     * Computes synced dual-motor battery-compensated commands for an explicit [targetRpm] and
     * [nominalVoltage].
     */
    @JvmOverloads
    fun computeDualForTarget(
        targetRpm: Double,
        nominalVoltage: Double,
        primaryMeasuredTicksPerSec: Double,
        secondaryMeasuredTicksPerSec: Double,
        primaryAppliedVoltage: Double,
        secondaryAppliedVoltage: Double,
        batteryVoltage: Double = nominalBatteryVoltage,
        encoderFeedbackAvailable: Boolean = abs(primaryMeasuredTicksPerSec) > 1.0 || abs(secondaryMeasuredTicksPerSec) > 1.0,
        out: DualFlywheelCommand = reusableDualCommand,
    ): DualFlywheelCommand {
        if (!targetRpm.isFinite() || targetRpm <= 0.0 || !nominalVoltage.isFinite() || nominalVoltage <= 0.0) {
            out.clear()
            return out
        }

        val safeBattery = if (batteryVoltage.isFinite() && batteryVoltage > 1.0) {
            batteryVoltage.coerceIn(minSafeBatteryVoltage, maxSafeBatteryVoltage)
        } else {
            nominalBatteryVoltage
        }
        val compScale = nominalBatteryVoltage / safeBattery
        val rpm1 = ticksPerSecondToRpm(primaryMeasuredTicksPerSec)
        val rpm2 = ticksPerSecondToRpm(secondaryMeasuredTicksPerSec)
        val target1 = targetRpm
        val target2 = targetRpm * secondarySpeedRatio
        val normalizedRpm2 = rpm2 / secondarySpeedRatio
        val syncError = rpm1 - normalizedRpm2

        out.primaryTargetRpm = target1
        out.secondaryTargetRpm = target2
        out.primaryMeasuredRpm = rpm1
        out.secondaryMeasuredRpm = rpm2
        out.syncErrorRpm = syncError
        out.batteryCompensationScale = compScale

        if (useClosedLoopVelocity && encoderFeedbackAvailable) {
            out.usedClosedLoopEncoder = true
            when (syncMode) {
                SyncMode.INDEPENDENT_SHAFTS -> {
                    val err1 = target1 - rpm1
                    val err2 = target2 - rpm2
                    // Cross-coupling trim: if wheel 1 is slower than wheel 2 (syncError < 0),
                    // boost wheel 1 slightly and trim wheel 2 slightly so they converge together.
                    val syncTrim = kSyncVoltsPerRpm * syncError
                    val raw1 = kSVolts + kVVoltsPerRpm * target1 + kPVoltsPerRpm * err1 - syncTrim
                    val raw2 = kSVolts + kVVoltsPerRpm * target2 + kPVoltsPerRpm * err2 + syncTrim
                    out.primaryVoltage = (raw1 * compScale).coerceIn(0.0, 12.0)
                    out.secondaryVoltage = (raw2 * compScale).coerceIn(0.0, 12.0)
                }
                SyncMode.MECHANICALLY_COUPLED -> {
                    val avgRpm = 0.5 * (rpm1 + normalizedRpm2)
                    val errAvg = target1 - avgRpm
                    val sharedVolts = ((kSVolts + kVVoltsPerRpm * target1 + kPVoltsPerRpm * errAvg) * compScale)
                        .coerceIn(0.0, 12.0)
                    out.primaryVoltage = sharedVolts
                    out.secondaryVoltage = sharedVolts
                }
            }
            out.primaryAtSpeed = abs(target1 - rpm1) <= speedToleranceRpm
            out.secondaryAtSpeed = abs(target2 - rpm2) <= speedToleranceRpm
            out.isSynced = abs(syncError) <= maxSyncErrorRpm
            out.hasSyncFault = abs(syncError) > syncFaultThresholdRpm
            out.isReadyToFire = out.primaryAtSpeed && out.secondaryAtSpeed && out.isSynced && !out.hasSyncFault
        } else {
            // Desktop simulation or unencoded bench fallback: command matched battery-compensated voltages.
            val target1Volts = (nominalVoltage * compScale).coerceIn(0.0, 12.0)
            val target2Volts = (nominalVoltage * secondarySpeedRatio * compScale).coerceIn(0.0, 12.0)
            out.primaryVoltage = target1Volts
            out.secondaryVoltage = target2Volts
            out.usedClosedLoopEncoder = false
            out.primaryAtSpeed = primaryAppliedVoltage.isFinite() &&
                primaryAppliedVoltage >= (target1Volts - voltageToleranceVolts).coerceAtLeast(0.5)
            out.secondaryAtSpeed = secondaryAppliedVoltage.isFinite() &&
                secondaryAppliedVoltage >= (target2Volts - voltageToleranceVolts).coerceAtLeast(0.5)
            out.isSynced = out.primaryAtSpeed && out.secondaryAtSpeed
            out.hasSyncFault = false
            out.isReadyToFire = out.primaryAtSpeed && out.secondaryAtSpeed
        }
        return out
    }

    /** Single-motor convenience wrapper for tests and single-wheel diagnostics. */
    @JvmOverloads
    fun computeForShot(
        solution: BiobuzzBallisticSolver.BallisticSolution,
        targetFlower: Boolean,
        measuredTicksPerSecond: Double,
        appliedFlywheelVoltage: Double,
        batteryVoltage: Double = nominalBatteryVoltage,
        encoderFeedbackAvailable: Boolean = abs(measuredTicksPerSecond) > 1.0,
        out: FlywheelCommand = reusableCommand,
    ): FlywheelCommand {
        val dual = computeDualForShot(
            solution = solution,
            targetFlower = targetFlower,
            primaryMeasuredTicksPerSec = measuredTicksPerSecond,
            secondaryMeasuredTicksPerSec = measuredTicksPerSecond * secondarySpeedRatio,
            primaryAppliedVoltage = appliedFlywheelVoltage,
            secondaryAppliedVoltage = appliedFlywheelVoltage,
            batteryVoltage = batteryVoltage,
            encoderFeedbackAvailable = encoderFeedbackAvailable,
        )
        return copyDualToSingle(dual, out)
    }

    /** Single-motor convenience wrapper for explicit RPM targets. */
    @JvmOverloads
    fun computeForTarget(
        targetRpm: Double,
        nominalVoltage: Double,
        measuredTicksPerSecond: Double,
        appliedFlywheelVoltage: Double,
        batteryVoltage: Double = nominalBatteryVoltage,
        encoderFeedbackAvailable: Boolean = abs(measuredTicksPerSecond) > 1.0,
        out: FlywheelCommand = reusableCommand,
    ): FlywheelCommand {
        val dual = computeDualForTarget(
            targetRpm = targetRpm,
            nominalVoltage = nominalVoltage,
            primaryMeasuredTicksPerSec = measuredTicksPerSecond,
            secondaryMeasuredTicksPerSec = measuredTicksPerSecond * secondarySpeedRatio,
            primaryAppliedVoltage = appliedFlywheelVoltage,
            secondaryAppliedVoltage = appliedFlywheelVoltage,
            batteryVoltage = batteryVoltage,
            encoderFeedbackAvailable = encoderFeedbackAvailable,
        )
        return copyDualToSingle(dual, out)
    }

    private fun copyDualToSingle(dual: DualFlywheelCommand, out: FlywheelCommand): FlywheelCommand {
        out.commandedVoltage = dual.primaryVoltage
        out.targetRpm = dual.primaryTargetRpm
        out.measuredRpm = dual.primaryMeasuredRpm
        out.rpmError = dual.primaryTargetRpm - dual.primaryMeasuredRpm
        out.batteryCompensationScale = dual.batteryCompensationScale
        out.usedClosedLoopEncoder = dual.usedClosedLoopEncoder
        out.isAtSpeed = dual.primaryAtSpeed
        return out
    }

    companion object {
        /** goBILDA 6000 RPM Yellow Jacket (1:1) encoder resolution: 28 ticks/rev. */
        const val DEFAULT_TICKS_PER_REV: Double = 28.0
        const val DEFAULT_KS_VOLTS: Double = 0.35
        const val DEFAULT_KV_VOLTS_PER_RPM: Double = (12.0 - DEFAULT_KS_VOLTS) / BiobuzzShotTable.DEFAULT_MAX_FLYWHEEL_RPM_AT_12V
        const val DEFAULT_KP_VOLTS_PER_RPM: Double = 0.0025
        const val DEFAULT_KSYNC_VOLTS_PER_RPM: Double = 0.0005
        const val DEFAULT_SPEED_TOLERANCE_RPM: Double = 120.0
        const val DEFAULT_MAX_SYNC_ERROR_RPM: Double = 150.0
        const val DEFAULT_SYNC_FAULT_THRESHOLD_RPM: Double = 500.0
        const val DEFAULT_VOLTAGE_TOLERANCE_VOLTS: Double = 0.5
        const val NOMINAL_BATTERY_VOLTAGE: Double = 12.0
        const val MIN_BATTERY_COMP_VOLTAGE: Double = 9.5
        const val MAX_BATTERY_COMP_VOLTAGE: Double = 14.5
    }
}
