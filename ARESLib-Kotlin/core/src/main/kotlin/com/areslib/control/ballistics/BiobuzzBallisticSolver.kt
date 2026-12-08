package com.areslib.control.ballistics

import com.areslib.hardware.vision.ClusterTargetSnapshot
import com.areslib.math.geometry.Pose2d
import com.areslib.math.wrapAngle
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Zero-GC 3D projectile ballistic and shoot-on-the-move lead solver for FTC BIOBUZZ.
 *
 * Models the exact projectile kinematics of the BIOBUZZ launcher:
 * - Release nozzle at [nozzleForwardOffsetMeters] (`0.28 m`) ahead of robot center and height
 *   [nozzleHeightMeters] (`0.36 m`).
 * - Fixed launch elevation angle [launchElevationRadians] (`60°` default) with maximum launch speed
 *   [maxLaunchSpeedMps] (`5.8 m/s` at `12.0 V`).
 * - Receiver entry must occur on the **descending arc** ($v_z(T) < 0$) at the target receiver plane:
 *   - Flower mouth plane: $z_{\text{flower}} = 0.5461 + r_{\text{ball}}$ (`~0.5817 m` for pollen).
 *   - Hive active cell opening plane: $z_{\text{hive}} = 1.46 + r_{\text{ball}}$ (`~1.4956 m` for pollen).
 *
 * All hot-path methods populate a preallocated [BallisticSolution] or [LandingPrediction] instance
 * with zero heap allocations.
 */
class BiobuzzBallisticSolver(
    val nozzleForwardOffsetMeters: Double = DEFAULT_NOZZLE_FORWARD_METERS,
    val nozzleHeightMeters: Double = DEFAULT_NOZZLE_HEIGHT_METERS,
    val launchElevationDegrees: Double = DEFAULT_LAUNCH_ELEVATION_DEG,
    val maxLaunchSpeedMps: Double = DEFAULT_MAX_LAUNCH_SPEED_MPS,
    val maxFlywheelVoltage: Double = MAX_FLYWHEEL_VOLTAGE,
    val gravityMps2: Double = DEFAULT_GRAVITY_MPS2,
) {
    init {
        require(nozzleForwardOffsetMeters.isFinite() && nozzleForwardOffsetMeters >= 0.0)
        require(nozzleHeightMeters.isFinite() && nozzleHeightMeters >= 0.0)
        require(launchElevationDegrees.isFinite() && launchElevationDegrees in 5.0..85.0)
        require(maxLaunchSpeedMps.isFinite() && maxLaunchSpeedMps > 0.1)
        require(maxFlywheelVoltage.isFinite() && maxFlywheelVoltage > 0.1)
        require(gravityMps2.isFinite() && gravityMps2 > 0.1)
    }

    val launchElevationRadians: Double = Math.toRadians(launchElevationDegrees)
    private val cosElevation: Double = cos(launchElevationRadians)
    private val sinElevation: Double = sin(launchElevationRadians)
    private val tanElevation: Double = tan(launchElevationRadians)

    /** Preallocated solution buffer for zero-GC control loops. */
    val reusableSolution: BallisticSolution = BallisticSolution()

    /** Preallocated landing prediction buffer for zero-GC telemetry/HUD loops. */
    val reusableLanding: LandingPrediction = LandingPrediction()

    /** Preallocated 2-element `[fieldX, fieldY]` scratch buffer for zero-GC cluster projection. */
    private val clusterFieldXY = DoubleArray(2)

    /**
     * Mutable container holding the output of [solveShot] or [solveClusterShot].
     */
    class BallisticSolution {
        var isValid: Boolean = false
        var isDescendingArc: Boolean = false
        var isWithinVoltageBounds: Boolean = false
        var aimHeadingRadians: Double = 0.0
        var headingErrorRadians: Double = 0.0
        var requiredLaunchSpeedMps: Double = 0.0
        var recommendedFlywheelVoltage: Double = 0.0
        var timeOfFlightSeconds: Double = 0.0
        var verticalEntryVelocityMps: Double = 0.0
        var horizontalNozzleDistanceMeters: Double = 0.0
        var virtualTargetX: Double = 0.0
        var virtualTargetY: Double = 0.0
        var targetZ: Double = 0.0

        fun clear() {
            isValid = false
            isDescendingArc = false
            isWithinVoltageBounds = false
            aimHeadingRadians = 0.0
            headingErrorRadians = 0.0
            requiredLaunchSpeedMps = 0.0
            recommendedFlywheelVoltage = 0.0
            timeOfFlightSeconds = 0.0
            verticalEntryVelocityMps = 0.0
            horizontalNozzleDistanceMeters = 0.0
            virtualTargetX = 0.0
            virtualTargetY = 0.0
            targetZ = 0.0
        }

        fun copyFrom(other: BallisticSolution) {
            isValid = other.isValid
            isDescendingArc = other.isDescendingArc
            isWithinVoltageBounds = other.isWithinVoltageBounds
            aimHeadingRadians = other.aimHeadingRadians
            headingErrorRadians = other.headingErrorRadians
            requiredLaunchSpeedMps = other.requiredLaunchSpeedMps
            recommendedFlywheelVoltage = other.recommendedFlywheelVoltage
            timeOfFlightSeconds = other.timeOfFlightSeconds
            verticalEntryVelocityMps = other.verticalEntryVelocityMps
            horizontalNozzleDistanceMeters = other.horizontalNozzleDistanceMeters
            virtualTargetX = other.virtualTargetX
            virtualTargetY = other.virtualTargetY
            targetZ = other.targetZ
        }
    }

    /**
     * Mutable container holding the output of [predictLandingPoint].
     */
    class LandingPrediction {
        var reachesTargetHeight: Boolean = false
        var landingX: Double = 0.0
        var landingY: Double = 0.0
        var targetZ: Double = 0.0
        var timeOfFlightSeconds: Double = 0.0
        var verticalImpactVelocityMps: Double = 0.0
        var apexHeightMeters: Double = 0.0

        fun clear() {
            reachesTargetHeight = false
            landingX = 0.0
            landingY = 0.0
            targetZ = 0.0
            timeOfFlightSeconds = 0.0
            verticalImpactVelocityMps = 0.0
            apexHeightMeters = 0.0
        }
    }

    /**
     * Solves the 3D ballistic trajectory and moving-robot velocity lead for a field-space target
     * $([targetX], [targetY], [targetZ])$.
     *
     * Uses 2 fixed-point lead-compensation iterations to account for robot translational velocity
     * $([robotVxMps], [robotVyMps])$ without heap allocation.
     */
    @JvmOverloads
    fun solveShot(
        robotPose: Pose2d,
        targetX: Double,
        targetY: Double,
        targetZ: Double = HIVE_POLLEN_ENTRY_HEIGHT_METERS,
        robotVxMps: Double = 0.0,
        robotVyMps: Double = 0.0,
        out: BallisticSolution = reusableSolution,
    ): BallisticSolution {
        out.clear()
        if (!robotPose.x.isFinite() || !robotPose.y.isFinite() || !robotPose.heading.radians.isFinite() ||
            !targetX.isFinite() || !targetY.isFinite() || !targetZ.isFinite() ||
            !robotVxMps.isFinite() || !robotVyMps.isFinite()
        ) {
            return out
        }

        val deltaZ = targetZ - nozzleHeightMeters
        var virtualX = targetX
        var virtualY = targetY
        var tof = 0.0
        var aimHeading = robotPose.heading.radians
        var nozzleDist = 0.0
        var requiredSpeed = 0.0
        var vzFinal = 0.0
        var descending = false

        // Up to 8 fixed-point lead-compensation refinements with early convergence exit
        for (iteration in 0 until 8) {
            val prevTof = tof
            virtualX = targetX - robotVxMps * tof
            virtualY = targetY - robotVyMps * tof
            val dxCenter = virtualX - robotPose.x
            val dyCenter = virtualY - robotPose.y
            val centerDist = hypot(dxCenter, dyCenter)
            if (centerDist <= nozzleForwardOffsetMeters + 0.05) {
                return out
            }
            aimHeading = atan2(dyCenter, dxCenter)
            nozzleDist = centerDist - nozzleForwardOffsetMeters

            // Vertical displacement at nozzleDist:
            // deltaZ = nozzleDist * tan(alpha) - 0.5 * g * T^2
            // => 0.5 * g * T^2 = nozzleDist * tan(alpha) - deltaZ
            val dropMeters = nozzleDist * tanElevation - deltaZ
            if (dropMeters <= 1e-4) {
                return out
            }
            tof = sqrt((2.0 * dropMeters) / gravityMps2)
            val horizontalLaunchSpeed = nozzleDist / tof
            requiredSpeed = horizontalLaunchSpeed / cosElevation
            val vzInitial = requiredSpeed * sinElevation
            vzFinal = vzInitial - gravityMps2 * tof
            descending = vzFinal < -0.05
            if (iteration > 0 && abs(tof - prevTof) < 1e-6) {
                break
            }
        }
        virtualX = targetX - robotVxMps * tof
        virtualY = targetY - robotVyMps * tof
        aimHeading = atan2(virtualY - robotPose.y, virtualX - robotPose.x)

        val unclampedVoltage = maxFlywheelVoltage * (requiredSpeed / maxLaunchSpeedMps)
        val withinVoltage = unclampedVoltage in MIN_ACTIVE_FLYWHEEL_VOLTAGE..maxFlywheelVoltage
        val clampedVoltage = unclampedVoltage.coerceIn(0.0, maxFlywheelVoltage)

        out.targetZ = targetZ
        out.virtualTargetX = virtualX
        out.virtualTargetY = virtualY
        out.aimHeadingRadians = wrapAngle(aimHeading)
        out.headingErrorRadians = wrapAngle(out.aimHeadingRadians - robotPose.heading.radians)
        out.horizontalNozzleDistanceMeters = nozzleDist
        out.timeOfFlightSeconds = tof
        out.requiredLaunchSpeedMps = requiredSpeed
        out.recommendedFlywheelVoltage = clampedVoltage
        out.verticalEntryVelocityMps = vzFinal
        out.isDescendingArc = descending
        out.isWithinVoltageBounds = withinVoltage
        out.isValid = descending && withinVoltage
        return out
    }

    /**
     * Solves a 3D ballistic shot directly from a live [ClusterTargetSnapshot] (BioBuzz AprilTags 30–45).
     *
     * Fails closed (`out.isValid = false`) if [clusterTarget] is null or stale according to [nowMs] and [maxAgeMs].
     * Camera optical coordinates (`+X` right, `+Y` down, `+Z` forward) are transformed into field space
     * using [robotPose] and camera mounting offsets before solving the descending-arc lead solution.
     */
    @JvmOverloads
    fun solveClusterShot(
        robotPose: Pose2d,
        clusterTarget: ClusterTargetSnapshot?,
        nowMs: Long,
        maxAgeMs: Long = 250L,
        robotVxMps: Double = 0.0,
        robotVyMps: Double = 0.0,
        cameraForwardOffsetMeters: Double = 0.0,
        cameraLeftOffsetMeters: Double = 0.0,
        cameraYawOffsetRadians: Double = 0.0,
        targetHeightMeters: Double = HIVE_POLLEN_ENTRY_HEIGHT_METERS,
        out: BallisticSolution = reusableSolution,
        cameraPitchUpRadians: Double = 0.0,
    ): BallisticSolution {
        out.clear()
        if (clusterTarget == null || !clusterTarget.isFresh(nowMs, maxAgeMs) ||
            !clusterTargetToFieldXY(
                robotPose = robotPose,
                clusterTarget = clusterTarget,
                cameraForwardOffsetMeters = cameraForwardOffsetMeters,
                cameraLeftOffsetMeters = cameraLeftOffsetMeters,
                cameraPitchUpRadians = cameraPitchUpRadians,
                cameraYawOffsetRadians = cameraYawOffsetRadians,
                outXY = clusterFieldXY,
            )
        ) {
            return out
        }

        return solveShot(
            robotPose = robotPose,
            targetX = clusterFieldXY[0],
            targetY = clusterFieldXY[1],
            targetZ = targetHeightMeters,
            robotVxMps = robotVxMps,
            robotVyMps = robotVyMps,
            out = out,
        )
    }

    /**
     * Predicts where a ball launched at [flywheelVoltage] (or [launchSpeedMps]) from [robotPose]
     * with chassis velocity $([robotVxMps], [robotVyMps])$ will cross [targetHeightMeters] on its
     * descending arc.
     */
    @JvmOverloads
    fun predictLandingPoint(
        robotPose: Pose2d,
        flywheelVoltage: Double,
        targetHeightMeters: Double = HIVE_POLLEN_ENTRY_HEIGHT_METERS,
        robotVxMps: Double = 0.0,
        robotVyMps: Double = 0.0,
        out: LandingPrediction = reusableLanding,
    ): LandingPrediction {
        val clampedVoltage = if (flywheelVoltage.isFinite()) flywheelVoltage.coerceIn(0.0, maxFlywheelVoltage) else 0.0
        val launchSpeed = maxLaunchSpeedMps * (clampedVoltage / maxFlywheelVoltage)
        return predictLandingPointFromSpeed(
            robotPose = robotPose,
            launchSpeedMps = launchSpeed,
            targetHeightMeters = targetHeightMeters,
            robotVxMps = robotVxMps,
            robotVyMps = robotVyMps,
            out = out,
        )
    }

    /**
     * Predicts where a ball launched at [launchSpeedMps] from [robotPose] crosses [targetHeightMeters]
     * on its descending arc.
     */
    @JvmOverloads
    fun predictLandingPointFromSpeed(
        robotPose: Pose2d,
        launchSpeedMps: Double,
        targetHeightMeters: Double = HIVE_POLLEN_ENTRY_HEIGHT_METERS,
        robotVxMps: Double = 0.0,
        robotVyMps: Double = 0.0,
        out: LandingPrediction = reusableLanding,
    ): LandingPrediction {
        out.clear()
        if (!robotPose.x.isFinite() || !robotPose.y.isFinite() || !robotPose.heading.radians.isFinite() ||
            !launchSpeedMps.isFinite() || launchSpeedMps <= 0.05 ||
            !targetHeightMeters.isFinite() || !robotVxMps.isFinite() || !robotVyMps.isFinite()
        ) {
            return out
        }

        val heading = robotPose.heading.radians
        val cosH = cos(heading)
        val sinH = sin(heading)
        val startX = robotPose.x + nozzleForwardOffsetMeters * cosH
        val startY = robotPose.y + nozzleForwardOffsetMeters * sinH
        val horizSpeed = launchSpeedMps * cosElevation
        val vx = horizSpeed * cosH + robotVxMps
        val vy = horizSpeed * sinH + robotVyMps
        val vz0 = launchSpeedMps * sinElevation

        val apexHeight = nozzleHeightMeters + (vz0 * vz0) / (2.0 * gravityMps2)
        out.apexHeightMeters = apexHeight
        out.targetZ = targetHeightMeters

        val deltaZ = targetHeightMeters - nozzleHeightMeters
        val discriminant = vz0 * vz0 - 2.0 * gravityMps2 * deltaZ
        if (discriminant <= 0.0) {
            return out
        }

        // Descending-arc root: t = (vz0 + sqrt(vz0^2 - 2 * g * deltaZ)) / g
        val tof = (vz0 + sqrt(discriminant)) / gravityMps2
        if (tof <= 0.0) {
            return out
        }

        out.reachesTargetHeight = true
        out.timeOfFlightSeconds = tof
        out.landingX = startX + vx * tof
        out.landingY = startY + vy * tof
        out.verticalImpactVelocityMps = vz0 - gravityMps2 * tof
        return out
    }

    /**
     * Returns `true` when the flywheel has spun up within [voltageTolerance] of [targetFlywheelVoltage]
     * (and optionally when [headingErrorRadians] is within [headingToleranceRadians]).
     */
    @JvmOverloads
    fun isFlywheelAtSpeed(
        targetFlywheelVoltage: Double,
        measuredFlywheelVoltage: Double,
        voltageTolerance: Double = DEFAULT_VOLTAGE_TOLERANCE,
        headingErrorRadians: Double = 0.0,
        headingToleranceRadians: Double = DEFAULT_HEADING_TOLERANCE_RAD,
    ): Boolean {
        if (!targetFlywheelVoltage.isFinite() || !measuredFlywheelVoltage.isFinite()) return false
        if (targetFlywheelVoltage < MIN_ACTIVE_FLYWHEEL_VOLTAGE) return false
        val voltageReady = abs(targetFlywheelVoltage - measuredFlywheelVoltage) <= voltageTolerance
        val headingReady = abs(headingErrorRadians) <= headingToleranceRadians
        return voltageReady && headingReady
    }

    /**
     * At-Speed Feeder Interlock: returns [requestedFeederVoltage] only when [isFlywheelAtSpeed] is `true`,
     * or `0.0` while the flywheel is spinning up or misaligned.
     */
    @JvmOverloads
    fun gateFeederVoltage(
        requestedFeederVoltage: Double,
        targetFlywheelVoltage: Double,
        measuredFlywheelVoltage: Double,
        voltageTolerance: Double = DEFAULT_VOLTAGE_TOLERANCE,
        headingErrorRadians: Double = 0.0,
        headingToleranceRadians: Double = DEFAULT_HEADING_TOLERANCE_RAD,
    ): Double {
        if (!requestedFeederVoltage.isFinite() || requestedFeederVoltage <= 0.0) return 0.0
        return if (isFlywheelAtSpeed(
                targetFlywheelVoltage = targetFlywheelVoltage,
                measuredFlywheelVoltage = measuredFlywheelVoltage,
                voltageTolerance = voltageTolerance,
                headingErrorRadians = headingErrorRadians,
                headingToleranceRadians = headingToleranceRadians,
            )
        ) {
            requestedFeederVoltage.coerceIn(0.0, maxFlywheelVoltage)
        } else {
            0.0
        }
    }

    companion object {
        const val DEFAULT_NOZZLE_FORWARD_METERS: Double = 0.28
        const val DEFAULT_NOZZLE_HEIGHT_METERS: Double = 0.36
        const val DEFAULT_LAUNCH_ELEVATION_DEG: Double = 60.0
        const val DEFAULT_MAX_LAUNCH_SPEED_MPS: Double = 5.8
        const val MAX_FLYWHEEL_VOLTAGE: Double = 12.0
        const val MIN_ACTIVE_FLYWHEEL_VOLTAGE: Double = 1.0
        const val DEFAULT_GRAVITY_MPS2: Double = 9.81

        const val POLLEN_DIAMETER_METERS: Double = 0.07112
        const val NECTAR_DIAMETER_METERS: Double = 0.09144
        const val FLOWER_MOUTH_HEIGHT_METERS: Double = 0.5461
        const val FLOWER_MOUTH_RADIUS_METERS: Double = 0.0508
        const val HIVE_OPENING_HEIGHT_METERS: Double = 1.46
        const val HIVE_CELL_OFFSET_METERS: Double = 0.39116
        const val HIVE_CELL_DEPTH_METERS: Double = 0.3058
        const val HIVE_CELL_WIDTH_METERS: Double = 0.508
        const val HIVE_STABLE_ANGLE_RAD: Double = Math.PI / 6.0

        const val FLOWER_POLLEN_ENTRY_HEIGHT_METERS: Double = FLOWER_MOUTH_HEIGHT_METERS + POLLEN_DIAMETER_METERS / 2.0
        const val HIVE_POLLEN_ENTRY_HEIGHT_METERS: Double = HIVE_OPENING_HEIGHT_METERS + POLLEN_DIAMETER_METERS / 2.0

        const val DEFAULT_VOLTAGE_TOLERANCE: Double = 0.45
        const val DEFAULT_HEADING_TOLERANCE_RAD: Double = 0.08726646259971647 // 5 degrees
        const val RED_HIVE_Y_METERS: Double = 0.32385
        const val BLUE_HIVE_Y_METERS: Double = -0.32385
        const val DEFAULT_FIELD_HALF_HYSTERESIS_METERS: Double = 0.10

        /** Returns the canonical field Y coordinate (meters) of the Red or Blue Hive pivot. */
        @JvmStatic
        fun hivePivotYMeters(isRedAlliance: Boolean): Double =
            if (isRedAlliance) RED_HIVE_Y_METERS else BLUE_HIVE_Y_METERS

        /**
         * Selects which Hive cell (`0` for `-X` half, `1` for `+X` half) faces the robot's current
         * field half, applying a deadband of [halfHysteresisMeters] around `x = 0` when
         * [previousCellIndex] is `0` or `1` to prevent centerline chatter.
         */
        @JvmStatic
        @JvmOverloads
        fun hiveCellIndexForFieldHalf(
            robotX: Double,
            previousCellIndex: Int = -1,
            halfHysteresisMeters: Double = DEFAULT_FIELD_HALF_HYSTERESIS_METERS,
        ): Int = BiobuzzBallisticProjection.hiveCellIndexForFieldHalf(
            robotX = robotX,
            previousCellIndex = previousCellIndex,
            halfHysteresisMeters = halfHysteresisMeters,
        )

        /**
         * Allocation-free projection of a camera-optical [ClusterTargetSnapshot] into field-space
         * `[x, y]` meters written into [outXY] (length >= 2). Returns `false` if any input is
         * non-finite or [outXY] is too small.
         */
        @JvmStatic
        @JvmOverloads
        fun clusterTargetToFieldXY(
            robotPose: Pose2d,
            clusterTarget: ClusterTargetSnapshot,
            cameraForwardOffsetMeters: Double = 0.0,
            cameraLeftOffsetMeters: Double = 0.0,
            cameraPitchUpRadians: Double = 0.0,
            cameraYawOffsetRadians: Double = 0.0,
            outXY: DoubleArray,
        ): Boolean = BiobuzzBallisticProjection.clusterTargetToFieldXY(
            robotPose = robotPose,
            clusterTarget = clusterTarget,
            cameraForwardOffsetMeters = cameraForwardOffsetMeters,
            cameraLeftOffsetMeters = cameraLeftOffsetMeters,
            cameraPitchUpRadians = cameraPitchUpRadians,
            cameraYawOffsetRadians = cameraYawOffsetRadians,
            outXY = outXY,
        )

        /**
         * Computes the field X coordinate of an active upward Hive cell center given the Hive pivot X,
         * which cell (`0` or `1`) is currently facing upward, and the Hive tilt angle in radians.
         */
        @JvmStatic
        @JvmOverloads
        fun activeHiveCellCenterX(
            hivePivotX: Double = 0.0,
            upwardCellIndex: Int,
            hiveAngleRadians: Double = HIVE_STABLE_ANGLE_RAD,
        ): Double {
            val sign = if (upwardCellIndex == 0) -1.0 else 1.0
            return hivePivotX + sign * HIVE_CELL_OFFSET_METERS * cos(hiveAngleRadians)
        }
    }
}
