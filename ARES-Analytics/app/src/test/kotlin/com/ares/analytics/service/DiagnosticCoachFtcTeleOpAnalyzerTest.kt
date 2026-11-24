package com.ares.analytics.service

import com.ares.analytics.shared.models.TelemetryFrame
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DiagnosticCoachFtcTeleOpAnalyzerTest {
    @Test
    fun `detects FTC motor drag asymmetry, Pinpoint I2C failover, loop profiling bottleneck, and spin offsets`() = runTest {
        withService { database, service ->
            val frames = mutableListOf<TelemetryFrame>()
            // 1. 40 frames (0.8s) of active driving where FR drags (4.4 A, 360 t/s vs 1.2 A, 1400 t/s peers)
            //    and pure-spin odometry with miscalibrated Pinpoint pod offsets (-15.8 mm, -176.6 mm)
            val trueXOffMeters = -0.0158
            val trueYOffMeters = -0.1766
            val omega = 2.0 // rad/s CCW
            val dt = 0.02
            var heading = 0.0
            for (i in 0 until 80) {
                val tsMs = 1_000L + i * 20L
                val tsUs = tsMs * 1_000L
                val isGlitch = i in 20..24
                frames += TelemetryFrame(tsMs, "ftc-run", "Robot/BatteryVoltage", 12.6, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "ftc-run", "Profiling/LoopTime_ms", if (isGlitch) 55.0 else 18.0, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "ftc-run", "Profiling/HardwareInputs_ms", 13.5, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "ftc-run", "Profiling/Pinpoint_ms", if (isGlitch) 42.0 else 3.2, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "ftc-run", "Drive/Pinpoint_Status", 0.0, stringValue = if (isGlitch) "COMMUNICATION_FAILURE" else "HEALTHY", timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "ftc-run", "Drive/Odometry_Source", 0.0, stringValue = if (isGlitch) "DRIVETRAIN_FALLBACK" else "PINPOINT", timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "ftc-run", "Diagnostics/Pinpoint/I2cErrorCount", if (i >= 20) 5.0 else 0.0, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "ftc-run", "Diagnostics/Pinpoint/ConfiguredXOffsetMm", -10.0, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "ftc-run", "Diagnostics/Pinpoint/ConfiguredYOffsetMm", -50.0, timestampUs = tsUs)

                // Motors: FR binding for frames 0..39
                val frAmps = if (i < 40) 4.4 else 1.2
                val frVel = if (i < 40) 360.0 else 1400.0
                for ((name, amps, vel) in listOf(
                    Triple("fl", 1.2, 1400.0),
                    Triple("fr", frAmps, frVel),
                    Triple("rl", 1.3, 1380.0),
                    Triple("rr", 1.1, 1420.0),
                )) {
                    frames += TelemetryFrame(tsMs, "ftc-run", "Hardware/Motors/$name/CurrentAmps", amps, timestampUs = tsUs)
                    frames += TelemetryFrame(tsMs, "ftc-run", "Hardware/Motors/$name/Velocity", vel, timestampUs = tsUs)
                    frames += TelemetryFrame(tsMs, "ftc-run", "Hardware/Motors/$name/Power", 0.7, timestampUs = tsUs)
                }

                // Pure spin around fixed center (0.5, -0.2) with uncompensated pod offset + gentle drift
                // Spin CCW for the first half and CW for the second half so 2x2 OLS separates drift cleanly.
                val driftX = 0.01 * (i * dt)
                val x = 0.5 + trueXOffMeters * cos(heading) - trueYOffMeters * sin(heading) + driftX
                val y = -0.2 + trueXOffMeters * sin(heading) + trueYOffMeters * cos(heading)
                frames += TelemetryFrame(tsMs, "ftc-run", "Drive/Odom_X", x, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "ftc-run", "Drive/Odom_Y", y, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "ftc-run", "Drive/Odom_Heading", heading, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "ftc-run", "Gamepad1/LeftStick_X", 0.0, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "ftc-run", "Gamepad1/LeftStick_Y", 0.0, timestampUs = tsUs)
                val signedOmega = if (i < 40) omega else -omega
                heading += signedOmega * dt
            }
            database.insertTelemetryFrames(frames)

            val summary = service.analyze("ftc-run")

            val drag = summary.findings.firstOrNull { it.id == "ftc-motor-drag-fr" }
            assertNotNull(drag, "Expected FR drag finding in ${summary.findings.map { it.id }}")
            assertTrue(drag.observation.contains("4.4 A"))
            assertFalse(drag.observation.contains("caused by", ignoreCase = true))

            val pp = summary.findings.firstOrNull { it.id == "pinpoint-i2c-health" }
            assertNotNull(pp, "Expected Pinpoint I2C finding in ${summary.findings.map { it.id }}")
            assertEquals(DiagnosticSeverity.URGENT, pp.severity)
            assertTrue(pp.observation.contains("non-healthy Pinpoint status"))
            assertTrue(pp.observation.contains("fallback"))

            val loop = summary.findings.firstOrNull { it.id == "loop-timing-profile" }
            assertNotNull(loop, "Expected loop timing profile finding in ${summary.findings.map { it.id }}")
            // 5/80 frames (6.25%) spiked Pinpoint_ms to 42 ms, making Pinpoint_ms the p95 bottleneck
            assertTrue(loop.observation.contains("Pinpoint_ms"), loop.observation)

            val spin = summary.findings.firstOrNull { it.id == "pinpoint-spin-offset-estimate" }
            assertNotNull(spin, "Expected Pinpoint spin offset finding in ${summary.findings.map { it.id }}")
            assertEquals(DiagnosticSeverity.REVIEW, spin.severity)
            assertTrue(spin.observation.contains("dX = -15.") || spin.observation.contains("dX = -16."), spin.observation)
            assertTrue(spin.observation.contains("dY = -176."), spin.observation)

            val health = summary.ftcTeleOpHealth
            assertNotNull(health, "Expected structured ftcTeleOpHealth snapshot")
            assertEquals(-10.0, health.recordedPinpointXOffsetMm!!, 1e-6)
            assertEquals(-50.0, health.recordedPinpointYOffsetMm!!, 1e-6)
            assertNotNull(health.spinEstimate)
            assertEquals("fr", health.motorDrag.single().motorName)
        }
    }

    @Test
    fun `balanced healthy FTC run produces zero drag, Pinpoint, or high-latency findings`() = runTest {
        withService { database, service ->
            val frames = mutableListOf<TelemetryFrame>()
            for (i in 0 until 40) {
                val tsMs = 2_000L + i * 10L
                val tsUs = tsMs * 1_000L
                frames += TelemetryFrame(tsMs, "healthy-run", "Robot/BatteryVoltage", 12.8, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "healthy-run", "Profiling/LoopTime_ms", 8.2, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "healthy-run", "Profiling/HardwareInputs_ms", 4.1, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "healthy-run", "Profiling/Pinpoint_ms", 2.0, timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "healthy-run", "Drive/Pinpoint_Status", 0.0, stringValue = "HEALTHY", timestampUs = tsUs)
                frames += TelemetryFrame(tsMs, "healthy-run", "Drive/Odometry_Source", 0.0, stringValue = "PINPOINT", timestampUs = tsUs)
                for (name in listOf("fl", "fr", "rl", "rr")) {
                    frames += TelemetryFrame(tsMs, "healthy-run", "Hardware/Motors/$name/CurrentAmps", 1.8, timestampUs = tsUs)
                    frames += TelemetryFrame(tsMs, "healthy-run", "Hardware/Motors/$name/Velocity", 1450.0, timestampUs = tsUs)
                    frames += TelemetryFrame(tsMs, "healthy-run", "Hardware/Motors/$name/Power", 0.7, timestampUs = tsUs)
                }
            }
            database.insertTelemetryFrames(frames)

            val summary = service.analyze("healthy-run")
            assertTrue(summary.findings.isEmpty(), "Expected no findings on healthy run, got ${summary.findings}")
        }
    }

    private suspend fun withService(block: suspend (DatabaseService, DiagnosticCoachService) -> Unit) {
        val dir = Files.createTempDirectory("ares-ftc-coach-test").toFile()
        val database = DatabaseService(dir.resolve("coach.duckdb").absolutePath)
        try {
            block(database, DiagnosticCoachService(database))
        } finally {
            database.close()
            dir.deleteRecursively()
        }
    }
}
