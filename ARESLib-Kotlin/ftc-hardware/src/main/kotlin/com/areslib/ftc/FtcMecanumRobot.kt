package com.areslib.ftc

import com.areslib.action.RobotAction
import com.areslib.control.assist.SysIdManager
import com.areslib.control.drivetrain.VisionAlignController
import com.areslib.control.tuning.PIDFCoefficients
import com.areslib.control.tuning.SimpleFeedforwardCoeffs
import com.areslib.ftc.calibration.FtcMecanumCalibrationController
import com.areslib.ftc.core.retainFtcFailure
import com.areslib.ftc.drivetrain.MecanumFallbackOdometry
import com.areslib.ftc.drivetrain.MecanumHardwareIO
import com.areslib.ftc.drivetrain.MecanumKinematicsController
import com.areslib.ftc.drivetrain.MecanumTrajectoryFollower
import com.areslib.ftc.telemetry.LimelightProxyAutoStart
import com.areslib.math.geometry.Pose2d
import com.areslib.math.geometry.Vector3
import com.areslib.pathing.AutoBuilder
import com.areslib.reducer.rootReducer
import com.areslib.state.RobotState
import com.areslib.state.TuningState
import com.areslib.subsystem.DriveSubsystem
import com.areslib.subsystem.MecanumDriveFacade
import com.areslib.tuning.TuningManager
import com.qualcomm.robotcore.hardware.DcMotorSimple
import com.qualcomm.robotcore.hardware.HardwareMap
import org.firstinspires.ftc.robotcore.external.Telemetry

/** Reference frame applied to normal FTC TeleOp translation commands. */
enum class FtcTeleopDriveFrame {
    FIELD_RELATIVE,
    ROBOT_RELATIVE,
}

/**
 * Ready-to-use standard 4-wheel FTC Mecanum Robot facade in ARESLib-Kotlin.
 *
 * Extends [FtcBaseRobot] to provide out-of-the-box forward/inverse kinematics, Closed-Loop PIDF velocity motor control,
 * voltage-compensated feedforward drive scaling, path following, trajectory execution, and AprilTag alignment.
 *
 * ### Drivetrain Kinematics & Mechanics:
 * Wheel layout: Front-Left ($FL$), Front-Right ($FR$), Rear-Left ($RL$), Rear-Right ($RR$).
 * Given chassis velocity $\mathbf{v} = [v_x, v_y, \omega]^T$ ($m/s, m/s, rad/s$):
 * $$v_{FL} = v_x - v_y - \omega (L_x + L_y)$$
 * $$v_{FR} = v_x + v_y + \omega (L_x + L_y)$$
 * $$v_{RL} = v_x + v_y - \omega (L_x + L_y)$$
 * $$v_{RR} = v_x - v_y + \omega (L_x + L_y)$$
 * where track width $W = 2 L_y$ and wheel base $B = 2 L_x$ in meters ($m$).
 *
 * ### Physical Units:
 * - Position $(x, y)$: Meters ($m$)
 * - Heading $\theta$: Radians ($rad$), **CCW-positive** (0 rad = +X, $\pi/2$ rad = +Y)
 * - Linear Velocity: Meters per second ($m/s$)
 * - Angular Velocity: Radians per second ($rad/s$)
 * - Electrical: Volts ($V$), Amperes ($A$), Power Scaling $[0.0, 1.0]$
 * - Motor Encoders: Ticks per meter ($ticks/m$, default 2000.0 ticks/m)
 *
 * ### Zero-GC Compliance Guarantee:
 * All high-frequency update loops ([updateHardwareInputs], [updateSubsystems], [driveFieldCentric]) run with zero heap allocations.
 * Intermediate velocity buffers, wheel power arrays, and target poses are pre-allocated and updated in-place.
 *
 * @param hardwareMap Qualcomm FTC SDK hardware map reference.
 * @param flName Front Left motor hardware name. Defaults to `"fl"`.
 * @param frName Front Right motor hardware name. Defaults to `"fr"`.
 * @param rlName Rear Left motor hardware name. Defaults to `"rl"`.
 * @param rrName Rear Right motor hardware name. Defaults to `"rr"`.
 * @param flDirection Front Left motor direction.
 * @param frDirection Front Right motor direction.
 * @param rlDirection Rear Left motor direction.
 * @param rrDirection Rear Right motor direction.
 * @param pinpointName Hardware map name for GoBilda Pinpoint computer (or `null`).
 * @param limelightName Hardware map name for Limelight 3A camera (or `null`).
 * @param imuName Hardware map name for internal Control Hub IMU (default `"imu"`).
 * @param localTelemetry FTC telemetry channel for Driver Station / Dashboard logging.
 * @param trackWidthMeters Lateral distance between left and right wheel centers ($m$).
 * @param wheelBaseMeters Longitudinal distance between front and rear wheel centers ($m$).
 * @param maxWheelSpeedMetersPerSecond Canonical maximum wheel surface speed used for command normalization ($m/s$).
 * @param driveZeroPowerBehavior FTC motor neutral behavior applied to all four drive motors during construction.
 * @param limelightProxyEnabled Starts the bounded Control Hub camera proxy for this robot instance.
 * @param headingGains PIDF gain coefficients for heading stabilization controller.
 * @param headingDeadzoneDeg Angular deadzone for heading targeting ($deg$).
 * @param driveFeedforward Feedforward coefficients $(kS, kV, kA)$ for motor voltage feedforward calculations.
 * @param useClosedLoopVelocity Enables FTC SDK velocity closed-loop control mode on motor encoders.
 * @param driveSlewRateLimit Maximum allowable acceleration slew rate ($1/s$).
 * @param pathTranslationGains PIDF gains for path-following translation controllers.
 * @param pathRotationGains PIDF gains for path-following heading controllers.
 * @param odomQx EKF process noise for X pose estimation ($m^2$).
 * @param odomQy EKF process noise for Y pose estimation ($m^2$).
 * @param odomQtheta EKF process noise for heading pose estimation ($rad^2$).
 * @param pinpointXOffsetMm GoBilda Pinpoint mounting offset along robot X-axis ($mm$).
 * @param pinpointYOffsetMm GoBilda Pinpoint mounting offset along robot Y-axis ($mm$).
 * @param pinpointEncoderResolution Pinpoint encoder resolution ($ticks/mm$).
 * @param pinpointXDirection Direction configuration for X odometry pod encoder.
 * @param pinpointYDirection Direction configuration for Y odometry pod encoder.
 * @param pinpointIsCcwPositive Physical mounting polarity flag. Set `true` if mounting orientation outputs CCW+ heading natively.
 * @param motorGains Motor velocity closed-loop PIDF coefficients.
 * @param ticksPerMeter Drive wheel encoder resolution ($ticks/m$).
 * @param visionStdDevs AprilTag vision measurement standard deviations $(m, m, rad)$.
 * @param visionFilterConfig Outlier rejection threshold parameters for vision updates.
 * @param reducer Custom state reducer function (defaults to [rootReducer]).
 */
open class FtcMecanumRobot @kotlin.jvm.JvmOverloads constructor(
    hardwareMap: HardwareMap,
    flName: String = "fl",
    frName: String = "fr",
    rlName: String = "rl",
    rrName: String = "rr",
    flDirection: DcMotorSimple.Direction = DcMotorSimple.Direction.REVERSE,
    frDirection: DcMotorSimple.Direction = DcMotorSimple.Direction.FORWARD,
    rlDirection: DcMotorSimple.Direction = DcMotorSimple.Direction.REVERSE,
    rrDirection: DcMotorSimple.Direction = DcMotorSimple.Direction.FORWARD,
    pinpointName: String? = null,
    limelightName: String? = null,
    imuName: String? = "imu",
    localTelemetry: Telemetry? = null,

    // Drivetrain Tunable Constants
    val trackWidthMeters: Double = 0.45,
    val wheelBaseMeters: Double = 0.45,
    val headingGains: PIDFCoefficients = PIDFCoefficients(2.2, 0.0, 0.12),
    val headingDeadzoneDeg: Double = 0.75,
    val driveFeedforward: SimpleFeedforwardCoeffs = SimpleFeedforwardCoeffs(0.05, 0.638, 0.02),
    val useClosedLoopVelocity: Boolean = false,
    val driveSlewRateLimit: Double? = null,
    val pathTranslationGains: PIDFCoefficients = PIDFCoefficients(2.0, 0.0, 0.2),
    val pathRotationGains: PIDFCoefficients = PIDFCoefficients(2.5, 0.0, 0.2),

    // EKF Process Noise Constants
    odomQx: Double = 0.01,
    odomQy: Double = 0.01,
    odomQtheta: Double = 0.01,

    // Pinpoint physical parameters
    pinpointXOffsetMm: Double = 0.0,
    pinpointYOffsetMm: Double = 0.0,
    pinpointEncoderResolution: Double? = null,
    pinpointXDirection: com.qualcomm.hardware.gobilda.GoBildaPinpointDriver.EncoderDirection = com.qualcomm.hardware.gobilda.GoBildaPinpointDriver.EncoderDirection.FORWARD,
    pinpointYDirection: com.qualcomm.hardware.gobilda.GoBildaPinpointDriver.EncoderDirection = com.qualcomm.hardware.gobilda.GoBildaPinpointDriver.EncoderDirection.FORWARD,
    pinpointIsCcwPositive: Boolean = true,

    // Motor Tunable Constants
    val motorGains: PIDFCoefficients? = PIDFCoefficients(0.4, 0.1, 0.01, 0.0),
    val ticksPerMeter: Double = 2000.0,

    // Vision Filtering Constants
    visionStdDevs: Vector3 = Vector3(0.35, 0.35, 0.80),
    visionFilterConfig: com.areslib.hardware.vision.VisionFilterConfig = com.areslib.hardware.vision.VisionFilterConfig.ftcDefaults(),
    initialTuningState: com.areslib.state.TuningState = com.areslib.state.TuningState(),
    reducer: (RobotState, RobotAction) -> RobotState = ::rootReducer,
    val maxWheelSpeedMetersPerSecond: Double = 3.5,
    val driveZeroPowerBehavior: com.qualcomm.robotcore.hardware.DcMotor.ZeroPowerBehavior =
        com.qualcomm.robotcore.hardware.DcMotor.ZeroPowerBehavior.BRAKE,
    private val limelightProxyEnabled: Boolean = false,
) : FtcBaseRobot(
    hardwareMap = hardwareMap,
    pinpointName = pinpointName,
    limelightName = limelightName,
    imuName = imuName,
    localTelemetry = localTelemetry,
    odomQx = odomQx,
    odomQy = odomQy,
    odomQtheta = odomQtheta,
    pinpointXOffsetMm = pinpointXOffsetMm,
    pinpointYOffsetMm = pinpointYOffsetMm,
    pinpointEncoderResolution = pinpointEncoderResolution,
    pinpointXDirection = pinpointXDirection,
    pinpointYDirection = pinpointYDirection,
    pinpointIsCcwPositive = pinpointIsCcwPositive,
    visionStdDevs = visionStdDevs,
    visionFilterConfig = visionFilterConfig,
    initialTuningState = initialTuningState,
    reducer = reducer
) {

    /**
     * Reference frame used by the season TeleOp input boundary.
     *
     * Physical FTC operation defaults to field-relative. The desktop simulator updates this
     * value from its leased atomic drive frame before invoking the OpMode, so the displayed mode
     * and the command actually dispatched to Redux cannot diverge.
     */
    @Volatile
    var teleopDriveFrame: FtcTeleopDriveFrame = FtcTeleopDriveFrame.FIELD_RELATIVE

    /** Subsystem state holder for drive states. */
    val drive = DriveSubsystem(store)

    /** Subsystem facade managing closed-loop field-centric mecanum drive controls. */
    val mecanumDrive = MecanumDriveFacade(store, headingGains, headingDeadzoneDeg)

    private val visionAlignController = VisionAlignController()
    private var tuningClosed = false
    /** Owned tuning transport. Replace only with updates stopped; replacement drains the old writer. */
    var tuningManager: TuningManager? = null
        @Synchronized set(value) {
            check(!tuningClosed) { "Robot tuning is closed" }
            if (field === value) return
            field?.close()
            field = value
        }

    init {
        com.areslib.telemetry.RobotStatusTracker.ftcLimelightProxyConfigured = limelightProxyEnabled
        if (isAndroid && limelightProxyEnabled) LimelightProxyAutoStart.start()
    }

    /** Low-level IO cluster managing physical drive motors ($FL, FR, RL, RR$). */
    val mecanumIO = MecanumHardwareIO(
        hardwareMap = hardwareMap,
        hardwareRegistry = hardwareRegistry,
        flName = flName, frName = frName, rlName = rlName, rrName = rrName,
        maxWheelSpeedMetersPerSecond = maxWheelSpeedMetersPerSecond,
        flDirection = flDirection, frDirection = frDirection, rlDirection = rlDirection, rrDirection = rrDirection,
        zeroPowerBehavior = driveZeroPowerBehavior,
        initialKs = driveFeedforward.kS,
        useClosedLoopVelocity = useClosedLoopVelocity,
        ticksPerMeter = ticksPerMeter,
        initialSlewRateLimit = driveSlewRateLimit,
        motorKp = motorGains?.kP, motorKi = motorGains?.kI, motorKd = motorGains?.kD, motorKf = motorGains?.kF
    )

    private var lastTuning: TuningState? = null
    private val calibrationController = FtcMecanumCalibrationController()
    private val fallbackOdometry = MecanumFallbackOdometry()
    private var wheelFallbackHeadingRadians: Double = 0.0
    private var lastFallbackFlTicks: Double = 0.0
    private var lastFallbackFrTicks: Double = 0.0
    private var lastFallbackRlTicks: Double = 0.0
    private var lastFallbackRrTicks: Double = 0.0
    private var lastFallbackHeadingTimestampMs: Long = 0L
    private var hasWheelFallbackHeadingBaseline: Boolean = false

    // Delegated Controllers
    private val kinematicsController = MecanumKinematicsController(mecanumIO, drive, mecanumDrive, calibrationController)
    private val trajectoryFollower = MecanumTrajectoryFollower(drive)

    /** Accessor to System Identification (SysId) empirical gain characterization suite. */
    val sysIdManager: SysIdManager get() = calibrationController.sysIdManager

    /** Optional custom velocity supplier function for SysId calibration runs. */
    var customSysIdVelocityProvider: (() -> Double)?
        get() = calibrationController.customSysIdVelocityProvider
        set(value) { calibrationController.customSysIdVelocityProvider = value }

    /** Season flywheel used by the shared SysId mechanism adapter. */
    var sysIdFlywheelIO: com.areslib.hardware.actuator.FlywheelIO?
        get() = calibrationController.flywheelIO
        set(value) { calibrationController.flywheelIO = value }

    /** True only for a calibration-specific OpMode that opted in locally. */
    val isCalibrationModeEnabled: Boolean get() = calibrationController.modeEnabled

    /** True after the enabled OpMode receives a fresh neutral dashboard handshake. */
    val isCalibrationModeArmed: Boolean get() = calibrationController.networkArmed

    /** True only while a fresh FTC calibration STOP lease owns and holds neutral outputs. */
    val isCalibrationNeutralOutputHoldActive: Boolean get() = calibrationController.neutralOutputHoldActive

    /** True when drivetrain writes are blocked pending explicit neutral recovery. */
    val isDriveOutputFaultLatched: Boolean get() = mecanumIO.outputFaultLatched

    /**
     * Enables calibration control for this OpMode. A fresh `SysId/EnableToken` with a `STOP`
     * command is still required before any calibration command can own hardware outputs.
     */
    fun enableCalibrationMode() {
        calibrationController.enableMode(telemetryManager, mecanumIO)
    }

    /** Immediately disarms calibration and neutrals drivetrain/flywheel characterization output. */
    fun disableCalibrationMode() {
        calibrationController.disableMode(telemetryManager, mecanumIO)
    }

    /**
     * Clears a drivetrain output fault only while normal Redux drive intent is neutral and calibration
     * does not own the motors. All four physical motors must accept neutral in the same attempt.
     */
    fun recoverDriveOutputWithNeutral(): Boolean {
        val driveState = store.state.drive
        val commandIsNeutral = kotlin.math.abs(driveState.xVelocityMetersPerSecond) <= DRIVE_RECOVERY_EPSILON &&
            kotlin.math.abs(driveState.yVelocityMetersPerSecond) <= DRIVE_RECOVERY_EPSILON &&
            kotlin.math.abs(driveState.angularVelocityRadiansPerSecond) <= DRIVE_RECOVERY_EPSILON
        if (!commandIsNeutral || isCalibrationModeEnabled) {
            mecanumIO.safe()
            return false
        }
        return mecanumIO.recoverWithNeutral()
    }

    /** Autonomous trajectory builder providing high-level motion path generation. */
    val autoBuilder: AutoBuilder get() = trajectoryFollower.autoBuilder

    /** Shared follower used by native ARES auto compilation and online pathfinding. */
    val pathFollower get() = trajectoryFollower.pathfindFollower
    private val driveTelemetry = FtcMecanumTelemetry()

    init {
        val maxSpeed = mecanumIO.maxWheelSpeedMetersPerSecond
        val maxAngularSpeed = maxSpeed / kinematicsController.kinematics.k
        drive.maxSpeedMps = maxSpeed
        drive.maxAngularSpeedRadiansPerSecond = maxAngularSpeed
        mecanumDrive.maxSpeedMps = maxSpeed
        mecanumDrive.maxAngularSpeedRps = maxAngularSpeed
    }

    /**
     * Refreshes all physical hardware inputs and runs live tuning updates.
     */
    override fun updateHardwareInputs() {
        hardwareRegistry.refreshAll()
        calibrationController.updateHardwareInputs(
            store = store,
            telemetryManager = telemetryManager,
            mecanumIO = mecanumIO,
            pinpointIO = pinpointIO,
            onResetTuning = { lastTuning = null }
        )
        // Process STOP/token/lease state first. A disabled-only tuning request must never use an
        // arm state that expired or changed earlier in this same robot frame.
        if (isLiveTuningEnabled) {
            tuningManager?.update()
        }
    }

    /**
     * Executes drivetrain subsystem updates, applying kinematic inverse solvers and voltage feedforward outputs.
     *
     * @param dtSeconds Delta time step in seconds ($s$).
     * @param batteryVoltage Measured battery voltage ($V$).
     * @param powerScale Brownout protection power scaling coefficient $[0.0, 1.0]$.
     */
    override fun updateSubsystems(dtSeconds: Double, batteryVoltage: Double, powerScale: Double) {
        val currentTuning = store.state.tuning
        if (currentTuning !== lastTuning) {
            // A rejected attempt must allow reapplying the exact prior snapshot on rollback.
            lastTuning = null
            kinematicsController.updateTuning(currentTuning)
            trajectoryFollower.updateTuning(currentTuning)

            visionTracker.setStdDevs(
                currentTuning.vision.stdDevsX,
                currentTuning.vision.stdDevsY,
                currentTuning.vision.stdDevsHeading
            )
            com.areslib.math.estimation.PoseEstimator.qX = currentTuning.localization.ekfNoise.qX
            com.areslib.math.estimation.PoseEstimator.qY = currentTuning.localization.ekfNoise.qY
            com.areslib.math.estimation.PoseEstimator.qTheta = currentTuning.localization.ekfNoise.qTheta

            pinpointIO?.let {
                val pinpoint = currentTuning.localization.ftcPinpoint
                if (pinpoint.xOffsetMm != 0.0 || pinpoint.yOffsetMm != 0.0) {
                    it.setOffsets(pinpoint.xOffsetMm, pinpoint.yOffsetMm)
                }
                if (pinpoint.encoderResolution != 0.0) {
                    it.setEncoderResolution(pinpoint.encoderResolution)
                }
            }
            lastTuning = currentTuning
        }

        kinematicsController.updateSubsystems(store, batteryVoltage, dtSeconds, telemetryManager) { lastTuning = null }
    }

    /**
     * Emits motor voltage, encoder velocities, current draw ($A$), and diagnostic parameters to Driver Station & NT4.
     *
     * @param timestamp System clock timestamp in milliseconds ($ms$).
     */
    override fun publishRobotTelemetry(timestamp: Long) {
        driveTelemetry.publish(timestamp, telemetryManager, powerManager, mecanumIO)

        calibrationController.publishRobotTelemetry(
            timestamp, store, telemetryManager, mecanumIO, visionTracker, ticksPerMeter, 2000.0
        )
    }

    /**
     * Safely halts all drivetrain motors and resets output states.
     */
    override fun safeHardware() {
        var firstFailure: Throwable? = null
        try { calibrationController.disableMode(telemetryManager, mecanumIO) }
        catch (failure: Throwable) { firstFailure = retainFtcFailure(firstFailure, failure) }
        // disableMode owns drivetrain/calibration neutralization; the registry owns all other
        // registered devices. stopAll delegates to this same traversal, so call it only once.
        try { stopAll() }
        catch (failure: Throwable) { firstFailure = retainFtcFailure(firstFailure, failure) }
        firstFailure?.let { throw it }
    }

    /**
     * Drives the robot field-centrically with joystick normalized inputs.
     *
     * @param x Forward translation input $[-1.0, 1.0]$.
     * @param y Strafe translation input $[-1.0, 1.0]$.
     * @param rotation Angular rotation input $[-1.0, 1.0]$.
     */
    fun drive(x: Double, y: Double, rotation: Double) = driveFieldCentric(x, y, rotation)

    /**
     * Dispatches a field-centric driver command into the Redux store.
     *
     * @param x Field X forward velocity intent $[-1.0, 1.0]$.
     * @param y Field Y leftward velocity intent $[-1.0, 1.0]$.
     * @param rotation Angular CCW rotation velocity intent $[-1.0, 1.0]$.
     */
    fun driveFieldCentric(x: Double, y: Double, rotation: Double) {
        mecanumDrive.driveFieldRelativeNormalized(x, y, rotation)
    }

    /**
     * Dispatches a robot-centric driver command into the Redux store.
     *
     * @param x Robot forward velocity intent $[-1.0, 1.0]$.
     * @param y Robot strafe left velocity intent $[-1.0, 1.0]$.
     * @param rotation Angular CCW rotation velocity intent $[-1.0, 1.0]$.
     */
    fun driveRobotCentric(x: Double, y: Double, rotation: Double) {
        mecanumDrive.driveRobotRelativeNormalized(x, y, rotation)
    }

    /**
     * Locks drivetrain heading and position relative to an active Limelight AprilTag target ID.
     *
     * @param tagId AprilTag identification integer.
     */
    fun alignToTag(tagId: Int) {
        visionAlignController.calculate(store.state, tagId, true)?.let { store.dispatch(it) }
    }

    /**
     * Commands the path follower to navigate directly to a specified field coordinate target pose.
     *
     * @param targetPose Target destination pose $(x, y, \theta)$ ($m, m, rad$).
     * @param isRequested Enables or disables target tracking task.
     * @param mirrorForAlliance Applies the active season field's symmetry for the alliance opposite the Red-authored target.
     */
    @kotlin.jvm.JvmOverloads
    fun driveToPose(targetPose: Pose2d, isRequested: Boolean, mirrorForAlliance: Boolean = true) {
        trajectoryFollower.driveToPose(store, mecanumIO, targetPose, isRequested, mirrorForAlliance)
    }

    /**
     * Commands the robot to navigate to a named waypoint loaded from autonomous configuration.
     *
     * @param name Named waypoint identifier string.
     * @param isRequested Enables or disables waypoint tracking task.
     * @param mirrorForAlliance Applies the active season field's symmetry for the alliance opposite the Red-authored waypoint.
     */
    @kotlin.jvm.JvmOverloads
    fun driveToWaypoint(name: String, isRequested: Boolean, mirrorForAlliance: Boolean = true) {
        trajectoryFollower.driveToWaypoint(store, mecanumIO, telemetryManager, name, isRequested, mirrorForAlliance)
    }

    /** Stops all hardware devices registered in [com.areslib.hardware.HardwareRegistry]. */
    fun stopAll() = hardwareRegistry.safeAll()
    
    /**
     * Computes dead-reckoning fallback odometry when Pinpoint hardware is offline.
     *
     * @param timestampMs System clock timestamp in milliseconds ($ms$).
     * @return Formatted pose update structure derived from wheel encoder ticks.
     */
    override fun getFallbackPoseUpdate(timestampMs: Long): RobotAction.PoseUpdate {
        if (!allFallbackEncodersFinite()) {
            // A slow Pinpoint I2C timeout (>100 ms) can age out the frame's motor encoder samples
            // before fallback runs; re-reading once prevents spurious NaN rejections mid-match.
            mecanumIO.refresh()
        }
        val flPos = mecanumIO.flIO.position
        val frPos = mecanumIO.frIO.position
        val rlPos = mecanumIO.rlIO.position
        val rrPos = mecanumIO.rrIO.position
        val hasValidImu = cachedImuInputs.timestampMs > 0L
        if (!flPos.isFinite() || !frPos.isFinite() || !rlPos.isFinite() || !rrPos.isFinite() ||
            (hasValidImu && !cachedImuInputs.headingRadians.isFinite())
        ) {
            val pose = store.state.drive.poseEstimator.estimatedPose
            return RobotAction.PoseUpdate(
                xMeters = pose.x,
                yMeters = pose.y,
                headingRadians = pose.heading.radians,
                timestampMs = timestampMs,
                motionMeasurementsValid = false,
            )
        }
        val configuredTpm = store.state.tuning.drive.ftc.ticksPerMeter
        val effectiveTpm = if (configuredTpm.isFinite() && configuredTpm > 0.0) configuredTpm else ticksPerMeter
        val rawHeading: Double
        val angularVelocity: Double
        if (hasValidImu) {
            rawHeading = cachedImuInputs.headingRadians
            angularVelocity = cachedImuInputs.yawVelocityRadPerSec
        } else {
            if (hasWheelFallbackHeadingBaseline && timestampMs > lastFallbackHeadingTimestampMs) {
                val effectiveRadius = (trackWidthMeters + wheelBaseMeters) * 0.5
                if (effectiveTpm.isFinite() && effectiveTpm > 0.0 && effectiveRadius.isFinite() && effectiveRadius > 1e-6) {
                    val dFl = (flPos - lastFallbackFlTicks) / effectiveTpm
                    val dFr = (frPos - lastFallbackFrTicks) / effectiveTpm
                    val dRl = (rlPos - lastFallbackRlTicks) / effectiveTpm
                    val dRr = (rrPos - lastFallbackRrTicks) / effectiveTpm
                    val deltaTheta = (-dFl + dFr - dRl + dRr) / (4.0 * effectiveRadius)
                    val dtSeconds = (timestampMs - lastFallbackHeadingTimestampMs) / 1000.0
                    if (deltaTheta.isFinite()) {
                        wheelFallbackHeadingRadians = com.areslib.math.wrapAngle(wheelFallbackHeadingRadians + deltaTheta)
                        cachedImuInputs.headingRadians = wheelFallbackHeadingRadians
                        cachedImuInputs.yawVelocityRadPerSec = if (dtSeconds > 0.0) deltaTheta / dtSeconds else 0.0
                    }
                }
            } else {
                cachedImuInputs.headingRadians = wheelFallbackHeadingRadians
                cachedImuInputs.yawVelocityRadPerSec = 0.0
            }
            lastFallbackFlTicks = flPos
            lastFallbackFrTicks = frPos
            lastFallbackRlTicks = rlPos
            lastFallbackRrTicks = rrPos
            lastFallbackHeadingTimestampMs = timestampMs
            hasWheelFallbackHeadingBaseline = true
            rawHeading = wheelFallbackHeadingRadians
            angularVelocity = cachedImuInputs.yawVelocityRadPerSec
        }
        return fallbackOdometry.getFallbackPoseUpdate(
            timestampMs, flPos, frPos, rlPos, rrPos,
            configuredTpm, ticksPerMeter,
            rawHeading,
            angularVelocity
        )
    }

    private fun allFallbackEncodersFinite(): Boolean =
        mecanumIO.flIO.position.isFinite() &&
            mecanumIO.frIO.position.isFinite() &&
            mecanumIO.rlIO.position.isFinite() &&
            mecanumIO.rrIO.position.isFinite()

    override fun prepareFallbackOdometry(pose: Pose2d, rawImuHeadingRadians: Double) {
        if (cachedImuInputs.timestampMs <= 0L) {
            wheelFallbackHeadingRadians = pose.heading.radians
            hasWheelFallbackHeadingBaseline = false
            cachedImuInputs.headingRadians = wheelFallbackHeadingRadians
            cachedImuInputs.yawVelocityRadPerSec = 0.0
            fallbackOdometry.reset(pose, wheelFallbackHeadingRadians)
        } else {
            fallbackOdometry.reset(pose, rawImuHeadingRadians)
        }
    }

    /**
     * Shuts down subsystem threads, disables motor hardware, and clears proxy servers.
     */
    @Synchronized
    override fun close() {
        if (tuningClosed) return
        tuningClosed = true
        var firstFailure: Throwable? = null
        fun attempt(action: () -> Unit) {
            try { action() } catch (failure: Throwable) {
                firstFailure = retainFtcFailure(firstFailure, failure)
            }
        }
        // Neutralize and release hardware before waiting on any filesystem operation.
        attempt { super.close() }
        attempt { tuningManager?.close() }
        attempt { if (isAndroid && limelightProxyEnabled) LimelightProxyAutoStart.stop() }
        firstFailure?.let { throw it }
    }

    private companion object {
        const val DRIVE_RECOVERY_EPSILON: Double = 1e-6
    }
}
