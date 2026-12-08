// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.vision

import com.areslib.control.ballistics.BiobuzzBallisticSolver
import com.areslib.control.turret.AxonTurretServoController
import com.areslib.hardware.vision.ClusterTargetSnapshot
import com.areslib.math.geometry.Pose2d
import com.areslib.math.wrapAngle
import com.areslib.state.Alliance
import com.areslib.state.RobotState
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Zero-GC BIOBUZZ Auto-Aim, Shoot-on-the-Move, and At-Speed Feeder Interlock controller.
 *
 * Supports both fixed-chassis aiming ([solveHiveShot] + [computeAimOmegaRadiansPerSecond]) and
 * positional-servo turret aiming ([solveTurretHiveShot] + [AxonTurretServoController], including
 * a Limelight 3A mounted directly on the rotating turret with Axon analog position feedback).
 *
 * Uses a two-stage Hive targeting strategy:
 * 1. **Odometry coarse aim (`ODOMETRY_FIELD_HALF`):** Uses the robot's alliance color
 *    (`preferRedAlliance ?: (state.drive.alliance == Alliance.RED)`) and which half of the field
 *    the robot occupies (`pose.x < 0` -> `-X` cell, `pose.x >= 0` -> `+X` cell, with centerline
 *    hysteresis) to point toward the expected Hive cell immediately from Pinpoint odometry—even
 *    before any AprilTags enter the camera's field of view.
 * 2. **Camera fine-tune (`CAMERA_FINE_TUNED`):** Once fresh, upright, alliance-matched AprilTag
 *    cluster feedback (`30..45` in [BiobuzzTagClusters]) enters view and passes optional height,
 *    turret slew-rate, and Hive-pivot deviation sanity checks, refines the target position using
 *    the live camera observation (using capture-time turret angle interpolation when
 *    [cameraMountedOnTurret] is `true`).
 */
class BiobuzzAutoAimController @JvmOverloads constructor(
    val solver: BiobuzzBallisticSolver = BiobuzzBallisticSolver(),
    val headingKp: Double = DEFAULT_AIM_HEADING_KP,
    val maxAimOmegaRadPerSec: Double = DEFAULT_MAX_AIM_OMEGA_RAD_PER_SEC,
    val cameraForwardOffsetMeters: Double = 0.0,
    val cameraLeftOffsetMeters: Double = 0.0,
    val cameraHeightMeters: Double = 0.0,
    val cameraPitchUpRadians: Double = 0.0,
    val cameraYawOffsetRadians: Double = 0.0,
    val minUprightAlignment: Double = DEFAULT_MIN_UPRIGHT_ALIGNMENT,
    val minHiveOpeningHeightMeters: Double? = null,
    val fieldHalfHysteresisMeters: Double = BiobuzzBallisticSolver.DEFAULT_FIELD_HALF_HYSTERESIS_METERS,
    val cameraFineTuneWeight: Double = 1.0,
    val maxCameraDeviationFromHivePivotMeters: Double? = null,
    /** Set `true` when the Limelight 3A rotates with the turret (offsets become turret-pivot-relative). */
    val cameraMountedOnTurret: Boolean = false,
    /** Turret rotation pivot forward offset from robot center (`+X` robot FLU, meters). */
    val turretPivotForwardMeters: Double = 0.0,
    /** Turret rotation pivot left offset from robot center (`+Y` robot FLU, meters). */
    val turretPivotLeftMeters: Double = 0.0,
    /** Maximum turret slew rate (rad/s) at which on-turret camera updates are accepted. */
    val maxTurretSlewRateForCameraRadPerSec: Double = DEFAULT_MAX_TURRET_SLEW_FOR_CAMERA_RAD_PER_SEC,
    /** Exponential smoothing factor (`0..1`) on camera target updates (`1.0` = no smoothing). */
    val cameraTargetSmoothingAlpha: Double = if (cameraMountedOnTurret) DEFAULT_ON_TURRET_SMOOTHING_ALPHA else 1.0,
    /** Consecutive distinct camera frames required before adopting a new Stage 2 camera target (`1` = immediate). */
    val cameraConfirmFrames: Int = DEFAULT_CAMERA_CONFIRM_FRAMES,
    /** Maximum field-space jump (meters) between confirming frames for the same Hive cluster. */
    val cameraConfirmGateMeters: Double = DEFAULT_CAMERA_CONFIRM_GATE_METERS,
    /** Enables bounded turret tag-search sweep (for drifted odometry) and opposite-cell redirect (for tipped Hive cells). */
    val enableTurretTagSearch: Boolean = false,
    /** Delay (ms) on Stage 1 odometry before starting an active turret search sweep. */
    val searchStartDelayMs: Long = DEFAULT_SEARCH_START_DELAY_MS,
    /** Half-angle amplitude (radians) of the turret search sweep around the expected Hive bearing. */
    val searchSweepAmplitudeRadians: Double = DEFAULT_SEARCH_AMPLITUDE_RAD,
    /** Constant angular speed (rad/s) during turret search; kept below camera slew gate so tags lock mid-sweep. */
    val searchSweepRateRadPerSec: Double = DEFAULT_SEARCH_SWEEP_RATE_RAD_PER_SEC,
    /** Maximum active search duration (ms) before returning cleanly to Stage 1 odometry fallback (`0` = never time out). */
    val searchMaxDurationMs: Long = DEFAULT_SEARCH_MAX_DURATION_MS,
) {
    /** Identifies which stage produced the most recent Hive aiming solution. */
    enum class AimSource { NONE, ODOMETRY_FIELD_HALF, CAMERA_FINE_TUNED }

    /** Exact zero-GC reason why Stage 2 camera fine-tune did not lock on the most recent Hive solve. */
    enum class CameraRejectionReason {
        NONE,
        DISABLED,
        TURRET_FEEDBACK_UNAVAILABLE,
        TURRET_SLEWING_TOO_FAST,
        NO_CLUSTER_VISIBLE,
        STALE_FRAME,
        WRONG_ALLIANCE,
        CELL_UPSIDE_DOWN,
        BELOW_MIN_HEIGHT,
        PROJECTION_INVALID,
        OUTSIDE_HIVE_SANITY_RADIUS,
        CONFIRMING_FRAMES,
        OUT_OF_BALLISTIC_RANGE,
    }

    init {
        require(cameraFineTuneWeight.isFinite() && cameraFineTuneWeight in 0.0..1.0) {
            "cameraFineTuneWeight must be in 0.0..1.0, got $cameraFineTuneWeight"
        }
        require(
            maxCameraDeviationFromHivePivotMeters == null ||
                (maxCameraDeviationFromHivePivotMeters.isFinite() && maxCameraDeviationFromHivePivotMeters > 0.0)
        ) {
            "maxCameraDeviationFromHivePivotMeters must be finite and positive when set"
        }
        require(turretPivotForwardMeters.isFinite() && turretPivotLeftMeters.isFinite())
        require(maxTurretSlewRateForCameraRadPerSec.isFinite() && maxTurretSlewRateForCameraRadPerSec > 0.0)
        require(cameraTargetSmoothingAlpha.isFinite() && cameraTargetSmoothingAlpha > 0.0 && cameraTargetSmoothingAlpha <= 1.0) {
            "cameraTargetSmoothingAlpha must be in (0.0, 1.0], got $cameraTargetSmoothingAlpha"
        }
        require(cameraConfirmFrames >= 1) { "cameraConfirmFrames must be >= 1, got $cameraConfirmFrames" }
        require(cameraConfirmGateMeters.isFinite() && cameraConfirmGateMeters > 0.0) {
            "cameraConfirmGateMeters must be finite and > 0, got $cameraConfirmGateMeters"
        }
        require(searchStartDelayMs >= 0L)
        require(searchSweepAmplitudeRadians.isFinite() && searchSweepAmplitudeRadians > 0.0)
        require(searchSweepRateRadPerSec.isFinite() && searchSweepRateRadPerSec > 0.0)
        require(searchMaxDurationMs >= 0L)
    }

    /** Stage that produced the last [solveHiveShot], [solveTurretHiveShot], or [solveOdometryHiveShot] result. */
    var lastAimSource: AimSource = AimSource.NONE
        private set

    /** Reason Stage 2 camera fine-tune did not lock on the last Hive solve (`NONE` when locked). */
    var lastCameraRejectionReason: CameraRejectionReason = CameraRejectionReason.NO_CLUSTER_VISIBLE
        private set

    /** Nearest raw cluster seen on the last Hive solve (even if unscorable/tipped), or `null`. */
    var lastNearestClusterId: String? = null
        private set
    var lastNearestClusterRangeMeters: Double = Double.NaN
        private set
    var lastNearestClusterUpright: Double = Double.NaN
        private set
    var lastNearestClusterIsUpright: Boolean = false
        private set
    var lastNearestClusterAgeMs: Long = Long.MAX_VALUE
        private set

    /** Distinct-frame confirmation streak currently accumulated for Stage 2 camera fine-tune. */
    var cameraConfirmStreak: Int = 0
        private set

    /** True while the turret is actively sweeping or redirecting to locate an upright Hive cell. */
    var isSearchingForTags: Boolean = false
        private set

    /** True when a tipped (`CELL_UPSIDE_DOWN`) cell caused search to redirect toward the opposite cell of the Hive. */
    var searchSwitchedToOppositeCell: Boolean = false
        private set

    /** Cluster ID suggested by opposite-cell redirect (e.g., `"red-audience"`), or `null`. */
    var searchSuggestedClusterId: String? = null
        private set

    /** Current turret angular sweep offset (radians) applied during an active search sweep. */
    var lastSearchOffsetRadians: Double = 0.0
        private set

    /** Final target X/Y (field meters) solved on the most recent Hive shot. */
    var lastTargetX: Double = 0.0
        private set
    var lastTargetY: Double = 0.0
        private set

    /** Stage 1 odometry field-half target X/Y (field meters) on the most recent Hive shot. */
    var lastOdometryTargetX: Double = 0.0
        private set
    var lastOdometryTargetY: Double = 0.0
        private set

    /** Magnitude (meters) of the Stage 2 camera adjustment applied on top of Stage 1 odometry. */
    var lastCameraCorrectionMeters: Double = 0.0
        private set

    /** Last odometry field-half Hive cell index (`0` for `-X`, `1` for `+X`, `-1` unset). */
    var lastSelectedCellIndex: Int = -1
        private set

    private val cameraFieldXY = DoubleArray(2)
    private var hasSmoothedCameraTarget = false
    private var smoothedCameraX = 0.0
    private var smoothedCameraY = 0.0
    private var cameraConfirmed = false
    private var confirmClusterId: String? = null
    private var confirmX = 0.0
    private var confirmY = 0.0
    private var lastConfirmTimestampMs = Long.MIN_VALUE
    private var searchNoLockStartMs = Long.MIN_VALUE
    private var searchOppositeCellOverride = -1

    /** Clears centerline hysteresis, camera confirmation/smoothing, search state, and diagnostics between OpMode runs. */
    fun reset() {
        lastAimSource = AimSource.NONE
        lastCameraRejectionReason = CameraRejectionReason.NO_CLUSTER_VISIBLE
        clearNearestClusterDiagnostics()
        lastTargetX = 0.0
        lastTargetY = 0.0
        lastOdometryTargetX = 0.0
        lastOdometryTargetY = 0.0
        lastCameraCorrectionMeters = 0.0
        lastSelectedCellIndex = -1
        clearCameraConfirmation()
        clearSearchState()
    }

    /** Resets only the active turret tag-search sweep (call when driver releases the aim button). */
    fun clearSearchState() {
        isSearchingForTags = false
        searchSwitchedToOppositeCell = false
        searchSuggestedClusterId = null
        lastSearchOffsetRadians = 0.0
        searchNoLockStartMs = Long.MIN_VALUE
        searchOppositeCellOverride = -1
    }

    private fun clearNearestClusterDiagnostics() {
        lastNearestClusterId = null
        lastNearestClusterRangeMeters = Double.NaN
        lastNearestClusterUpright = Double.NaN
        lastNearestClusterIsUpright = false
        lastNearestClusterAgeMs = Long.MAX_VALUE
    }

    private fun clearCameraConfirmation() {
        hasSmoothedCameraTarget = false
        smoothedCameraX = 0.0
        smoothedCameraY = 0.0
        cameraConfirmed = false
        cameraConfirmStreak = 0
        confirmClusterId = null
        confirmX = 0.0
        confirmY = 0.0
        lastConfirmTimestampMs = Long.MIN_VALUE
    }

    /**
     * Human-readable one-line diagnostic summarizing Stage 2 camera lock or exact rejection reason.
     * Intended for pit telemetry (allocates a `String`; do not call inside a zero-GC control loop).
     */
    fun formatCameraDiagnostic(): String {
        val reason = lastCameraRejectionReason
        val id = lastNearestClusterId
        return when (reason) {
            CameraRejectionReason.NONE ->
                String.format(java.util.Locale.US, "LOCKED %s (corr=%.2fm)", confirmClusterId ?: id ?: "cluster", lastCameraCorrectionMeters)
            CameraRejectionReason.CONFIRMING_FRAMES ->
                String.format(java.util.Locale.US, "CONFIRMING %s (%d/%d)", confirmClusterId ?: id ?: "cluster", cameraConfirmStreak, cameraConfirmFrames)
            CameraRejectionReason.CELL_UPSIDE_DOWN ->
                String.format(java.util.Locale.US, "REJECT %s UPSIDE_DOWN (up=%.2f<%.2f)", id ?: "cluster", lastNearestClusterUpright, minUprightAlignment)
            CameraRejectionReason.WRONG_ALLIANCE ->
                "REJECT ${id ?: "cluster"} WRONG_ALLIANCE"
            CameraRejectionReason.STALE_FRAME ->
                "REJECT ${id ?: "cluster"} STALE (${lastNearestClusterAgeMs}ms)"
            else ->
                if (id != null) "REJECT $id ${reason.name}" else reason.name
        }
    }

    /**
     * Stage 1 pure-odometry Hive shot: aims at the alliance's Hive cell on whichever X half of the
     * field the robot currently occupies (unless [cellIndexOverride] explicitly selects `0` or `1`).
     */
    @JvmOverloads
    fun solveOdometryHiveShot(
        state: RobotState,
        preferRedAlliance: Boolean? = null,
        cellIndexOverride: Int? = null,
        out: BiobuzzBallisticSolver.BallisticSolution = solver.reusableSolution,
    ): BiobuzzBallisticSolver.BallisticSolution {
        val pose = state.drive.poseEstimator.estimatedPose
        val isRed = preferRedAlliance ?: (state.drive.alliance == Alliance.RED)
        val cellIndex = resolveFieldHalfCellIndex(pose.x, cellIndexOverride)
        val odomX = BiobuzzBallisticSolver.activeHiveCellCenterX(hivePivotX = 0.0, upwardCellIndex = cellIndex)
        val odomY = BiobuzzBallisticSolver.hivePivotYMeters(isRed)

        lastSelectedCellIndex = cellIndex
        lastOdometryTargetX = odomX
        lastOdometryTargetY = odomY
        lastTargetX = odomX
        lastTargetY = odomY
        lastCameraCorrectionMeters = 0.0
        hasSmoothedCameraTarget = false

        val originPose = turretPivotFieldPose(pose)
        val solution = solver.solveShot(
            robotPose = originPose,
            targetX = odomX,
            targetY = odomY,
            targetZ = BiobuzzBallisticSolver.HIVE_POLLEN_ENTRY_HEIGHT_METERS,
            robotVxMps = state.drive.xVelocityMetersPerSecond,
            robotVyMps = state.drive.yVelocityMetersPerSecond,
            out = out,
        )
        lastAimSource = if (solution.isValid) AimSource.ODOMETRY_FIELD_HALF else AimSource.NONE
        return solution
    }

    /**
     * Two-stage Hive shot solver for fixed-chassis aiming (or camera mounted on the chassis).
     */
    @JvmOverloads
    fun solveHiveShot(
        state: RobotState,
        nowMs: Long,
        preferRedAlliance: Boolean? = null,
        cellIndexOverride: Int? = null,
        maxClusterAgeMs: Long = 250L,
        out: BiobuzzBallisticSolver.BallisticSolution = solver.reusableSolution,
    ): BiobuzzBallisticSolver.BallisticSolution = solveHiveShotInternal(
        state = state,
        turret = null,
        nowMs = nowMs,
        preferRedAlliance = preferRedAlliance,
        cellIndexOverride = cellIndexOverride,
        maxClusterAgeMs = maxClusterAgeMs,
        out = out,
    )

    /**
     * Two-stage Hive shot solver for an **Axon positional-servo turret** (with optional Limelight 3A
     * mounted directly on the rotating turret and Axon analog position feedback).
     *
     * Populates [outSolution] with the 3D ballistic solution (required flywheel voltage, time of
     * flight, aim heading) and returns [outTurret] containing the direct normalized Axon servo
     * target `[0.0..1.0]` (no external motor PID) plus `isAtPosition` readiness from the analog
     * feedback wire. Chassis rotation is left completely untouched so the robot can drive freely.
     */
    @JvmOverloads
    fun solveTurretHiveShot(
        state: RobotState,
        turret: AxonTurretServoController,
        nowMs: Long,
        preferRedAlliance: Boolean? = null,
        cellIndexOverride: Int? = null,
        maxClusterAgeMs: Long = 250L,
        outSolution: BiobuzzBallisticSolver.BallisticSolution = solver.reusableSolution,
        outTurret: AxonTurretServoController.TurretCommand = turret.reusableCommand,
    ): AxonTurretServoController.TurretCommand {
        val isRed = preferRedAlliance ?: (state.drive.alliance == Alliance.RED)
        val effectiveOverride = cellIndexOverride ?: searchOppositeCellOverride.takeIf { it >= 0 }
        var solution = solveHiveShotInternal(
            state = state,
            turret = turret,
            nowMs = nowMs,
            preferRedAlliance = isRed,
            cellIndexOverride = effectiveOverride,
            maxClusterAgeMs = maxClusterAgeMs,
            out = outSolution,
        )

        if (lastAimSource == AimSource.CAMERA_FINE_TUNED) {
            // Stage 2 confirmed lock: immediately cancel any search sweep!
            clearSearchState()
        } else if (enableTurretTagSearch) {
            if (lastCameraRejectionReason == CameraRejectionReason.CELL_UPSIDE_DOWN) {
                // We saw our own Hive cell, and it's tipped -> immediately point at the opposite cell!
                val tippedCell = cellIndexForClusterId(lastNearestClusterId)
                    ?: lastSelectedCellIndex.coerceIn(0, 1)
                val oppositeCell = 1 - tippedCell
                searchOppositeCellOverride = oppositeCell
                searchSwitchedToOppositeCell = true
                searchSuggestedClusterId = clusterIdForAllianceCell(isRed, oppositeCell)
                isSearchingForTags = true
                lastSearchOffsetRadians = 0.0
                if (searchNoLockStartMs == Long.MIN_VALUE) {
                    searchNoLockStartMs = nowMs
                }
                solution = solveOdometryHiveShot(
                    state = state,
                    preferRedAlliance = isRed,
                    cellIndexOverride = oppositeCell,
                    out = outSolution,
                )
            } else if (lastCameraRejectionReason == CameraRejectionReason.NO_CLUSTER_VISIBLE ||
                lastCameraRejectionReason == CameraRejectionReason.STALE_FRAME
            ) {
                if (searchNoLockStartMs == Long.MIN_VALUE) {
                    searchNoLockStartMs = nowMs
                }
                val missingMs = (nowMs - searchNoLockStartMs).coerceAtLeast(0L)
                val inSweepWindow = missingMs >= searchStartDelayMs &&
                    (searchMaxDurationMs == 0L || (missingMs - searchStartDelayMs) <= searchMaxDurationMs)
                if (inSweepWindow) {
                    val sweepSec = (missingMs - searchStartDelayMs) / 1000.0
                    lastSearchOffsetRadians = computeTriangleSweepOffset(sweepSec)
                    isSearchingForTags = true
                } else {
                    lastSearchOffsetRadians = 0.0
                    isSearchingForTags = false
                }
            } else {
                // Confirming frames or non-search rejection: pause sweeping so the camera gets steady frames.
                lastSearchOffsetRadians = 0.0
                isSearchingForTags = false
            }
        } else {
            lastSearchOffsetRadians = 0.0
            isSearchingForTags = false
        }

        if (!solution.isValid) {
            outTurret.clear(turret.centerServoPosition)
            outTurret.servoPosition = turret.reusableCommand.servoPosition
            outTurret.isFeedbackValid = turret.isFeedbackFresh(nowMs)
            outTurret.measuredAngleRadians = turret.measuredAngleRadians
            outTurret.measuredVelocityRadPerSec = turret.measuredVelocityRadPerSec
            return outTurret
        }
        val robotHeading = state.drive.poseEstimator.estimatedPose.heading.radians
        val desiredHeading = if (isSearchingForTags && lastSearchOffsetRadians != 0.0) {
            wrapAngle(solution.aimHeadingRadians + lastSearchOffsetRadians)
        } else {
            solution.aimHeadingRadians
        }
        val cmd = turret.commandFieldHeading(
            desiredFieldHeadingRadians = desiredHeading,
            robotHeadingRadians = robotHeading,
            nowMs = nowMs,
            out = outTurret,
        )
        // Never fire blindly while actively sweeping or redirecting off a tipped cell!
        if (isSearchingForTags) {
            cmd.isAtPosition = false
        }
        return cmd
    }

    /**
     * Zero-GC passive check for status LEDs: returns `true` when any fresh, upright, alliance-matched
     * Hive cluster is currently visible in camera view (even when the driver is not holding aim).
     */
    @JvmOverloads
    fun hasFreshUprightAllianceCluster(
        state: RobotState,
        nowMs: Long,
        preferRedAlliance: Boolean? = null,
        maxClusterAgeMs: Long = 250L,
    ): Boolean {
        val isRed = preferRedAlliance ?: (state.drive.alliance == Alliance.RED)
        return selectBestCluster(
            clusters = state.vision.clusterTargets,
            nowMs = nowMs,
            preferRedAlliance = isRed,
            maxAgeMs = maxClusterAgeMs,
        ) != null
    }

    private fun computeTriangleSweepOffset(sweepSeconds: Double): Double {
        val amp = searchSweepAmplitudeRadians
        val period = (4.0 * amp) / searchSweepRateRadPerSec
        if (!period.isFinite() || period <= 1e-6) return 0.0
        val phase = ((sweepSeconds % period) + period) % period / period
        return when {
            phase < 0.25 -> 4.0 * amp * phase
            phase < 0.75 -> amp - 4.0 * amp * (phase - 0.25)
            else -> -amp + 4.0 * amp * (phase - 0.75)
        }
    }

    private fun cellIndexForClusterId(clusterId: String?): Int? = when (clusterId) {
        "red-scoring", "blue-audience" -> 0 // -X half
        "red-audience", "blue-scoring" -> 1 // +X half
        else -> null
    }

    private fun clusterIdForAllianceCell(isRed: Boolean, cellIndex: Int): String = when {
        isRed && cellIndex == 0 -> "red-scoring"
        isRed -> "red-audience"
        cellIndex == 0 -> "blue-audience"
        else -> "blue-scoring"
    }

    /**
     * Solves a 3D ballistic shot to the nearest BIOBUZZ Flower (`Flower 1..4`) and directly
     * commands the Axon turret servo without rotating the chassis.
     */
    @JvmOverloads
    fun solveTurretFlowerShot(
        state: RobotState,
        turret: AxonTurretServoController,
        nowMs: Long,
        outSolution: BiobuzzBallisticSolver.BallisticSolution = solver.reusableSolution,
        outTurret: AxonTurretServoController.TurretCommand = turret.reusableCommand,
    ): AxonTurretServoController.TurretCommand {
        val solution = solveNearestFlowerShot(state, outSolution)
        if (!solution.isValid) {
            outTurret.clear(turret.centerServoPosition)
            outTurret.isFeedbackValid = turret.isFeedbackFresh(nowMs)
            outTurret.measuredAngleRadians = turret.measuredAngleRadians
            return outTurret
        }
        return turret.commandFieldHeading(
            desiredFieldHeadingRadians = solution.aimHeadingRadians,
            robotHeadingRadians = state.drive.poseEstimator.estimatedPose.heading.radians,
            nowMs = nowMs,
            out = outTurret,
        )
    }

    /**
     * Solves a 3D ballistic shot to the nearest BIOBUZZ Flower (`Flower 1..4`).
     */
    @JvmOverloads
    fun solveNearestFlowerShot(
        state: RobotState,
        out: BiobuzzBallisticSolver.BallisticSolution = solver.reusableSolution,
    ): BiobuzzBallisticSolver.BallisticSolution {
        val pose = turretPivotFieldPose(state.drive.poseEstimator.estimatedPose)
        var bestIdx = 0
        var bestDist = Double.POSITIVE_INFINITY
        for (i in FLOWER_COORDINATES_METERS.indices) {
            val fx = FLOWER_COORDINATES_METERS[i][0]
            val fy = FLOWER_COORDINATES_METERS[i][1]
            val d = hypot(fx - pose.x, fy - pose.y)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return solver.solveShot(
            robotPose = pose,
            targetX = FLOWER_COORDINATES_METERS[bestIdx][0],
            targetY = FLOWER_COORDINATES_METERS[bestIdx][1],
            targetZ = BiobuzzBallisticSolver.FLOWER_POLLEN_ENTRY_HEIGHT_METERS,
            robotVxMps = state.drive.xVelocityMetersPerSecond,
            robotVyMps = state.drive.yVelocityMetersPerSecond,
            out = out,
        )
    }

    /**
     * Computes a bounded rotational velocity command ($\omega$, CCW-positive rad/s) to align a
     * fixed-shooter robot chassis with [solution].
     */
    fun computeAimOmegaRadiansPerSecond(
        currentPose: Pose2d,
        solution: BiobuzzBallisticSolver.BallisticSolution,
    ): Double {
        if (!solution.isValid) return 0.0
        val error = wrapAngle(solution.aimHeadingRadians - currentPose.heading.radians)
        return (error * headingKp).coerceIn(-maxAimOmegaRadPerSec, maxAimOmegaRadPerSec)
    }

    /**
     * Gates the feeder transfer voltage (`0..12 V`) for a fixed-shooter chassis until the flywheel
     * and chassis heading are within tolerance.
     */
    @JvmOverloads
    fun gateFeederVoltage(
        requestedFeederVoltage: Double,
        targetFlywheelVoltage: Double,
        measuredFlywheelVoltage: Double,
        headingErrorRadians: Double = 0.0,
    ): Double = solver.gateFeederVoltage(
        requestedFeederVoltage = requestedFeederVoltage,
        targetFlywheelVoltage = targetFlywheelVoltage,
        measuredFlywheelVoltage = measuredFlywheelVoltage,
        headingErrorRadians = headingErrorRadians,
    )

    /**
     * Turret-aware feeder interlock: gates transfer voltage (`0..12 V`) until the flywheel is at
     * speed AND the Axon analog feedback wire confirms the turret is within soft limits, settled,
     * and close to position (`turretCommand.isAtPosition == true`).
     */
    fun gateTurretFeederVoltage(
        requestedFeederVoltage: Double,
        targetFlywheelVoltage: Double,
        measuredFlywheelVoltage: Double,
        turretCommand: AxonTurretServoController.TurretCommand,
    ): Double {
        if (!turretCommand.isAtPosition) return 0.0
        return solver.gateFeederVoltage(
            requestedFeederVoltage = requestedFeederVoltage,
            targetFlywheelVoltage = targetFlywheelVoltage,
            measuredFlywheelVoltage = measuredFlywheelVoltage,
            headingErrorRadians = 0.0,
        )
    }

    private fun solveHiveShotInternal(
        state: RobotState,
        turret: AxonTurretServoController?,
        nowMs: Long,
        preferRedAlliance: Boolean?,
        cellIndexOverride: Int?,
        maxClusterAgeMs: Long,
        out: BiobuzzBallisticSolver.BallisticSolution,
    ): BiobuzzBallisticSolver.BallisticSolution {
        val robotPose = state.drive.poseEstimator.estimatedPose
        val originPose = turretPivotFieldPose(robotPose)
        val vx = state.drive.xVelocityMetersPerSecond
        val vy = state.drive.yVelocityMetersPerSecond
        val isRed = preferRedAlliance ?: (state.drive.alliance == Alliance.RED)

        // Stage 1: Alliance + field-half odometry target
        val cellIndex = resolveFieldHalfCellIndex(robotPose.x, cellIndexOverride)
        val odomX = BiobuzzBallisticSolver.activeHiveCellCenterX(hivePivotX = 0.0, upwardCellIndex = cellIndex)
        val hiveY = BiobuzzBallisticSolver.hivePivotYMeters(isRed)
        lastSelectedCellIndex = cellIndex
        lastOdometryTargetX = odomX
        lastOdometryTargetY = hiveY

        // Record nearest raw cluster diagnostics even when unscorable (e.g., tipped/upside-down cell).
        val clusters = state.vision.clusterTargets
        var nearestRaw: ClusterTargetSnapshot? = null
        for (i in clusters.indices) {
            val c = clusters[i]
            if (nearestRaw == null || c.rangeMeters < nearestRaw.rangeMeters) {
                nearestRaw = c
            }
        }
        if (nearestRaw != null) {
            lastNearestClusterId = nearestRaw.clusterId
            lastNearestClusterRangeMeters = nearestRaw.rangeMeters
            lastNearestClusterUpright = nearestRaw.uprightAlignment(cameraPitchUpRadians)
            lastNearestClusterIsUpright = nearestRaw.isUpright(cameraPitchUpRadians, minUprightAlignment)
            lastNearestClusterAgeMs = (nowMs - nearestRaw.timestampMs).coerceAtLeast(0L)
        } else {
            clearNearestClusterDiagnostics()
        }

        // Stage 2: Camera fine-tune when a fresh, upright, alliance-matched, confirmed cluster is visible
        var rejection: CameraRejectionReason = when {
            cameraFineTuneWeight <= 0.0 -> CameraRejectionReason.DISABLED
            cameraMountedOnTurret && (turret == null || !turret.isFeedbackFresh(nowMs)) ->
                CameraRejectionReason.TURRET_FEEDBACK_UNAVAILABLE
            cameraMountedOnTurret && turret != null &&
                abs(turret.measuredVelocityRadPerSec) > maxTurretSlewRateForCameraRadPerSec ->
                CameraRejectionReason.TURRET_SLEWING_TOO_FAST
            else -> CameraRejectionReason.NONE
        }

        if (rejection == CameraRejectionReason.NONE) {
            val cluster = selectBestCluster(
                clusters = clusters,
                nowMs = nowMs,
                preferRedAlliance = isRed,
                maxAgeMs = maxClusterAgeMs,
            )
            if (cluster == null) {
                rejection = diagnoseNearestClusterRejection(nearestRaw, nowMs, isRed, maxClusterAgeMs)
            } else {
                val effectiveCamFwd: Double
                val effectiveCamLeft: Double
                val effectiveCamYaw: Double
                if (cameraMountedOnTurret && turret != null) {
                    val captureTurretAngle = turret.angleAtTimestamp(cluster.timestampMs)
                    val ct = cos(captureTurretAngle)
                    val st = sin(captureTurretAngle)
                    effectiveCamFwd = turretPivotForwardMeters +
                        cameraForwardOffsetMeters * ct - cameraLeftOffsetMeters * st
                    effectiveCamLeft = turretPivotLeftMeters +
                        cameraForwardOffsetMeters * st + cameraLeftOffsetMeters * ct
                    effectiveCamYaw = captureTurretAngle + cameraYawOffsetRadians
                } else {
                    effectiveCamFwd = cameraForwardOffsetMeters
                    effectiveCamLeft = cameraLeftOffsetMeters
                    effectiveCamYaw = cameraYawOffsetRadians
                }

                if (!BiobuzzBallisticSolver.clusterTargetToFieldXY(
                        robotPose = robotPose,
                        clusterTarget = cluster,
                        cameraForwardOffsetMeters = effectiveCamFwd,
                        cameraLeftOffsetMeters = effectiveCamLeft,
                        cameraPitchUpRadians = cameraPitchUpRadians,
                        cameraYawOffsetRadians = effectiveCamYaw,
                        outXY = cameraFieldXY,
                    )
                ) {
                    rejection = CameraRejectionReason.PROJECTION_INVALID
                } else {
                    val rawCamX = cameraFieldXY[0]
                    val rawCamY = cameraFieldXY[1]
                    val maxDev = maxCameraDeviationFromHivePivotMeters
                    val withinSanityBounds = maxDev == null || hypot(rawCamX, rawCamY - hiveY) <= maxDev
                    if (!withinSanityBounds) {
                        rejection = CameraRejectionReason.OUTSIDE_HIVE_SANITY_RADIUS
                    } else if (!advanceCameraConfirmation(cluster.clusterId, cluster.timestampMs, rawCamX, rawCamY)) {
                        rejection = CameraRejectionReason.CONFIRMING_FRAMES
                    } else {
                        val camX: Double
                        val camY: Double
                        if (hasSmoothedCameraTarget && cameraTargetSmoothingAlpha < 1.0) {
                            camX = smoothedCameraX + cameraTargetSmoothingAlpha * (rawCamX - smoothedCameraX)
                            camY = smoothedCameraY + cameraTargetSmoothingAlpha * (rawCamY - smoothedCameraY)
                        } else {
                            camX = rawCamX
                            camY = rawCamY
                        }
                        smoothedCameraX = camX
                        smoothedCameraY = camY
                        hasSmoothedCameraTarget = true

                        val refinedX = odomX + cameraFineTuneWeight * (camX - odomX)
                        val refinedY = hiveY + cameraFineTuneWeight * (camY - hiveY)
                        val refinedSolution = solver.solveShot(
                            robotPose = originPose,
                            targetX = refinedX,
                            targetY = refinedY,
                            targetZ = BiobuzzBallisticSolver.HIVE_POLLEN_ENTRY_HEIGHT_METERS,
                            robotVxMps = vx,
                            robotVyMps = vy,
                            out = out,
                        )
                        if (refinedSolution.isValid) {
                            lastCameraRejectionReason = CameraRejectionReason.NONE
                            lastAimSource = AimSource.CAMERA_FINE_TUNED
                            lastTargetX = refinedX
                            lastTargetY = refinedY
                            lastCameraCorrectionMeters = hypot(refinedX - odomX, refinedY - hiveY)
                            return refinedSolution
                        }
                        rejection = CameraRejectionReason.OUT_OF_BALLISTIC_RANGE
                    }
                }
            }
        }

        // Fallback to Stage 1 odometry solution when tags are out of view, upside down, confirming, or rejected
        lastCameraRejectionReason = rejection
        if (rejection != CameraRejectionReason.CONFIRMING_FRAMES) {
            clearCameraConfirmation()
        } else {
            hasSmoothedCameraTarget = false
        }
        lastTargetX = odomX
        lastTargetY = hiveY
        lastCameraCorrectionMeters = 0.0
        val odomSolution = solver.solveShot(
            robotPose = originPose,
            targetX = odomX,
            targetY = hiveY,
            targetZ = BiobuzzBallisticSolver.HIVE_POLLEN_ENTRY_HEIGHT_METERS,
            robotVxMps = vx,
            robotVyMps = vy,
            out = out,
        )
        lastAimSource = if (odomSolution.isValid) AimSource.ODOMETRY_FIELD_HALF else AimSource.NONE
        return odomSolution
    }

    private fun advanceCameraConfirmation(
        clusterId: String,
        timestampMs: Long,
        rawCamX: Double,
        rawCamY: Double,
    ): Boolean {
        if (cameraConfirmFrames <= 1) {
            confirmClusterId = clusterId
            confirmX = rawCamX
            confirmY = rawCamY
            lastConfirmTimestampMs = timestampMs
            cameraConfirmStreak = 1
            cameraConfirmed = true
            return true
        }
        // Switching to a different cell (e.g., after a Hive tip) requires fresh confirmation.
        if (confirmClusterId != clusterId) {
            confirmClusterId = clusterId
            confirmX = rawCamX
            confirmY = rawCamY
            lastConfirmTimestampMs = timestampMs
            cameraConfirmStreak = 1
            cameraConfirmed = false
            hasSmoothedCameraTarget = false
            return false
        }
        // Re-polling the exact same camera frame does not advance confirmation, but keeps an
        // already-confirmed lock smoothly active until the next camera frame arrives.
        if (timestampMs == lastConfirmTimestampMs) {
            return cameraConfirmed
        }
        val jump = hypot(rawCamX - confirmX, rawCamY - confirmY)
        confirmX = rawCamX
        confirmY = rawCamY
        lastConfirmTimestampMs = timestampMs
        if (jump > cameraConfirmGateMeters) {
            cameraConfirmStreak = 1
            cameraConfirmed = false
            hasSmoothedCameraTarget = false
            return false
        }
        if (cameraConfirmStreak < cameraConfirmFrames) {
            cameraConfirmStreak++
        }
        if (cameraConfirmStreak >= cameraConfirmFrames) {
            cameraConfirmed = true
        }
        return cameraConfirmed
    }

    private fun diagnoseNearestClusterRejection(
        nearest: ClusterTargetSnapshot?,
        nowMs: Long,
        preferRedAlliance: Boolean,
        maxAgeMs: Long,
    ): CameraRejectionReason {
        if (nearest == null) return CameraRejectionReason.NO_CLUSTER_VISIBLE
        if (!nearest.isFresh(nowMs, maxAgeMs)) return CameraRejectionReason.STALE_FRAME
        val isRedCluster = nearest.clusterId.startsWith("red-")
        if (isRedCluster != preferRedAlliance) return CameraRejectionReason.WRONG_ALLIANCE
        if (!nearest.isUpright(cameraPitchUpRadians, minUprightAlignment)) {
            return CameraRejectionReason.CELL_UPSIDE_DOWN
        }
        val minHeight = minHiveOpeningHeightMeters
        if (minHeight != null) {
            val h = nearest.targetHeightMeters(cameraHeightMeters, cameraPitchUpRadians)
            if (!h.isFinite() || h < minHeight) return CameraRejectionReason.BELOW_MIN_HEIGHT
        }
        return CameraRejectionReason.NO_CLUSTER_VISIBLE
    }

    private fun turretPivotFieldPose(robotPose: Pose2d): Pose2d {
        if (turretPivotForwardMeters == 0.0 && turretPivotLeftMeters == 0.0) return robotPose
        val c = robotPose.heading.cos
        val s = robotPose.heading.sin
        return Pose2d(
            robotPose.x + turretPivotForwardMeters * c - turretPivotLeftMeters * s,
            robotPose.y + turretPivotForwardMeters * s + turretPivotLeftMeters * c,
            robotPose.heading,
        )
    }

    internal fun selectBestCluster(
        clusters: List<ClusterTargetSnapshot>,
        nowMs: Long,
        preferRedAlliance: Boolean?,
        maxAgeMs: Long,
    ): ClusterTargetSnapshot? {
        var best: ClusterTargetSnapshot? = null
        val minHeight = minHiveOpeningHeightMeters
        for (i in clusters.indices) {
            val c = clusters[i]
            if (!c.isFresh(nowMs, maxAgeMs)) continue
            if (!c.isUpright(cameraPitchUpRadians, minUprightAlignment)) continue
            if (minHeight != null) {
                val h = c.targetHeightMeters(cameraHeightMeters, cameraPitchUpRadians)
                if (!h.isFinite() || h < minHeight) continue
            }
            if (preferRedAlliance != null) {
                val isRedCluster = c.clusterId.startsWith("red-")
                if (isRedCluster != preferRedAlliance) continue
            }
            if (best == null || c.contributingTags > best.contributingTags ||
                (c.contributingTags == best.contributingTags && c.rangeMeters < best.rangeMeters)
            ) {
                best = c
            }
        }
        return best
    }

    private fun resolveFieldHalfCellIndex(robotX: Double, cellIndexOverride: Int?): Int {
        if (cellIndexOverride != null) {
            return cellIndexOverride.coerceIn(0, 1)
        }
        return BiobuzzBallisticSolver.hiveCellIndexForFieldHalf(
            robotX = robotX,
            previousCellIndex = lastSelectedCellIndex,
            halfHysteresisMeters = fieldHalfHysteresisMeters,
        )
    }

    companion object {
        const val DEFAULT_AIM_HEADING_KP: Double = 4.2
        const val DEFAULT_MAX_AIM_OMEGA_RAD_PER_SEC: Double = 3.5
        /** Rejects upside-down cells and mid-tip transitions (~69.5 deg from vertical). */
        const val DEFAULT_MIN_UPRIGHT_ALIGNMENT: Double = 0.35
        /** Recommended secondary height gate above the 1.116 m Hive pivot toward the 1.46 m upward opening. */
        const val DEFAULT_MIN_UPWARD_HIVE_HEIGHT_METERS: Double = 1.25
        /** Recommended sanity bound from the alliance Hive pivot when Pinpoint is field-localized. */
        const val DEFAULT_MAX_CAMERA_DEVIATION_METERS: Double = 1.25
        /** Maximum turret slew speed (rad/s) for accepting on-turret camera fine-tuning updates. */
        const val DEFAULT_MAX_TURRET_SLEW_FOR_CAMERA_RAD_PER_SEC: Double = 2.5
        /** Default exponential target smoothing alpha when the Limelight rides on the turret. */
        const val DEFAULT_ON_TURRET_SMOOTHING_ALPHA: Double = 0.35
        /** Default confirmation frame count (`1` = immediate; set `2` on physical hardware to reject single-frame glitches). */
        const val DEFAULT_CAMERA_CONFIRM_FRAMES: Int = 1
        /** Maximum field-space jump (meters) allowed between consecutive confirming camera frames. */
        const val DEFAULT_CAMERA_CONFIRM_GATE_METERS: Double = 0.25
        /** Delay (ms) on Stage 1 odometry before starting a bounded turret tag-search sweep. */
        const val DEFAULT_SEARCH_START_DELAY_MS: Long = 350L
        /** Default half-angle amplitude of turret search sweep (`+/-35 deg`). */
        val DEFAULT_SEARCH_AMPLITUDE_RAD: Double = Math.toRadians(35.0)
        /** Default turret search rate (`0.6 rad/s` ~= `34 deg/s`, well below the camera slew gate). */
        const val DEFAULT_SEARCH_SWEEP_RATE_RAD_PER_SEC: Double = 0.6
        /** Default maximum search duration (`2.0 s`) before returning to Stage 1 odometry fallback. */
        const val DEFAULT_SEARCH_MAX_DURATION_MS: Long = 2_000L
        const val RED_HIVE_Y_METERS: Double = BiobuzzBallisticSolver.RED_HIVE_Y_METERS
        const val BLUE_HIVE_Y_METERS: Double = BiobuzzBallisticSolver.BLUE_HIVE_Y_METERS

        val FLOWER_COORDINATES_METERS: Array<DoubleArray> = arrayOf(
            doubleArrayOf(1.728216, 0.5941695),
            doubleArrayOf(-0.5941695, 1.728216),
            doubleArrayOf(-1.728216, -0.5941695),
            doubleArrayOf(0.5941695, -1.728216),
        )
    }
}
