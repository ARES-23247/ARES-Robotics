package com.areslib.codegen

import com.areslib.subsystem.FaultRecoveryActionKind
import com.areslib.subsystem.SubsystemDocument
import com.areslib.subsystem.SubsystemFaultRecoveryDocument
import com.areslib.subsystem.SubsystemPlatform
import com.areslib.subsystem.SubsystemTemplate
import com.areslib.subsystem.SubsystemTemplates
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Regression tests for codegen hardware-safety fixes discovered in the 2026-12-07 fresh audit. */
class SubsystemCodegenSafetyAuditTest {
    private fun ftcActuator(): SubsystemDocument = SubsystemTemplates.create(
        template = SubsystemTemplate.POSITION_CONTROLLED_MECHANISM,
        documentId = "audit-intake",
        kotlinTypeName = "AuditIntake",
        platform = SubsystemPlatform.FTC,
    )

    private fun frcActuator(): SubsystemDocument = SubsystemTemplates.create(
        template = SubsystemTemplate.POSITION_CONTROLLED_MECHANISM,
        documentId = "audit-frc-intake",
        kotlinTypeName = "AuditFrcIntake",
        platform = SubsystemPlatform.FRC,
    )

    @Test
    fun `generated FTC and FRC close() neutralize hardware before setting closed true`() {
        val ftcIo = SubsystemFtcIoRenderer.render(ftcActuator(), "org.example.generated")
        val frcIo = SubsystemFrcIoRenderer.render(frcActuator(), "org.example.generated")

        val normalizedFtc = ftcIo.replace(Regex("\\s+"), " ")
        val normalizedFrc = frcIo.replace(Regex("\\s+"), " ")
        val expectedClosePrefix = "override fun close() { if (closed) return safe() closed = true"
        assertTrue(normalizedFtc.contains(expectedClosePrefix), "FTC close() must call safe() before closed = true:\n$ftcIo")
        assertTrue(normalizedFrc.contains(expectedClosePrefix), "FRC close() must call safe() before closed = true:\n$frcIo")
    }

    @Test
    fun `generated FRC TalonFX IO configures signal update frequencies and refreshes with status checks`() {
        val frcIo = SubsystemFrcIoRenderer.render(frcActuator(), "org.example.generated")

        assertTrue(frcIo.contains("import com.ctre.phoenix6.BaseStatusSignal"), "Expected BaseStatusSignal import")
        assertTrue(frcIo.contains("setUpdateFrequency(50.0).isOK"), "Expected explicit 50 Hz signal update frequency check before optimizeBusUtilization()")
        assertTrue(
            frcIo.indexOf("setUpdateFrequency(50.0).isOK") < frcIo.indexOf("optimizeBusUtilization()"),
            "setUpdateFrequency must be configured before optimizeBusUtilization()",
        )
        assertTrue(frcIo.contains("BaseStatusSignal.refreshAll(motorStatusSignals).isOK"), "Expected batch refreshAll() in refresh()")
        assertTrue(frcIo.contains(".status.isOK && ") && frcIo.contains(".timestamp.isValid"), "Expected status.isOK && timestamp.isValid guard per TalonFX signal")
    }

    @Test
    fun `generated SERVO_POSITION falls back to declared safeOutput and respects loop bounds`() {
        val servo = SubsystemTemplates.create(
            template = SubsystemTemplate.POSITIONAL_SERVO,
            documentId = "audit-claw",
            kotlinTypeName = "AuditClaw",
            platform = SubsystemPlatform.FTC,
        )
        val controller = SubsystemControllerRenderer.render(servo, "org.example.generated")

        assertTrue(
            controller.contains("takeIf(Double::isFinite) ?: 0.5).coerceIn(0.0, 1.0)"),
            "SERVO_POSITION must fall back to declared safeOutput (0.5), not hardcoded 0.0:\n$controller",
        )
    }

    @Test
    fun `generated automatic recovery and homing honor brownout power scale`() {
        val base = ftcActuator()
        val withRecovery = base.copy(
            safety = base.safety.copy(
                faultRecovery = SubsystemFaultRecoveryDocument(
                    enabled = true,
                    currentFieldId = "currentAmps",
                    actuatorId = "motor",
                    currentThresholdAmps = 20.0,
                    currentDurationMs = 200L,
                    recoveryAction = FaultRecoveryActionKind.REVERSE_BRIEFLY,
                    reverseDutyCycle = -0.5,
                    reverseDurationMs = 250L,
                    maxRetries = 2,
                ),
            ),
        )
        val recoveryController = SubsystemControllerRenderer.render(withRecovery, "org.example.generated")
        assertTrue(
            recoveryController.contains("io.commandAutomaticRecovery(-6.0 * scale)"),
            "Automatic recovery must multiply output by power scale:\n$recoveryController",
        )

        val homed = SubsystemTemplates.create(
            template = SubsystemTemplate.ELEVATOR_LIFT,
            documentId = "audit-lift",
            kotlinTypeName = "AuditLift",
            platform = SubsystemPlatform.FTC,
        )
        val homedController = SubsystemControllerRenderer.render(homed, "org.example.generated")
        val homedFtcIo = SubsystemFtcIoRenderer.render(homed, "org.example.generated")
        assertTrue(homedController.contains("io.commandHoming(scale)"), "Controller must pass power scale to io.commandHoming(scale)")
        assertTrue(homedFtcIo.contains("override fun commandHoming(scale: Double): Boolean"), "Physical IO must accept scale parameter")
        assertTrue(homedFtcIo.contains("scale.coerceIn(0.0, 1.0)"), "Physical IO must scale homing search output")
    }

    @Test
    fun `generated FTC IO defaults absent optional numeric motor sensors to NaN`() {
        val ftcIo = SubsystemFtcIoRenderer.render(ftcActuator(), "org.example.generated")
        assertTrue(
            !ftcIo.contains("?.currentPosition?.toDouble() ?: 0.0") &&
                !ftcIo.contains("?.velocity ?: 0.0"),
            "Missing optional FTC motor readings must default to Double.NaN rather than 0.0:\n$ftcIo",
        )
    }
}
