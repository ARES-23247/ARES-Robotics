// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.auto

import com.areslib.action.RobotAction
import com.areslib.control.turret.AxonTurretServoController
import com.areslib.pathing.CommandKey
import com.areslib.pathing.NamedCommandDescriptor
import com.areslib.pathing.NamedCommands
import com.areslib.sequencer.Task
import com.areslib.sequencer.TaskResources
import com.areslib.state.RobotState
import com.areslib.util.RobotClock
import org.firstinspires.ftc.teamcode.shooter.BiobuzzFlywheelController
import org.firstinspires.ftc.teamcode.subsystems.biobuzz_intake.BiobuzzIntakeSubsystem
import org.firstinspires.ftc.teamcode.subsystems.biobuzz_shooter.BiobuzzShooterSubsystem
import org.firstinspires.ftc.teamcode.vision.BiobuzzAutoAimController

/**
 * Reusable BIOBUZZ autonomous tasks for intake sweeps and two-stage (Pinpoint odometry + Limelight
 * camera fine-tune) Hive and Flower shooting.
 *
 * Supports both positional-servo Axon turret aiming ([turret] != null, chassis untouched) and
 * fixed-chassis aiming ([turret] == null). Every task neutralizes mechanism outputs on `pause()`
 * and `end()` to uphold ARES fail-closed safety invariants.
 */
object BiobuzzAutoCapabilities {
    val INTAKE_START = NamedCommandDescriptor(
        key = CommandKey("biobuzz.intake.start"),
        displayName = "Start BIOBUZZ intake",
        description = "Runs the BIOBUZZ intake at collecting voltage (12 V) until stopped or interrupted.",
        category = "BIOBUZZ Intake",
        requiredResources = TaskResources.INTAKE,
    )

    val INTAKE_STOP = NamedCommandDescriptor(
        key = CommandKey("biobuzz.intake.stop"),
        displayName = "Stop BIOBUZZ intake",
        description = "Neutralizes the BIOBUZZ intake motor to 0 V.",
        category = "BIOBUZZ Intake",
        requiredResources = TaskResources.INTAKE,
    )

    const val SHOOTER_RESOURCES: Long = TaskResources.FLYWHEEL or TaskResources.FEEDER

    val SHOOT_HIVE = NamedCommandDescriptor(
        key = CommandKey("biobuzz.shoot.hive"),
        displayName = "Aim and shoot Hive",
        description = "Aims via odometry field-half + Limelight fine-tune, spins flywheel, gates feeder until ready, and neutralizes safely.",
        category = "BIOBUZZ Shooter",
        requiredResources = SHOOTER_RESOURCES,
    )

    val SHOOT_FLOWER = NamedCommandDescriptor(
        key = CommandKey("biobuzz.shoot.flower"),
        displayName = "Aim and shoot nearest Flower",
        description = "Aims at the nearest BIOBUZZ Flower, spins flywheel to flower voltage, feeds when ready, and neutralizes safely.",
        category = "BIOBUZZ Shooter",
        requiredResources = SHOOTER_RESOURCES,
    )

    val SHOOTER_STOP = NamedCommandDescriptor(
        key = CommandKey("biobuzz.shooter.stop"),
        displayName = "Stop BIOBUZZ shooter",
        description = "Neutralizes flywheel and transfer motors to 0 V.",
        category = "BIOBUZZ Shooter",
        requiredResources = SHOOTER_RESOURCES,
    )

    /**
     * Registers all BIOBUZZ autonomous actions in [NamedCommands] so generated `.aresroutine`
     * documents resolve them automatically at runtime.
     */
    @JvmStatic
    @JvmOverloads
    fun registerAll(
        autoAim: BiobuzzAutoAimController,
        turret: AxonTurretServoController? = null,
        turretServoSetter: ((Double) -> Unit)? = null,
        flywheelController: BiobuzzFlywheelController? = null,
        batteryVoltageProvider: (() -> Double)? = null,
        intakeVoltage: Double = DEFAULT_INTAKE_VOLTAGE,
        hiveMaxDurationMs: Long = DEFAULT_SHOOT_MAX_DURATION_MS,
        hiveFeedDurationMs: Long = DEFAULT_FEED_DURATION_MS,
    ) {
        NamedCommands.register(INTAKE_START) {
            BiobuzzSetIntakeVoltageTask(INTAKE_START.displayName, intakeVoltage)
        }
        NamedCommands.register(INTAKE_STOP) {
            BiobuzzSetIntakeVoltageTask(INTAKE_STOP.displayName, 0.0)
        }
        NamedCommands.register(SHOOT_HIVE) {
            BiobuzzAimAndShootTask(
                name = SHOOT_HIVE.displayName,
                autoAim = autoAim,
                targetFlower = false,
                turret = turret,
                turretServoSetter = turretServoSetter,
                flywheelController = flywheelController,
                batteryVoltageProvider = batteryVoltageProvider,
                maxDurationMs = hiveMaxDurationMs,
                feedDurationMs = hiveFeedDurationMs,
            )
        }
        NamedCommands.register(SHOOT_FLOWER) {
            BiobuzzAimAndShootTask(
                name = SHOOT_FLOWER.displayName,
                autoAim = autoAim,
                targetFlower = true,
                turret = turret,
                turretServoSetter = turretServoSetter,
                flywheelController = flywheelController,
                batteryVoltageProvider = batteryVoltageProvider,
                maxDurationMs = hiveMaxDurationMs,
                feedDurationMs = hiveFeedDurationMs,
            )
        }
        NamedCommands.register(SHOOTER_STOP) {
            BiobuzzStopShooterTask()
        }
    }

    const val DEFAULT_INTAKE_VOLTAGE: Double = 12.0
    const val DEFAULT_FEED_VOLTAGE: Double = 12.0
    const val DEFAULT_SHOOT_MAX_DURATION_MS: Long = 2_200L
    const val DEFAULT_FEED_DURATION_MS: Long = 800L
}

/**
 * Sets the BIOBUZZ intake voltage immediately (for use as a sequential action or `duringActionKeys`).
 * Neutralizes the intake to `0 V` when interrupted (such as when a `during` drive finishes).
 */
class BiobuzzSetIntakeVoltageTask(
    override val name: String,
    private val targetVoltage: Double,
) : Task {
    override val requiredResources: Long = TaskResources.INTAKE
    private var applied = false

    override fun initialize(state: RobotState): List<RobotAction> {
        super.initialize(state)
        applied = true
        val current = BiobuzzIntakeSubsystem.state(state)
        return listOf(
            RobotAction.UpdateNamedSubsystemState(
                BiobuzzIntakeSubsystem.ID,
                current.copy(intakeVoltage = targetVoltage.coerceIn(0.0, 12.0)),
            )
        )
    }

    override fun isCompleted(state: RobotState, elapsedMs: Long): Boolean = applied

    override fun pause(state: RobotState): List<RobotAction> = stopIntake(state)

    override fun end(state: RobotState, interrupted: Boolean): List<RobotAction> {
        super.end(state, interrupted)
        return if (interrupted && targetVoltage > 0.0) stopIntake(state) else emptyList()
    }

    override fun releaseRuntimeState() {
        applied = false
        super.releaseRuntimeState()
    }

    private fun stopIntake(state: RobotState): List<RobotAction> {
        val current = BiobuzzIntakeSubsystem.state(state)
        return listOf(
            RobotAction.UpdateNamedSubsystemState(
                BiobuzzIntakeSubsystem.ID,
                current.copy(intakeVoltage = 0.0),
            )
        )
    }
}

/** Immediately neutralizes the BIOBUZZ shooter flywheel and transfer motors to `0 V`. */
class BiobuzzStopShooterTask : Task {
    override val name: String = BiobuzzAutoCapabilities.SHOOTER_STOP.displayName
    override val requiredResources: Long = BiobuzzAutoCapabilities.SHOOTER_RESOURCES
    private var done = false

    override fun initialize(state: RobotState): List<RobotAction> {
        super.initialize(state)
        done = true
        val current = BiobuzzShooterSubsystem.state(state)
        return listOf(
            RobotAction.UpdateNamedSubsystemState(
                BiobuzzShooterSubsystem.ID,
                current.copy(flywheelVoltage = 0.0, flywheel2Voltage = 0.0, transferVoltage = 0.0),
            )
        )
    }

    override fun isCompleted(state: RobotState, elapsedMs: Long): Boolean = done

    override fun releaseRuntimeState() {
        done = false
        super.releaseRuntimeState()
    }
}

/**
 * Timed, interlock-gated Hive or Flower shooting task.
 *
 * - **Axon turret mode (`turret != null`):** Commands the positional servo directly without
 *   touching chassis rotation, and unlocks the feeder only once `turretCommand.isAtPosition` (from
 *   the Axon analog wire) and flywheel speed are both satisfied.
 * - **Fixed-chassis mode (`turret == null`):** Rotates the chassis toward the ballistic heading
 *   and unlocks the feeder once flywheel speed and heading tolerance are satisfied.
 *
 * Always neutralizes flywheel and transfer voltages to `0 V` on completion, timeout, pause, or
 * interruption.
 */
class BiobuzzAimAndShootTask @JvmOverloads constructor(
    override val name: String,
    private val autoAim: BiobuzzAutoAimController,
    private val targetFlower: Boolean = false,
    private val turret: AxonTurretServoController? = null,
    private val turretServoSetter: ((Double) -> Unit)? = null,
    private val preferRedAlliance: Boolean? = null,
    private val flywheelController: BiobuzzFlywheelController? = null,
    private val batteryVoltageProvider: (() -> Double)? = null,
    private val feedVoltage: Double = BiobuzzAutoCapabilities.DEFAULT_FEED_VOLTAGE,
    private val maxDurationMs: Long = BiobuzzAutoCapabilities.DEFAULT_SHOOT_MAX_DURATION_MS,
    private val feedDurationMs: Long = BiobuzzAutoCapabilities.DEFAULT_FEED_DURATION_MS,
) : Task {
    override val requiredResources: Long =
        if (turret != null) BiobuzzAutoCapabilities.SHOOTER_RESOURCES
        else (BiobuzzAutoCapabilities.SHOOTER_RESOURCES or TaskResources.DRIVE)

    private var feedingStartedAtElapsedMs: Long = Long.MIN_VALUE
    private var completed: Boolean = false

    override fun initialize(state: RobotState): List<RobotAction> {
        super.initialize(state)
        feedingStartedAtElapsedMs = Long.MIN_VALUE
        completed = false
        return emptyList()
    }

    override fun execute(state: RobotState, elapsedMs: Long): List<RobotAction> {
        super.execute(state, elapsedMs)
        if (elapsedMs >= maxDurationMs) {
            completed = true
            return neutralizeActions(state)
        }

        val nowMs = RobotClock.currentTimeMillis()
        val currentShooter = BiobuzzShooterSubsystem.state(state)
        val actions = ArrayList<RobotAction>(2)

        val batteryV = batteryVoltageProvider?.invoke() ?: BiobuzzFlywheelController.NOMINAL_BATTERY_VOLTAGE
        val gatedFeeder: Double
        val targetFlywheel1V: Double
        val targetFlywheel2V: Double
        if (turret != null) {
            val cmd = if (targetFlower) {
                autoAim.solveTurretFlowerShot(state, turret, nowMs)
            } else {
                autoAim.solveTurretHiveShot(state, turret, nowMs, preferRedAlliance = preferRedAlliance)
            }
            val sol = autoAim.solver.reusableSolution
            if (!sol.isValid) {
                return neutralizeActions(state)
            }
            turretServoSetter?.invoke(cmd.servoPosition)
            val fw = flywheelController?.computeDualForShot(
                solution = sol,
                targetFlower = targetFlower,
                primaryMeasuredTicksPerSec = currentShooter.flywheelVelocity,
                secondaryMeasuredTicksPerSec = currentShooter.flywheel2Velocity,
                primaryAppliedVoltage = currentShooter.flywheelVoltage,
                secondaryAppliedVoltage = currentShooter.flywheel2Voltage,
                batteryVoltage = batteryV,
            )
            targetFlywheel1V = fw?.primaryVoltage ?: sol.recommendedFlywheelVoltage
            targetFlywheel2V = fw?.secondaryVoltage ?: sol.recommendedFlywheelVoltage
            gatedFeeder = if (fw != null) {
                if (cmd.isAtPosition && fw.isReadyToFire) feedVoltage else 0.0
            } else {
                autoAim.gateTurretFeederVoltage(
                    requestedFeederVoltage = feedVoltage,
                    targetFlywheelVoltage = targetFlywheel1V,
                    measuredFlywheelVoltage = currentShooter.flywheelVoltage,
                    turretCommand = cmd,
                )
            }
        } else {
            val sol = if (targetFlower) {
                autoAim.solveNearestFlowerShot(state)
            } else {
                autoAim.solveHiveShot(state, nowMs, preferRedAlliance = preferRedAlliance)
            }
            if (!sol.isValid) {
                return neutralizeActions(state)
            }
            val pose = state.drive.poseEstimator.estimatedPose
            val omega = autoAim.computeAimOmegaRadiansPerSecond(pose, sol)
            actions.add(
                RobotAction.JoystickDriveIntent(
                    targetXVelocity = 0.0,
                    targetYVelocity = 0.0,
                    targetAngularVelocity = omega,
                    timestampMs = nowMs,
                    isFieldCentric = true,
                    fromHeadingHold = true,
                )
            )
            val fw = flywheelController?.computeDualForShot(
                solution = sol,
                targetFlower = targetFlower,
                primaryMeasuredTicksPerSec = currentShooter.flywheelVelocity,
                secondaryMeasuredTicksPerSec = currentShooter.flywheel2Velocity,
                primaryAppliedVoltage = currentShooter.flywheelVoltage,
                secondaryAppliedVoltage = currentShooter.flywheel2Voltage,
                batteryVoltage = batteryV,
            )
            targetFlywheel1V = fw?.primaryVoltage ?: sol.recommendedFlywheelVoltage
            targetFlywheel2V = fw?.secondaryVoltage ?: sol.recommendedFlywheelVoltage
            gatedFeeder = if (fw != null) {
                val aimed = kotlin.math.abs(sol.headingErrorRadians) <= com.areslib.control.ballistics.BiobuzzBallisticSolver.DEFAULT_HEADING_TOLERANCE_RAD
                if (aimed && fw.isReadyToFire) feedVoltage else 0.0
            } else {
                autoAim.gateFeederVoltage(
                    requestedFeederVoltage = feedVoltage,
                    targetFlywheelVoltage = targetFlywheel1V,
                    measuredFlywheelVoltage = currentShooter.flywheelVoltage,
                    headingErrorRadians = sol.headingErrorRadians,
                )
            }
        }

        if (gatedFeeder > 0.0) {
            if (feedingStartedAtElapsedMs == Long.MIN_VALUE) {
                feedingStartedAtElapsedMs = elapsedMs
            } else if (elapsedMs - feedingStartedAtElapsedMs >= feedDurationMs) {
                completed = true
                return neutralizeActions(state)
            }
        }

        actions.add(
            RobotAction.UpdateNamedSubsystemState(
                BiobuzzShooterSubsystem.ID,
                currentShooter.copy(
                    flywheelVoltage = targetFlywheel1V,
                    flywheel2Voltage = targetFlywheel2V,
                    transferVoltage = gatedFeeder,
                ),
            )
        )
        return actions
    }

    override fun isCompleted(state: RobotState, elapsedMs: Long): Boolean =
        completed || elapsedMs >= maxDurationMs

    override fun pause(state: RobotState): List<RobotAction> = neutralizeActions(state)

    override fun end(state: RobotState, interrupted: Boolean): List<RobotAction> {
        super.end(state, interrupted)
        return neutralizeActions(state)
    }

    override fun releaseRuntimeState() {
        feedingStartedAtElapsedMs = Long.MIN_VALUE
        completed = false
        super.releaseRuntimeState()
    }

    private fun neutralizeActions(state: RobotState): List<RobotAction> {
        val currentShooter = BiobuzzShooterSubsystem.state(state)
        val shooterNeutral = RobotAction.UpdateNamedSubsystemState(
            BiobuzzShooterSubsystem.ID,
            currentShooter.copy(flywheelVoltage = 0.0, flywheel2Voltage = 0.0, transferVoltage = 0.0),
        )
        return if (turret == null) {
            listOf(
                shooterNeutral,
                RobotAction.JoystickDriveIntent(0.0, 0.0, 0.0, RobotClock.currentTimeMillis()),
            )
        } else {
            listOf(shooterNeutral)
        }
    }
}
