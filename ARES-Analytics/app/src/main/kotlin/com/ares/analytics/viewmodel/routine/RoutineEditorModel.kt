package com.ares.analytics.viewmodel.routine

import com.ares.analytics.shared.models.League
import com.ares.analytics.ui.components.pathplanner.Waypoint
import com.ares.analytics.viewmodel.pathing.RobotDimensions
import com.ares.analytics.viewmodel.pathing.legalCenterBounds
import com.areslib.catalog.ActionDescriptor
import com.areslib.catalog.CapabilityCatalogDocument
import com.areslib.catalog.CapabilityParameterDescriptor
import com.areslib.catalog.ConditionDescriptor
import com.areslib.catalog.validateCapabilityArguments
import com.areslib.routine.AutonomousCatalogEntry
import com.areslib.routine.RoutineDocument
import com.areslib.routine.RoutineAlliance
import com.areslib.routine.RoutineDriveStep
import com.areslib.routine.RoutinePose
import com.areslib.routine.RoutineStep
import com.areslib.routine.RoutineStepKind
import com.areslib.routine.RoutineValidationContext
import com.areslib.routine.RoutineValidationIssue
import com.areslib.routine.RoutineValidationSeverity
import com.areslib.routine.validateRoutine
import kotlin.math.hypot

/**
 * Review-only input for the novice First Routine guide.
 *
 * Applying this model creates an unsaved canonical draft. It never writes project files, runs
 * code generation, or commands either a simulator or physical robot.
 */
data class GuidedFirstRoutinePlan(
    val name: String,
    val startingPose: RoutinePose,
    val targetPose: RoutinePose,
    val authoredAlliance: RoutineAlliance = RoutineAlliance.RED,
    val mirrorForOppositeAlliance: Boolean = true,
)

/** Conservative, field-valid starting values that the student must still review on the canvas. */
fun defaultGuidedFirstRoutinePlan(
    league: League,
    dimensions: RobotDimensions,
): GuidedFirstRoutinePlan {
    val bounds = legalCenterBounds(league, dimensions, headingRadians = 0.0)
    val startX = (bounds.minX + bounds.maxX) / 2.0
    val startY = (bounds.minY + bounds.maxY) / 2.0
    val forwardRoom = bounds.maxX - startX
    val backwardRoom = startX - bounds.minX
    val direction = if (forwardRoom >= 0.60 || forwardRoom >= backwardRoom) 1.0 else -1.0
    val available = if (direction > 0.0) forwardRoom else backwardRoom
    val distance = available.coerceAtMost(0.75).coerceAtLeast(0.0)
    return GuidedFirstRoutinePlan(
        name = "First simulator drive",
        startingPose = RoutinePose(startX, startY, 0.0),
        targetPose = RoutinePose(startX + direction * distance, startY, 0.0),
    )
}

/** Plain-language, fail-closed checks shared by the dialog and the state owner. */
fun validateGuidedFirstRoutinePlan(
    plan: GuidedFirstRoutinePlan,
    league: League,
    dimensions: RobotDimensions,
): List<String> = buildList {
    if (plan.name.isBlank()) add("Give the routine a name so it can be found again.")
    if (plan.name.trim().length > 80) add("Keep the routine name to 80 characters or fewer.")

    fun validatePose(label: String, pose: RoutinePose) {
        if (!pose.xMeters.isFinite() || !pose.yMeters.isFinite() || !pose.headingRadians.isFinite()) {
            add("$label must use finite X, Y, and heading values.")
            return
        }
        if (!routinePoseFitsField(pose, league, dimensions)) {
            add("$label would place part of the robot outside the field boundary.")
        }
    }
    validatePose("Starting pose", plan.startingPose)
    validatePose("Drive goal", plan.targetPose)

    if (listOf(plan.startingPose, plan.targetPose).all {
            it.xMeters.isFinite() && it.yMeters.isFinite()
        }
    ) {
        val distance = hypot(
            plan.targetPose.xMeters - plan.startingPose.xMeters,
            plan.targetPose.yMeters - plan.startingPose.yMeters,
        )
        if (distance < 0.10) add("Move the drive goal at least 0.10 m from the starting pose.")
        if (distance > 2.00) add("Keep a first guided move at 2.00 m or less; add later goals in the full editor.")
    }
}.distinct()

fun guidedFirstRoutineDocument(documentId: String, plan: GuidedFirstRoutinePlan): RoutineDocument =
    RoutineDocument(
        documentId = documentId,
        name = plan.name.trim(),
        description = "A simulator-first autonomous draft created by the guided First Routine flow.",
        steps = listOf(
            RoutineStep.driveTo(
                RoutineDriveStep(
                    target = plan.targetPose,
                    motionPresetKey = "safe",
                ),
            ),
        ),
    )

fun guidedFirstRoutineEntry(documentId: String, plan: GuidedFirstRoutinePlan): AutonomousCatalogEntry =
    AutonomousCatalogEntry(
        entryId = documentId,
        displayName = plan.name.trim(),
        routineId = documentId,
        startingPose = plan.startingPose,
        authoredAlliance = plan.authoredAlliance,
        mirrorForOppositeAlliance = plan.mirrorForOppositeAlliance,
    )

/** Creates a valid novice-friendly starting payload for every supported routine node. */
fun defaultRoutineStep(
    kind: RoutineStepKind,
    pose: RoutinePose,
    actionKey: String?,
    conditionKey: String?,
    calledRoutineId: String?
): RoutineStep = when (kind) {
    RoutineStepKind.ACTION -> RoutineStep.action(actionKey ?: "select.action")
    RoutineStepKind.DRIVE_TO -> RoutineStep.driveTo(RoutineDriveStep(pose))
    RoutineStepKind.WAIT -> RoutineStep.wait(1.0)
    RoutineStepKind.WAIT_UNTIL -> RoutineStep.waitUntil(conditionKey ?: "select.condition", 2.0)
    RoutineStepKind.TOGETHER -> RoutineStep.together(listOf(RoutineStep.wait(0.25)))
    RoutineStepKind.FIRST_TO_FINISH -> RoutineStep.firstToFinish(listOf(RoutineStep.wait(0.25)))
    RoutineStepKind.DEADLINE -> RoutineStep.deadline(RoutineStep.wait(1.0), emptyList())
    RoutineStepKind.CALL -> RoutineStep.call(calledRoutineId ?: "select-routine")
    RoutineStepKind.REPEAT -> RoutineStep.repeat(2, listOf(RoutineStep.wait(0.25)))
    RoutineStepKind.BRANCH -> RoutineStep.branch(
        conditionKey ?: "select.condition",
        whenTrue = listOf(RoutineStep.wait(0.25))
    )
}

internal fun routinePoseFitsField(pose: RoutinePose, league: League, dimensions: RobotDimensions): Boolean {
    if (!pose.xMeters.isFinite() || !pose.yMeters.isFinite() || !pose.headingRadians.isFinite()) return false
    val bounds = legalCenterBounds(league, dimensions, pose.headingRadians)
    return bounds.canFit && pose.xMeters in bounds.minX..bounds.maxX && pose.yMeters in bounds.minY..bounds.maxY
}

fun clampRoutinePose(pose: RoutinePose, league: League, dimensions: RobotDimensions): RoutinePose {
    if (!pose.xMeters.isFinite() || !pose.yMeters.isFinite() || !pose.headingRadians.isFinite()) return pose
    val bounds = legalCenterBounds(league, dimensions, pose.headingRadians)
    return pose.copy(
        xMeters = pose.xMeters.coerceIn(bounds.minX, bounds.maxX),
        yMeters = pose.yMeters.coerceIn(bounds.minY, bounds.maxY)
    )
}

fun RoutineStep.clampDriveTargets(league: League, dimensions: RobotDimensions): RoutineStep {
    val driveStep = drive
    return copy(
        drive = driveStep?.copy(target = clampRoutinePose(driveStep.target, league, dimensions)),
        children = children.map { it.clampDriveTargets(league, dimensions) },
        deadline = deadline?.clampDriveTargets(league, dimensions),
        elseChildren = elseChildren.map { it.clampDriveTargets(league, dimensions) }
    )
}

fun List<RoutineStep>.lastRoutineDriveTarget(): RoutinePose? = asReversed().firstNotNullOfOrNull { step ->
    step.elseChildren.lastRoutineDriveTarget()
        ?: step.children.lastRoutineDriveTarget()
        ?: step.deadline?.let { listOf(it).lastRoutineDriveTarget() }
        ?: step.drive?.target
}

fun List<RoutineStep>.routineDriveStepsInExecutionOrder(): List<RoutineDriveStep> = buildList {
    fun visit(step: RoutineStep) {
        step.drive?.let(::add)
        step.deadline?.let(::visit)
        step.children.forEach(::visit)
        step.elseChildren.forEach(::visit)
    }
    this@routineDriveStepsInExecutionOrder.forEach(::visit)
}

/** Replaces exactly one nested node without depending on its current list position. */
fun List<RoutineStep>.updateStepById(stepId: String, transform: (RoutineStep) -> RoutineStep): List<RoutineStep> =
    map { step ->
        if (step.stepId == stepId) transform(step).copy(stepId = stepId) else step.copy(
            children = step.children.updateStepById(stepId, transform),
            deadline = step.deadline?.let { listOf(it).updateStepById(stepId, transform).single() },
            elseChildren = step.elseChildren.updateStepById(stepId, transform)
        )
    }

/** Removes one nested node while preserving every unaffected node identity. */
fun List<RoutineStep>.removeStepById(stepId: String): List<RoutineStep> = mapNotNull { step ->
    if (step.stepId == stepId) null else step.copy(
        children = step.children.removeStepById(stepId),
        deadline = step.deadline?.takeUnless { it.stepId == stepId }?.let {
            listOf(it).removeStepById(stepId).singleOrNull()
        },
        elseChildren = step.elseChildren.removeStepById(stepId)
    )
}

/** Moves a node only within its owning sibling lane. */
fun List<RoutineStep>.moveStepById(stepId: String, direction: Int): List<RoutineStep> {
    if (direction == 0) return this
    val index = indexOfFirst { it.stepId == stepId }
    if (index >= 0) {
        val destination = index.toLong() + direction
        if (destination < 0 || destination >= size) return this
        return toMutableList().apply { add(destination.toInt(), removeAt(index)) }
    }
    var updated: MutableList<RoutineStep>? = null
    for (i in indices) {
        val original = this[i]
        val changed = original.moveDescendantsById(stepId, direction)
        if (changed !== original) {
            if (updated == null) updated = toMutableList()
            updated[i] = changed
        }
    }
    return updated ?: this
}

private fun RoutineStep.moveDescendantsById(stepId: String, direction: Int): RoutineStep {
    val updatedChildren = children.moveStepById(stepId, direction)
    // The deadline itself has no sibling lane, but its descendants may have one.
    val updatedDeadline = deadline?.moveDescendantsById(stepId, direction)
    val updatedElse = elseChildren.moveStepById(stepId, direction)
    return if (updatedChildren === children && updatedDeadline === deadline && updatedElse === elseChildren) this
    else copy(children = updatedChildren, deadline = updatedDeadline, elseChildren = updatedElse)
}

fun List<RoutineStep>.withRoutineRouteWaypoints(
    waypoints: Iterator<Waypoint>,
    league: League,
    dimensions: RobotDimensions
): List<RoutineStep> = map { step ->
    val updatedDrive = step.drive?.let { drive ->
        if (!waypoints.hasNext()) return@let drive
        val waypoint = waypoints.next()
        drive.copy(
            target = clampRoutinePose(
                RoutinePose(
                    waypoint.x,
                    waypoint.y,
                    waypoint.rotationDeg?.let(Math::toRadians) ?: waypoint.headingRad ?: 0.0
                ),
                league,
                dimensions
            )
        )
    }
    val updatedDeadline = step.deadline?.let { deadline ->
        listOf(deadline).withRoutineRouteWaypoints(waypoints, league, dimensions).single()
    }
    step.copy(
        drive = updatedDrive,
        deadline = updatedDeadline,
        children = step.children.withRoutineRouteWaypoints(waypoints, league, dimensions),
        elseChildren = step.elseChildren.withRoutineRouteWaypoints(waypoints, league, dimensions)
    )
}

/** Validation assembled from the same offline documents that code generation consumes. */
fun routineEditorValidation(
    routine: RoutineDocument,
    catalog: CapabilityCatalogDocument?,
    projectRoutines: List<RoutineDocument>,
    league: League,
    dimensions: RobotDimensions,
    autonomousEntry: AutonomousCatalogEntry?
): List<RoutineValidationIssue> {
    val actions = catalog?.actions.orEmpty().associateBy(ActionDescriptor::key)
    val conditions = catalog?.conditions.orEmpty().associateBy(ConditionDescriptor::key)
    val documents = (projectRoutines + routine).associateBy(RoutineDocument::documentId)
    val context = RoutineValidationContext(
        documents = documents,
        requireResolvedCalls = true,
        hasAction = catalog?.let { { key: String -> key in actions } },
        hasCondition = catalog?.let { { key: String -> key in conditions } },
        resourcesForAction = { key -> actions[key]?.resources.orEmpty().mapTo(linkedSetOf()) { it.resourceKey } }
    )
    return buildList {
        addAll(validateRoutine(routine, context))
        validateStepFields(
            routine = routine,
            steps = routine.steps,
            path = "steps",
            actions = actions,
            conditions = conditions,
            catalogAvailable = catalog != null,
            league = league,
            dimensions = dimensions,
            issues = this,
        )
        validateSweptFootprintWarnings(routine, league, dimensions, autonomousEntry, this)
        if (league == League.FTC) {
            addAll(com.ares.analytics.ui.components.routine.BiobuzzRoutineInventoryValidator.simulateRoutineInventory(routine).issues)
        }
        autonomousEntry?.let { entry ->
            if (entry.routineId != routine.documentId) {
                add(routineIssue(routine, "autonomousEntry.routineId", "wrong_routine", "Autonomous choice points to another routine"))
            }
            if (!routinePoseFitsField(entry.startingPose, league, dimensions)) {
                add(routineIssue(routine, "autonomousEntry.startingPose", "robot_outside_field", "Starting robot footprint crosses the field boundary"))
            }
        }
    }.distinctBy { listOf(it.path, it.code, it.message) }
}

private fun validateStepFields(
    routine: RoutineDocument,
    steps: List<RoutineStep>,
    path: String,
    actions: Map<String, ActionDescriptor>,
    conditions: Map<String, ConditionDescriptor>,
    catalogAvailable: Boolean,
    league: League,
    dimensions: RobotDimensions,
    issues: MutableList<RoutineValidationIssue>
) {
    steps.forEach { step ->
        val stepPath = "$path/${step.stepId}"
        step.drive?.let { drive ->
            if (!routinePoseFitsField(drive.target, league, dimensions)) {
                issues += routineIssue(routine, "$stepPath.drive.target", "robot_outside_field", "Drive goal robot footprint crosses the field boundary")
            }
            drive.markers.forEachIndexed { index, marker ->
                if (marker.progress !in 0.0..1.0) {
                    issues += routineIssue(routine, "$stepPath.drive.markers[$index]", "invalid_marker_progress", "Marker progress must be between 0% and 100% (0.0 to 1.0)")
                }
                if (catalogAvailable && marker.actionKey !in actions) {
                    issues += routineIssue(routine, "$stepPath.drive.markers[$index].actionKey", "unknown_marker_action", "Marker references unknown action '${marker.actionKey}'")
                } else if (!catalogAvailable) {
                    issues += routineIssue(
                        routine,
                        "$stepPath.drive.markers[$index].actionKey",
                        "capability_catalog_unavailable",
                        "Regenerate the project action catalog before using marker action '${marker.actionKey}'",
                    )
                }
            }
            if (catalogAvailable) {
                drive.duringActionKeys.filter { it !in actions }.forEach { missing ->
                    issues += routineIssue(routine, "$stepPath.drive.duringActionKeys", "unknown_during_action", "During-motion action '$missing' is not declared in action catalog")
                }
                drive.arrivalActionKeys.filter { it !in actions }.forEach { missing ->
                    issues += routineIssue(routine, "$stepPath.drive.arrivalActionKeys", "unknown_arrival_action", "Arrival action '$missing' is not declared in action catalog")
                }
            } else {
                (drive.duringActionKeys + drive.arrivalActionKeys).distinct().forEach { unresolved ->
                    issues += routineIssue(
                        routine,
                        "$stepPath.drive.actions",
                        "capability_catalog_unavailable",
                        "Regenerate the project action catalog before using drive action '$unresolved'",
                    )
                }
            }
        }
        step.durationSeconds?.let { dur ->
            if (dur < 0.0 || dur > 120.0 || !dur.isFinite()) {
                issues += routineIssue(routine, "$stepPath.durationSeconds", "invalid_duration", "Duration must be between 0.0 and 120.0 seconds")
            }
        }
        step.timeoutSeconds?.let { timeout ->
            if (timeout <= 0.0 || timeout > 120.0 || !timeout.isFinite()) {
                issues += routineIssue(routine, "$stepPath.timeoutSeconds", "invalid_timeout", "Timeout must be between 0.0 and 120.0 seconds")
            }
        }
        when (step.kind) {
            RoutineStepKind.ACTION -> {
                if (!catalogAvailable) {
                    issues += routineIssue(
                        routine,
                        "$stepPath.actionKey",
                        "capability_catalog_unavailable",
                        "Regenerate the project action catalog before using action '${step.actionKey}'",
                    )
                }
                actions[step.actionKey]?.let { descriptor ->
                    validateArguments(routine, stepPath, step.arguments, descriptor.parameters, issues)
                }
            }
            RoutineStepKind.WAIT_UNTIL,
            RoutineStepKind.BRANCH -> {
                if (!catalogAvailable) {
                    issues += routineIssue(
                        routine,
                        "$stepPath.conditionKey",
                        "capability_catalog_unavailable",
                        "Regenerate the project condition catalog before using condition '${step.conditionKey}'",
                    )
                }
                conditions[step.conditionKey]?.let { descriptor ->
                    validateArguments(routine, stepPath, step.arguments, descriptor.parameters, issues)
                }
            }
            else -> Unit
        }
        step.deadline?.let {
            validateStepFields(
                routine,
                listOf(it),
                "$stepPath.deadline",
                actions,
                conditions,
                catalogAvailable,
                league,
                dimensions,
                issues,
            )
        }
        validateStepFields(
            routine,
            step.children,
            "$stepPath.children",
            actions,
            conditions,
            catalogAvailable,
            league,
            dimensions,
            issues,
        )
        validateStepFields(
            routine,
            step.elseChildren,
            "$stepPath.elseChildren",
            actions,
            conditions,
            catalogAvailable,
            league,
            dimensions,
            issues,
        )
    }
}

private fun validateArguments(
    routine: RoutineDocument,
    path: String,
    arguments: Map<String, String>,
    parameters: List<CapabilityParameterDescriptor>,
    issues: MutableList<RoutineValidationIssue>
) {
    validateCapabilityArguments(parameters, arguments).forEach { issue ->
        issues += routineIssue(
            routine,
            "$path.arguments.${issue.key}",
            issue.code,
            issue.message,
        )
    }
}

private fun routineIssue(
    routine: RoutineDocument,
    path: String,
    code: String,
    message: String
) = RoutineValidationIssue(RoutineValidationSeverity.ERROR, routine.documentId, path, code, message)

fun defaultAutonomousEntry(
    routine: RoutineDocument,
    league: League,
    dimensions: RobotDimensions,
): AutonomousCatalogEntry = AutonomousCatalogEntry(
    entryId = routine.documentId,
    displayName = routine.name,
    routineId = routine.documentId,
    startingPose = clampRoutinePose(
        routine.steps.firstOrNull()?.drive?.target ?: RoutinePose(0.0, 0.0, 0.0),
        league,
        dimensions,
    ),
    authoredAlliance = RoutineAlliance.RED,
    mirrorForOppositeAlliance = true,
)


fun List<RoutineStep>.withRoutineRouteWaypointsAndAppendRemaining(
    driveWaypoints: List<Waypoint>,
    league: League,
    dimensions: RobotDimensions,
): List<RoutineStep> {
    val iterator = driveWaypoints.iterator()
    val updatedExisting = withRoutineRouteWaypoints(iterator, league, dimensions)
    val remaining = buildList {
        while (iterator.hasNext()) {
            add(iterator.next())
        }
    }
    if (remaining.isEmpty()) return updatedExisting
    val appendedSteps = remaining.mapIndexed { idx, wp ->
        val isInterior = remaining.size >= 2 && idx < remaining.lastIndex
        val clamped = clampRoutinePose(
            RoutinePose(
                xMeters = wp.x,
                yMeters = wp.y,
                headingRadians = wp.rotationDeg?.let(Math::toRadians) ?: wp.headingRad ?: 0.0,
            ),
            league,
            dimensions,
        )
        RoutineStep.driveTo(
            RoutineDriveStep(
                target = clamped,
                motionPresetKey = "balanced",
                headingMode = if (isInterior) com.areslib.routine.RoutineHeadingMode.TANGENTIAL else com.areslib.routine.RoutineHeadingMode.LINEAR,
                blendHandoff = isInterior,
            ),
        )
    }
    return updatedExisting + appendedSteps
}

internal fun validateSweptFootprintWarnings(
    routine: RoutineDocument,
    league: League,
    dimensions: RobotDimensions,
    autonomousEntry: AutonomousCatalogEntry?,
    issues: MutableList<RoutineValidationIssue>,
) {
    var previousPose: RoutinePose? = autonomousEntry?.startingPose
    val driveStepsWithPaths = mutableListOf<Pair<String, RoutineDriveStep>>()
    fun collectDrives(steps: List<RoutineStep>, pathPrefix: String) {
        steps.forEach { step ->
            val stepPath = "$pathPrefix/${step.stepId}"
            step.drive?.let { driveStepsWithPaths += stepPath to it }
            step.deadline?.let { collectDrives(listOf(it), "$stepPath.deadline") }
            collectDrives(step.children, "$stepPath.children")
            collectDrives(step.elseChildren, "$stepPath.elseChildren")
        }
    }
    collectDrives(routine.steps, "steps")
    driveStepsWithPaths.forEachIndexed { idx, (stepPath, drive) ->
        val start = previousPose
        val end = drive.target
        if (start != null && routinePoseFitsField(start, league, dimensions) && routinePoseFitsField(end, league, dimensions)) {
            val dx = end.xMeters - start.xMeters
            val dy = end.yMeters - start.yMeters
            val chordHeading = kotlin.math.atan2(dy, dx)
            var sweptCrossesBoundary = false
            for (sampleIdx in 1..15) {
                val alpha = sampleIdx / 16.0
                val x = start.xMeters + dx * alpha
                val y = start.yMeters + dy * alpha
                val heading = when (drive.headingMode) {
                    com.areslib.routine.RoutineHeadingMode.CONSTANT -> start.headingRadians
                    com.areslib.routine.RoutineHeadingMode.TANGENTIAL -> chordHeading
                    com.areslib.routine.RoutineHeadingMode.TANGENTIAL_REVERSE -> chordHeading + kotlin.math.PI
                    com.areslib.routine.RoutineHeadingMode.POINT_TOWARDS -> {
                        val lookAt = drive.lookAtPoint
                        if (lookAt != null) kotlin.math.atan2(lookAt.yMeters - y, lookAt.xMeters - x) else start.headingRadians
                    }
                    com.areslib.routine.RoutineHeadingMode.LINEAR -> {
                        var dTheta = (end.headingRadians - start.headingRadians + kotlin.math.PI) % (2.0 * kotlin.math.PI)
                        if (dTheta < 0.0) dTheta += 2.0 * kotlin.math.PI
                        start.headingRadians + (dTheta - kotlin.math.PI) * alpha
                    }
                }
                if (!routinePoseFitsField(RoutinePose(x, y, heading), league, dimensions)) {
                    sweptCrossesBoundary = true
                    break
                }
            }
            if (sweptCrossesBoundary) {
                issues += RoutineValidationIssue(
                    severity = RoutineValidationSeverity.WARNING,
                    documentId = routine.documentId,
                    path = "$stepPath.drive.sweptFootprint",
                    code = "swept_footprint_collision_warning",
                    message = "Swept robot footprint along drive ${idx + 1} rotates across the field boundary during motion",
                )
            }
        }
        previousPose = end
    }
}
