package org.aresfirst.starter.frc

import com.areslib.action.RobotAction
import com.areslib.math.coordinate.AllianceMirroring
import com.areslib.math.coordinate.FieldOrigin
import com.areslib.math.geometry.Pose2d
import com.areslib.math.geometry.Rotation2d
import com.areslib.routine.AutonomousCatalogEntry
import com.areslib.routine.AutonomousCatalogResolution
import com.areslib.routine.AutonomousCatalogResolver
import com.areslib.routine.RoutineAlliance
import com.areslib.routine.RoutineDocument
import com.areslib.routine.RoutineDriveStep
import com.areslib.routine.RoutineHeadingMode
import com.areslib.routine.RoutinePose
import com.areslib.routine.RoutineRequestResult
import com.areslib.routine.RoutineStep
import com.areslib.routine.ownRoutineTaskTree
import com.areslib.sequencer.ParallelDeadlineGroup
import com.areslib.sequencer.ParallelTaskGroup
import com.areslib.sequencer.SequentialTaskGroup
import com.areslib.sequencer.Task
import com.areslib.sequencer.TaskCallbacks
import com.areslib.sequencer.TaskStateMachine
import com.areslib.sequencer.TaskStatus
import com.areslib.sequencer.TaskTimeoutManager
import com.areslib.state.Alliance
import com.areslib.state.FieldType
import com.areslib.state.RobotFieldConfig
import com.areslib.state.RobotFieldManager
import com.areslib.state.RobotFieldValidator
import com.areslib.state.RoutineExecutionStatus
import com.areslib.util.RobotClock
import edu.wpi.first.networktables.NetworkTableInstance
import edu.wpi.first.wpilibj.DriverStation
import com.areslib.frc.runtime.FrcGeneratedProjectControlsRuntime
import org.aresfirst.starter.frc.generated.GeneratedAresProject
import org.aresfirst.starter.frc.generated.GeneratedAresProjectCapabilities
import org.aresfirst.starter.frc.generated.drivebase.GeneratedAresDrivebaseConfig
import kotlin.math.hypot

internal typealias StarterAutonomousSelection = AutonomousCatalogResolution

/** Shares enabled-entry ordering and configured fallback policy with the other league hosts. */
internal class StarterFrcAutonomousSelector(
    entries: List<AutonomousCatalogEntry>,
    defaultEntryId: String?,
) {
    private val resolver = AutonomousCatalogResolver(entries, defaultEntryId)

    val availableEntryIds: List<String> get() = resolver.availableEntryIds

    fun resolve(requestedId: String): StarterAutonomousSelection = resolver.resolve(requestedId)
}

/** Platform-neutral transform shared by starter pose seeding and every generated drive target. */
internal fun transformStarterFrcPose(
    pose: RoutinePose,
    entry: AutonomousCatalogEntry,
    activeAlliance: Alliance,
    field: RobotFieldConfig = RobotFieldManager.activeConfig,
): Pose2d {
    require(pose.xMeters.isFinite() && pose.yMeters.isFinite() && pose.headingRadians.isFinite()) {
        "FRC autonomous pose must contain finite coordinates and raw heading"
    }
    require(field.fieldType == FieldType.FRC &&
        (field.widthMeters == 0.0 || field.widthMeters.isFinite() && field.widthMeters > 0.0) &&
        (field.heightMeters == 0.0 || field.heightMeters.isFinite() && field.heightMeters > 0.0)) {
        "FRC autonomous transforms require a valid FRC field"
    }
    val authoredAlliance = when (entry.authoredAlliance) {
        RoutineAlliance.RED -> Alliance.RED
        RoutineAlliance.BLUE -> Alliance.BLUE
    }
    val base = Pose2d(pose.xMeters, pose.yMeters, Rotation2d(pose.headingRadians))
    if (!entry.mirrorForOppositeAlliance || authoredAlliance == activeAlliance) return base
    return AllianceMirroring.mirror(
        pose = base,
        alliance = Alliance.RED,
        symmetry = field.allianceSymmetry,
        fieldLength = field.resolvedWidthMeters,
        fieldWidth = field.resolvedHeightMeters,
        fieldOrigin = FieldOrigin.CORNER,
    )
}

/** A fail-safe no-motion entry must never teleport the simulated or estimated robot pose. */
internal fun shouldSeedStarterFrcAutonomousPose(entry: AutonomousCatalogEntry): Boolean =
    entry.entryId != "do-nothing" || entry.routineId != "do-nothing"

internal fun resolveStarterFrcAutonomousRequest(
    aresRequested: String?,
    smartDashboardRequested: String?,
    fallback: String,
): String = aresRequested?.trim()?.takeIf(String::isNotEmpty)
    ?: smartDashboardRequested?.trim()?.takeIf(String::isNotEmpty)
    ?: fallback

/** Capability boundary used by both generated TeleOp bindings and generated autonomous routines. */
internal class StarterGeneratedCapabilities(
    private val robot: StarterRobotRuntime,
    private val drivePermitted: Boolean,
    private val actionFactory: ((String) -> Task?)? = null,
) : GeneratedAresProjectCapabilities {
    private var autonomousEntry: AutonomousCatalogEntry? = null
    private var autonomousAlliance: Alliance = Alliance.BLUE
    private var autonomousField: RobotFieldConfig? = null
    private val driveCommand = RobotAction.JoystickDriveIntent(0.0, 0.0, 0.0, isFieldCentric = true)
    private val actionBindings by lazy { GeneratedAresProject.runtimeBindings(this) }

    fun configureAutonomous(entry: AutonomousCatalogEntry, alliance: Alliance) {
        autonomousEntry = entry
        autonomousAlliance = alliance
        autonomousField = RobotFieldManager.activeConfig
    }

    fun clearAutonomous() {
        autonomousEntry = null
        autonomousField = null
    }

    fun transform(pose: RoutinePose): Pose2d = transformStarterFrcPose(
        pose,
        checkNotNull(autonomousEntry) { "Autonomous entry was not configured" },
        autonomousAlliance,
        checkNotNull(autonomousField) { "Autonomous field was not configured" },
    )

    override fun onDriveCommand(vx: Double, vy: Double, omega: Double, active: Boolean) {
        val permitted = drivePermitted && active && vx.isFinite() && vy.isFinite() && omega.isFinite()
        val allianceScale = if (robot.store.state.drive.alliance == Alliance.RED) -1.0 else 1.0
        val x = if (permitted) vx.coerceIn(-1.0, 1.0) else 0.0
        val y = if (permitted) vy.coerceIn(-1.0, 1.0) else 0.0
        val linearScale = (GeneratedAresDrivebaseConfig.MAX_LINEAR_SPEED_METERS_PER_SECOND /
            hypot(x, y).coerceAtLeast(1.0)) * allianceScale
        driveCommand.targetXVelocity = if (x == 0.0) 0.0 else x * linearScale
        driveCommand.targetYVelocity = if (y == 0.0) 0.0 else y * linearScale
        driveCommand.targetAngularVelocity = if (permitted) omega.coerceIn(-1.0, 1.0) *
            GeneratedAresDrivebaseConfig.MAX_ANGULAR_SPEED_RADIANS_PER_SECOND else 0.0
        driveCommand.timestampMs = RobotClock.currentTimeMillis()
        robot.store.dispatch(driveCommand)
    }

    override fun createDriveTask(step: RoutineDriveStep): Task {
        check(drivePermitted) { "FRC drive tasks require a permitted simulation or reviewed physical adapter" }
        val target = transform(step.target)
        val lookAtPoint = step.lookAtPoint?.let { raw ->
            require(raw.xMeters.isFinite() && raw.yMeters.isFinite()) {
                "FRC autonomous lookAtPoint must contain finite coordinates"
            }
            transform(RoutinePose(raw.xMeters, raw.yMeters, 0.0)).translation
        }
        require(step.headingMode != RoutineHeadingMode.POINT_TOWARDS || lookAtPoint != null) {
            "POINT_TOWARDS drive step requires a finite lookAtPoint"
        }
        val preset = StarterFrcMotionPreset.fromKey(step.motionPresetKey)
        val created = ArrayList<Task>()
        val cleanupOwners = java.util.IdentityHashMap<Task, Boolean>()
        fun <T : Task> own(task: T): T {
            check(TaskStateMachine.getStatus(task) == TaskStatus.PENDING) { "Action factories must return unstarted tasks" }
            check(!cleanupOwners.containsKey(task)) { "Action factories must return distinct task instances" }
            cleanupOwners[task] = true
            created += task
            return task
        }
        try {
            val drive = own(StarterFrcDriveToPoseTask(target, preset, step.headingMode, lookAtPoint, step.blendHandoff))
            val markerTasks = step.markers.map { marker ->
                val action = own(requireGeneratedAction(marker.actionKey))
                own(StarterFrcDriveMarkerTask(target, marker.progress, action)).also {
                    cleanupOwners[action] = false // The marker owns its private child metadata.
                }
            }
            val duringTasks = step.duringActionKeys.map { own(requireGeneratedAction(it)) }
            val companions = markerTasks + duringTasks
            val driveWithCompanions: Task = if (companions.isEmpty()) drive else own(ParallelDeadlineGroup(drive, companions))
            val arrivals = step.arrivalActionKeys.map { own(requireGeneratedAction(it)) }
            return when (arrivals.size) {
                0 -> driveWithCompanions
                1 -> own(SequentialTaskGroup(listOf(driveWithCompanions, arrivals.single())))
                else -> own(SequentialTaskGroup(listOf(driveWithCompanions, own(ParallelTaskGroup(arrivals)))))
            }
        } catch (failure: Throwable) {
            retainStarterFailure(null, failure)
            for (index in created.indices.reversed()) {
                val task = created[index]
                try {
                    if (cleanupOwners[task] == true) releaseStarterTaskMetadata(task)
                } catch (cleanup: Throwable) { retainStarterFailure(failure, cleanup) }
                finally { TaskTimeoutManager.reset(task); TaskCallbacks.reset(task) }
            }
            throw failure
        }
    }

    private fun requireGeneratedAction(key: String): Task = ownRoutineTaskTree(requireNotNull(
        if (actionFactory != null) actionFactory.invoke(key)
        else actionBindings.createActionTask(key, emptyMap())
    ) { "Generated drive action '$key' is unavailable" })
}

internal enum class StarterFrcMotionPreset(val speedScale: Double) {
    SAFE(0.35),
    BALANCED(0.60),
    FAST(0.85),
    ADAPTIVE(0.50);

    companion object {
        fun fromKey(key: String): StarterFrcMotionPreset = when (key.lowercase()) {
            "safe" -> SAFE
            "balanced" -> BALANCED
            "fast" -> FAST
            "adaptive" -> ADAPTIVE
            else -> throw IllegalArgumentException("Unknown FRC starter motion preset '$key'")
        }
    }
}

/** Validates start pose and every DRIVE_TO target against the active FRC field bounds and obstacles. */
internal fun validateStarterFrcAutonomousBounds(
    entry: AutonomousCatalogEntry,
    activeAlliance: Alliance,
    field: RobotFieldConfig = RobotFieldManager.activeConfig,
    routines: Map<String, RoutineDocument> = GeneratedAresProject.runtimeDefinition.routines,
) {
    if (RobotFieldValidator.validate(field, FieldType.FRC).isNotEmpty()) return
    val halfLength = GeneratedAresProject.ROBOT_LENGTH_METERS / 2.0
    val halfWidth = GeneratedAresProject.ROBOT_WIDTH_METERS / 2.0
    val collision = StarterDriveCollision(field, halfLength, halfWidth)
    if (shouldSeedStarterFrcAutonomousPose(entry)) {
        val start = transformStarterFrcPose(entry.startingPose, entry, activeAlliance, field)
        require(collision.isPoseFree(start.x, start.y, start.heading.radians)) {
            "FRC autonomous start pose (${start.x}, ${start.y}) leaves the field or overlaps a blocking obstacle"
        }
    }
    val routine = routines[entry.routineId] ?: return
    fun visit(steps: List<RoutineStep>) {
        for (step in steps) {
            step.drive?.let { drive ->
                val target = transformStarterFrcPose(drive.target, entry, activeAlliance, field)
                require(collision.isPoseFree(target.x, target.y, target.heading.radians)) {
                    "FRC autonomous drive target (${target.x}, ${target.y}) leaves the field or overlaps a blocking obstacle"
                }
            }
            visit(step.children)
            visit(step.elseChildren)
        }
    }
    visit(routine.steps)
}

/** Owns FRC match-mode selection and the generated routine lifecycle for the generic starter. */
internal class StarterFrcAutonomousRuntime(
    private val robot: StarterRobotRuntime,
    private val simulation: StarterDriveSimulation,
    private val generatedControls: FrcGeneratedProjectControlsRuntime<GeneratedAresProjectCapabilities>,
    private val capabilities: StarterGeneratedCapabilities,
    private val isSimulation: Boolean,
    entries: List<AutonomousCatalogEntry> = GeneratedAresProject.autonomousEntries,
    defaultEntryId: String? = GeneratedAresProject.DEFAULT_AUTONOMOUS_ENTRY_ID,
    private val selectionProvider: () -> String = ::dashboardSelection,
    private val cancelGenerated: (String) -> Unit = generatedControls::cancelAll,
) {
    private val selector = StarterFrcAutonomousSelector(entries, defaultEntryId)
    private var activeExecutionId: Long? = null
    private var selectedEntryId = defaultEntryId ?: "do-nothing"
    private var finished = true
    private var startedAtMs = -1L

    fun publishCatalog() {
        robot.telemetry.putString("ARES/Auto/AvailableDocuments", selector.availableEntryIds.joinToString(","))
        robot.telemetry.putString("ARES/Auto/Source", "generated:${GeneratedAresProject.CONTENT_SHA256}")
        publishStatus("Idle")
    }

    fun autonomousInit() {
        stop("Autonomous reinitialized", status = "Starting")
        try {
            val selection = selector.resolve(selectionProvider())
            val entry = selection.entry
            selectedEntryId = entry.entryId
            val activeAlliance = robot.store.state.drive.alliance
            capabilities.configureAutonomous(entry, activeAlliance)
            validateStarterFrcAutonomousBounds(entry, activeAlliance)
            val now = RobotClock.currentTimeMillis()
            if (shouldSeedStarterFrcAutonomousPose(entry)) {
                val startPose = capabilities.transform(entry.startingPose)
                if (isSimulation) simulation.resetPose(startPose.x, startPose.y, startPose.heading.radians)
                robot.store.dispatch(
                    RobotAction.PoseUpdate(
                        xMeters = startPose.x,
                        yMeters = startPose.y,
                        headingRadians = startPose.heading.radians,
                        timestampMs = now,
                        isReset = true,
                        isExternalEstimate = true,
                        applyControlHubGyroCorrection = false,
                        motionMeasurementsValid = true,
                        imuMeasurementsValid = true,
                    )
                )
            }
            when (val request = generatedControls.requestRoutine(entry.routineId)) {
                is RoutineRequestResult.Accepted -> activeExecutionId = request.executionId
                is RoutineRequestResult.AlreadyRunning -> activeExecutionId = request.executionId
                is RoutineRequestResult.Rejected -> error(request.issues.joinToString("; ") { it.message })
            }
            startedAtMs = now
            finished = false
            publishStatus(if (selection.usedFallback) "Running fallback" else "Running")
        } catch (failure: Throwable) {
            fail("Autonomous preflight failed: ${failure.message ?: failure::class.java.simpleName}")
        }
    }

    fun autonomousPeriodic() {
        if (finished) return
        val now = RobotClock.currentTimeMillis()
        if (startedAtMs < 0L || now < startedAtMs || now - startedAtMs > MATCH_AUTONOMOUS_LIMIT_MS) {
            fail("Autonomous exceeded the 14.8 second match-safe limit")
            return
        }
        val executionId = activeExecutionId ?: run {
            fail("Autonomous routine was not armed")
            return
        }
        try {
            generatedControls.updateRoutines()
            val active = robot.store.state.routineState.executions[executionId]
            if (active != null) {
                robot.telemetry.putString("ARES/Auto/ActiveTask", active.activeStepPath ?: active.routineId)
                return
            }
            val terminal = robot.store.state.routineState.lastTerminalExecution
            if (terminal?.executionId != executionId) {
                fail("Autonomous ended without a matching terminal result")
                return
            }
            when (terminal.status) {
                RoutineExecutionStatus.COMPLETED -> {
                    stop("Autonomous complete", status = "Complete")
                }
                RoutineExecutionStatus.FAILED -> fail(terminal.message ?: "Autonomous task failed")
                RoutineExecutionStatus.CANCELLED -> fail(terminal.message ?: "Autonomous was cancelled")
                RoutineExecutionStatus.REQUESTED,
                RoutineExecutionStatus.RUNNING -> fail("Autonomous left the active set before completion")
            }
        } catch (failure: Throwable) {
            fail("Autonomous runtime failed: ${failure.message ?: failure::class.java.simpleName}")
        }
    }

    fun stop(reason: String, status: String = "Stopped") {
        activeExecutionId = null
        startedAtMs = -1L
        finished = true
        capabilities.clearAutonomous()
        var failure: Throwable? = null
        try { cancelGenerated(reason) } catch (error: Throwable) { failure = retainStarterFailure(failure, error) }
        try { capabilities.onDriveCommand(0.0, 0.0, 0.0, active = false) }
        catch (error: Throwable) { failure = retainStarterFailure(failure, error) }
        try { robot.safeHardware() } catch (error: Throwable) { failure = retainStarterFailure(failure, error) }
        try { publishStatus(status) } catch (error: Throwable) { failure = retainStarterFailure(failure, error) }
        failure?.let { throw it }
    }

    private fun fail(message: String) {
        stop(message, status = "Blocked")
        robot.telemetry.putString("ARES/Auto/Error", message)
        runCatching { DriverStation.reportError("ARES auto: $message", false) }
    }

    private fun publishStatus(status: String) {
        robot.telemetry.putString("ARES/Auto/Selected", selectedEntryId)
        robot.telemetry.putString("ARES/Auto/Status", status)
    }

    internal val isFinishedForTest: Boolean get() = finished
    internal val selectedEntryIdForTest: String get() = selectedEntryId

    private companion object {
        const val ARES_REQUESTED_AUTO_ENTRY = "ARES/Auto/Requested"
        const val SMART_DASHBOARD_TABLE = "SmartDashboard"
        const val SELECTED_AUTO_ENTRY = "SelectedAuto"
        const val MATCH_AUTONOMOUS_LIMIT_MS = 14_800L

        fun dashboardSelection(): String {
            val fallback = GeneratedAresProject.DEFAULT_AUTONOMOUS_ENTRY_ID ?: "do-nothing"
            return runCatching {
                val instance = NetworkTableInstance.getDefault()
                resolveStarterFrcAutonomousRequest(
                    aresRequested = instance.getEntry(ARES_REQUESTED_AUTO_ENTRY).getString(""),
                    smartDashboardRequested = instance.getTable(SMART_DASHBOARD_TABLE)
                        .getEntry(SELECTED_AUTO_ENTRY)
                        .getString(""),
                    fallback = fallback,
                )
            }.getOrDefault(fallback)
        }
    }
}
