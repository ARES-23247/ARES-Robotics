// ARES OWNERSHIP: GENERATED STARTER
// Generic FTC composition root. Canonical .ares documents own robot configuration.
package org.firstinspires.ftc.teamcode.opmodes

import com.areslib.action.RobotAction
import com.areslib.ftc.FtcBaseRobot
import com.areslib.ftc.FtcMecanumRobot
import com.areslib.hardware.HardwareRegistry
import com.areslib.pathing.NamedCommands
import com.areslib.state.FieldType
import com.areslib.state.RobotFieldConfig
import com.areslib.state.RobotFieldDocument
import com.areslib.state.RobotFieldManager
import com.areslib.state.RobotFieldValidator
import com.areslib.state.aprilTagPoseMap
import com.areslib.subsystem.Subsystem
import com.areslib.tuning.TuningApplyContext
import com.areslib.tuning.TuningManager
import com.areslib.tuning.TuningValue
import com.areslib.tuning.TypedTuningConsumer
import com.qualcomm.robotcore.hardware.HardwareMap
import org.firstinspires.ftc.robotcore.external.Telemetry
import org.firstinspires.ftc.teamcode.dsl.FtcAutoCapabilities
import org.firstinspires.ftc.teamcode.config.AresRuntimePolicy
import org.firstinspires.ftc.teamcode.generated.drivebase.GeneratedAresFtcMecanumRuntimeConfig
import org.firstinspires.ftc.teamcode.generated.drivebase.GeneratedAresTuningConfig
import org.firstinspires.ftc.teamcode.subsystems.GeneratedSubsystemRegistry
import org.firstinspires.ftc.teamcode.subsystems.superstructure.GeneratedSuperstructureRegistry
import java.nio.file.Paths

internal fun installGeneratedSubsystems(
    hardwareMap: HardwareMap,
    hardwareRegistry: HardwareRegistry,
    register: (Subsystem) -> Unit,
    createAll: (HardwareMap, HardwareRegistry) -> List<Subsystem> = GeneratedSubsystemRegistry::createAll,
): List<Subsystem> = registerGeneratedSubsystems(createAll(hardwareMap, hardwareRegistry), register)

internal fun installGeneratedSuperstructures(
    register: (Subsystem) -> Unit,
    createAll: () -> List<Subsystem> = GeneratedSuperstructureRegistry::createAll,
): List<Subsystem> = registerGeneratedSubsystems(createAll(), register)

private fun registerGeneratedSubsystems(subsystems: List<Subsystem>, register: (Subsystem) -> Unit): List<Subsystem> {
    var registered = 0
    try {
        while (registered < subsystems.size) {
            register(subsystems[registered])
            registered++
        }
        return subsystems
    } catch (failure: Throwable) {
        preserveInterrupt(failure)
        val released = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Subsystem, Boolean>())
        for (index in 0 until registered) released.add(subsystems[index])
        for (index in subsystems.lastIndex downTo registered) {
            val subsystem = subsystems[index]
            if (!released.add(subsystem)) continue
            try { subsystem.close() }
            catch (cleanup: Throwable) { retainSuppressed(failure, cleanup) }
        }
        throw failure
    }
}

private fun preserveInterrupt(failure: Throwable) {
    if (failure is InterruptedException || failure.cause is InterruptedException) Thread.currentThread().interrupt()
}

private fun retainSuppressed(primary: Throwable, failure: Throwable) {
    preserveInterrupt(failure)
    if (primary !== failure && primary.suppressed.none { it === failure }) primary.addSuppressed(failure)
}

/**
 * Generic zero-code FTC composition root.
 *
 * Hardware reads remain cached and occur once per shared update. Generated mechanisms consume the
 * same frame and power scale. An escaped exception latches this instance and makes neutral output
 * final; recovery requires normal OpMode reconstruction.
 */
class AresRobot(
    val hardwareMap: HardwareMap,
    val localTelemetry: Telemetry? = null,
) {
    val base: FtcMecanumRobot = GeneratedAresFtcMecanumRuntimeConfig.createRobot(
        hardwareMap,
        localTelemetry,
        limelightProxyEnabled = AresRuntimePolicy.options.limelightProxyEnabled,
    )
    private val typedTuningRuntime = GeneratedAresTuningConfig.createRuntime()
    private val tuningConsumers = ArrayList<TypedTuningConsumer>()
    private var fatalFrameFailure: Throwable? = null
    private var closed = false

    /** True when the checked-in canonical field document was decoded and validated. */
    var hasCanonicalFieldContract: Boolean = false
        private set

    val fatalUpdateFailure: Throwable?
        get() = fatalFrameFailure ?: base.fatalUpdateFailure

    init {
        try {
            val projectRoot = if (FtcBaseRobot.isAndroid) Paths.get("/sdcard/FIRST")
                else Paths.get("").toAbsolutePath().normalize()
            val tuningManager = TuningManager(
                runtime = typedTuningRuntime,
                telemetry = base.telemetryManager.dataLoggingTelemetry,
                contextProvider = {
                    TuningApplyContext(
                        sessionArmed = base.isCalibrationModeArmed,
                        robotDisabled = false,
                        calibrationParameterUids = emptySet(),
                        outputsNeutralAndInhibited = base.isCalibrationNeutralOutputHoldActive,
                    )
                },
                onApplied = { parameterUid, value ->
                    if (GeneratedAresFtcMecanumRuntimeConfig.supportsRuntimeParameter(parameterUid)) {
                        base.store.dispatch(
                            RobotAction.UpdateTuningState(
                                GeneratedAresFtcMecanumRuntimeConfig.withRuntimeValues(
                                    base.store.state.tuning,
                                    typedTuningRuntime,
                                )
                            )
                        )
                        true
                    } else applySubsystemTuning(parameterUid, value)
                },
                isConsumerSupported = ::supportsRuntimeParameter,
                localProjectRoot = projectRoot,
                localOverlayFile = projectRoot.resolve(".ares/local/tuning/runtime.arestuning"),
            )
            base.tuningManager = tuningManager

            val fieldReadResult = runCatching {
                hardwareMap.appContext.assets.open("paths/field.json").use { it.readBytes() }
            }
            val fieldConfig = fieldReadResult.getOrNull()?.let(::loadStarterFtcFieldContract)
            if (fieldConfig != null) {
                RobotFieldManager.setActiveConfig(fieldConfig)
                com.areslib.math.estimation.PoseEstimator.activeTags = fieldConfig.aprilTagPoseMap()
                hasCanonicalFieldContract = true
            } else {
                val readFailure = fieldReadResult.exceptionOrNull()
                val errorDetail = if (readFailure != null) {
                    readFailure.message ?: readFailure::class.java.simpleName
                } else {
                    StarterFtcFieldContractLoader.error ?: "field file unavailable"
                }
                // Manual driving remains available, but localization must never inherit a stale tag map.
                RobotFieldManager.setActiveConfig(emptyStarterField())
                com.areslib.math.estimation.PoseEstimator.activeTags = emptyMap()
                addTelemetry(
                    "Field",
                    "Canonical field unavailable; AprilTag localization disabled: $errorDetail",
                )
            }

            NamedCommands.clear()
            installGeneratedSubsystems(hardwareMap, base.hardwareRegistry, base::registerSubsystem).forEach { subsystem ->
                if (subsystem is TypedTuningConsumer) {
                    tuningConsumers += subsystem
                    applyCanonicalValues(subsystem)
                }
            }
            installGeneratedSuperstructures(base::registerSubsystem)
            FtcAutoCapabilities.registerDriveRecovery(base::recoverDriveOutputWithNeutral)
            tuningManager.publishMetadataAndValues()
        } catch (failure: Throwable) {
            preserveInterrupt(failure)
            try { base.close() } catch (cleanup: Throwable) { retainSuppressed(failure, cleanup) }
            throw failure
        }
    }

    fun addTelemetry(key: String, value: Any) {
        base.telemetryManager.customDriverStationText[key] = value.toString().take(150)
    }

    private fun supportsRuntimeParameter(parameterUid: String): Boolean {
        if (GeneratedAresFtcMecanumRuntimeConfig.supportsRuntimeParameter(parameterUid)) return true
        var matches = 0
        for (index in tuningConsumers.indices) {
            if (tuningConsumers[index].supportsTuningParameter(parameterUid)) matches += 1
        }
        return matches == 1
    }

    private fun applySubsystemTuning(parameterUid: String, value: TuningValue): Boolean {
        var matchIndex = -1
        for (index in tuningConsumers.indices) {
            if (!tuningConsumers[index].supportsTuningParameter(parameterUid)) continue
            if (matchIndex >= 0) return false
            matchIndex = index
        }
        return matchIndex >= 0 && tuningConsumers[matchIndex].applyTuningParameter(parameterUid, value)
    }

    private fun applyCanonicalValues(consumer: TypedTuningConsumer) {
        typedTuningRuntime.metadata.declarations.forEach { declaration ->
            if (consumer.supportsTuningParameter(declaration.uid)) {
                check(consumer.applyTuningParameter(declaration.uid, requireNotNull(typedTuningRuntime.value(declaration.uid)))) {
                    "Generated subsystem rejected canonical tuning parameter '${declaration.uid}'"
                }
            }
        }
    }

    @JvmOverloads
    fun update(
        gamepad1: com.areslib.telemetry.GamepadState? = null,
        gamepad2: com.areslib.telemetry.GamepadState? = null,
    ) {
        check(!closed) { "AresRobot is closed" }
        fatalUpdateFailure?.let { failure ->
            try { base.safeAll() } catch (cleanup: Throwable) { retainSuppressed(failure, cleanup) }
            try { base.safeHardware() } catch (cleanup: Throwable) { retainSuppressed(failure, cleanup) }
            throw failure
        }
        try {
            // FtcBaseRobot.update() refreshes IO, computes power scale, executes registered
            // subsystems (readAllSensors/writeAllOutputs), publishes telemetry, and paces the loop.
            base.update(gamepad1, gamepad2)
        } catch (failure: Throwable) {
            preserveInterrupt(failure)
            fatalFrameFailure = failure
            try { base.safeAll() } catch (cleanup: Throwable) { retainSuppressed(failure, cleanup) }
            try { base.safeHardware() } catch (cleanup: Throwable) { retainSuppressed(failure, cleanup) }
            throw failure
        }
    }

    fun close() {
        if (closed) return
        closed = true
        var firstFailure: Throwable? = null
        fun attempt(block: () -> Unit) {
            try {
                block()
            } catch (failure: Throwable) {
                preserveInterrupt(failure)
                val prior = firstFailure
                if (prior == null) firstFailure = failure
                else retainSuppressed(prior, failure)
            }
        }
        attempt { base.safeAll() }
        attempt { base.safeHardware() }
        attempt { base.close() }
        NamedCommands.clear()
        firstFailure?.let { throw it }
    }
}

internal fun emptyStarterField(): RobotFieldConfig = RobotFieldConfig(
    id = "unavailable-starter-ftc-field",
    name = "Unavailable starter FTC field",
    fieldType = FieldType.FTC,
    widthMeters = 3.6576,
    heightMeters = 3.6576,
    apriltags = emptyList(),
)

/** Pure, unit-testable loader for the starter's canonical Field Studio document. */
internal object StarterFtcFieldContractLoader {
    var error: String? = null
        private set

    fun load(bytes: ByteArray): RobotFieldConfig? {
        error = null
        val config = runCatching { RobotFieldDocument.decode(bytes.decodeToString()) }
            .getOrElse { failure ->
                error = failure.message ?: failure::class.java.simpleName
                return null
            }
        val issues = RobotFieldValidator.validate(
            config = config,
            requiredFieldType = FieldType.FTC,
            requireAprilTags = false,
        )
        if (issues.isNotEmpty()) {
            error = issues.first().message
            return null
        }
        return config
    }
}

internal fun loadStarterFtcFieldContract(bytes: ByteArray): RobotFieldConfig? =
    StarterFtcFieldContractLoader.load(bytes)
