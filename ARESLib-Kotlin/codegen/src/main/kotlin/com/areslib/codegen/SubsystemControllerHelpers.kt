package com.areslib.codegen

import com.areslib.subsystem.FaultRecoveryActionKind
import com.areslib.subsystem.SubsystemControlLoopDocument
import com.areslib.subsystem.SubsystemControlStrategy
import com.areslib.subsystem.SubsystemDocument
import com.areslib.subsystem.SubsystemFeedforwardKind
import com.areslib.subsystem.SubsystemHardwareKind
import com.areslib.subsystem.SubsystemStateFieldDocument

/** Extracted recovery and feedforward rendering helpers for [SubsystemControllerRenderer]. */
internal object SubsystemControllerHelpers {
    fun automaticRecoveryControllerHelper(document: SubsystemDocument): String {
        val recovery = document.safety.faultRecovery
        if (!recovery.enabled) return ""
        val actuator = document.hardware.single { it.hardwareId == recovery.actuatorId }
        val outputScale = if (actuator.kind == SubsystemHardwareKind.MOTOR) 12.0 else 1.0
        val recoveryOutput = (recovery.reverseDutyCycle * outputScale).kotlinDouble()
        val evidence = numericStateExpression(document, requireNotNull(recovery.currentFieldId))
        val action = when (recovery.recoveryAction) {
            FaultRecoveryActionKind.REVERSE_BRIEFLY -> """
        if (automaticRecoveryRetries >= ${recovery.maxRetries}) {
            io.latchOutputFault()
            resetAutomaticRecovery()
            return true
        }
        automaticRecoveryRetries++
        automaticRecoveryStartedAtMs = now
        jamEvidenceSinceMs = Long.MIN_VALUE
        if (!io.commandAutomaticRecovery($recoveryOutput * scale)) {
            io.latchOutputFault()
            resetAutomaticRecovery()
        }
        return true"""
            FaultRecoveryActionKind.NEUTRAL_STOP -> """
        io.latchOutputFault()
        resetAutomaticRecovery()
        return true"""
            FaultRecoveryActionKind.NONE,
            FaultRecoveryActionKind.HOLD_POSITION -> error("Unsupported generated automatic recovery action")
        }
        return """

    private fun handleAutomaticRecovery(
        state: ${document.kotlinTypeName}State,
        scale: Double,
        interlocksPermitted: Boolean,
        now: Long,
    ): Boolean {
        val healthy = interlocksPermitted && scale.isFinite() && scale > 0.0 &&
            state.feedbackValid && state.configurationHealthy && state.homed && state.calibrated &&
            state.currentReadingValid && !state.outputFaultLatched
        if (!healthy) {
            resetAutomaticRecovery()
            return false
        }
        if (automaticRecoveryStartedAtMs != Long.MIN_VALUE) {
            if (now < automaticRecoveryStartedAtMs) {
                io.safe()
                resetAutomaticRecovery()
                return true
            }
            if (now - automaticRecoveryStartedAtMs < ${recovery.reverseDurationMs}L) {
                if (!io.commandAutomaticRecovery($recoveryOutput * scale)) {
                    io.latchOutputFault()
                    resetAutomaticRecovery()
                }
                return true
            }
            io.safe()
            automaticRecoveryStartedAtMs = Long.MIN_VALUE
            jamEvidenceSinceMs = Long.MIN_VALUE
            recoveryHealthySinceMs = Long.MIN_VALUE
            return true
        }

        val recoveryCurrentAmps = $evidence
        if (!recoveryCurrentAmps.isFinite() || recoveryCurrentAmps < ${recovery.currentThresholdAmps.kotlinDouble()}) {
            jamEvidenceSinceMs = Long.MIN_VALUE
            if (automaticRecoveryRetries > 0) {
                if (!recoveryCurrentAmps.isFinite() || now < recoveryHealthySinceMs) {
                    recoveryHealthySinceMs = Long.MIN_VALUE
                } else if (recoveryHealthySinceMs == Long.MIN_VALUE) {
                    recoveryHealthySinceMs = now
                } else if (now - recoveryHealthySinceMs >= ${recovery.currentDurationMs}L) {
                    automaticRecoveryRetries = 0
                    recoveryHealthySinceMs = Long.MIN_VALUE
                }
            }
            return false
        }
        recoveryHealthySinceMs = Long.MIN_VALUE
        if (jamEvidenceSinceMs == Long.MIN_VALUE || now < jamEvidenceSinceMs) {
            jamEvidenceSinceMs = now
            return false
        }
        if (now - jamEvidenceSinceMs < ${recovery.currentDurationMs}L) return false
$action
    }

    private fun resetAutomaticRecovery() {
        jamEvidenceSinceMs = Long.MIN_VALUE
        automaticRecoveryStartedAtMs = Long.MIN_VALUE
        recoveryHealthySinceMs = Long.MIN_VALUE
        automaticRecoveryRetries = 0
    }
        """.trimEnd().prependIndent("            ")
    }

    fun clampedExpression(field: SubsystemStateFieldDocument, expression: String): String {
        val lowerBound = field.minimum
        val upperBound = field.maximum
        return when {
            lowerBound != null && upperBound != null ->
                "($expression).coerceIn(${lowerBound.kotlinDouble()}, ${upperBound.kotlinDouble()})"
            lowerBound != null -> "($expression).coerceAtLeast(${lowerBound.kotlinDouble()})"
            upperBound != null -> "($expression).coerceAtMost(${upperBound.kotlinDouble()})"
            else -> expression
        }
    }

    fun numericStateExpression(
        document: SubsystemDocument,
        fieldId: String,
        receiver: String = "state",
    ): String = requireNotNull(document.field(fieldId)) { "State field '$fieldId' does not exist" }
        .numericExpression(receiver)

    fun feedforwardExpression(document: SubsystemDocument, loop: SubsystemControlLoopDocument): String {
        val ff = loop.feedforward
        if (ff.kind == SubsystemFeedforwardKind.NONE) return "            val ${loop.loopId}Feedforward = 0.0"
        val defaultVelocity = when (loop.strategy) {
            SubsystemControlStrategy.VELOCITY_PID -> "${loop.loopId}Target"
            SubsystemControlStrategy.PROFILED_POSITION_PID -> "${loop.loopId}ProfileVelocity"
            else -> "0.0"
        }
        val velocity = ff.velocityFieldId?.let { numericStateExpression(document, it) } ?: defaultVelocity
        val acceleration = ff.accelerationFieldId?.let { numericStateExpression(document, it) }
            ?: if (loop.strategy == SubsystemControlStrategy.PROFILED_POSITION_PID) "${loop.loopId}ProfileAcceleration" else "0.0"
        val gravity = when (ff.kind) {
            SubsystemFeedforwardKind.NONE, SubsystemFeedforwardKind.SIMPLE_MOTOR -> "0.0"
            SubsystemFeedforwardKind.ELEVATOR -> document.controllerTuningExpression(loop, "kg", ff.kG)
            SubsystemFeedforwardKind.ARM ->
                "${document.controllerTuningExpression(loop, "kg", ff.kG)} * kotlin.math.cos(${numericStateExpression(document, requireNotNull(ff.gravityAngleFieldId))})"
            SubsystemFeedforwardKind.TWO_DOF_ARM -> {
                val linkage = document.linkage
                val theta1 = numericStateExpression(document, requireNotNull(linkage.joint1AngleFieldId))
                val theta2 = numericStateExpression(document, requireNotNull(linkage.joint2AngleFieldId))
                val sharedDistal = "(${linkage.link2MassKg.kotlinDouble()} * ${linkage.link2CenterOfMassMeters.kotlinDouble()} * 9.80665 * kotlin.math.cos($theta1 + $theta2))"
                val torque = if (ff.linkageJoint == 1) {
                    "((${linkage.link1MassKg.kotlinDouble()} * ${linkage.link1CenterOfMassMeters.kotlinDouble()} + ${linkage.link2MassKg.kotlinDouble()} * ${linkage.link1LengthMeters.kotlinDouble()}) * 9.80665 * kotlin.math.cos($theta1) + $sharedDistal)"
                } else {
                    sharedDistal
                }
                "${document.controllerTuningExpression(loop, "kg", ff.kG)} * $torque"
            }
            SubsystemFeedforwardKind.FOUR_BAR_LINKAGE ->
                error("Generated four-bar feedforward requires a closed-chain model and is intentionally unsupported")
        }
        return """            val ${loop.loopId}DesiredVelocity = $velocity
            val ${loop.loopId}DesiredAcceleration = $acceleration
            val ${loop.loopId}Static = if (${loop.loopId}DesiredVelocity == 0.0) 0.0 else ${document.controllerTuningExpression(loop, "ks", ff.kS)} * sign(${loop.loopId}DesiredVelocity)
            val ${loop.loopId}Feedforward = ${loop.loopId}Static + ${document.controllerTuningExpression(loop, "kv", ff.kV)} * ${loop.loopId}DesiredVelocity +
                ${document.controllerTuningExpression(loop, "ka", ff.kA)} * ${loop.loopId}DesiredAcceleration + $gravity"""
    }
}
