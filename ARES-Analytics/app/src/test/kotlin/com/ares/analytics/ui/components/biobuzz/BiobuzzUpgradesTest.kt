package com.ares.analytics.ui.components.biobuzz

import com.ares.analytics.shared.models.League
import com.ares.analytics.ui.components.routine.BiobuzzRoutineInventoryValidator
import com.ares.analytics.ui.components.routine.BiobuzzSemanticTarget
import com.ares.analytics.viewmodel.pathing.RobotDimensions
import com.ares.analytics.viewmodel.routine.RoutinePreviewAction
import com.ares.analytics.viewmodel.routine.routineEditorValidation
import com.ares.analytics.viewmodel.routine.routinePoseFitsField
import com.areslib.routine.RoutineDocument
import com.areslib.routine.RoutineDriveStep
import com.areslib.routine.RoutineHeadingMode
import com.areslib.routine.RoutinePose
import com.areslib.routine.RoutineStep
import com.areslib.routine.RoutineValidationSeverity
import org.ares.biobuzz.BallKind
import org.ares.biobuzz.BiobuzzSnapshot
import org.ares.biobuzz.FlowerView
import org.ares.biobuzz.HiveView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BiobuzzUpgradesTest {

    @Test
    fun `hive tipping summary calculates exact detent load fraction and remaining balls to tip`() {
        // 3 preloaded Red Nectar in upward cell 0 (3 * 0.091 lb = 0.273 lb vs 0.440 lb threshold)
        val redHive = HiveView(
            x = 0.0,
            y = 0.32385,
            red = true,
            angle = Math.PI / 6.0,
            upward = 0,
            tipping = false,
            tips = 1,
            cells = listOf(
                listOf(BallKind.RED_NECTAR, BallKind.RED_NECTAR, BallKind.RED_NECTAR),
                emptyList(),
            ),
        )
        val summary = BiobuzzTacticalCalculator.computeHiveTippingSummary(redHive)
        assertEquals(0, summary.pollenCount)
        assertEquals(3, summary.nectarCount)
        assertEquals(0.273, summary.currentMassLbs, 1e-6)
        // 3 nectar + 4 pollen = 0.493 lb >= 0.440 lb; 3 nectar + 3 pollen = 0.438 lb < 0.440 lb => 4 pollen needed!
        assertEquals(4, summary.remainingPollenToTip)
        // 3 nectar + 2 nectar = 5 nectar = 0.455 lb >= 0.440 lb => 2 nectar needed!
        assertEquals(2, summary.remainingNectarToTip)
        assertTrue(summary.statusBadge.contains("4P/2N to tip"))
    }

    @Test
    fun `flower bottom blocker and live score breakdown identify blocked apertures and alliance points`() {
        val snapshot = BiobuzzSnapshot(
            x = 0.7282,
            y = 0.5942,
            heading = 0.0,
            enabled = true,
            inventory = listOf(BallKind.POLLEN, BallKind.RED_NECTAR),
            balls = emptyList(),
            flowers = listOf(
                // Flower 1: bottom is RED_NECTAR -> blocked!
                FlowerView(1.728216, 0.5941695, listOf(BallKind.RED_NECTAR, BallKind.POLLEN)),
                // Flower 2: bottom is POLLEN -> unblocked!
                FlowerView(-0.5941695, 1.728216, listOf(BallKind.POLLEN, BallKind.POLLEN)),
                FlowerView(-1.728216, -0.5941695, listOf(BallKind.POLLEN)),
                FlowerView(0.5941695, -1.728216, listOf(BallKind.BLUE_NECTAR)),
            ),
            hives = listOf(
                HiveView(0.0, 0.32385, true, Math.PI / 6.0, 0, false, 2, listOf(listOf(BallKind.RED_NECTAR), emptyList())),
                HiveView(0.0, -0.32385, false, -Math.PI / 6.0, 1, false, 1, listOf(emptyList(), listOf(BallKind.BLUE_NECTAR, BallKind.POLLEN))),
            ),
            redReserve = 4,
            blueReserve = 5,
        )

        val hud = BiobuzzTacticalCalculator.computeHudState(snapshot)
        assertEquals(listOf(0, 3), hud.score.blockedFlowerIndices)
        assertTrue(hud.flowerBlockedFlags[0])
        assertFalse(hud.flowerBlockedFlags[1])
        assertTrue(hud.score.redScore > hud.score.blueScore)

        // Robot is at Flower 1 Sweet-Spot (0.7282, 0.5942, heading 0.0) -> flowerReticle must lock onto F1!
        val flowerReticle = hud.flowerReticle
        assertNotNull(flowerReticle)
        assertTrue(flowerReticle!!.isAlignedWithReceiver)
        assertEquals("F1", flowerReticle.alignedReceiverName)
    }

    @Test
    fun `semantic BIOBUZZ targets snap within legal field footprint and set heading modes`() {
        val dimensions = RobotDimensions(widthMeters = 0.4572, lengthMeters = 0.4572)
        val initialDrive = RoutineDriveStep(target = RoutinePose(0.0, 0.0, 0.0))

        for (preset in BiobuzzSemanticTarget.entries) {
            val updated = preset.applyTo(initialDrive)
            if (preset.pose != null) {
                assertTrue(
                    "Preset ${preset.name} must fit within FTC field footprint bounds",
                    routinePoseFitsField(updated.target, League.FTC, dimensions),
                )
                assertEquals(RoutineHeadingMode.LINEAR, updated.headingMode)
            } else {
                assertEquals(RoutineHeadingMode.POINT_TOWARDS, updated.headingMode)
                assertNotNull(updated.lookAtPoint)
            }
        }
    }

    @Test
    fun `routine inventory validator warns on capacity overflow and empty shots without blocking save`() {
        val routine = RoutineDocument(
            documentId = "biobuzz-auto",
            name = "BIOBUZZ Auto",
            steps = listOf(
                // Starts at 4/4 preloads -> intaking immediately overflows capacity (4/4)!
                RoutineStep.action(
                    key = "subsystem.biobuzz-intake.set.intakeVoltage",
                    arguments = mapOf("value" to "12.0"),
                    stepId = "step-overflow",
                ),
                // Shoot all 4 preloads -> 4 -> 3 -> 2 -> 1 -> 0
                RoutineStep.action("subsystem.biobuzz-shooter.set.transferVoltage", mapOf("value" to "12.0"), stepId = "shot-1"),
                RoutineStep.action("subsystem.biobuzz-shooter.set.transferVoltage", mapOf("value" to "12.0"), stepId = "shot-2"),
                RoutineStep.action("subsystem.biobuzz-shooter.set.transferVoltage", mapOf("value" to "12.0"), stepId = "shot-3"),
                RoutineStep.action("subsystem.biobuzz-shooter.set.transferVoltage", mapOf("value" to "12.0"), stepId = "shot-4"),
                // 5th shot with 0 balls -> empty shot warning!
                RoutineStep.action("subsystem.biobuzz-shooter.set.transferVoltage", mapOf("value" to "12.0"), stepId = "shot-empty"),
            ),
        )

        val sim = BiobuzzRoutineInventoryValidator.simulateRoutineInventory(routine)
        assertTrue(sim.usesBiobuzzActions)
        assertEquals(0, sim.finalBalls)
        assertEquals(2, sim.issues.size)
        assertTrue(sim.issues.all { it.severity == RoutineValidationSeverity.WARNING })
        assertTrue(sim.issues.any { it.code == BiobuzzRoutineInventoryValidator.CAPACITY_OVERFLOW_WARNING_CODE })
        assertTrue(sim.issues.any { it.code == BiobuzzRoutineInventoryValidator.EMPTY_SHOT_WARNING_CODE })

        // Also verify routineEditorValidation surfaces these warnings in FTC mode
        val allIssues = routineEditorValidation(
            routine = routine,
            catalog = null,
            projectRoutines = emptyList(),
            league = League.FTC,
            dimensions = RobotDimensions(0.4572, 0.4572),
            autonomousEntry = null,
        )
        assertTrue(allIssues.any { it.code == BiobuzzRoutineInventoryValidator.EMPTY_SHOT_WARNING_CODE })

        // Verify timeline scrubber inventory sampling at different timestamps
        val previewActions = listOf(
            RoutinePreviewAction(1.0, "shot-1", "subsystem.biobuzz-shooter.set.transferVoltage", mapOf("value" to "12.0")),
            RoutinePreviewAction(2.0, "shot-2", "subsystem.biobuzz-shooter.set.transferVoltage", mapOf("value" to "12.0")),
            RoutinePreviewAction(3.5, "intake-1", "subsystem.biobuzz-intake.set.intakeVoltage", mapOf("value" to "12.0")),
        )
        assertEquals(4, BiobuzzRoutineInventoryValidator.sampleInventoryAtTime(previewActions, 0.5))
        assertEquals(3, BiobuzzRoutineInventoryValidator.sampleInventoryAtTime(previewActions, 1.2))
        assertEquals(2, BiobuzzRoutineInventoryValidator.sampleInventoryAtTime(previewActions, 2.5))
        assertEquals(3, BiobuzzRoutineInventoryValidator.sampleInventoryAtTime(previewActions, 4.0))
    }
}
