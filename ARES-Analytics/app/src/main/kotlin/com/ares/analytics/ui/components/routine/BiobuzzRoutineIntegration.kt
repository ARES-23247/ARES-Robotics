package com.ares.analytics.ui.components.routine

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.ares.analytics.ui.theme.AresGold
import com.ares.analytics.ui.theme.AresSurface
import com.ares.analytics.ui.theme.AresTextPrimary
import com.ares.analytics.viewmodel.routine.RoutinePreviewAction
import com.areslib.routine.RoutineDocument
import com.areslib.routine.RoutineDriveStep
import com.areslib.routine.RoutineHeadingMode
import com.areslib.routine.RoutinePose
import com.areslib.routine.RoutineStep
import com.areslib.routine.RoutineStepKind
import com.areslib.routine.RoutineValidationIssue
import com.areslib.routine.RoutineValidationSeverity
import kotlin.math.PI
import kotlin.math.atan2

/**
 * Canonical BIOBUZZ field targets for 1-click pose & heading snapping in the Routine Builder.
 */
enum class BiobuzzSemanticTarget(
    val displayName: String,
    val category: String,
    val pose: RoutinePose?,
    val lookAtPoint: RoutinePose? = null,
) {
    FLOWER_1_COLLECT(
        displayName = "Flower 1 · Collect (0.27m standoff)",
        category = "Collect",
        pose = RoutinePose(xMeters = 1.4582, yMeters = 0.5942, headingRadians = 0.0),
    ),
    FLOWER_2_COLLECT(
        displayName = "Flower 2 · Collect (0.27m standoff)",
        category = "Collect",
        pose = RoutinePose(xMeters = -0.5942, yMeters = 1.4582, headingRadians = PI / 2.0),
    ),
    FLOWER_3_COLLECT(
        displayName = "Flower 3 · Collect (0.27m standoff)",
        category = "Collect",
        pose = RoutinePose(xMeters = -1.4582, yMeters = -0.5942, headingRadians = PI),
    ),
    FLOWER_4_COLLECT(
        displayName = "Flower 4 · Collect (0.27m standoff)",
        category = "Collect",
        pose = RoutinePose(xMeters = 0.5942, yMeters = -1.4582, headingRadians = -PI / 2.0),
    ),
    FLOWER_1_SHOT(
        displayName = "Flower 1 · Sweet-Spot Shot (6.37V)",
        category = "Flower Shot",
        pose = RoutinePose(xMeters = 0.7282, yMeters = 0.5942, headingRadians = 0.0),
    ),
    FLOWER_2_SHOT(
        displayName = "Flower 2 · Sweet-Spot Shot (6.37V)",
        category = "Flower Shot",
        pose = RoutinePose(xMeters = -0.5942, yMeters = 0.7282, headingRadians = PI / 2.0),
    ),
    FLOWER_3_SHOT(
        displayName = "Flower 3 · Sweet-Spot Shot (6.37V)",
        category = "Flower Shot",
        pose = RoutinePose(xMeters = -0.7282, yMeters = -0.5942, headingRadians = PI),
    ),
    FLOWER_4_SHOT(
        displayName = "Flower 4 · Sweet-Spot Shot (6.37V)",
        category = "Flower Shot",
        pose = RoutinePose(xMeters = 0.5942, yMeters = -0.7282, headingRadians = -PI / 2.0),
    ),
    RED_HIVE_SWEET_SPOT(
        displayName = "Red Hive · Sweet-Spot Shot (11.5–12V)",
        category = "Hive Shot",
        pose = RoutinePose(
            xMeters = 1.35,
            yMeters = 1.35,
            headingRadians = atan2(0.32385 - 1.35, -0.33875 - 1.35),
        ),
    ),
    BLUE_HIVE_SWEET_SPOT(
        displayName = "Blue Hive · Sweet-Spot Shot (11.5–12V)",
        category = "Hive Shot",
        pose = RoutinePose(
            xMeters = -1.35,
            yMeters = -1.35,
            headingRadians = atan2(-0.32385 - (-1.35), 0.33875 - (-1.35)),
        ),
    ),
    LOOK_AT_RED_HIVE(
        displayName = "Aim Point-Towards · Red Hive Cell",
        category = "Look-At",
        pose = null,
        lookAtPoint = RoutinePose(xMeters = -0.33875, yMeters = 0.32385, headingRadians = 0.0),
    ),
    LOOK_AT_BLUE_HIVE(
        displayName = "Aim Point-Towards · Blue Hive Cell",
        category = "Look-At",
        pose = null,
        lookAtPoint = RoutinePose(xMeters = 0.33875, yMeters = -0.32385, headingRadians = 0.0),
    );

    /**
     * Applies this semantic target preset to a [RoutineDriveStep].
     */
    fun applyTo(drive: RoutineDriveStep): RoutineDriveStep = when {
        pose != null -> drive.copy(
            target = pose,
            headingMode = RoutineHeadingMode.LINEAR,
        )
        lookAtPoint != null -> drive.copy(
            headingMode = RoutineHeadingMode.POINT_TOWARDS,
            lookAtPoint = lookAtPoint,
            target = RoutinePose(
                xMeters = drive.target.xMeters,
                yMeters = drive.target.yMeters,
                headingRadians = atan2(
                    lookAtPoint.yMeters - drive.target.yMeters,
                    lookAtPoint.xMeters - drive.target.xMeters,
                ),
            ),
        )
        else -> drive
    }
}

/**
 * Result of simulating BIOBUZZ `0..4` ball inventory across a [RoutineDocument].
 */
data class BiobuzzInventorySimulationResult(
    val usesBiobuzzActions: Boolean,
    val initialBalls: Int,
    val finalBalls: Int,
    val stepBallCounts: Map<String, Int>,
    val issues: List<RoutineValidationIssue>,
)

object BiobuzzRoutineInventoryValidator {
    const val MAX_CAPACITY: Int = 4
    const val DEFAULT_INITIAL_PRELOADS: Int = 4

    const val EMPTY_SHOT_WARNING_CODE: String = "biobuzz_empty_shot_warning"
    const val CAPACITY_OVERFLOW_WARNING_CODE: String = "biobuzz_capacity_overflow_warning"

    fun isBiobuzzIntakeAction(actionKey: String?, arguments: Map<String, String> = emptyMap()): Boolean {
        if (actionKey == null) return false
        val key = actionKey.lowercase()
        if (!key.contains("biobuzz-intake") && !key.contains("biobuzz_intake")) return false
        val voltage = arguments["value"]?.toDoubleOrNull()
        return voltage == null || voltage > 1.0
    }

    fun isBiobuzzFeedShotAction(actionKey: String?, arguments: Map<String, String> = emptyMap()): Boolean {
        if (actionKey == null) return false
        val key = actionKey.lowercase()
        val isTransfer = (key.contains("biobuzz-shooter") || key.contains("biobuzz_shooter")) &&
            (key.contains("transfer") || key.contains("feed") || key.contains("shoot"))
        if (!isTransfer) return false
        val voltage = arguments["value"]?.toDoubleOrNull()
        return voltage == null || voltage > 1.0
    }

    /**
     * Simulates ball inventory (`0..4`) across [routine] and emits non-blocking
     * [RoutineValidationSeverity.WARNING] diagnostics when shooting empty (`0/4`) or intaking when
     * already full (`4/4`).
     */
    fun simulateRoutineInventory(
        routine: RoutineDocument,
        initialBalls: Int = DEFAULT_INITIAL_PRELOADS,
        maxCapacity: Int = MAX_CAPACITY,
    ): BiobuzzInventorySimulationResult {
        var balls = initialBalls.coerceIn(0, maxCapacity)
        var usesBiobuzz = false
        val stepBallCounts = linkedMapOf<String, Int>()
        val issues = mutableListOf<RoutineValidationIssue>()

        fun applyActionEffect(
            stepPath: String,
            stepId: String,
            actionKey: String?,
            arguments: Map<String, String>,
        ) {
            if (actionKey == null) return
            if (actionKey.lowercase().contains("biobuzz")) {
                usesBiobuzz = true
            }
            if (isBiobuzzIntakeAction(actionKey, arguments)) {
                usesBiobuzz = true
                if (balls >= maxCapacity) {
                    issues += RoutineValidationIssue(
                        severity = RoutineValidationSeverity.WARNING,
                        documentId = routine.documentId,
                        path = stepPath,
                        code = CAPACITY_OVERFLOW_WARNING_CODE,
                        message = "BIOBUZZ intake action '$actionKey' runs when simulated inventory is already full ($balls/$maxCapacity balls)",
                    )
                } else {
                    balls = (balls + 1).coerceAtMost(maxCapacity)
                }
            } else if (isBiobuzzFeedShotAction(actionKey, arguments)) {
                usesBiobuzz = true
                if (balls <= 0) {
                    issues += RoutineValidationIssue(
                        severity = RoutineValidationSeverity.WARNING,
                        documentId = routine.documentId,
                        path = stepPath,
                        code = EMPTY_SHOT_WARNING_CODE,
                        message = "BIOBUZZ shooter feed action '$actionKey' runs when simulated inventory is empty (0/$maxCapacity balls)",
                    )
                } else {
                    balls = (balls - 1).coerceAtLeast(0)
                }
            }
            stepBallCounts[stepId] = balls
        }

        fun walkSteps(steps: List<RoutineStep>, pathPrefix: String) {
            for (step in steps) {
                val stepPath = "$pathPrefix/${step.stepId}"
                when (step.kind) {
                    RoutineStepKind.ACTION -> {
                        applyActionEffect(stepPath, step.stepId, step.actionKey, step.arguments)
                    }
                    RoutineStepKind.DRIVE_TO -> {
                        val drive = step.drive
                        if (drive != null) {
                            drive.duringActionKeys.forEach { key ->
                                applyActionEffect("$stepPath.drive.duringActionKeys", step.stepId, key, emptyMap())
                            }
                            drive.markers.sortedBy { it.progress }.forEachIndexed { idx, marker ->
                                applyActionEffect("$stepPath.drive.markers[$idx]", step.stepId, marker.actionKey, emptyMap())
                            }
                            drive.arrivalActionKeys.forEach { key ->
                                applyActionEffect("$stepPath.drive.arrivalActionKeys", step.stepId, key, emptyMap())
                            }
                        }
                        stepBallCounts[step.stepId] = balls
                    }
                    RoutineStepKind.REPEAT -> {
                        val count = (step.repeatCount ?: 1).coerceIn(1, 20)
                        repeat(count) {
                            walkSteps(step.children, "$stepPath.children")
                        }
                        stepBallCounts[step.stepId] = balls
                    }
                    else -> {
                        step.deadline?.let { walkSteps(listOf(it), "$stepPath.deadline") }
                        walkSteps(step.children, "$stepPath.children")
                        walkSteps(step.elseChildren, "$stepPath.elseChildren")
                        stepBallCounts[step.stepId] = balls
                    }
                }
            }
        }

        walkSteps(routine.steps, "steps")
        return BiobuzzInventorySimulationResult(
            usesBiobuzzActions = usesBiobuzz,
            initialBalls = initialBalls.coerceIn(0, maxCapacity),
            finalBalls = balls,
            stepBallCounts = stepBallCounts,
            issues = if (usesBiobuzz) issues else emptyList(),
        )
    }

    /**
     * Computes the simulated `0..4` ball inventory at [timeSeconds] along the routine timeline scrubber
     * when the routine uses BIOBUZZ actions, or returns `null` for non-BIOBUZZ routines.
     */
    fun sampleInventoryAtTime(
        previewActions: List<RoutinePreviewAction>,
        timeSeconds: Double,
        initialBalls: Int = DEFAULT_INITIAL_PRELOADS,
        maxCapacity: Int = MAX_CAPACITY,
    ): Int? {
        val hasBiobuzz = previewActions.any { it.actionKey.lowercase().contains("biobuzz") }
        if (!hasBiobuzz) return null
        var balls = initialBalls.coerceIn(0, maxCapacity)
        val sorted = previewActions.sortedBy { it.timeSeconds }
        for (action in sorted) {
            if (action.timeSeconds > timeSeconds + 1e-6) break
            if (isBiobuzzIntakeAction(action.actionKey, action.arguments)) {
                balls = (balls + 1).coerceAtMost(maxCapacity)
            } else if (isBiobuzzFeedShotAction(action.actionKey, action.arguments)) {
                balls = (balls - 1).coerceAtLeast(0)
            }
        }
        return balls
    }
}

/**
 * 1-click BIOBUZZ semantic target picker for `DRIVE_TO` step cards in the Routine Builder.
 */
@Composable
internal fun BiobuzzSemanticTargetPicker(
    drive: RoutineDriveStep,
    onUpdateDrive: (RoutineDriveStep) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    Box(modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = AresGold),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Snap to BIOBUZZ Target (Flower / Hive)...",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium,
                )
                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = AresSurface,
        ) {
            BiobuzzSemanticTarget.entries.forEach { target ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = target.displayName,
                            color = AresTextPrimary,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    },
                    onClick = {
                        expanded = false
                        onUpdateDrive(target.applyTo(drive))
                    },
                )
            }
        }
    }
}
