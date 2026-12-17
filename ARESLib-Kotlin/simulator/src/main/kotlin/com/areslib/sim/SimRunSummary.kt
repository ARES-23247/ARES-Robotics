package com.areslib.sim

import com.areslib.math.wrapAngle
import java.io.File
import java.util.Locale
import kotlin.math.sqrt

/** One run's aligned estimator errors (meters, CCW radians) and highest finite drive motor current. */
internal class SimRunSummary {
    private var squaredX = 0.0
    private var squaredY = 0.0
    private var squaredHeading = 0.0
    private var peakAmps = Double.NaN
    private var samples = 0L
    private val shutdownHook = Thread(::write, "ARES-SimSummary")

    fun register() = Runtime.getRuntime().addShutdownHook(shutdownHook)

    fun finish() {
        try {
            if (Runtime.getRuntime().removeShutdownHook(shutdownHook)) write()
        } catch (_: IllegalStateException) {
            // JVM shutdown has already started. The registered hook owns the final write.
        }
    }

    @Synchronized
    fun observeError(dx: Double, dy: Double, headingError: Double) {
        if (!dx.isFinite() || !dy.isFinite() || !headingError.isFinite()) return
        val dh = wrapAngle(headingError)
        squaredX += dx * dx
        squaredY += dy * dy
        squaredHeading += dh * dh
        samples++
    }

    @Synchronized
    fun observeCurrent(amps: Double) {
        if (amps.isFinite() && amps >= 0.0 && (!peakAmps.isFinite() || amps > peakAmps)) peakAmps = amps
    }

    @Synchronized
    fun json(): String {
        fun number(value: Double) = if (value.isFinite()) String.format(Locale.ROOT, "%.5f", value) else "null"
        return listOf(
            "\"rmseX\": " + number(sqrt(squaredX / samples)),
            "\"rmseY\": " + number(sqrt(squaredY / samples)),
            "\"rmseHeading\": " + number(sqrt(squaredHeading / samples)),
            "\"maxCurrentAmps\": " + number(peakAmps),
            "\"sampleCount\": " + samples,
        ).joinToString(",\n  ", "{\n  ", "\n}\n")
    }

    private fun write() {
        try {
            val file = File(System.getProperty(DesktopSimLauncher.SUMMARY_OUTPUT_PROPERTY, "ares_run_summary.json"))
            file.writeText(json())
            println("[Simulator] Wrote run summary to " + file.absolutePath)
        } catch (failure: Exception) {
            System.err.println("Failed to write simulation run summary: " + failure.message)
        }
    }
}
