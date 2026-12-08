package com.areslib.control.turret

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import kotlin.math.PI
import kotlin.test.*

class AxonTurretServoControllerTest {
    private fun controller(
        servoDir: Double = 1.0,
        analogDir: Double = 1.0,
    ) = AxonTurretServoController(
        centerServoPosition = 0.5,
        turretRadiansPerServoUnit = Math.toRadians(360.0),
        servoDirection = servoDir,
        minTurretAngleRadians = Math.toRadians(-160.0),
        maxTurretAngleRadians = Math.toRadians(160.0),
        analogCenterVolts = 1.65,
        turretRadiansPerVolt = Math.toRadians(355.0) / 3.3,
        analogDirection = analogDir,
        positionToleranceRadians = Math.toRadians(4.0),
        maxFireVelocityRadPerSec = 1.2,
        commandDeadbandRadians = Math.toRadians(0.5),
    )

    private fun voltsForAngle(ctrl: AxonTurretServoController, angleRad: Double): Double =
        ctrl.analogCenterVolts + (angleRad / ctrl.turretRadiansPerVolt) * ctrl.analogDirection

    @Test
    fun `maps angles directly to Axon servo commands with soft stops and deadband`() {
        val turret = controller()
        // Straight ahead -> 0.5
        assertEquals(0.5, turret.angleToServoPosition(0.0), 1e-12)
        // +90 deg CCW -> 0.5 + 90/360 = 0.75
        assertEquals(0.75, turret.angleToServoPosition(PI / 2.0), 1e-12)
        // -90 deg CW -> 0.25
        assertEquals(0.25, turret.angleToServoPosition(-PI / 2.0), 1e-12)

        // Dead-zone clamp (+175 deg exceeds +160 deg soft limit)
        assertTrue(turret.updateFeedback(voltsForAngle(turret, Math.toRadians(160.0)), 1000L))
        val clamped = turret.commandTurretAngle(Math.toRadians(175.0), 1000L)
        assertFalse(clamped.isWithinLimits)
        assertFalse(clamped.isAtPosition, "Out-of-limit target must never report ready to fire")
        assertEquals(Math.toRadians(160.0), clamped.targetAngleRadians, 1e-12)
        assertEquals(0.5 + 160.0 / 360.0, clamped.servoPosition, 1e-12)

        // Tiny sub-deadband jitter around +45 deg does not buzz the servo output
        val initial = turret.commandTurretAngle(Math.toRadians(45.0), 1020L)
        val initialServo = initial.servoPosition
        val jitter = turret.commandTurretAngle(Math.toRadians(45.2), 1040L)
        assertEquals(initialServo, jitter.servoPosition, 1e-12)
    }

    @Test
    fun `analog wire feedback gates close-to-position and fails closed on disconnect or stale readings`() {
        val turret = controller()
        val targetRad = Math.toRadians(60.0)

        // Turret is still at 0 deg -> not close to 60 deg target
        assertTrue(turret.updateFeedback(voltsForAngle(turret, 0.0), 1000L))
        val slewing = turret.commandTurretAngle(targetRad, 1000L)
        assertTrue(slewing.isWithinLimits)
        assertTrue(slewing.isFeedbackValid)
        assertFalse(slewing.isAtPosition)

        // Turret reaches 58 deg (within 4 deg tolerance) while moving fast -> velocity gate holds off
        assertTrue(turret.updateFeedback(voltsForAngle(turret, Math.toRadians(58.0)), 1020L))
        val movingFast = turret.commandTurretAngle(targetRad, 1020L)
        assertFalse(movingFast.isAtPosition, "Fast slewing turret must settle before firing")

        // Turret settles at 59 deg over several frames -> close to position and ready!
        var t = 1040L
        repeat(10) {
            assertTrue(turret.updateFeedback(voltsForAngle(turret, Math.toRadians(59.0)), t))
            t += 20L
        }
        val settled = turret.commandTurretAngle(targetRad, t - 20L)
        assertTrue(settled.isFeedbackValid)
        assertTrue(settled.isAtPosition)
        assertEquals(Math.toRadians(1.0), settled.angleErrorRadians, 1e-9)

        // Stale feedback (> 150 ms old) -> fails closed
        val stale = turret.commandTurretAngle(targetRad, t + 200L)
        assertFalse(stale.isFeedbackValid)
        assertFalse(stale.isAtPosition)

        // Unplugged (0.0 V) or shorted (3.3 V) analog wire -> fails closed
        assertFalse(turret.updateFeedback(0.0, t + 220L))
        assertFalse(turret.commandTurretAngle(targetRad, t + 220L).isAtPosition)
        assertFalse(turret.updateFeedback(3.3, t + 240L))
        assertFalse(turret.commandTurretAngle(targetRad, t + 240L).isAtPosition)
    }

    @Test
    fun `capture-time ring buffer interpolates turret angle across wraps and clock resets`() {
        val turret = controller()
        for (i in 0 until 40) {
            val t = 1000L + i * 20L
            val angle = Math.toRadians(-40.0 + i * 2.0) // 2 deg per 20ms
            assertTrue(turret.updateFeedback(voltsForAngle(turret, angle), t))
        }
        // Sample 38 is at t=1760 (+36 deg), sample 39 is at t=1780 (+38 deg) -> midpoint t=1770 = +37 deg
        assertEquals(Math.toRadians(37.0), turret.angleAtTimestamp(1770L), 1e-10)
        // Clamps to newest beyond range
        assertEquals(Math.toRadians(38.0), turret.angleAtTimestamp(2000L), 1e-10)

        // Clock reset cleanly restarts history
        assertTrue(turret.updateFeedback(voltsForAngle(turret, Math.toRadians(-10.0)), 100L))
        assertEquals(Math.toRadians(-10.0), turret.angleAtTimestamp(100L), 1e-10)
    }

    @Test
    fun `steady-state feedback update, angle lookup, and command allocate zero heap bytes`() {
        val turret = controller()
        val volts = voltsForAngle(turret, Math.toRadians(30.0))
        repeat(20_000) { i ->
            val t = 1000L + i
            turret.updateFeedback(volts, t)
            turret.angleAtTimestamp(t - 15L)
            turret.commandFieldHeading(1.2, 0.7, t)
        }
        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        bean.isThreadAllocatedMemoryEnabled = true
        val tid = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(tid)
        repeat(5_000) { i ->
            val t = 30_000L + i
            turret.updateFeedback(volts, t)
            turret.angleAtTimestamp(t - 15L)
            turret.commandFieldHeading(1.2, 0.7, t)
        }
        val allocated = bean.getThreadAllocatedBytes(tid) - before
        assertTrue(allocated <= 256, "Expected zero steady-state allocations, saw $allocated bytes")
    }
}
