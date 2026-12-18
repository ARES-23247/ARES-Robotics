package com.areslib.sim.network

import com.areslib.ftc.FtcBaseRobot
import com.areslib.networktables.NT4Instance
import com.areslib.networktables.NT4Server
import com.areslib.sim.DesktopSimLauncher
import com.areslib.sim.SimRunSummary
import com.areslib.sim.field.SimGamePieceTelemetryFrame
import com.areslib.sim.infra.SimGamepadManager
import com.areslib.sim.model.MecanumRobotDouble
import com.areslib.sim.opmode.SimOpModeLifecycle
import com.areslib.sim.opmode.SimOpModeState
import com.areslib.sim.physics.SimPhysicsWorld
import org.firstinspires.ftc.robotcore.external.navigation.CurrentUnit

/** Publishes one coherent simulator observation per tick, reusing the game-piece buffer. */
internal class SimulatorFramePublisher(
    private val physicsWorld: SimPhysicsWorld,
    private val robotDouble: MecanumRobotDouble,
    private val driverStation: SimGamepadManager,
    private val summary: SimRunSummary,
) {
    private var gamePieceTelemetryBuffer = DoubleArray(SimGamePieceTelemetryFrame.requiredSize(0))

    fun publish(
        mode: SimOpModeLifecycle?,
        inventoryCount: Int,
        currentPhysX: Double,
        currentPhysY: Double,
        currentPhysHeading: Double,
        postStepX: Double,
        postStepY: Double,
        postStepHeading: Double,
        trace: Boolean,
    ) {
        NT4Server.publishTopic("Superstructure/SimInventoryCount", inventoryCount.toLong())

        // Stream dynamic game piece positions to NT4 for live visual rendering
        val pieces = physicsWorld.gamePieces
        val requiredGamePieceDoubles = SimGamePieceTelemetryFrame.requiredSize(pieces.size)
        if (gamePieceTelemetryBuffer.size != requiredGamePieceDoubles) {
            // Population changes are infrequent; reuse the exact-sized buffer on every stable
            // 50 Hz frame. The atomic frame retains a header and sequence even at zero count.
            gamePieceTelemetryBuffer = DoubleArray(requiredGamePieceDoubles)
        }

        if (pieces.isNotEmpty()) {
            for (i in pieces.indices) {
                SimGamePieceTelemetryFrame.writeBody(gamePieceTelemetryBuffer, i, pieces[i])
            }
        }
        TelemetryPublisher.publishGamePieceFrame(gamePieceTelemetryBuffer, pieces.size)

        // The OpMode tick above consumed the sensor sample written after the previous physics
        // step. Publish that same observation pose alongside the Redux odometry/EKF state.
        // Publishing the newly advanced physics pose here would make truth one frame newer than
        // both estimators and create a visible, artificial trailing overlay while moving.
        TelemetryPublisher.publishTruePose(currentPhysX, currentPhysY, currentPhysHeading)

        // Extract OpMode display lines from MockTelemetry and publish to NT4 for ARES-Analytics
        val mockTelemetry = mode?.telemetry as? org.firstinspires.ftc.robotcore.external.MockTelemetry
        val displayLines = mockTelemetry?.displayLines ?: emptyList()
        for (i in displayLines.indices) {
            NT4Server.publishTopic("ARES/DriverStation/Telemetry/$i", displayLines[i])
        }

        val activeInstance = FtcBaseRobot.activeInstance
        if (activeInstance != null) {
            val state = activeInstance.store.state
            TelemetryPublisher.publish(
                state = state,
                hardwareRegistry = activeInstance.hardwareRegistry,
                dtSeconds = DesktopSimLauncher.SIM_TIMESTEP_SECONDS,
            )
            TelemetryPublisher.publishSimulatorPoseFrame(
                trueX = currentPhysX,
                trueY = currentPhysY,
                trueHeading = currentPhysHeading,
                state = state,
            )
            val estimate = state.drive.poseEstimator
            summary.observeError(
                estimate.estimatedPoseX - currentPhysX,
                estimate.estimatedPoseY - currentPhysY,
                estimate.estimatedPoseHeading - currentPhysHeading,
            )
            activeInstance.profiler.publishSensorsProfiling(activeInstance.telemetryManager)

            if (trace) {
                println("[SimTelemetry] observedTruthY=%.3f".format(currentPhysY))
            }
            // TelemetryPublisher.publish(state) is the sole owner of Drive/Pose_* and
            // ARES/EstimatedPose/*. Do not overwrite the real Redux EKF with Dyn4j truth.
            TelemetryPublisher.publishTargetPose(postStepX, postStepY, postStepHeading)
        }

        publishMotors()
        val activeState = mode?.publishedState ?: SimOpModeState.DISABLED
        // MatchState is dashboard-owned match sequencing (AUTO_INIT/TRANSITION/etc.). The
        // simulator publishes its observed robot lifecycle on a distinct topic so neither
        // publisher can overwrite the other's state machine.
        NT4Server.publishTopic(DesktopSimLauncher.ACTIVE_OP_MODE_STATE_TOPIC, activeState.name)
        TelemetryPublisher.publishDriveMode(
            fieldCentric = driverStation.appliedIsFieldCentric,
            teleopMode = activeState == SimOpModeState.TELEOP_RUNNING,
            redAlliance = driverStation.effectiveIsRedAlliance,
        )
        NT4Instance.defaultInstance.defaultServer?.flush()
    }

    private fun publishMotors() {
        // Always publish the canonical FTC motor names on every 50 Hz physics tick. `rl`/`rr`
        // are the hardware-map contract; duplicate `bl`/`br` aliases would add hot-path work
        // and cannot provide an atomic cross-topic snapshot to independent readers.
        val flPower = robotDouble.fl.rawPower
        val frPower = robotDouble.fr.rawPower
        val rlPower = robotDouble.rl.rawPower
        val rrPower = robotDouble.rr.rawPower
        val flVelocity = if (robotDouble.fl.inputValid) robotDouble.fl.velocity else Double.NaN
        val frVelocity = if (robotDouble.fr.inputValid) robotDouble.fr.velocity else Double.NaN
        val rlVelocity = if (robotDouble.rl.inputValid) robotDouble.rl.velocity else Double.NaN
        val rrVelocity = if (robotDouble.rr.inputValid) robotDouble.rr.velocity else Double.NaN
        NT4Server.publishTopic("Hardware/Motors/fl/Power", flPower)
        NT4Server.publishTopic("Hardware/Motors/fr/Power", frPower)
        NT4Server.publishTopic("Hardware/Motors/rl/Power", rlPower)
        NT4Server.publishTopic("Hardware/Motors/rr/Power", rrPower)
        NT4Server.publishTopic("Hardware/Motors/fl/Velocity", flVelocity)
        NT4Server.publishTopic("Hardware/Motors/fr/Velocity", frVelocity)
        NT4Server.publishTopic("Hardware/Motors/rl/Velocity", rlVelocity)
        NT4Server.publishTopic("Hardware/Motors/rr/Velocity", rrVelocity)

        val flCurrent = robotDouble.fl.getCurrent(CurrentUnit.AMPS)
        val frCurrent = robotDouble.fr.getCurrent(CurrentUnit.AMPS)
        val rlCurrent = robotDouble.rl.getCurrent(CurrentUnit.AMPS)
        val rrCurrent = robotDouble.rr.getCurrent(CurrentUnit.AMPS)
        NT4Server.publishTopic("Hardware/Motors/fl/CurrentAmps", flCurrent)
        NT4Server.publishTopic("Hardware/Motors/fr/CurrentAmps", frCurrent)
        NT4Server.publishTopic("Hardware/Motors/rl/CurrentAmps", rlCurrent)
        NT4Server.publishTopic("Hardware/Motors/rr/CurrentAmps", rrCurrent)
        TelemetryPublisher.publishMecanumMotorFrame(
            flPower = flPower,
            frPower = frPower,
            rlPower = rlPower,
            rrPower = rrPower,
            flVelocity = flVelocity,
            frVelocity = frVelocity,
            rlVelocity = rlVelocity,
            rrVelocity = rrVelocity,
            flCurrentAmps = flCurrent,
            frCurrentAmps = frCurrent,
            rlCurrentAmps = rlCurrent,
            rrCurrentAmps = rrCurrent,
        )
        summary.observeCurrent(flCurrent)
        summary.observeCurrent(frCurrent)
        summary.observeCurrent(rlCurrent)
        summary.observeCurrent(rrCurrent)
    }
}
