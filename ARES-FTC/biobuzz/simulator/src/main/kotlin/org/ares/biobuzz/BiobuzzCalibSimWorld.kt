package org.ares.biobuzz

import com.areslib.control.ballistics.BiobuzzBallisticSolver
import com.areslib.math.geometry.Pose2d
import com.areslib.math.geometry.Rotation2d
import com.areslib.math.wrapAngle
import com.areslib.telemetry.schema.ShotCalibProtocol
import com.google.gson.Gson
import org.firstinspires.ftc.teamcode.calibration.BiobuzzAutoCalibController
import org.firstinspires.ftc.teamcode.calibration.CalibLoopInputs
import org.firstinspires.ftc.teamcode.calibration.CalibLoopOutputs
import org.firstinspires.ftc.teamcode.shooter.BiobuzzFlywheelController
import org.firstinspires.ftc.teamcode.vision.BiobuzzAutoAimController
import org.firstinspires.ftc.teamcode.vision.SimBallSensorIO
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Hidden physical perturbations applied by the 3D ballistic plant, unknown to the AI optimizer.
 *
 * Defaults emulate realistic FTC BIOBUZZ field errors: flywheel wheel slip (-9%), quadratic
 * aerodynamic drag, +3.4 deg turret/camera yaw mounting offset, -1.2 deg rail tilt error,
 * +115 ms mechanical transfer latency, and realistic shot-to-shot Gaussian scatter.
 */
data class PerturbedPlantConfig(
    val speedEfficiencyScale: Double = 0.91,
    val dragCoeffPerMeter: Double = 0.045,
    val hiddenYawBiasRad: Double = Math.toRadians(3.4),
    val hiddenElevationBiasDeg: Double = -1.2,
    val hiddenFeederDelaySeconds: Double = 0.115,
    val speedNoiseStdFraction: Double = 0.006,
    val yawNoiseStdRad: Double = Math.toRadians(0.35),
    val maxLaunchSpeedAtMaxRpmMps: Double = BiobuzzBallisticSolver.DEFAULT_MAX_LAUNCH_SPEED_MPS,
    val maxFlywheelRpm: Double = 4200.0,
    val randomSeed: Long = 23247L,
)

/** Structured shot-grading result matching the laptop Gemini VLM + local-CV schema. */
data class SimShotOutcome(
    val shotSeq: Long,
    val fireTsMs: Long,
    val targetType: Int,
    val outcome: String,
    val ballEnteredGoal: Boolean,
    val radialErrorCm: Double,
    val lateralErrorCm: Double,
    val nozzleDistM: Double,
    val targetRpm: Double,
    val yawOffsetRad: Double,
    val sotmLeadScale: Double,
    val feederDelaySec: Double,
    val robotVxMps: Double,
    val robotVyMps: Double,
    val confidence: Double = 0.97,
)

data class SimFloorBallDto(val id: Int, val x: Double, val y: Double)

data class SimObservationSnapshot(
    val timestampMs: Long,
    val hopperCount: Int,
    val scoredInBatch: Int,
    val floorBalls: List<SimFloorBallDto>,
    val lastShot: SimShotOutcome?,
    val poseX: Double,
    val poseY: Double,
    val poseHeadingRad: Double,
)

/**
 * Closed-loop desktop simulation world driving the production [BiobuzzAutoCalibController]
 * against a perturbed 3D aerodynamic-drag projectile plant and floor-ball batch dynamics.
 */
class BiobuzzCalibSimWorld(
    val plant: PerturbedPlantConfig = PerturbedPlantConfig(),
    val controller: BiobuzzAutoCalibController = BiobuzzAutoCalibController(
        flywheelController = BiobuzzFlywheelController(
            kSVolts = 0.45,
            kVVoltsPerRpm = 11.55 / 5600.0,
            kPVoltsPerRpm = 0.004,
        ),
    ),
    val initialBatchSize: Int = 10,
) {
    private val rng = Random(plant.randomSeed)
    private val gson = Gson()
    private val inputs = CalibLoopInputs()

    var nowMs: Long = 1000L
        private set
    var poseX: Double = -1.35
        private set
    var poseY: Double = -1.05
        private set
    var poseHeadingRad: Double = 0.0
        private set
    var vxFieldMps: Double = 0.0
        private set
    var vyFieldMps: Double = 0.0
        private set
    var turretAngleRad: Double = 0.0
        private set
    var flywheel1Rpm: Double = 0.0
        private set
    var flywheel2Rpm: Double = 0.0
        private set
    var hopperCount: Int = 4
        private set
    var scoredInBatch: Int = 0
        private set
    var lastShotOutcome: SimShotOutcome? = null
        private set

    private data class FloorBall(val id: Int, var x: Double, var y: Double)

    private val floorBalls = ArrayList<FloorBall>()
    private var nextBallId = 1
    private var pendingFeedStartMs: Long = -1L
    private var lastShotSeqObserved: Long = 0L

    // Delayed release state to accurately simulate hidden mechanical feeder latency during SOTM.
    private var pendingLaunchActive = false
    private var pendingLaunchDueMs = 0L
    private var pendingLaunchTargetType = 0
    private var pendingLaunchRpm = 0.0
    private var pendingLaunchYawOffset = 0.0
    private var pendingLaunchSotmScale = 1.0
    private var pendingLaunchFeederDelay = 0.0
    private var pendingLaunchNozzleDist = 0.0
    private var pendingLaunchShotSeq = 0L
    private var pendingLaunchPoseX = 0.0
    private var pendingLaunchPoseY = 0.0
    private var pendingLaunchHeadingRad = 0.0
    private var pendingLaunchVx = 0.0
    private var pendingLaunchVy = 0.0

    val ballSensorIO = SimBallSensorIO(
        poseProvider = { Pose2d(poseX, poseY, Rotation2d(poseHeadingRad)) },
        floorBallsProvider = { floorBalls.map { it.x to it.y } },
    )

    init {
        resetBatch()
    }

    fun setRobotPose(x: Double, y: Double, headingRad: Double) {
        poseX = x
        poseY = y
        poseHeadingRad = wrapAngle(headingRad)
        vxFieldMps = 0.0
        vyFieldMps = 0.0
    }

    /** Resets a fresh batch of [initialBatchSize] balls (4 preloaded + remaining safely on floor). */
    fun resetBatch() {
        floorBalls.clear()
        scoredInBatch = 0
        hopperCount = minOf(4, initialBatchSize)
        val remaining = (initialBatchSize - hopperCount).coerceAtLeast(0)
        // Place floor balls safely inside the Red-side geofence (clear of walls & central Hive).
        val spawnSlots = listOf(
            -1.25 to 0.95, -1.05 to 1.15, -1.30 to -0.85, -1.00 to -1.10,
            -0.95 to 0.95, -1.32 to 0.25, -1.15 to -0.55, -0.90 to -0.90,
        )
        for (i in 0 until remaining) {
            val (sx, sy) = spawnSlots[i % spawnSlots.size]
            floorBalls += FloorBall(nextBallId++, sx, sy)
        }
    }

    fun floorBallPositions(): List<Pair<Double, Double>> = floorBalls.map { it.x to it.y }

    /** Advances simulation by one 20 ms tick using [rawCommandFrame] from NT4. */
    fun step(rawCommandFrame: DoubleArray?, dtMs: Long = 20L): CalibLoopOutputs {
        val dtSec = dtMs / 1000.0
        nowMs += dtMs

        val sensor = ballSensorIO.read(nowMs)
        inputs.nowMs = nowMs
        inputs.motionTimestampMs = nowMs
        inputs.motionValid = true
        inputs.poseX = poseX
        inputs.poseY = poseY
        inputs.poseHeadingRad = poseHeadingRad
        inputs.vxFieldMps = vxFieldMps
        inputs.vyFieldMps = vyFieldMps
        inputs.batteryVoltage = 12.2
        inputs.flywheel1Rpm = flywheel1Rpm
        inputs.flywheel2Rpm = flywheel2Rpm
        inputs.flywheelEncodersValid = true
        inputs.intakeCurrentAmps = 2.0
        inputs.transferCurrentAmps = 1.0
        inputs.isRedAlliance = true
        inputs.turretEnabled = true
        inputs.turretAngleRad = turretAngleRad
        inputs.turretFeedbackValid = true
        inputs.externalShotConfirmed = false
        if (sensor.isFresh(nowMs)) {
            inputs.ballSensor.hasTarget = true
            inputs.ballSensor.txRadians = sensor.txRadians
            inputs.ballSensor.tyRadians = sensor.tyRadians
            inputs.ballSensor.areaPercent = sensor.areaPercent
            inputs.ballSensor.timestampMs = sensor.timestampMs
        } else {
            inputs.ballSensor.clear()
        }

        val out = controller.update(rawCommandFrame, inputs)

        // 1. Integrate chassis kinematics (smooth 1st-order response).
        val alphaVel = (dtSec / 0.06).coerceIn(0.0, 1.0)
        vxFieldMps += (out.cmdVxFieldMps - vxFieldMps) * alphaVel
        vyFieldMps += (out.cmdVyFieldMps - vyFieldMps) * alphaVel
        poseX = (poseX + vxFieldMps * dtSec).coerceIn(-1.60, 1.60)
        poseY = (poseY + vyFieldMps * dtSec).coerceIn(-1.60, 1.60)
        poseHeadingRad = wrapAngle(poseHeadingRad + out.cmdOmegaRadPerSec * dtSec)

        // 2. Integrate turret servo slew.
        if (out.hasTurretTarget) {
            val err = wrapAngle(out.targetTurretAngleRad - turretAngleRad)
            val maxStep = Math.toRadians(360.0) * dtSec
            turretAngleRad = wrapAngle(turretAngleRad + err.coerceIn(-maxStep, maxStep))
        }

        // 3. Integrate dual flywheel RPM plant (voltage -> RPM, 5600 RPM @ 12V motor headroom).
        val kv = controller.flywheelController.kVVoltsPerRpm
        val ks = controller.flywheelController.kSVolts
        val eqRpm1 = ((out.flywheel1Voltage - ks).coerceAtLeast(0.0) / kv).coerceIn(0.0, 5800.0)
        val eqRpm2 = ((out.flywheel2Voltage - ks).coerceAtLeast(0.0) / kv).coerceIn(0.0, 5800.0)
        val fwAlpha = (dtSec / 0.14).coerceIn(0.0, 1.0)
        flywheel1Rpm += (eqRpm1 - flywheel1Rpm) * fwAlpha
        flywheel2Rpm += (eqRpm2 - flywheel2Rpm) * fwAlpha

        // 4. Intake floor ball pickup.
        if (out.intakeVoltage >= 6.0 && hopperCount < 4) {
            val idx = floorBalls.indexOfFirst { hypot(it.x - poseX, it.y - poseY) <= 0.22 }
            if (idx >= 0) {
                floorBalls.removeAt(idx)
                hopperCount++
            }
        }

        // 5. Realistic ball-feed RPM dip when hopper has a ball.
        if (out.transferVoltage >= 6.0 && hopperCount > 0) {
            if (pendingFeedStartMs < 0L) {
                pendingFeedStartMs = nowMs
            }
            if (nowMs - pendingFeedStartMs >= 40L) {
                // Simulate ball engaging flywheels -> real -110 RPM dip caught by FlywheelShotDipDetector.
                flywheel1Rpm = (flywheel1Rpm - 110.0).coerceAtLeast(0.0)
                flywheel2Rpm = (flywheel2Rpm - 110.0).coerceAtLeast(0.0)
                pendingFeedStartMs = -1L
            }
        } else {
            pendingFeedStartMs = -1L
        }

        // 6. Schedule physical ball release after hidden feeder delay when ShotEvent emits.
        if (out.shotEventEmitted && hopperCount > 0) {
            val seq = out.shotEventFrame[ShotCalibProtocol.SHOT_SEQ_INDEX].toLong()
            if (seq != lastShotSeqObserved) {
                lastShotSeqObserved = seq
                hopperCount--
                pendingLaunchActive = true
                pendingLaunchShotSeq = seq
                pendingLaunchDueMs = nowMs + (plant.hiddenFeederDelaySeconds * 1000.0).toLong()
                pendingLaunchTargetType = out.shotEventFrame[ShotCalibProtocol.SHOT_TARGET_TYPE_INDEX].toInt()
                pendingLaunchRpm = out.shotEventFrame[ShotCalibProtocol.SHOT_TARGET_RPM_INDEX]
                pendingLaunchYawOffset = out.shotEventFrame[ShotCalibProtocol.SHOT_YAW_OFFSET_INDEX]
                pendingLaunchSotmScale = out.shotEventFrame[ShotCalibProtocol.SHOT_SOTM_LEAD_SCALE_INDEX]
                pendingLaunchFeederDelay = out.shotEventFrame[ShotCalibProtocol.SHOT_FEEDER_DELAY_INDEX]
                pendingLaunchNozzleDist = out.shotEventFrame[ShotCalibProtocol.SHOT_NOZZLE_DIST_INDEX]
                // Physical ball leaves after hidden mechanical feeder delay while robot carries
                // its release-time strafe velocity and turret aiming heading.
                pendingLaunchPoseX = poseX + vxFieldMps * plant.hiddenFeederDelaySeconds
                pendingLaunchPoseY = poseY + vyFieldMps * plant.hiddenFeederDelaySeconds
                pendingLaunchHeadingRad = wrapAngle(poseHeadingRad + turretAngleRad)
                pendingLaunchVx = vxFieldMps
                pendingLaunchVy = vyFieldMps
            }
        }

        if (pendingLaunchActive && nowMs >= pendingLaunchDueMs) {
            pendingLaunchActive = false
            val outcome = simulate3DProjectile(
                shotSeq = pendingLaunchShotSeq,
                fireTsMs = nowMs,
                targetType = pendingLaunchTargetType,
                launchPoseX = pendingLaunchPoseX,
                launchPoseY = pendingLaunchPoseY,
                launchHeadingRad = pendingLaunchHeadingRad,
                launchVxMps = pendingLaunchVx,
                launchVyMps = pendingLaunchVy,
                targetRpm = pendingLaunchRpm,
                yawOffsetRad = pendingLaunchYawOffset,
                sotmLeadScale = pendingLaunchSotmScale,
                feederDelaySec = pendingLaunchFeederDelay,
                nozzleDistM = pendingLaunchNozzleDist,
            )
            lastShotOutcome = outcome
            if (outcome.ballEnteredGoal) {
                scoredInBatch++
            } else {
                // Missed ball bounces back onto the safe floor zone for autonomous retrieval.
                val bx = (-1.35 + rng.nextDouble() * 0.45).coerceIn(-1.42, -0.88)
                val by = (-1.20 + rng.nextDouble() * 2.40).coerceIn(-1.35, 1.35)
                floorBalls += FloorBall(nextBallId++, bx, by)
            }
        }

        return out
    }

    /** Integrates 3D ballistic trajectory with quadratic air drag and hidden hardware biases. */
    fun simulate3DProjectile(
        shotSeq: Long,
        fireTsMs: Long,
        targetType: Int,
        launchPoseX: Double,
        launchPoseY: Double,
        launchHeadingRad: Double,
        launchVxMps: Double,
        launchVyMps: Double,
        targetRpm: Double,
        yawOffsetRad: Double,
        sotmLeadScale: Double,
        feederDelaySec: Double,
        nozzleDistM: Double,
    ): SimShotOutcome {
        val targetX: Double
        val targetY: Double
        val targetZ: Double
        val radialTolM: Double
        val lateralTolM: Double
        if (targetType == ShotCalibProtocol.TARGET_FLOWER) {
            var bestIdx = 0
            var bestD = Double.POSITIVE_INFINITY
            for (i in BiobuzzAutoAimController.FLOWER_COORDINATES_METERS.indices) {
                val fx = BiobuzzAutoAimController.FLOWER_COORDINATES_METERS[i][0]
                val fy = BiobuzzAutoAimController.FLOWER_COORDINATES_METERS[i][1]
                val d = hypot(fx - launchPoseX, fy - launchPoseY)
                if (d < bestD) { bestD = d; bestIdx = i }
            }
            targetX = BiobuzzAutoAimController.FLOWER_COORDINATES_METERS[bestIdx][0]
            targetY = BiobuzzAutoAimController.FLOWER_COORDINATES_METERS[bestIdx][1]
            targetZ = BiobuzzBallisticSolver.FLOWER_POLLEN_ENTRY_HEIGHT_METERS
            radialTolM = 0.055
            lateralTolM = 0.055
        } else {
            val cellIndex = BiobuzzBallisticSolver.hiveCellIndexForFieldHalf(launchPoseX)
            targetX = BiobuzzBallisticSolver.activeHiveCellCenterX(0.0, cellIndex)
            targetY = BiobuzzBallisticSolver.hivePivotYMeters(true)
            targetZ = BiobuzzBallisticSolver.HIVE_POLLEN_ENTRY_HEIGHT_METERS
            radialTolM = 0.13
            lateralTolM = 0.18
        }

        val speedNoise = 1.0 + rng.nextGaussian() * plant.speedNoiseStdFraction
        val yawNoise = rng.nextGaussian() * plant.yawNoiseStdRad
        val trueSpeed = plant.maxLaunchSpeedAtMaxRpmMps *
            (targetRpm / plant.maxFlywheelRpm) *
            plant.speedEfficiencyScale *
            speedNoise
        val trueYaw = wrapAngle(launchHeadingRad + plant.hiddenYawBiasRad + yawNoise)
        val trueElev = Math.toRadians(BiobuzzBallisticSolver.DEFAULT_LAUNCH_ELEVATION_DEG + plant.hiddenElevationBiasDeg)

        val cosY = cos(trueYaw)
        val sinY = sin(trueYaw)
        val cosE = cos(trueElev)
        val sinE = sin(trueElev)

        var x = launchPoseX + BiobuzzBallisticSolver.DEFAULT_NOZZLE_FORWARD_METERS * cosY
        var y = launchPoseY + BiobuzzBallisticSolver.DEFAULT_NOZZLE_FORWARD_METERS * sinY
        var z = BiobuzzBallisticSolver.DEFAULT_NOZZLE_HEIGHT_METERS
        var vx = trueSpeed * cosE * cosY + launchVxMps
        var vy = trueSpeed * cosE * sinY + launchVyMps
        var vz = trueSpeed * sinE

        val dt = 0.001
        val g = BiobuzzBallisticSolver.DEFAULT_GRAVITY_MPS2
        val kDrag = plant.dragCoeffPerMeter
        var crossed = false
        var crossX = x
        var crossY = y
        var maxZ = z

        for (step in 0 until 2500) {
            val prevX = x
            val prevY = y
            val prevZ = z
            val speed = sqrt(vx * vx + vy * vy + vz * vz)
            val ax = -kDrag * speed * vx
            val ay = -kDrag * speed * vy
            val az = -g - kDrag * speed * vz
            vx += ax * dt
            vy += ay * dt
            vz += az * dt
            x += vx * dt
            y += vy * dt
            z += vz * dt
            if (z > maxZ) maxZ = z

            // Descending-arc crossing of target receiver plane.
            if (vz < 0.0 && prevZ >= targetZ && z <= targetZ) {
                val frac = ((prevZ - targetZ) / (prevZ - z).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)
                crossX = prevX + (x - prevX) * frac
                crossY = prevY + (y - prevY) * frac
                crossed = true
                break
            }
            if (z <= 0.0) break
        }

        // Compute radial (along shooter->target line) and lateral (left = +, right = -) errors.
        val losX = targetX - launchPoseX
        val losY = targetY - launchPoseY
        val losDist = hypot(losX, losY).coerceAtLeast(1e-6)
        val ux = losX / losDist
        val uy = losY / losDist
        // Left perpendicular unit vector in CCW field coordinates: (-uy, ux).
        val lx = -uy
        val ly = ux

        val radialErrCm: Double
        val lateralErrCm: Double
        if (!crossed) {
            // Never reached target height -> definitely short!
            val apexDeficitM = (targetZ - maxZ).coerceAtLeast(0.05)
            radialErrCm = -(25.0 + apexDeficitM * 100.0)
            val ex = x - targetX
            val ey = y - targetY
            lateralErrCm = (ex * lx + ey * ly) * 100.0
        } else {
            val ex = crossX - targetX
            val ey = crossY - targetY
            radialErrCm = (ex * ux + ey * uy) * 100.0
            lateralErrCm = (ex * lx + ey * ly) * 100.0
        }

        val absRad = abs(radialErrCm)
        val absLat = abs(lateralErrCm)
        val entered: Boolean
        val label: String
        if (crossed && absRad <= radialTolM * 100.0 && absLat <= lateralTolM * 100.0) {
            entered = true
            label = if (absRad <= radialTolM * 75.0 && absLat <= lateralTolM * 75.0) "MAKE_CLEAN" else "MAKE_RIM"
        } else {
            entered = false
            val radTag = when {
                radialErrCm < -radialTolM * 100.0 -> "SHORT"
                radialErrCm > radialTolM * 100.0 -> "LONG"
                else -> ""
            }
            val latTag = when {
                lateralErrCm > lateralTolM * 100.0 -> "LEFT"
                lateralErrCm < -lateralTolM * 100.0 -> "RIGHT"
                else -> ""
            }
            label = when {
                radTag.isNotEmpty() && latTag.isNotEmpty() -> "MISS_${radTag}_${latTag}"
                radTag.isNotEmpty() -> "MISS_$radTag"
                latTag.isNotEmpty() -> "MISS_$latTag"
                else -> "MISS_SHORT"
            }
        }

        return SimShotOutcome(
            shotSeq = shotSeq,
            fireTsMs = fireTsMs,
            targetType = targetType,
            outcome = label,
            ballEnteredGoal = entered,
            radialErrorCm = radialErrCm,
            lateralErrorCm = lateralErrCm,
            nozzleDistM = nozzleDistM,
            targetRpm = targetRpm,
            yawOffsetRad = yawOffsetRad,
            sotmLeadScale = sotmLeadScale,
            feederDelaySec = feederDelaySec,
            robotVxMps = launchVxMps,
            robotVyMps = launchVyMps,
        )
    }

    fun encodeObservationJson(): String = gson.toJson(
        SimObservationSnapshot(
            timestampMs = nowMs,
            hopperCount = hopperCount,
            scoredInBatch = scoredInBatch,
            floorBalls = floorBalls.map { SimFloorBallDto(it.id, it.x, it.y) },
            lastShot = lastShotOutcome,
            poseX = poseX,
            poseY = poseY,
            poseHeadingRad = poseHeadingRad,
        )
    )
}
