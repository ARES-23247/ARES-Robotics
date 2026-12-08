package org.aresfirst.marvin

import com.areslib.action.RobotAction
import com.areslib.frc.FrcSwerveRobot
import com.areslib.frc.runtime.FrcGeneratedProjectControlsRuntime
import com.areslib.frc.updateState
import com.areslib.hardware.HardwareRegistry
import com.areslib.state.RobotState
import com.areslib.state.SuperstructureState
import com.areslib.state.VisionState
import com.areslib.telemetry.GamepadState
import edu.wpi.first.wpilibj.DriverStation
import edu.wpi.first.wpilibj.Filesystem
import edu.wpi.first.wpilibj.RobotBase
import edu.wpi.first.wpilibj.TimedRobot
import edu.wpi.first.wpilibj.XboxController
import org.aresfirst.marvin.generated.GeneratedAresProject
import org.aresfirst.marvin.generated.GeneratedAresProjectCapabilities
import org.aresfirst.marvin.generated.subsystems.GeneratedSubsystemRegistry
import org.aresfirst.marvin.generated.subsystems.superstructure.GeneratedSuperstructureRegistry
import org.aresfirst.marvin.marvin.*
import org.aresfirst.marvin.robot.FRCAutoOrchestrator
import org.aresfirst.marvin.robot.FRCTeleOpDriveController
import org.aresfirst.marvin.robot.FrcAutoCapabilities
import org.aresfirst.marvin.robot.FrcSysIdController
import org.aresfirst.marvin.sim.FrcDashboardDriveInput
import org.aresfirst.marvin.sim.applyTo

/**
 * WPILib lifecycle and dependency-composition root for Marvin XIX.
 *
 * This shell selects real or simulated IO, owns controller snapshots, and delegates
 * state/control work to [FrcSwerveRobot], [FRCTeleOpDriveController], and
 * [FRCAutoOrchestrator]. Its registered 20 ms ARES update refreshes hardware before
 * sensor reads and Redux-derived output writes. Mode callbacks remain orchestration-only.
 */
class ARESRobot : TimedRobot() {

    private val hardwareRegistry = HardwareRegistry()
    private var closeStarted = false
    private lateinit var robot: FrcSwerveRobot
    private var sim: Dyn4jSimulation? = null
    private var dashboardDriveInput: FrcDashboardDriveInput? = null
    private var dashboardDriveActive = false
    private lateinit var tuningCoordinator: FrcMarvinTuningCoordinator
    private lateinit var marvinShooter: MarvinShooterSubsystem

    private val controller = XboxController(0)
    private val coPilotController = XboxController(1)
    private val controllerState = GamepadState()
    private val coPilotControllerState = GamepadState()

    private lateinit var teleOpController: FRCTeleOpDriveController
    private lateinit var autoOrchestrator: FRCAutoOrchestrator
    private lateinit var generatedControlsRuntime: FrcGeneratedProjectControlsRuntime<GeneratedAresProjectCapabilities>
    private lateinit var teleopGeneratedCapabilities: org.aresfirst.marvin.generatedruntime.FrcGeneratedRoutineCapabilities
    private lateinit var sysIdController: FrcSysIdController
    private val testCalibration = FrcTestCalibrationCoordinator()

    private var cachedAlliance: DriverStation.Alliance = DriverStation.Alliance.Blue
    private val RED_SPEAKER = MarvinConfig.FieldTargets.redSpeaker
    private val BLUE_SPEAKER = MarvinConfig.FieldTargets.blueSpeaker
    private val superstructureTelemetry = DoubleArray(14)
    private val swerveCalibrationSamples = SwerveOffsetCalibrationSampleCache()
    private val calibrationEncoderPositions = DoubleArray(SwerveOffsetCalibrationSampleCache.MODULE_COUNT)
    private lateinit var mechanismCommissioning: FrcMechanismCommissioningController

    // Simulation timing
    private var lastSimTime = 0.0
    private val can2Bus = com.ctre.phoenix6.CANBus(
        org.aresfirst.marvin.generated.drivebase.GeneratedAresDrivebaseConfig.CTRE_CAN_BUS
    )
    private var powerDistribution: edu.wpi.first.wpilibj.PowerDistribution? = null

    /** Constructs IO, the composed reducer/store, subsystem lifecycle, and mode controllers. */
    override fun robotInit() {
        initializeFrcRobot(initialize = { initializeRobot() }, cleanup = { close() })
    }

    private fun initializeRobot() {
        edu.wpi.first.wpilibj.Threads.setCurrentThreadPriority(true, 10)

        val isReal = RobotBase.isReal()
        val fieldReadResult = runCatching {
            java.io.File(Filesystem.getDeployDirectory(), "paths/field.json").readBytes()
        }
        val fieldContract = fieldReadResult.getOrNull()?.let(::loadFrcFieldContract)
        if (fieldContract != null) {
            com.areslib.state.RobotFieldManager.setActiveConfig(fieldContract.config)
        } else {
            val readFailure = fieldReadResult.exceptionOrNull()
            val errorDetail = if (readFailure != null) {
                readFailure.message ?: readFailure::class.java.simpleName
            } else {
                FrcFieldContractLoader.error ?: "field file unavailable"
            }
            com.areslib.state.RobotFieldManager.setActiveConfig(
                com.areslib.state.RobotFieldConfig(
                    id = "unavailable-frc-season-field",
                    name = "Unavailable FRC season field",
                    fieldType = com.areslib.state.FieldType.FRC,
                    widthMeters = 16.541,
                    heightMeters = 8.211,
                    apriltags = emptyList(),
                )
            )
            DriverStation.reportError(
                "ARES: canonical field unavailable; AprilTag localization disabled: $errorDetail",
                false,
            )
        }

        val hardware = FrcSeasonHardwareFactory.create(isReal, fieldContract, can2Bus)
        powerDistribution = hardware.powerDistribution
        sim = hardware.simulation
        dashboardDriveInput = hardware.dashboardDriveInput
        val swerveIO = hardware.swerveIO
        val visionIO = hardware.visionIO
        val flywheelIO = hardware.flywheelIO
        val cowlIO = hardware.cowlIO
        val intakeIO = hardware.intakeIO
        val feederIO = hardware.feederIO
        val floorIO = hardware.floorIO
        val climberIO = hardware.climberIO

        // Preserve teardown ownership before casts, topology registration or robot construction.
        hardwareRegistry.retainFrcHardware(
            swerveIO, visionIO, flywheelIO, cowlIO, intakeIO, feederIO, floorIO, climberIO,
        )

        val mechanismConfigurationDevices = listOf(
            flywheelIO, cowlIO, intakeIO, feederIO, floorIO, climberIO
        ).mapNotNull { it as? org.aresfirst.marvin.hardware.FrcMechanismConfigurationStatus }
            .toTypedArray()
        val mechanismConfigurationContractComplete = !isReal ||
            mechanismConfigurationDevices.size == EXPECTED_REAL_MECHANISM_COUNT
        val mechanismHomingDevices = if (isReal) {
            arrayOf(
                cowlIO as org.aresfirst.marvin.hardware.FrcMechanismHomingStatus,
                intakeIO as org.aresfirst.marvin.hardware.FrcMechanismHomingStatus,
                climberIO as org.aresfirst.marvin.hardware.FrcMechanismHomingStatus
            )
        } else {
            emptyArray()
        }

        registerMarvinMechanismTopology(
            hardwareRegistry = hardwareRegistry,
            flywheelIO = flywheelIO,
            cowlIO = cowlIO,
            intakeIO = intakeIO,
            feederIO = feederIO,
            floorIO = floorIO,
            climberIO = climberIO,
        )

        fun composedReducer(state: RobotState, action: RobotAction): RobotState = MarvinReducer.reduce(state, action)

        val initialState = RobotState(
            superstructure = SuperstructureState(custom = MarvinState()),
            vision = VisionState(filterConfig = com.areslib.hardware.vision.VisionFilterConfig.frcDefaults()),
            tuning = org.aresfirst.marvin.config.CanonicalDrivebaseConfig.initialTuningState(),
        )

        robot = FrcSwerveRobot(
            swerveIO = swerveIO,
            visionIO = visionIO,
            isSimulation = !isReal,
            initialState = initialState,
            reducer = ::composedReducer,
            hardwareRegistry = hardwareRegistry,
        )
        mechanismCommissioning = FrcMechanismCommissioningController(
            robot = robot,
            configurationDevices = mechanismConfigurationDevices,
            configurationContractComplete = mechanismConfigurationContractComplete,
            homingDevices = mechanismHomingDevices,
            flywheelTuningStatus = flywheelIO as? org.aresfirst.marvin.hardware.FrcFlywheelTuningStatus,
        )

        tuningCoordinator = FrcMarvinTuningCoordinator(robot).also { it.installTuningManager() }
        registerMarvinSwerveAndVisionTopology(hardwareRegistry, swerveIO, visionIO)
        installSwerveOffsetCalibrationListener(robot, swerveIO, swerveCalibrationSamples, calibrationEncoderPositions)
        mechanismCommissioning.applySafetyPolicy("initialization")

        tuningCoordinator.registerGeneratedSubsystems(
            GeneratedSubsystemRegistry.createAll(isReal, hardwareRegistry),
            bindTuning = true,
        )
        tuningCoordinator.registerGeneratedSubsystems(
            GeneratedSuperstructureRegistry.createAll(),
            bindTuning = false,
        )
        robot.tuningManager?.publishMetadataAndValues()

        robot.registerSubsystem(
            MarvinSuperstructure(
                flywheelIO = flywheelIO,
                cowlIO = cowlIO,
                intakeIO = intakeIO,
                feederIO = feederIO,
                floorIO = floorIO,
                climberIO = climberIO,
            )
        )
        marvinShooter = MarvinShooterSubsystem(robot.store)
        installMarvinTelemetryPublisher(robot, superstructureTelemetry) { cachedCan2Utilization }

        lastSimTime = com.areslib.util.RobotClock.currentTimeMillis() / 1000.0
        robot.batteryVoltageSupplier = java.util.function.DoubleSupplier {
            try {
                edu.wpi.first.wpilibj.RobotController.getBatteryVoltage()
            } catch (_: Exception) {
                0.0
            }
        }
        if (isReal) {
            robot.totalCurrentSupplier = java.util.function.DoubleSupplier {
                val reading = try {
                    powerDistribution?.totalCurrent ?: Double.NaN
                } catch (_: Exception) {
                    Double.NaN
                }
                validatedPdhCurrent(reading, DriverStation.isEnabled())
            }
            robot.brownedOutSupplier = java.util.function.BooleanSupplier {
                edu.wpi.first.wpilibj.RobotController.isBrownedOut()
            }
        }

        teleOpController = FRCTeleOpDriveController(
            robot, marvinShooter,
            controller, coPilotController, controllerState, coPilotControllerState,
        )
        sysIdController = FrcSysIdController(robot.telemetryManager.dataLoggingTelemetry, flywheelIO)
        applyAlliance(DriverStation.getAlliance().orElse(DriverStation.Alliance.Blue))
        FrcAutoCapabilities.register()
        teleopGeneratedCapabilities = org.aresfirst.marvin.generatedruntime.FrcGeneratedRoutineCapabilities(robot)
        generatedControlsRuntime = FrcGeneratedProjectControlsRuntime(
            definition = GeneratedAresProject.runtimeDefinition,
            stateProvider = { robot.store.state },
            dispatch = robot.store::dispatch,
            capabilities = teleopGeneratedCapabilities,
            driveEmissionGate = {
                !teleOpController.drivetrainAssistActive &&
                    !teleOpController.isFaultLatched &&
                    !dashboardDriveActive
            },
        )
        autoOrchestrator = FRCAutoOrchestrator(robot, sim)
        autoOrchestrator.publishCatalog()
        robot.telemetry.putString("ARES/Controls/Source", generatedControlsRuntime.controlsSource)
        robot.publishHardwareTopology(MARVIN_ROBOT_ID)

        addPeriodic({
            try {
                robot.update(controllerState, coPilotControllerState)
                mechanismCommissioning.requirePeriodicHealth()
                if (swerveIO != null) {
                    swerveCalibrationSamples.record(swerveIO, com.areslib.util.RobotClock.currentTimeMillis())
                }
                val tuningEnabled = DriverStation.isTestEnabled()
                robot.isLiveTuningEnabled = tuningEnabled
                sysIdController.update(
                    timestampMs = com.areslib.util.RobotClock.currentTimeMillis(),
                    state = robot.store.state,
                    enabledForTuning = tuningEnabled,
                    hardwareSafetyPermitted = mechanismCommissioning.isHardwarePermitted(),
                    powerScale = robot.powerManager.powerScale,
                    brownedOut = robot.powerManager.isBrownedOut,
                )
            } catch (failure: Throwable) {
                DriverStation.reportError(
                    "Periodic loop exception: ${failure.message ?: failure::class.java.simpleName}",
                    false,
                )
                mechanismCommissioning.latchFault(
                    "Periodic loop exception: ${failure.message ?: failure::class.java.simpleName}"
                )
            }
        }, 0.02, 0.005)
    }

    private var allianceCheckCounter = 0
    @Volatile private var cachedCan2Utilization = Double.NaN

    /** Refreshes cached controller snapshots and polls alliance changes while disabled. */
    override fun robotPeriodic() {
        if (RobotBase.isReal() && allianceCheckCounter % 25 == 0) {
            cachedCan2Utilization = try {
                can2Bus.status.BusUtilization.toDouble()
            } catch (_: Throwable) {
                Double.NaN
            }
        }
        if (DriverStation.isDisabled() && allianceCheckCounter % 50 == 0) {
            val alliance = DriverStation.getAlliance().orElse(null)
            if (alliance != null && alliance != cachedAlliance) {
                applyAlliance(alliance)
            }
        }
        allianceCheckCounter++
        controller.updateState(controllerState)
        coPilotController.updateState(coPilotControllerState)
        val dashboardCommand = dashboardDriveInput?.poll(com.areslib.util.RobotClock.currentTimeMillis())
        dashboardDriveActive = dashboardCommand != null
        dashboardCommand?.let { command ->
            command.applyTo(controllerState)
            val requestedAlliance = if (command.isRedAlliance) {
                DriverStation.Alliance.Red
            } else {
                DriverStation.Alliance.Blue
            }
            if (requestedAlliance != cachedAlliance) applyAlliance(requestedAlliance)
        }
    }

    private fun applyAlliance(alliance: DriverStation.Alliance) {
        cachedAlliance = alliance
        robot.store.dispatch(
            RobotAction.SetAlliance(
                if (alliance == DriverStation.Alliance.Red) com.areslib.state.Alliance.RED else com.areslib.state.Alliance.BLUE
            )
        )
        teleOpController.cachedAlliance = alliance
        teleOpController.speakerTranslation = if (alliance == DriverStation.Alliance.Red) RED_SPEAKER else BLUE_SPEAKER
    }

    override fun disabledInit() {
        dashboardDriveActive = false
        runFrcDisableCleanup(
            cancelControls = { cancelGeneratedControls("FRC disabled") },
            stopAuto = { if (::autoOrchestrator.isInitialized) autoOrchestrator.stop() },
            stopSysId = { if (::sysIdController.isInitialized) sysIdController.stop() },
            inhibitMechanisms = { if (::mechanismCommissioning.isInitialized) mechanismCommissioning.stopForDisable() },
            stopDriverRumble = { controller.setRumble(edu.wpi.first.wpilibj.GenericHID.RumbleType.kBothRumble, 0.0) },
            stopOperatorRumble = { coPilotController.setRumble(edu.wpi.first.wpilibj.GenericHID.RumbleType.kBothRumble, 0.0) },
        )
    }

    override fun disabledPeriodic() {
        handleMechanismHomingRequest()
    }

    override fun teleopInit() {
        cancelGeneratedControls("FRC TeleOp initialized")
        autoOrchestrator.stop()
        sysIdController.stop()
        applyAlliance(DriverStation.getAlliance().orElse(cachedAlliance))
        teleOpController.teleopInit()
        mechanismCommissioning.applySafetyPolicy("teleop initialization")
    }

    override fun teleopPeriodic() {
        try {
            teleOpController.teleopPeriodic()
            if (teleOpController.isFaultLatched) {
                cancelGeneratedControls("Teleop controller fault latched")
                return
            }
            generatedControlsRuntime.update()
        } catch (error: Throwable) {
            cancelGeneratedControls("Teleop control exception")
            DriverStation.reportError(
                "Teleop control exception: ${error.message ?: error::class.java.simpleName}",
                false,
            )
            mechanismCommissioning.latchFault(
                "Teleop control exception: ${error.message ?: error::class.java.simpleName}"
            )
        }
    }

    override fun autonomousInit() {
        cancelGeneratedControls("FRC autonomous initialized")
        sysIdController.stop()
        mechanismCommissioning.applySafetyPolicy("autonomous initialization")
        applyAlliance(DriverStation.getAlliance().orElse(cachedAlliance))
        autoOrchestrator.autonomousInit()
    }

    override fun autonomousPeriodic() {
        autoOrchestrator.autonomousPeriodic()
    }

    override fun autonomousExit() {
        autoOrchestrator.stop()
    }

    override fun testInit() {
        cancelGeneratedControls("FRC test initialized")
        autoOrchestrator.stop()
        sysIdController.stop()
        applyAlliance(DriverStation.getAlliance().orElse(cachedAlliance))
        mechanismCommissioning.applySafetyPolicy("test initialization")
        robot.swerveDrive.brake()
        testCalibration.start(robot)
    }

    override fun testPeriodic() {
        val homingComboPressed = handleMechanismHomingRequest()
        if (!testCalibration.isActive) return
        teleOpController.drivePeriodic()
        testCalibration.update(controller, robot, homingComboPressed)
    }

    override fun testExit() {
        if (::robot.isInitialized) robot.isLiveTuningEnabled = false
        sysIdController.stop()
        testCalibration.stop()
    }

    private fun handleMechanismHomingRequest(): Boolean {
        val comboPressed = mechanismHomingComboPressed(
            controller.backButton,
            controller.startButton,
            coPilotController.backButton,
            coPilotController.startButton,
        )
        return mechanismCommissioning.handleHomingRequest(
            comboPressed = comboPressed,
            isDisabled = DriverStation.isDisabled(),
            isTestEnabled = DriverStation.isTestEnabled(),
        )
    }

    private fun cancelGeneratedControls(reason: String) {
        if (!::generatedControlsRuntime.isInitialized) return
        try {
            generatedControlsRuntime.cancelAll(reason)
        } catch (error: Throwable) {
            DriverStation.reportError(
                "Generated controller cleanup failed: ${error.message ?: error::class.java.simpleName}",
                false,
            )
            if (::mechanismCommissioning.isInitialized) {
                mechanismCommissioning.latchFault(
                    "Generated controller cleanup failed: ${error.message ?: error::class.java.simpleName}"
                )
            }
        }
    }

    @Synchronized
    override fun close() {
        if (closeStarted) return
        closeStarted = true
        val failures = FrcCleanupFailures()
        try { cancelGeneratedControls("FRC robot closing") } catch (error: Throwable) { failures.capture(error) }
        try { if (::autoOrchestrator.isInitialized) autoOrchestrator.stop() } catch (error: Throwable) { failures.capture(error) }
        try { if (::sysIdController.isInitialized) sysIdController.stop() } catch (error: Throwable) { failures.capture(error) }
        try {
            if (::robot.isInitialized) robot.isLiveTuningEnabled = false
            testCalibration.stop()
        } catch (error: Throwable) {
            failures.capture(error)
        }
        try {
            if (::robot.isInitialized) robot.close() else hardwareRegistry.closeAll()
        } catch (error: Throwable) {
            failures.capture(error)
        }
        try { dashboardDriveInput?.close() } catch (error: Throwable) { failures.capture(error) } finally { dashboardDriveInput = null }
        try { sim?.close() } catch (error: Throwable) { failures.capture(error) } finally { sim = null }
        try { powerDistribution?.close() } catch (error: Throwable) { failures.capture(error) } finally { powerDistribution = null }
        try { super.close() } catch (error: Throwable) { failures.capture(error) }
        failures.throwIfAny()
    }

    override fun simulationPeriodic() {
        if (!RobotBase.isSimulation()) return
        val simInstance = sim ?: return
        val now = com.areslib.util.RobotClock.currentTimeMillis() / 1000.0
        val dt = (now - lastSimTime).coerceIn(0.0, 0.05)
        lastSimTime = now
        val actions = simInstance.step(robot.store.state, dt)
        for (action in actions) robot.store.dispatch(action)
        robot.store.dispatch(simInstance.getPoseUpdate())
        simInstance.publishVisualization(robot.store.state, robot.telemetry)
    }

    private companion object {
        const val EXPECTED_REAL_MECHANISM_COUNT = 6
        const val MARVIN_ROBOT_ID = "Marvin-XIX"
    }
}
