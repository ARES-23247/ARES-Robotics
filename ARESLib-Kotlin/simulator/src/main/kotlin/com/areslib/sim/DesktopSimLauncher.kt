package com.areslib.sim

import com.areslib.networktables.NT4Server
import com.areslib.action.RobotAction
import com.areslib.ftc.FtcMecanumRobot
import com.areslib.ftc.FtcTeleopDriveFrame
import com.areslib.math.geometry.Pose2d
import com.areslib.math.geometry.Rotation2d
import com.areslib.sim.cli.SimCliParser
import com.areslib.sim.field.MecanumInteractionModel
import com.areslib.sim.network.SimulatorFramePublisher
import com.areslib.sim.infra.VirtualDriverStation
import com.areslib.sim.infra.SimGamepadManager
import com.areslib.sim.model.MecanumRobotDouble
import com.areslib.sim.network.TelemetryPublisher
import com.areslib.sim.opmode.SimOpModeRunner
import com.areslib.sim.opmode.SimOpModeKind
import com.areslib.sim.opmode.SimOpModeLifecycle
import com.areslib.sim.opmode.SimOpModeLifecycleSlot
import com.areslib.sim.physics.SimPhysicsWorld
import com.areslib.util.RobotClock

/** Owns one FTC physics loop, Driver Station session and OpMode lifecycle. */
object DesktopSimLauncher {
    internal const val SIM_TIMESTEP_SECONDS = 0.02
    internal const val SIM_TIMESTEP_MS = 20L
    internal const val ACTIVE_OP_MODE_STATE_TOPIC = "ARES/DriverStation/ActiveOpModeState"
    internal const val ACTIVE_OP_MODE_CLASS_TOPIC = "ARES/DriverStation/ActiveOpModeClass"
    internal const val ACTIVE_OP_MODE_DISPLAY_NAME_TOPIC = "ARES/DriverStation/ActiveOpModeDisplayName"
    internal const val SUMMARY_OUTPUT_PROPERTY = "ares.sim.summary.path"

    /** Completes exactly one runner-owned simulator frame. */
    internal fun paceFrame(pacer: SimFramePacer) {
        if (RobotClock.isMocked) {
            RobotClock.useMockTime(RobotClock.currentTimeMillis() + SIM_TIMESTEP_MS)
        }
        pacer.awaitNextFrame()
    }

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            val interactionModel = com.areslib.sim.field.DescriptorSimInteractionLoader
                .loadFrom(java.nio.file.Path.of(System.getProperty("user.dir")))
                ?: MecanumInteractionModel()
            launch(args, interactionModel)
        } catch (t: Throwable) {
            System.err.println("FATAL CRASH IN SIMULATOR:")
            t.printStackTrace()
            System.err.flush()
            throw t
        }
    }

    @Volatile
    var isSimRunning = true

    fun launch(
        args: Array<String>,
        interactionModel: SimInteractionModel,
        opModeArg: Any? = null
    ) {
        isSimRunning = true
        println("Starting ARESLib Desktop Simulation...")
        RobotClock.useMockTime(0L)
        com.areslib.telemetry.SimInputBridge.reset()
        com.areslib.simulation.SimAppliedOutputRegistry.reset()
        interactionModel.reset()

        // 1. CLI Parsing
        val cliArgs = SimCliParser.parseArgs(args)
        val activeConfig = SimCliParser.loadFieldConfig(cliArgs.fieldConfigArg)
        // 2. Telemetry & Web Server Initialization
        println("Initializing Telemetry (NT4 & DataLog)...")
        try {
            if (com.areslib.networktables.NT4Instance.defaultInstance.defaultServer == null) {
                com.areslib.networktables.NT4Instance.defaultInstance.startServer("0.0.0.0", 5810)
                println("[Simulator] NT4 Server started on port 5810 for ARES-Analytics")
            }
        } catch (e: Exception) {
            println("[Simulator] Warning starting NT4 Server: ${e.message}")
        }
        TelemetryPublisher.javaClass
        // Wire up ARESNetworkStatePublisher so telemetry (loop times, odometry,
        // vision, indicator lights, etc.) is published to connected clients.
        val nt4Telemetry = com.areslib.telemetry.NT4Telemetry()
        val networkStatePublisher = com.areslib.telemetry.ARESNetworkStatePublisher(nt4Telemetry)
        TelemetryPublisher.init(nt4Telemetry, networkStatePublisher)
        com.areslib.logging.LogManagerServer.startServer()

        val serverMode = opModeArg == null && cliArgs.opModeClassName == null
        val driverStation = SimGamepadManager()
        val driverStationWindow = if (!cliArgs.headless && !serverMode) {
            VirtualDriverStation(driverStation) { isSimRunning = false }.also { it.isVisible = true }
        } else {
            null
        }

        var lifecycleStop: (() -> Unit)? = null
        val timing = SimLoopTimingRecorder.fromEnvironment()
        val summary = SimRunSummary()
        summary.register()
        try {

        if (serverMode) {
            println("[Simulator] Running in Driver Station Server Mode")
            SimOpModeRunner.scanAndPublishOpModes()
            publishActiveOpModeIdentity(null)
        }

        // 3. Dyn4j Physics World Initialization
        val physicsWorld = SimPhysicsWorld()
        physicsWorld.setupSpawnPose(driverStation.effectiveIsRedAlliance)
        physicsWorld.loadFieldElements(activeConfig)

        // 4. Mecanum Robot Double & OpMode Execution
        val robotDouble = MecanumRobotDouble()
        physicsWorld.loadedFieldConfig?.let(robotDouble::configureField)
        val primeRobotSensorsFromPhysics = {
            val robotInstance = com.areslib.ftc.FtcBaseRobot.activeInstance
            val isPinpointCcwPositive = robotInstance?.pinpointIsCcwPositive ?: true
            robotDouble.updateSensors(
                dt = SIM_TIMESTEP_SECONDS,
                actualVx = 0.0,
                actualVy = 0.0,
                actualOmega = 0.0,
                trueX = physicsWorld.robotBody.transform.translationX,
                trueY = physicsWorld.robotBody.transform.translationY,
                trueHeadingRad = physicsWorld.robotBody.transform.rotationAngle,
                isPinpointCcwPositive = isPinpointCcwPositive,
            )
            Unit
        }
        val synchronizeDriverStationState = {
            com.areslib.ftc.FtcBaseRobot.activeInstance?.let { robotInstance ->
                val alliance = if (driverStation.effectiveIsRedAlliance) {
                    com.areslib.state.Alliance.RED
                } else {
                    com.areslib.state.Alliance.BLUE
                }
                if (robotInstance.store.state.drive.alliance != alliance) {
                    robotInstance.store.dispatch(RobotAction.SetAlliance(alliance))
                }
                (robotInstance as? FtcMecanumRobot)?.let { mecanumRobot ->
                    mecanumRobot.teleopDriveFrame = if (driverStation.effectiveIsFieldCentric) {
                        FtcTeleopDriveFrame.FIELD_RELATIVE
                    } else {
                        FtcTeleopDriveFrame.ROBOT_RELATIVE
                    }
                    driverStation.recordAppliedDriveFrame(
                        mecanumRobot.teleopDriveFrame == FtcTeleopDriveFrame.FIELD_RELATIVE
                    )
                }
            }
            Unit
        }
        val syncRobotPoseToPhysics = { lifecycle: SimOpModeLifecycle ->
            com.areslib.ftc.FtcBaseRobot.activeInstance?.let { robotInstance ->
                val physicsPose = Pose2d(
                    physicsWorld.robotBody.transform.translationX,
                    physicsWorld.robotBody.transform.translationY,
                    Rotation2d(physicsWorld.robotBody.transform.rotationAngle),
                )
                val opModePose = robotInstance.store.state.drive.poseEstimator.estimatedPose
                val synchronizedPose = synchronizeSimulatorStartPose(
                    modeKind = lifecycle.modeKind,
                    opModePose = opModePose,
                    physicsPose = physicsPose,
                    applyPhysicsPose = { pose ->
                        physicsWorld.robotBody.transform.setTranslation(pose.x, pose.y)
                        physicsWorld.robotBody.transform.setRotation(pose.heading.radians)
                        physicsWorld.robotBody.linearVelocity = org.dyn4j.geometry.Vector2(0.0, 0.0)
                        physicsWorld.robotBody.angularVelocity = 0.0
                    },
                    // A Redux-only reset is overwritten by the next drivetrain fallback sample.
                    resetRobotPose = { robotInstance.resetPose(it, resetHardware = true) },
                )
                println("[Simulator] Synchronized ${lifecycle.modeKind} start pose: $synchronizedPose")
            }
            Unit
        }

        val opModeSlot = SimOpModeLifecycleSlot(
            SimOpModeRunner.createOpModeInstance(opModeArg, cliArgs.opModeClassName)
        )

        val stopActiveOpMode = {
            opModeSlot.stopActive()
            Unit
        }
        lifecycleStop = {
            opModeSlot.stopActiveForShutdown()
        }

        val framePacer = SimFramePacer()
        opModeSlot.activeMode?.let { initialMode ->
            publishActiveOpModeIdentity(initialMode)
            driverStation.resetInjectionState()
            initialMode.initialize(robotDouble.hardwareMap)
            // The Pinpoint mock captures its native origin during robot construction. Prime it
            // with the alliance spawn before the first OpMode observation and explicit pose reset;
            // otherwise a non-zero spawn becomes a permanent truth/odometry offset.
            primeRobotSensorsFromPhysics()

            // Give INIT one effective alliance/frame sample before choosing pose ownership. An
            // autonomous may intentionally seed (0, 0, 0), which is data rather than a sentinel.
            driverStation.writeEffectiveGamepads(initialMode.gamepad1, initialMode.gamepad2)
            synchronizeDriverStationState()
            initialMode.tick()
            syncRobotPoseToPhysics(initialMode)

            val initStartTime = RobotClock.currentTimeMillis()
            framePacer.reset()
            while (isSimRunning && RobotClock.currentTimeMillis() - initStartTime < 500) {
                driverStation.writeEffectiveGamepads(initialMode.gamepad1, initialMode.gamepad2)
                synchronizeDriverStationState()
                initialMode.tick()
                val ccwPos = com.areslib.ftc.FtcBaseRobot.activeInstance?.pinpointIsCcwPositive ?: true
                robotDouble.updateSensors(
                    SIM_TIMESTEP_SECONDS,
                    0.0,
                    0.0,
                    0.0,
                    physicsWorld.robotBody.transform.translationX,
                    physicsWorld.robotBody.transform.translationY,
                    physicsWorld.robotBody.transform.rotationAngle,
                    ccwPos,
                )
                paceFrame(framePacer)
            }

            if (!isSimRunning) return@let
            println("[Simulator] Driver clicked PLAY! Activating telemetry & drivetrain controls.")
            synchronizeDriverStationState()
            syncRobotPoseToPhysics(initialMode)
            initialMode.start()
            if (initialMode.modeKind == SimOpModeKind.TELEOP) {
                synchronizeDriverStationState()
                syncRobotPoseToPhysics(initialMode)
            }
        }

        println("Simulation Running at 50Hz. Press Ctrl+C to stop.")

        val publisher = SimulatorFramePublisher(physicsWorld, robotDouble, driverStation, summary)
        var sampleCount = 0L
        var lastDsCommand = ""
        var lastSelectedOpMode = ""
        var inventoryCount = 0
        val periodicTraceEnabled = java.lang.Boolean.getBoolean("ares.sim.trace")

        framePacer.reset()
        while (isSimRunning && !Thread.currentThread().isInterrupted) {
          try {
            timing?.beginFrame()
            TelemetryPublisher.pollWebInputs(driverStation)?.let { obstaclesJson ->
                physicsWorld.replaceObstaclesFromAnalyticsJson(obstaclesJson)
            }
            TelemetryPublisher.pollWebFieldConfig()?.let { fieldConfigJson ->
                if (physicsWorld.replaceFieldDocumentJson(fieldConfigJson)) {
                    physicsWorld.loadedFieldConfig?.let(robotDouble::configureField)
                }
            }
            // Check for Driver Station UI commands from ARES-Analytics dashboard or in-process NT4Server
            val dsCommand = NT4Server.getString("ARES/DriverStation/Command", "").trim()
            val selectedOpMode = NT4Server.getString("ARES/DriverStation/SelectedOpMode", "").trim()

            if (selectedOpMode.isNotEmpty() && selectedOpMode != lastSelectedOpMode) {
                lastSelectedOpMode = selectedOpMode
                println("[Simulator] Driver Station selected OpMode: $selectedOpMode")
            }

            if (dsCommand.isNotEmpty() && dsCommand != lastDsCommand) {
                lastDsCommand = dsCommand
                println("[Simulator] Driver Station command received: $dsCommand")
                when (dsCommand) {
                    "INIT" -> {
                        var candidate: SimOpModeLifecycle? = null
                        try {
                            stopActiveOpMode()
                            interactionModel.reset()
                            val targetOpMode = if (selectedOpMode.isNotEmpty()) selectedOpMode else lastSelectedOpMode
                            val newOpMode = SimOpModeRunner.createOpModeInstance(null, targetOpMode)
                                ?: throw IllegalArgumentException("Unknown or unsupported OpMode: '$targetOpMode'")
                            candidate = newOpMode
                            physicsWorld.setupSpawnPose(driverStation.effectiveIsRedAlliance)
                            driverStation.resetInjectionState()
                            newOpMode.initialize(robotDouble.hardwareMap)
                            primeRobotSensorsFromPhysics()
                            driverStation.writeEffectiveGamepads(newOpMode.gamepad1, newOpMode.gamepad2)
                            synchronizeDriverStationState()
                            // The final INIT callback synchronizes an unlocked auto selector and
                            // constructs its alliance-specific runtime before pose ownership runs.
                            newOpMode.tick()
                            syncRobotPoseToPhysics(newOpMode)
                            opModeSlot.install(newOpMode)
                            publishActiveOpModeIdentity(newOpMode)
                            println("[Simulator] Successfully INITED OpMode: ${newOpMode.displayName} (Alliance=${if (driverStation.effectiveIsRedAlliance) "RED" else "BLUE"})")
                        } catch (e: Exception) {
                            try {
                                opModeSlot.stopCandidate(candidate)
                            } catch (cleanupFailure: Throwable) {
                                if (cleanupFailure !== e) e.addSuppressed(cleanupFailure)
                            }
                            System.err.println("[Simulator] Failed to INIT OpMode: ${e.message}")
                            publishActiveOpModeIdentity(null)
                            if (opModeSlot.isTerminal) throw e
                        }
                    }
                    "START" -> {
                        opModeSlot.activeMode?.let { mode ->
                            synchronizeDriverStationState()
                            // Accept a drive-frame alliance received on the START frame before the
                            // autonomous freezes its selector for the run.
                            if (!mode.isStarted) mode.tick()
                            syncRobotPoseToPhysics(mode)
                            mode.start()
                            if (mode.modeKind == SimOpModeKind.TELEOP) {
                                synchronizeDriverStationState()
                                syncRobotPoseToPhysics(mode)
                            }
                            println("[Simulator] OpMode STARTED.")
                        }
                    }
                    "STOP" -> {
                        stopActiveOpMode()
                        publishActiveOpModeIdentity(null)
                        driverStation.resetInjectionState()
                        robotDouble.fl.power = 0.0
                        robotDouble.fr.power = 0.0
                        robotDouble.rl.power = 0.0
                        robotDouble.rr.power = 0.0
                        println("[Simulator] OpMode STOPPED.")
                    }
                }
            }

            opModeSlot.activeMode?.let { mode ->
                driverStation.writeEffectiveGamepads(mode.gamepad1, mode.gamepad2)
                synchronizeDriverStationState()
                // Linear OpModes run on their SDK-style worker thread. Iterative OpModes receive
                // exactly one INIT_LOOP or LOOP callback on each 50 Hz simulator frame.
                mode.tick()
            }

            val ccwPos = com.areslib.ftc.FtcBaseRobot.activeInstance?.pinpointIsCcwPositive ?: true
            val currentPhysX = physicsWorld.robotBody.transform.translationX
            val currentPhysY = physicsWorld.robotBody.transform.translationY
            val currentPhysHeading = physicsWorld.robotBody.transform.rotationAngle

            // Drive Dyn4j physics body from simulated motor powers without tripping fault-checked getters.
            val trace = periodicTraceEnabled && sampleCount % 250L == 0L
            val flP = robotDouble.fl.rawPower
            val frP = robotDouble.fr.rawPower
            val rlP = robotDouble.rl.rawPower
            val rrP = robotDouble.rr.rawPower
            val isNoInput = kotlin.math.abs(flP) < 1e-3 && kotlin.math.abs(frP) < 1e-3 && 
                            kotlin.math.abs(rlP) < 1e-3 && kotlin.math.abs(rrP) < 1e-3

            if (isNoInput) {
                physicsWorld.robotBody.setLinearVelocity(0.0, 0.0)
                physicsWorld.robotBody.angularVelocity = 0.0
            } else {
                val rawVx = (flP + frP + rlP + rrP) / 4.0 * 2.6
                val rawVy = (-flP + frP + rlP - rrP) / 4.0 * 2.6
                val rawOmega = (-flP + frP - rlP + rrP) / 4.0 * 3.5

                if (trace) {
                    println(
                        ("[SimPhysics] flP=%.2f, frP=%.2f, rlP=%.2f, rrP=%.2f, " +
                            "rawVx=%.2f, rawVy=%.2f, rawOmega=%.2f, physY=%.3f").format(
                                flP, frP, rlP, rrP, rawVx, rawVy, rawOmega, currentPhysY,
                            )
                    )
                }

                val heading = currentPhysHeading
                val cosH = kotlin.math.cos(heading)
                val sinH = kotlin.math.sin(heading)

                val fieldVx = rawVx * cosH - rawVy * sinH
                val fieldVy = rawVx * sinH + rawVy * cosH

                physicsWorld.robotBody.setAtRest(false)
                physicsWorld.robotBody.setLinearVelocity(fieldVx, fieldVy)
                physicsWorld.robotBody.angularVelocity = rawOmega
            }

            physicsWorld.world.step(1, SIM_TIMESTEP_SECONDS)

            val fieldVx = physicsWorld.robotBody.linearVelocity.x
            val fieldVy = physicsWorld.robotBody.linearVelocity.y
            val omega = physicsWorld.robotBody.angularVelocity
            val postStepX = physicsWorld.robotBody.transform.translationX
            val postStepY = physicsWorld.robotBody.transform.translationY
            val postStepHeading = physicsWorld.robotBody.transform.rotationAngle

            // Transform field-frame velocities back to robot-frame velocities for encoder simulation
            val heading = postStepHeading
            val cosH = kotlin.math.cos(heading)
            val sinH = kotlin.math.sin(heading)
            val robotVx = fieldVx * cosH + fieldVy * sinH
            val robotVy = -fieldVx * sinH + fieldVy * cosH

            robotDouble.updateSensors(SIM_TIMESTEP_SECONDS, robotVx, robotVy, omega, postStepX, postStepY, postStepHeading, ccwPos)

            val appliedOutputs = com.areslib.ftc.FtcBaseRobot.activeInstance?.simMechanismOutputProvider
            val intakeApplied: Boolean
            val flywheelApplied: Boolean
            val transferApplied: Boolean
            try {
                intakeApplied = appliedOutputs?.intakeApplied == true
                flywheelApplied = appliedOutputs?.flywheelApplied == true
                transferApplied = appliedOutputs?.transferApplied == true
            } catch (failure: Throwable) {
                throw IllegalStateException("Season mechanism output snapshot failed", failure)
            }
            val acceptedOutputs = appliedOutputs as? com.areslib.ftc.sim.FtcSimMechanismStateProvider
            driverStation.observeAcceptedMechanismState(
                intakeAccepted = acceptedOutputs?.intakeAccepted ?: intakeApplied,
                flywheelAccepted = acceptedOutputs?.flywheelAccepted ?: flywheelApplied,
            )
            inventoryCount = interactionModel.update(
                world = physicsWorld.world,
                robotBody = physicsWorld.robotBody,
                gamePieces = physicsWorld.gamePieces,
                intakeApplied = intakeApplied,
                flywheelApplied = flywheelApplied,
                transferApplied = transferApplied,
                currentInventoryCount = inventoryCount,
                robotHeading = postStepHeading,
                robotX = postStepX,
                robotY = postStepY
            )
            publisher.publish(
                opModeSlot.activeMode, inventoryCount,
                currentPhysX, currentPhysY, currentPhysHeading,
                postStepX, postStepY, postStepHeading, trace,
            )
            sampleCount++

            try {
                timing?.endWork(opModeSlot.activeMode?.isStarted == true)
                paceFrame(framePacer)
                timing?.endPacing(framePacer)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
          } catch (e: Exception) {
              System.err.println("[Simulator] CRASH in main loop iteration $sampleCount:")
              e.printStackTrace()
              throw e
          }
        }
        } finally {
            timing?.close()
            try {
                lifecycleStop?.invoke()
            } catch (error: Throwable) {
                System.err.println("[Simulator] Failed to stop OpMode during shutdown: ${error.message}")
            }
            try {
                driverStationWindow?.dispose()
            } catch (_: Throwable) {
            }
            try {
                driverStation.close()
            } catch (_: Throwable) {
            }
            try {
                com.areslib.logging.LogManagerServer.stop()
            } catch (_: Throwable) {
            }
            try {
                TelemetryPublisher.stop()
            } catch (_: Throwable) {
            }
            try {
                com.areslib.networktables.NT4Instance.defaultInstance.closeServer()
            } catch (_: Throwable) {
            }
            com.areslib.telemetry.SimInputBridge.reset()
            isSimRunning = false
            RobotClock.useSystemTime()
            summary.finish()
        }
    }

    /** Publishes an explicit lifecycle acknowledgement so a dashboard cannot infer it from a command echo. */
    private fun publishActiveOpModeIdentity(mode: SimOpModeLifecycle?) {
        NT4Server.publishTopic(ACTIVE_OP_MODE_CLASS_TOPIC, mode?.rawOpMode?.javaClass?.name.orEmpty())
        NT4Server.publishTopic(ACTIVE_OP_MODE_DISPLAY_NAME_TOPIC, mode?.displayName.orEmpty())
    }
}
