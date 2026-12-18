package com.areslib.sim

import com.areslib.networktables.NT4Server
import com.areslib.sim.opmode.SimOpModeState
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.pow

import com.areslib.math.wrapAngle

private const val DEFAULT_VERIFICATION_OPMODE =
    "org.firstinspires.ftc.teamcode.opmodes.ARESMecanumTeleOp"

/** Resolves the reviewed OpMode entry point without hard-wiring a season class into generic starters. */
internal fun verificationOpModeClassName(configured: String?): String =
    configured?.trim()?.takeIf(String::isNotBlank) ?: DEFAULT_VERIFICATION_OPMODE

/**
 * Converts a desired post-curve drive effort back into the normalized joystick axis consumed by
 * the season drive controller. The verification runner publishes driver intent, so sending its
 * feedback output directly would apply the controller's deadband and cubic curve a second time.
 */
internal fun verificationDriverAxis(
    desiredEffort: Double,
    deadband: Double = 0.05,
    exponent: Double = 3.0,
): Double {
    require(deadband in 0.0..<1.0) { "deadband must be in [0, 1)" }
    require(exponent > 0.0 && exponent.isFinite()) { "exponent must be finite and positive" }
    if (!desiredEffort.isFinite() || desiredEffort == 0.0) return 0.0
    val boundedEffort = abs(desiredEffort).coerceAtMost(1.0)
    val deadzonedMagnitude = boundedEffort.pow(1.0 / exponent)
    return kotlin.math.sign(desiredEffort) * (deadband + (1.0 - deadband) * deadzonedMagnitude)
}

/** The red driver faces +Y. The leased v2 frame accepts forward, left and CCW, in that order. */
internal fun writeVerificationAxes(frame: DoubleArray, fieldX: Double, fieldY: Double, omega: Double) {
    frame[4] = fieldY
    frame[5] = -fieldX
    frame[6] = omega
}

/** Read only the Redux estimate from one complete frame. Origin and zero heading are valid. */
internal fun verificationEstimate(frame: DoubleArray): Triple<Double, Double, Double>? {
    if (frame.size != 10 || !frame[3].isFinite() || !frame[4].isFinite() || !frame[5].isFinite()) return null
    return Triple(frame[3], frame[4], frame[5])
}

fun main() {
    val opModeClassName = verificationOpModeClassName(
        System.getProperty("ares.sim.verification.opmode"),
    )
    println("=================================================================")
    println("STARTING PROGRAMMATIC INTEGRATION VERIFICATION")
    println("=================================================================")

    // 1. Start simulator in background thread
    val simulator = thread {
        try {
            DesktopSimLauncher.launch(
                args = arrayOf("--opmode", opModeClassName, "--headless"),
                interactionModel = NoOpInteractionModel()
            )
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // One synchronized producer owns the exact v2 command frame.
    val commandLock = Any()
    val desiredAxes = DoubleArray(3)
    val setVx = { v: Double -> synchronized(commandLock) { desiredAxes[0] = v } }
    val setVy = { v: Double ->
        synchronized(commandLock) { desiredAxes[1] = v }
    }
    val setOmega = { v: Double ->
        synchronized(commandLock) { desiredAxes[2] = v }
    }

    // Start one frame publisher; sequence zero is the required neutral session handshake.
    val running = java.util.concurrent.atomic.AtomicBoolean(true)
    thread {
        val frame = DoubleArray(8)
        var sequence = 0L
        var clientMonotonicMs = 0L
        while (running.get()) {
            frame[0] = 2.0
            frame[1] = 23_247.0
            frame[2] = sequence++.toDouble()
            frame[3] = clientMonotonicMs.toDouble()
            synchronized(commandLock) {
                writeVerificationAxes(frame, desiredAxes[0], desiredAxes[1], desiredAxes[2])
            }
            frame[7] = 56.0 // teleop + field-centric + red alliance
            NT4Server.publishTopic(com.areslib.telemetry.TelemetryTopicConstants.DRIVE_INPUT_FRAME, frame)
            clientMonotonicMs += 20L
            try {
                Thread.sleep(20)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    // --opmode runs the full lifecycle. A second INIT/START would reset an already running robot.
    val missing = DoubleArray(0)
    fun estimate() = verificationEstimate(NT4Server.getDoubleArray("ARES/SimulatorPoseFrame", missing))
    fun getPose() = checkNotNull(estimate()) { "Missing or invalid packed estimator pose" }

    // Bound the wait even when the mock clock stalls or startup fails.
    var synced = false
    for (attempt in 1..250) {
        Thread.sleep(100)
        if (!simulator.isAlive) break
        val mode = NT4Server.getString(DesktopSimLauncher.ACTIVE_OP_MODE_STATE_TOPIC, "")
        val pose = estimate() ?: continue
        if (mode == SimOpModeState.TELEOP_RUNNING.name && abs(pose.second + 1.2) < 0.1) {
            synced = true
            break
        }
    }
    if (!synced) {
        System.err.println("Verification Failed: Simulator did not sync starting pose in 25s! Pose: " + estimate())
        System.exit(1)
    }

    fun rotateToTarget(targetRad: Double, toleranceRad: Double = 0.08, timeoutMs: Long = 8000): Boolean {
        println("Rotating to target: %.3f rad...".format(targetRad))
        val startTime = com.areslib.util.RobotClock.currentTimeMillis()
        var settledTicks = 0
        var lastH = getPose().third
        var lastTime = com.areslib.util.RobotClock.currentTimeMillis()
        while (com.areslib.util.RobotClock.currentTimeMillis() - startTime < timeoutMs) {
            val (_, _, currentH) = getPose()
            val now = com.areslib.util.RobotClock.currentTimeMillis()
            val dt = (now - lastTime) / 1000.0
            val velocity = if (dt > 0.01) wrapAngle(currentH - lastH) / dt else 0.0
            if (dt > 0.01) {
                lastH = currentH
                lastTime = now
            }

            val error = wrapAngle(targetRad - currentH)

            if (abs(error) < toleranceRad && abs(velocity) < 0.25) {
                settledTicks++
                if (settledTicks >= 4) { // Settle for ~80ms
                    setOmega(0.0)
                    Thread.sleep(250)
                    val (_, _, finalH) = getPose()
                    if (abs(wrapAngle(targetRad - finalH)) < toleranceRad + 0.02) {
                        println("Successfully stabilized at target: %.3f rad (actual: %.3f)".format(targetRad, finalH))
                        return true
                    }
                }
            } else {
                settledTicks = 0
            }

            val kP = 2.5
            val kD = 0.02
            val desiredEffort = (error * kP - velocity * kD).coerceIn(-1.0, 1.0)
            setOmega(verificationDriverAxis(desiredEffort))
            Thread.sleep(20)
        }
        setOmega(0.0)
        return false
    }

    // Measure starting pose
    val (startX, startY, startH) = getPose()
    println("Starting Pose: X=%.3f, Y=%.3f, Heading=%.3f".format(startX, startY, startH))

    // Check both the signed distance along each leg and the drift across it.
    fun driveLeg(label: String, x: Double, y: Double) {
        val before = getPose()
        setVx(x * 1.2)
        setVy(y * 1.2)
        Thread.sleep(1200)
        setVx(0.0)
        setVy(0.0)
        Thread.sleep(1000)
        val after = getPose()
        val dx = after.first - before.first
        val dy = after.second - before.second
        println("Square %s: dX=%.3f, dY=%.3f".format(label, dx, dy))
        if (dx * x + dy * y < 0.2 || abs(dx * y - dy * x) > 0.25) {
            running.set(false)
            System.err.println("Square Drive Failed: $label")
            System.exit(1)
        }
    }
    driveLeg("+Y", 0.0, 1.0)
    driveLeg("+X", 1.0, 0.0)
    driveLeg("-Y", 0.0, -1.0)
    driveLeg("-X", -1.0, 0.0)

    println("Test 1 Passed: Square Drive completed successfully!")

    // 6. Test 2: Rotate robot to facing ~0.0 heading
    println("Test 2: Rotating robot to 0.0 heading...")
    val rotatedOk = rotateToTarget(0.0, toleranceRad = 0.05, timeoutMs = 8000)
    if (!rotatedOk) {
        running.set(false)
        System.err.println("Verification Failed: Robot failed to rotate to 0.0 heading! Current heading: %.3f".format(getPose().third))
        System.exit(1)
    }
    println("Test 2 Passed: Robot successfully rotated to 0.0 heading.")

    Thread.sleep(2000) // Wait for heading lock PID to fully settle at 0.0
    val (pos2X, pos2Y, pos2H) = getPose()
    println("Settle Pose: X=%.3f, Y=%.3f, Heading=%.3f".format(pos2X, pos2Y, pos2H))

    // 7. Test 3: Command forward (+Y) again while facing 0.0 heading
    println("Test 3: Pushing forward (+Y) while rotated to 0.0 heading...")
    setVy(1.5)
    Thread.sleep(1500)
    setVy(0.0)
    Thread.sleep(1000) // Settle

    val (finalX, finalY, finalH) = getPose()
    println("Final Pose: X=%.3f, Y=%.3f, Heading=%.3f".format(finalX, finalY, finalH))

    val deltaY2 = finalY - pos2Y
    val deltaX2 = finalX - pos2X
    println("Test 3 Delta: dX=%.3f, dY=%.3f".format(deltaX2, deltaY2))

    // If it is field-centric: robot moves in +Y.
    // If it is robot-centric: robot moves in +X (since it's facing 0.0 heading).
    val ratio = abs(deltaY2) / (abs(deltaX2) + 1e-6)
    println("Ratio of Y movement to X movement: %.3f".format(ratio))

    if (!(deltaY2 > 0.2 && ratio > 2.0)) {
        running.set(false)
        if (deltaX2 > 0.2 && ratio < 0.5) {
            System.err.println("VERIFICATION FAILED: Robot is driving ROBOT-CENTRIC! Rotated forward command moved in X (longitudinal) instead of Y (field-centric).")
        } else {
            System.err.println("VERIFICATION FAILED: Inconclusive movement. dX=%.3f, dY=%.3f".format(deltaX2, deltaY2))
        }
        System.exit(1)
    }
    println("Test 3 Passed: Field-centric translation verified.")

    // 8. Test 4: Multi-Target Rotation Test (Dedicated Rotation Verification)
    println("Test 4: Starting Multi-Target Rotation Test...")

    // Target 1: Rotate to +90 degrees (+PI/2 rad)
    val rot1Ok = rotateToTarget(Math.PI / 2, toleranceRad = 0.05, timeoutMs = 8000)
    if (!rot1Ok) {
        running.set(false)
        System.err.println("Verification Failed: Robot failed to rotate to +90 degrees! Current heading: %.3f".format(getPose().third))
        System.exit(1)
    }
    Thread.sleep(1000)

    // Target 2: Rotate to -90 degrees (-PI/2 rad)
    val rot2Ok = rotateToTarget(-Math.PI / 2, toleranceRad = 0.05, timeoutMs = 8000)
    if (!rot2Ok) {
        running.set(false)
        System.err.println("Verification Failed: Robot failed to rotate to -90 degrees! Current heading: %.3f".format(getPose().third))
        System.exit(1)
    }
    Thread.sleep(1000)

    // Target 3: Rotate back to 0.0 rad
    val rot3Ok = rotateToTarget(0.0, toleranceRad = 0.05, timeoutMs = 8000)
    if (!rot3Ok) {
        running.set(false)
        System.err.println("Verification Failed: Robot failed to rotate back to 0.0 rad! Current heading: %.3f".format(getPose().third))
        System.exit(1)
    }

    println("Test 4 Passed: Multi-target rotation verified.")
    println("VERIFICATION SUCCESSFUL: Drivetrain translation and rotation function perfectly!")
    running.set(false)
    System.exit(0)
}
