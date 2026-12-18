package org.aresfirst.starter.frc

import com.areslib.action.RobotAction
import com.areslib.control.feedback.PIDController
import com.areslib.math.geometry.Pose2d
import com.areslib.math.geometry.Translation2d
import com.areslib.math.wrapAngle
import com.areslib.routine.RoutineHeadingMode
import com.areslib.sequencer.Task
import com.areslib.sequencer.TaskExecutor
import com.areslib.sequencer.TaskResources
import com.areslib.sequencer.TaskStateMachine
import com.areslib.sequencer.TaskStatus
import com.areslib.state.RobotState
import com.areslib.util.RobotClock
import org.aresfirst.starter.frc.generated.drivebase.GeneratedAresDrivebaseConfig
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot

/** Bounded pose controller that emits immutable-state drive intents and stops neutral on every exit. */
internal class StarterFrcDriveToPoseTask(
    private val target: Pose2d,
    private val preset: StarterFrcMotionPreset,
    internal val headingMode: RoutineHeadingMode = RoutineHeadingMode.LINEAR,
    internal val lookAtPoint: Translation2d? = null,
    internal val blendHandoff: Boolean = false,
) : Task {
    override val name: String = String.format(Locale.ROOT, "Starter FRC drive to (%.2f, %.2f)", target.x, target.y)
    override val requiredResources: Long = TaskResources.DRIVE
    private val command = RobotAction.JoystickDriveIntent(0.0, 0.0, 0.0, isFieldCentric = true)
    private val commandResult = listOf<RobotAction>(command)
    private val neutral = RobotAction.JoystickDriveIntent(0.0, 0.0, 0.0, isFieldCentric = true)
    private val neutralResult = listOf<RobotAction>(neutral)
    private val xController = PIDController(0.0, 0.0, 0.0)
    private val yController = PIDController(0.0, 0.0, 0.0)
    private val headingController = PIDController(0.0, 0.0, 0.0)
    private val targetHeading = wrapAngle(target.heading.rawRadians)
    private var initialHeading = targetHeading
    private var configuredTimeoutMs = MAX_DRIVE_DURATION_MS
    private var settledSamples = 0
    private var lastSettledObservationMs = -1L
    private var lastObservedTimestampMs = -1L
    private var lastControllerTimestampMs = -1L
    private var previousXVelocity = 0.0
    private var previousYVelocity = 0.0
    private var previousAngularVelocity = 0.0

    init {
        require(target.x.isFinite() && target.y.isFinite() && target.heading.rawRadians.isFinite()) {
            "FRC drive target must contain finite coordinates and heading"
        }
        headingController.enableContinuousInput(-PI, PI)
    }

    override fun withTimeout(ms: Long): Task {
        super.withTimeout(ms)
        configuredTimeoutMs = ms
        return this
    }

    override fun initialize(state: RobotState): List<RobotAction> {
        super.withTimeout(configuredTimeoutMs)
        super.initialize(state)
        if (state.drive.poseEstimator.estimatedPoseHeading.isFinite()) {
            initialHeading = wrapAngle(state.drive.poseEstimator.estimatedPoseHeading)
        }
        resetControlHistory()
        return emptyList()
    }

    internal fun desiredHeading(poseX: Double, poseY: Double): Double = when (headingMode) {
        RoutineHeadingMode.LINEAR -> targetHeading
        RoutineHeadingMode.CONSTANT -> initialHeading
        RoutineHeadingMode.TANGENTIAL ->
            if (hypot(target.x - poseX, target.y - poseY) > 1e-4) kotlin.math.atan2(target.y - poseY, target.x - poseX) else targetHeading
        RoutineHeadingMode.TANGENTIAL_REVERSE ->
            if (hypot(target.x - poseX, target.y - poseY) > 1e-4) wrapAngle(kotlin.math.atan2(target.y - poseY, target.x - poseX) + PI) else targetHeading
        RoutineHeadingMode.POINT_TOWARDS ->
            lookAtPoint?.takeIf { hypot(it.x - poseX, it.y - poseY) > 1e-6 }?.let { kotlin.math.atan2(it.y - poseY, it.x - poseX) } ?: targetHeading
    }

    private fun resetControlHistory() {
        settledSamples = 0
        lastSettledObservationMs = -1L
        lastObservedTimestampMs = -1L
        lastControllerTimestampMs = -1L
        previousXVelocity = 0.0
        previousYVelocity = 0.0
        previousAngularVelocity = 0.0
        xController.reset()
        yController.reset()
        headingController.reset()
    }

    override fun isCompleted(state: RobotState, elapsedMs: Long): Boolean {
        if (!usable(state, RobotClock.currentTimeMillis(), elapsedMs)) return false
        val pose = state.drive.poseEstimator
        if (pose.lastObservationTimestampMs == lastSettledObservationMs) return false
        lastSettledObservationMs = pose.lastObservationTimestampMs
        val positionTolerance = if (blendHandoff) POSITION_TOLERANCE_METERS * 2.5 else POSITION_TOLERANCE_METERS
        val positionReady = hypot(target.x - pose.estimatedPoseX, target.y - pose.estimatedPoseY) <= positionTolerance
        val desiredHead = desiredHeading(pose.estimatedPoseX, pose.estimatedPoseY)
        val headingReady = abs(wrapAngle(desiredHead - wrapAngle(pose.estimatedPoseHeading))) <= HEADING_TOLERANCE_RADIANS
        settledSamples = if (positionReady && headingReady) settledSamples + 1 else 0
        return settledSamples >= if (blendHandoff) 1 else REQUIRED_SETTLED_SAMPLES
    }

    override fun execute(state: RobotState, elapsedMs: Long): List<RobotAction> {
        super.execute(state, elapsedMs)
        val now = RobotClock.currentTimeMillis()
        if (!usable(state, now, elapsedMs)) return neutralAt(now)
        val pose = state.drive.poseEstimator
        val tunedScale = state.tuning.drive.pathVelocityScale.coerceIn(0.0, 1.0)
        val maximumLinear = GeneratedAresDrivebaseConfig.MAX_LINEAR_SPEED_METERS_PER_SECOND *
            preset.speedScale * tunedScale
        val maximumAngular = GeneratedAresDrivebaseConfig.MAX_ANGULAR_SPEED_RADIANS_PER_SECOND *
            preset.speedScale * tunedScale
        if (now == lastControllerTimestampMs) {
            return limitedCommand(previousXVelocity, previousYVelocity, previousAngularVelocity,
                maximumLinear, maximumAngular, now)
        }
        val dtSeconds = if (lastControllerTimestampMs < 0L) {
            NOMINAL_DT_SECONDS
        } else {
            ((now - lastControllerTimestampMs) / 1000.0).coerceAtMost(MAX_DT_SECONDS)
        }
        lastControllerTimestampMs = now
        val translationGains = state.tuning.drive.pathTranslationGains
        xController.p = translationGains.kP
        xController.i = translationGains.kI
        xController.d = translationGains.kD
        yController.p = translationGains.kP
        yController.i = translationGains.kI
        yController.d = translationGains.kD
        xController.setOutputLimits(-maximumLinear, maximumLinear)
        yController.setOutputLimits(-maximumLinear, maximumLinear)
        val rotationGains = state.tuning.drive.pathRotationGains
        headingController.p = rotationGains.kP
        headingController.i = rotationGains.kI
        headingController.d = rotationGains.kD
        headingController.setOutputLimits(-maximumAngular, maximumAngular)

        var requestedX = xController.calculate(pose.estimatedPoseX, target.x, dtSeconds)
        var requestedY = yController.calculate(pose.estimatedPoseY, target.y, dtSeconds)
        val desiredHead = desiredHeading(pose.estimatedPoseX, pose.estimatedPoseY)
        val requestedOmega = headingController.calculate(wrapAngle(pose.estimatedPoseHeading), desiredHead, dtSeconds)
        if (!xController.lastCalculationValid || !yController.lastCalculationValid || !headingController.lastCalculationValid) {
            TaskStateMachine.markFailed(this)
            return neutralAt(now)
        }
        val requestedMagnitude = hypot(requestedX, requestedY)
        if (requestedMagnitude > maximumLinear) {
            val scale = maximumLinear / requestedMagnitude
            requestedX *= scale
            requestedY *= scale
        }
        val accelerationLimit = state.tuning.drive.pathAccelerationLimit.coerceIn(0.05, 20.0)
        val translationDeltaLimit = accelerationLimit * dtSeconds
        val deltaX = requestedX - previousXVelocity
        val deltaY = requestedY - previousYVelocity
        val deltaMagnitude = hypot(deltaX, deltaY)
        val translationScale = if (deltaMagnitude > translationDeltaLimit && deltaMagnitude > 0.0) {
            translationDeltaLimit / deltaMagnitude
        } else 1.0
        val angularAccelerationLimit = accelerationLimit *
            (GeneratedAresDrivebaseConfig.MAX_ANGULAR_SPEED_RADIANS_PER_SECOND /
                GeneratedAresDrivebaseConfig.MAX_LINEAR_SPEED_METERS_PER_SECOND.coerceAtLeast(0.01))
        val angularDeltaLimit = angularAccelerationLimit * dtSeconds
        return limitedCommand(previousXVelocity + deltaX * translationScale,
            previousYVelocity + deltaY * translationScale,
            previousAngularVelocity + (requestedOmega - previousAngularVelocity).coerceIn(-angularDeltaLimit, angularDeltaLimit),
            maximumLinear, maximumAngular, now)
    }

    private fun limitedCommand(x: Double, y: Double, omega: Double, maximumLinear: Double, maximumAngular: Double,
        now: Long): List<RobotAction> {
        val magnitude = hypot(x, y)
        val scale = if (magnitude > maximumLinear) maximumLinear / magnitude else 1.0
        command.targetXVelocity = x * scale
        command.targetYVelocity = y * scale
        command.targetAngularVelocity = omega.coerceIn(-maximumAngular, maximumAngular)
        previousXVelocity = command.targetXVelocity
        previousYVelocity = command.targetYVelocity
        previousAngularVelocity = command.targetAngularVelocity
        command.timestampMs = now
        return commandResult
    }

    private fun usable(state: RobotState, now: Long, elapsedMs: Long): Boolean {
        if (TaskStateMachine.getStatus(this) != TaskStatus.RUNNING) return false
        val pose = state.drive.poseEstimator
        val observation = pose.lastObservationTimestampMs
        val tuning = state.tuning.drive
        val translation = tuning.pathTranslationGains
        val rotation = tuning.pathRotationGains
        if (elapsedMs < 0L || elapsedMs > configuredTimeoutMs ||
            !state.drive.measuredMotionValid || observation < 0L || now < observation ||
            now - observation > GeneratedAresDrivebaseConfig.STALE_FEEDBACK_TIMEOUT_MS ||
            observation < lastObservedTimestampMs || now < lastControllerTimestampMs ||
            !pose.estimatedPoseX.isFinite() || !pose.estimatedPoseY.isFinite() || !pose.estimatedPoseHeading.isFinite() ||
            !tuning.pathVelocityScale.isFinite() || !tuning.pathAccelerationLimit.isFinite() || tuning.pathAccelerationLimit <= 0.0 ||
            !translation.kP.isFinite() || !translation.kI.isFinite() || !translation.kD.isFinite() ||
            !rotation.kP.isFinite() || !rotation.kI.isFinite() || !rotation.kD.isFinite()) {
            TaskStateMachine.markFailed(this)
            return false
        }
        lastObservedTimestampMs = observation
        return true
    }

    private fun neutralAt(now: Long): List<RobotAction> {
        neutral.timestampMs = now
        return neutralResult
    }

    override fun pause(state: RobotState): List<RobotAction> {
        resetControlHistory()
        return neutralAt(RobotClock.currentTimeMillis())
    }

    override fun end(state: RobotState, interrupted: Boolean): List<RobotAction> {
        super.end(state, interrupted)
        return neutralAt(RobotClock.currentTimeMillis())
    }

    override fun releaseRuntimeState() {
        resetControlHistory()
        super.releaseRuntimeState()
    }

    companion object {
        const val POSITION_TOLERANCE_METERS = 0.05
        private val HEADING_TOLERANCE_RADIANS = Math.toRadians(2.0)
        private const val REQUIRED_SETTLED_SAMPLES = 3
        private const val MAX_DRIVE_DURATION_MS = 10_000L
        private const val NOMINAL_DT_SECONDS = 0.02
        private const val MAX_DT_SECONDS = 0.05
    }
}

/** Starts one generated action at translation progress; the accepted position tolerance is the endpoint. */
internal class StarterFrcDriveMarkerTask(
    private val target: Pose2d,
    private val progress: Double,
    private val action: Task,
) : Task {
    override val name: String = "FRC drive marker ${action.name} at ${(progress * 100.0).toInt()}%"
    override val requiredResources: Long = action.requiredResources
    private var executor = TaskExecutor()
    private var startDistance = 0.0
    private var triggered = false
    private var childReleased = false
    private var ended = false
    private var lastProgressObservationMs = -1L
    private var configuredTimeoutMs = -1L

    init {
        require(progress.isFinite() && progress in 0.0..1.0) { "Marker progress must be in [0, 1]" }
        require(target.x.isFinite() && target.y.isFinite() && target.heading.rawRadians.isFinite()) {
            "Marker target must be finite"
        }
    }

    override fun initialize(state: RobotState): List<RobotAction> {
        check(executor.size == 0) { "Cannot reinitialize a marker with an active action" }
        if (configuredTimeoutMs >= 0L) super.withTimeout(configuredTimeoutMs)
        super.initialize(state)
        executor.resume()
        triggered = false
        childReleased = false
        ended = false
        lastProgressObservationMs = -1L
        startDistance = remainingDistance(state)
        return emptyList()
    }

    override fun withTimeout(ms: Long): Task {
        super.withTimeout(ms)
        configuredTimeoutMs = ms
        return this
    }

    override fun isCompleted(state: RobotState, elapsedMs: Long): Boolean {
        propagateChildStatus()
        return !ended && TaskStateMachine.getStatus(this) == TaskStatus.RUNNING && triggered &&
            executor.size == 0 && TaskStateMachine.getStatus(action) == TaskStatus.COMPLETED
    }

    override fun execute(state: RobotState, elapsedMs: Long): List<RobotAction> {
        super.execute(state, elapsedMs)
        if (ended || TaskStateMachine.getStatus(this) != TaskStatus.RUNNING) {
            return if (executor.size > 0) executor.cancelAll(state) else emptyList()
        }
        if (!triggered) {
            val remaining = remainingDistance(state)
            if (TaskStateMachine.getStatus(this) != TaskStatus.RUNNING) return emptyList()
            val completed = if (remaining <= StarterFrcDriveToPoseTask.POSITION_TOLERANCE_METERS || startDistance <= 1e-9) {
                1.0
            } else (1.0 - remaining / startDistance).coerceIn(0.0, 1.0)
            if (completed >= progress) {
                executor.addTask(action)
                triggered = true
            }
        }
        if (!triggered) return emptyList()
        val actions = executor.update(state, RobotClock.currentTimeMillis())
        propagateChildStatus()
        return actions
    }

    private fun remainingDistance(state: RobotState): Double {
        val pose = state.drive.poseEstimator
        val now = RobotClock.currentTimeMillis()
        val observation = pose.lastObservationTimestampMs
        val remaining = hypot(target.x - pose.estimatedPoseX, target.y - pose.estimatedPoseY)
        if (!state.drive.measuredMotionValid || observation < 0L || observation > now ||
            now - observation > GeneratedAresDrivebaseConfig.STALE_FEEDBACK_TIMEOUT_MS ||
            observation < lastProgressObservationMs || !remaining.isFinite() || !pose.estimatedPoseHeading.isFinite()) {
            TaskStateMachine.markFailed(this)
        } else lastProgressObservationMs = observation
        return remaining
    }

    private fun propagateChildStatus() {
        if (!triggered || TaskStateMachine.getStatus(this) != TaskStatus.RUNNING) return
        when (TaskStateMachine.getStatus(action)) {
            TaskStatus.FAILED -> TaskStateMachine.markFailed(this)
            TaskStatus.CANCELLED -> TaskStateMachine.transitionTo(this, TaskStatus.CANCELLED)
            else -> Unit
        }
    }

    override fun pause(state: RobotState): List<RobotAction> {
        if (!triggered || executor.size == 0 || ended) return emptyList()
        try { return action.pause(state) } finally { executor.suspend() }
    }

    override fun resume(state: RobotState): List<RobotAction> {
        if (!triggered || executor.size == 0 || ended) return emptyList()
        executor.resume()
        return action.resume(state)
    }

    override fun end(state: RobotState, interrupted: Boolean): List<RobotAction> {
        if (ended) return emptyList()
        propagateChildStatus()
        ended = true
        if (!interrupted && (!triggered || executor.size > 0 || TaskStateMachine.getStatus(action) != TaskStatus.COMPLETED)) {
            TaskStateMachine.markFailed(this)
        }
        var cleanup: List<RobotAction> = emptyList()
        var failure: Throwable? = null
        try {
            if (executor.size > 0) {
                cleanup = executor.cancelAll(state)
            } else if (!triggered && !childReleased) {
                childReleased = true
                releaseStarterTaskMetadata(action)
            }
        } catch (error: Throwable) { failure = retainStarterFailure(failure, error) }
        try { super.end(state, interrupted) }
        catch (error: Throwable) { failure = retainStarterFailure(failure, error) }
        failure?.let { throw it }
        return cleanup
    }

    override fun releaseRuntimeState() {
        try {
            if (!childReleased && (!triggered || executor.size > 0)) {
                childReleased = true
                releaseStarterTaskMetadata(action, cancelled = triggered)
            }
        } finally {
            if (executor.size > 0) executor = TaskExecutor()
            startDistance = 0.0
            triggered = false
            childReleased = true
            ended = true
            lastProgressObservationMs = -1L
            super.releaseRuntimeState()
        }
    }
}
