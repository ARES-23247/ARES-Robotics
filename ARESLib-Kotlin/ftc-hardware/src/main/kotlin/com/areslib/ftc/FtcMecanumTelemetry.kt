package com.areslib.ftc

import com.areslib.ftc.drivetrain.FtcOdometrySource
import com.areslib.ftc.drivetrain.MecanumHardwareIO
import com.areslib.ftc.drivetrain.PinpointIO
import com.areslib.ftc.power.FtcPowerManager
import com.areslib.ftc.telemetry.FtcTelemetryManager
import com.areslib.hardware.sensor.ImuInputs
import com.areslib.telemetry.logDriveMotor
import java.util.Locale
import kotlin.math.abs

/**
 * Zero-GC per-wheel binding / high-current detector for 4-wheel mecanum drivetrains.
 *
 * Flags any wheel sustaining high current (`>= 3.5 A`) while lagging behind the other three
 * actively driven wheels (`< 65%` of their median speed) for at least `500 ms`.
 */
class FtcMotorDragMonitor(
    private val highCurrentThresholdAmps: Double = 3.5,
    private val minActivePower: Double = 0.35,
    private val minPeerMedianTicksPerSec: Double = 450.0,
    private val lagSpeedFraction: Double = 0.65,
    private val sustainDurationMs: Long = 500L,
) {
    private val names = arrayOf("fl", "fr", "rl", "rr")
    private val absPowers = DoubleArray(4)
    private val absVels = DoubleArray(4)
    private val amps = DoubleArray(4)
    private val dragStartMs = LongArray(4) { -1L }

    var peakObservedAmps: Double = 0.0
        private set
    var flaggedMotorName: String? = null
        private set
    var flaggedAmps: Double = 0.0
        private set
    var flaggedVelTicksPerSec: Double = 0.0
        private set
    var flaggedPeerMedianTicksPerSec: Double = 0.0
        private set

    fun update(
        nowMs: Long,
        flPower: Double, frPower: Double, rlPower: Double, rrPower: Double,
        flVel: Double, frVel: Double, rlVel: Double, rrVel: Double,
        flAmps: Double, frAmps: Double, rlAmps: Double, rrAmps: Double,
    ): Boolean {
        absPowers[0] = if (flPower.isFinite()) abs(flPower) else 0.0
        absPowers[1] = if (frPower.isFinite()) abs(frPower) else 0.0
        absPowers[2] = if (rlPower.isFinite()) abs(rlPower) else 0.0
        absPowers[3] = if (rrPower.isFinite()) abs(rrPower) else 0.0
        absVels[0] = if (flVel.isFinite()) abs(flVel) else 0.0
        absVels[1] = if (frVel.isFinite()) abs(frVel) else 0.0
        absVels[2] = if (rlVel.isFinite()) abs(rlVel) else 0.0
        absVels[3] = if (rrVel.isFinite()) abs(rrVel) else 0.0
        amps[0] = if (flAmps.isFinite()) flAmps else 0.0
        amps[1] = if (frAmps.isFinite()) frAmps else 0.0
        amps[2] = if (rlAmps.isFinite()) rlAmps else 0.0
        amps[3] = if (rrAmps.isFinite()) rrAmps else 0.0

        var activeCount = 0
        for (i in 0..3) {
            if (amps[i] > peakObservedAmps) peakObservedAmps = amps[i]
            if (absPowers[i] >= minActivePower) activeCount++
        }
        if (activeCount < 3) {
            for (i in 0..3) dragStartMs[i] = -1L
            return false
        }

        var alertChanged = false
        for (i in 0..3) {
            val peerMedian = medianOfOtherThree(i)
            val isDragging = absPowers[i] >= minActivePower &&
                amps[i] >= highCurrentThresholdAmps &&
                peerMedian >= minPeerMedianTicksPerSec &&
                absVels[i] < peerMedian * lagSpeedFraction
            if (isDragging) {
                val startedAt = dragStartMs[i]
                if (startedAt < 0L || nowMs < startedAt) {
                    dragStartMs[i] = nowMs
                } else if (nowMs - startedAt >= sustainDurationMs) {
                    val prev = flaggedMotorName
                    flaggedMotorName = names[i]
                    flaggedAmps = amps[i]
                    flaggedVelTicksPerSec = absVels[i]
                    flaggedPeerMedianTicksPerSec = peerMedian
                    if (prev != names[i]) alertChanged = true
                }
            } else {
                dragStartMs[i] = -1L
            }
        }
        return alertChanged
    }

    fun formatStatus(): String {
        val motor = flaggedMotorName
        return if (motor != null) {
            String.format(
                Locale.US,
                "WARN: %s dragging (%.1fA, %.0f vs %.0f t/s) - CHECK BINDING",
                motor,
                flaggedAmps,
                flaggedVelTicksPerSec,
                flaggedPeerMedianTicksPerSec,
            )
        } else {
            String.format(Locale.US, "OK (peak %.1fA)", peakObservedAmps)
        }
    }

    private fun medianOfOtherThree(excludedIndex: Int): Double {
        var a = 0.0
        var b = 0.0
        var c = 0.0
        var idx = 0
        for (i in 0..3) {
            if (i == excludedIndex) continue
            when (idx) {
                0 -> a = absVels[i]
                1 -> b = absVels[i]
                else -> c = absVels[i]
            }
            idx++
        }
        return maxOf(minOf(a, b), minOf(maxOf(a, b), c))
    }
}

/** Robot-owned motor, Pinpoint I2C, and Control Hub IMU diagnostics with Driver Station throttle. */
internal class FtcMecanumTelemetry {
    private var lastLocalTelemetryUpdateMs = 0L
    private val dragMonitor = FtcMotorDragMonitor()
    private var pinpointErrorCount = 0
    private var lastPinpointConsecutiveFailures = 0
    private var lastPinpointStatus: PinpointIO.HealthStatus? = null
    private var lastPinpointFaultStatus: PinpointIO.HealthStatus? = null
    private var lastOdometrySource: FtcOdometrySource? = null
    private var lastPublishedPinpointErrorCount = -1
    private var lastPublishedCalibrating = false

    fun publish(
        timestamp: Long,
        telemetryManager: FtcTelemetryManager,
        powerManager: FtcPowerManager,
        mecanumIO: MecanumHardwareIO,
        pinpointIO: PinpointIO? = null,
        odometrySource: FtcOdometrySource = FtcOdometrySource.UNINITIALIZED,
        imuPresent: Boolean = false,
        imuInputs: ImuInputs? = null,
    ) {
        val dragChanged = dragMonitor.update(
            nowMs = timestamp,
            flPower = mecanumIO.flIO.power, frPower = mecanumIO.frIO.power,
            rlPower = mecanumIO.rlIO.power, rrPower = mecanumIO.rrIO.power,
            flVel = mecanumIO.flIO.velocity, frVel = mecanumIO.frIO.velocity,
            rlVel = mecanumIO.rlIO.velocity, rrVel = mecanumIO.rrIO.velocity,
            flAmps = mecanumIO.flIO.currentAmps, frAmps = mecanumIO.frIO.currentAmps,
            rlAmps = mecanumIO.rlIO.currentAmps, rrAmps = mecanumIO.rrIO.currentAmps,
        )

        updatePinpointHealthBanner(telemetryManager, pinpointIO, odometrySource)

        if (dragChanged || timestamp - lastLocalTelemetryUpdateMs >= 100L || timestamp < lastLocalTelemetryUpdateMs) {
            telemetryManager.customDriverStationText["Motor Powers"] = String.format(
                Locale.US,
                "FL:%.2f | FR:%.2f | RL:%.2f | RR:%.2f",
                mecanumIO.flIO.power * mecanumIO.flIO.powerScale,
                mecanumIO.frIO.power * mecanumIO.frIO.powerScale,
                mecanumIO.rlIO.power * mecanumIO.rlIO.powerScale,
                mecanumIO.rrIO.power * mecanumIO.rrIO.powerScale,
            )
            telemetryManager.customDriverStationText["Current Draw"] = if (powerManager.floodgate != null) {
                String.format(Locale.US, "%.1f A (Physical)", powerManager.floodgate.current)
            } else {
                String.format(Locale.US, "%.1f A (Estimated)", powerManager.currentAmps)
            }
            telemetryManager.customDriverStationText["Drive Output Safety"] = if (mecanumIO.outputFaultLatched) {
                "FAULT LATCHED — release controls and run Recover drive after a fault"
            } else {
                "Ready — motor outputs permitted"
            }
            telemetryManager.customDriverStationText["Motor Health"] = dragMonitor.formatStatus()
            if (imuPresent && imuInputs != null) {
                telemetryManager.customDriverStationText["Hub IMU"] = formatHubImuStatus(imuInputs)
            }
            lastLocalTelemetryUpdateMs = timestamp
        }

        telemetryManager.dataLoggingTelemetry.putBoolean("Drive/OutputFaultLatched", mecanumIO.outputFaultLatched)
        telemetryManager.dataLoggingTelemetry.putNumber("Diagnostics/Pinpoint/I2cErrorCount", pinpointErrorCount.toDouble())
        if (pinpointIO != null) {
            telemetryManager.dataLoggingTelemetry.putNumber("Diagnostics/Pinpoint/ConfiguredXOffsetMm", pinpointIO.configuredXOffsetMm)
            telemetryManager.dataLoggingTelemetry.putNumber("Diagnostics/Pinpoint/ConfiguredYOffsetMm", pinpointIO.configuredYOffsetMm)
        }
        telemetryManager.dataLoggingTelemetry.putString("Diagnostics/Motors/FlaggedDragMotor", dragMonitor.flaggedMotorName ?: "")

        telemetryManager.dataLoggingTelemetry.logDriveMotor("fl", mecanumIO.flIO)
        telemetryManager.dataLoggingTelemetry.logDriveMotor("fr", mecanumIO.frIO)
        telemetryManager.dataLoggingTelemetry.logDriveMotor("rl", mecanumIO.rlIO)
        telemetryManager.dataLoggingTelemetry.logDriveMotor("rr", mecanumIO.rrIO)
    }

    private fun updatePinpointHealthBanner(
        telemetryManager: FtcTelemetryManager,
        pinpointIO: PinpointIO?,
        odometrySource: FtcOdometrySource,
    ) {
        if (pinpointIO == null) return
        val status = pinpointIO.healthStatus
        val consecutive = pinpointIO.consecutiveReadFailures
        val startupCalibrating = pinpointIO.isInitialCalibrating()
        val isFaultStatus = !startupCalibrating &&
            status != PinpointIO.HealthStatus.HEALTHY &&
            status != PinpointIO.HealthStatus.STARTING
        if (isFaultStatus && (consecutive > lastPinpointConsecutiveFailures || status != lastPinpointStatus)) {
            pinpointErrorCount++
            lastPinpointFaultStatus = status
        }
        lastPinpointConsecutiveFailures = consecutive

        if (status != lastPinpointStatus ||
            odometrySource != lastOdometrySource ||
            pinpointErrorCount != lastPublishedPinpointErrorCount ||
            startupCalibrating != lastPublishedCalibrating
        ) {
            lastPinpointStatus = status
            lastOdometrySource = odometrySource
            lastPublishedPinpointErrorCount = pinpointErrorCount
            lastPublishedCalibrating = startupCalibrating
            val rejectedSuffix = pinpointIO.lastRejectedDeviceStatus?.let { " ($it)" } ?: ""
            telemetryManager.customDriverStationText["Pinpoint I2C"] = when {
                startupCalibrating -> "CALIBRATING IMU (keep robot still ~1s)"
                odometrySource != FtcOdometrySource.PINPOINT || isFaultStatus ->
                    "BAD I2C! status=$status$rejectedSuffix errors=$pinpointErrorCount [$odometrySource]"
                pinpointErrorCount > 0 ->
                    "WARN: RECOVERED ($pinpointErrorCount I2C glitches, last=$lastPinpointFaultStatus$rejectedSuffix)"
                status == PinpointIO.HealthStatus.STARTING -> "STARTING (keep robot still ~1s)"
                else -> "OK (0 I2C errors)"
            }
        }
    }

    private fun formatHubImuStatus(imuInputs: ImuInputs): String {
        if (imuInputs.timestampMs <= 0L) return "WAITING / NOT DETECTED"
        val pitchDeg = Math.toDegrees(imuInputs.pitchRadians)
        val rollDeg = Math.toDegrees(imuInputs.rollRadians)
        if (!pitchDeg.isFinite() || !rollDeg.isFinite()) return "WAITING / NOT DETECTED"
        return if (abs(pitchDeg) > HUB_IMU_TILT_WARN_DEG || abs(rollDeg) > HUB_IMU_TILT_WARN_DEG) {
            String.format(Locale.US, "TILT/ORIENTATION WARN! pitch=%.1fdeg roll=%.1fdeg", pitchDeg, rollDeg)
        } else {
            String.format(Locale.US, "OK (pitch=%.1fdeg roll=%.1fdeg)", pitchDeg, rollDeg)
        }
    }

    private companion object {
        const val HUB_IMU_TILT_WARN_DEG = 15.0
    }
}
