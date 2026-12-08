package org.aresfirst.marvin

import com.areslib.action.RobotAction
import com.areslib.frc.FrcSwerveRobot
import com.areslib.subsystem.Subsystem
import com.areslib.tuning.TuningApplyContext
import com.areslib.tuning.TuningManager
import com.areslib.tuning.TuningValue
import com.areslib.tuning.TypedTuningConsumer
import com.areslib.tuning.TypedTuningRuntime
import edu.wpi.first.wpilibj.DriverStation
import org.aresfirst.marvin.config.CanonicalDrivebaseConfig
import org.aresfirst.marvin.generated.drivebase.GeneratedAresTuningConfig

/** Coordinates canonical drivebase + generated subsystem tuning and atomic subsystem registration. */
internal class FrcMarvinTuningCoordinator(private val robot: FrcSwerveRobot) {
    private val tuningRuntime: TypedTuningRuntime = GeneratedAresTuningConfig.createRuntime()
    private val generatedTuningConsumers = ArrayList<TypedTuningConsumer>()

    fun installTuningManager() {
        robot.tuningManager = TuningManager(
            runtime = tuningRuntime,
            telemetry = robot.telemetryManager.dataLoggingTelemetry,
            contextProvider = {
                // Marvin has no dedicated armed live-tuning mode yet. Metadata remains visible,
                // while all mutation fails closed until that explicit operator workflow exists.
                TuningApplyContext(
                    sessionArmed = false,
                    robotDisabled = DriverStation.isDisabled(),
                )
            },
            onApplied = { parameterUid, value ->
                if (CanonicalDrivebaseConfig.supportsRuntimeParameter(parameterUid)) {
                    robot.store.dispatch(
                        RobotAction.UpdateTuningState(
                            CanonicalDrivebaseConfig.withRuntimeValues(
                                robot.store.state.tuning,
                                tuningRuntime,
                            )
                        )
                    )
                    true
                } else {
                    applyGeneratedSubsystemTuning(parameterUid, value)
                }
            },
            isConsumerSupported = ::supportsRuntimeParameter,
        )
    }

    fun registerGeneratedSubsystems(subsystems: List<Subsystem>, bindTuning: Boolean): List<Subsystem> {
        var registered = 0
        try {
            while (registered < subsystems.size) {
                robot.registerSubsystem(subsystems[registered])
                registered++
            }
            if (bindTuning) {
                subsystems.forEach { subsystem ->
                    if (subsystem is TypedTuningConsumer) {
                        generatedTuningConsumers += subsystem
                        applyCanonicalTuningValues(subsystem)
                    }
                }
            }
            return subsystems
        } catch (failure: Throwable) {
            val released = java.util.Collections.newSetFromMap(
                java.util.IdentityHashMap<Subsystem, Boolean>(),
            )
            for (index in 0 until registered) released.add(subsystems[index])
            for (index in subsystems.lastIndex downTo registered) {
                val subsystem = subsystems[index]
                if (!released.add(subsystem)) continue
                runCatching { subsystem.close() }.exceptionOrNull()?.let { cleanup ->
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
            }
            throw failure
        }
    }

    private fun supportsRuntimeParameter(parameterUid: String): Boolean {
        if (CanonicalDrivebaseConfig.supportsRuntimeParameter(parameterUid)) return true
        var matches = 0
        for (index in generatedTuningConsumers.indices) {
            if (generatedTuningConsumers[index].supportsTuningParameter(parameterUid)) matches += 1
        }
        return matches == 1
    }

    private fun applyGeneratedSubsystemTuning(parameterUid: String, value: TuningValue): Boolean {
        var matchIndex = -1
        for (index in generatedTuningConsumers.indices) {
            if (!generatedTuningConsumers[index].supportsTuningParameter(parameterUid)) continue
            if (matchIndex >= 0) return false
            matchIndex = index
        }
        return matchIndex >= 0 && generatedTuningConsumers[matchIndex].applyTuningParameter(parameterUid, value)
    }

    private fun applyCanonicalTuningValues(consumer: TypedTuningConsumer) {
        tuningRuntime.metadata.declarations.forEach { declaration ->
            if (consumer.supportsTuningParameter(declaration.uid)) {
                check(consumer.applyTuningParameter(declaration.uid, requireNotNull(tuningRuntime.value(declaration.uid)))) {
                    "Generated subsystem rejected canonical tuning parameter '${declaration.uid}'"
                }
            }
        }
    }
}
