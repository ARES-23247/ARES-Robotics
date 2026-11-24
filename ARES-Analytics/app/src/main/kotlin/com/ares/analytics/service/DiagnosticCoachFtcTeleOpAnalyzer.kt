package com.ares.analytics.service

import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

data class FtcMotorDragStats(
    val motorName: String,
    val activeSamples: Long,
    val dragSamples: Long,
    val avgDragAmps: Double,
    val avgPeerAmps: Double,
    val avgDragVel: Double,
    val avgPeerVel: Double,
    val peakAmps: Double,
    val firstDragUs: Long,
    val lastDragUs: Long,
) {
    val dragSpanSeconds: Double get() = ((lastDragUs - firstDragUs).coerceAtLeast(0L)) / 1_000_000.0
}

data class PinpointHealthStats(
    val statusSamples: Long,
    val faultSamples: Long,
    val fallbackSamples: Long,
    val fallbackTransitions: Long,
    val firstFaultUs: Long,
    val peakPinpointMs: Double,
    val p95PinpointMs: Double,
    val slowPinpointSamples: Long,
    val reportedI2cErrorCount: Long,
)

data class LoopStageStats(
    val stageName: String,
    val topic: String,
    val meanMs: Double,
    val p95Ms: Double,
    val peakMs: Double,
)

data class LoopProfileStats(
    val sampleCount: Long,
    val p50Ms: Double,
    val p90Ms: Double,
    val p99Ms: Double,
    val peakMs: Double,
    val firstOverrunUs: Long,
    val loopTopic: String,
    val stages: List<LoopStageStats>,
)

data class FtcTeleOpHealthSnapshot(
    val motorDrag: List<FtcMotorDragStats> = emptyList(),
    val motorTelemetryPresent: Boolean = false,
    val pinpoint: PinpointHealthStats? = null,
    val loopProfile: LoopProfileStats? = null,
    val spinEstimate: PinpointSpinEstimate? = null,
    val recordedPinpointXOffsetMm: Double? = null,
    val recordedPinpointYOffsetMm: Double? = null,
) {
    val hasAnyFtcSignals: Boolean
        get() = motorTelemetryPresent ||
            motorDrag.isNotEmpty() ||
            pinpoint != null ||
            (loopProfile != null && loopProfile.sampleCount >= MIN_LOOP_PROFILE_SAMPLES) ||
            spinEstimate != null
}

internal data class FtcTeleOpAnalysisResult(
    val snapshot: FtcTeleOpHealthSnapshot,
    val findings: List<DiagnosticFinding>,
)

internal data class PinpointSpinSufficientStats(
    val sampleCount: Long,
    val sweptRadians: Double,
    val firstTimestampUs: Long,
    val sHh: Double,
    val sHt: Double,
    val sTt: Double,
    val sHDxr: Double,
    val sTDxr: Double,
    val sDxr2: Double,
    val sHDyr: Double,
    val sTDyr: Double,
    val sDyr2: Double,
    val poseTopic: String,
)

data class PinpointSpinEstimate(
    val deltaXOffsetMm: Double,
    val deltaYOffsetMm: Double,
    val orbitRadiusBeforeMm: Double,
    val orbitRadiusAfterMm: Double,
    val radiusReductionFraction: Double,
    val varianceReductionFraction: Double,
    val sweptDegrees: Double,
    val sampleCount: Long,
    val firstTimestampUs: Long,
    val poseTopic: String,
)

/**
 * Solves residual Pinpoint pod-offset corrections from robot-frame differential spin sufficient statistics:
 *
 * `dx_r = -deltaY_m * dh + vx_drift * dt`
 * `dy_r = +deltaX_m * dh + vy_drift * dt`
 *
 * Matches `PinpointIO.setOffsets(xOffsetMm, yOffsetMm)` (`xOffsetMm` = Y-pod fore/aft, `yOffsetMm` = X-pod left/right).
 */
internal fun solvePinpointSpinOffsets(stats: PinpointSpinSufficientStats): PinpointSpinEstimate? {
    if (stats.sampleCount < MIN_SPIN_SAMPLES || stats.sweptRadians < MIN_SPIN_SWEPT_RADIANS) return null
    if (!stats.sHh.isFinite() || stats.sHh <= 1e-6) return null
    val rawSse = stats.sDxr2 + stats.sDyr2
    if (!rawSse.isFinite() || rawSse <= 1e-12) return null

    val det = stats.sHh * stats.sTt - stats.sHt * stats.sHt
    val denom = stats.sHh * stats.sTt
    val useDriftModel = denom.isFinite() && denom > 1e-12 && det.isFinite() && (det / denom) > 0.02
    val aX: Double
    val bX: Double
    val aY: Double
    val bY: Double
    if (useDriftModel) {
        aX = (stats.sTt * stats.sHDxr - stats.sHt * stats.sTDxr) / det
        bX = (stats.sHh * stats.sTDxr - stats.sHt * stats.sHDxr) / det
        aY = (stats.sTt * stats.sHDyr - stats.sHt * stats.sTDyr) / det
        bY = (stats.sHh * stats.sTDyr - stats.sHt * stats.sHDyr) / det
    } else {
        // Steady single-speed spin (dh proportional to dt): solve the well-conditioned 1-parameter pure-spin OLS.
        aX = stats.sHDxr / stats.sHh
        bX = 0.0
        aY = stats.sHDyr / stats.sHh
        bY = 0.0
    }
    if (!aX.isFinite() || !bX.isFinite() || !aY.isFinite() || !bY.isFinite()) return null

    val deltaXOffsetMm = aY * 1_000.0
    val deltaYOffsetMm = -aX * 1_000.0
    if (abs(deltaXOffsetMm) > MAX_PLAUSIBLE_OFFSET_MM || abs(deltaYOffsetMm) > MAX_PLAUSIBLE_OFFSET_MM) return null

    val resSseX = (stats.sDxr2 - (aX * stats.sHDxr + bX * stats.sTDxr)).coerceAtLeast(0.0)
    val resSseY = (stats.sDyr2 - (aY * stats.sHDyr + bY * stats.sTDyr)).coerceAtLeast(0.0)
    val resSse = resSseX + resSseY
    val rBeforeMm = sqrt(rawSse / stats.sHh) * 1_000.0
    val rAfterMm = sqrt(resSse / stats.sHh) * 1_000.0
    if (!rBeforeMm.isFinite() || !rAfterMm.isFinite() || rBeforeMm <= 1e-6) return null

    return PinpointSpinEstimate(
        deltaXOffsetMm = deltaXOffsetMm,
        deltaYOffsetMm = deltaYOffsetMm,
        orbitRadiusBeforeMm = rBeforeMm,
        orbitRadiusAfterMm = rAfterMm,
        radiusReductionFraction = (1.0 - rAfterMm / rBeforeMm).coerceIn(0.0, 1.0),
        varianceReductionFraction = (1.0 - resSse / rawSse).coerceIn(0.0, 1.0),
        sweptDegrees = Math.toDegrees(stats.sweptRadians),
        sampleCount = stats.sampleCount,
        firstTimestampUs = stats.firstTimestampUs,
        poseTopic = stats.poseTopic,
    )
}

internal fun buildFtcTeleOpFindings(
    motorDrag: List<FtcMotorDragStats>,
    pinpoint: PinpointHealthStats?,
    loopProfile: LoopProfileStats?,
    spinEstimate: PinpointSpinEstimate?,
): List<DiagnosticFinding> = buildList {
    for (m in motorDrag) {
        val currentRatio = if (m.avgPeerAmps > 0.1) m.avgDragAmps / m.avgPeerAmps else 0.0
        val speedRatio = if (m.avgPeerVel > 1.0) m.avgDragVel / m.avgPeerVel else 1.0
        val severe = m.dragSpanSeconds >= 2.0 || (speedRatio < 0.55 && currentRatio >= 2.0)
        add(
            DiagnosticFinding(
                id = "ftc-motor-drag-${m.motorName}",
                title = "Drive motor '${m.motorName}' showed high-current speed asymmetry",
                severity = if (severe) DiagnosticSeverity.URGENT else DiagnosticSeverity.REVIEW,
                timestampSeconds = m.firstDragUs / 1_000_000.0,
                observation = "Motor '${m.motorName}' recorded ${m.dragSamples} active-drive samples drawing ${fmt(m.avgDragAmps, 1)} A avg (peak ${fmt(m.peakAmps, 1)} A) vs ${fmt(m.avgPeerAmps, 1)} A peer median while turning at ${fmt(m.avgDragVel, 0)} t/s vs ${fmt(m.avgPeerVel, 0)} t/s peer median (${fmt(speedRatio * 100.0, 0)}% of peer speed).",
                thresholdContext = "ARES screens 4-wheel FTC drive motors sustaining >= 3.0 A, >= 1.6x peer current, and < 75% peer speed while actively driven (|power| >= 0.35). Telemetry asymmetry does not establish a specific mechanical fault.",
                possibleCauses = listOf(
                    "Mechanical binding, rubbing wheel/pod, or misaligned bevel gear or bearing",
                    "Bent shaft, loose set screw, or worn gearbox on the '${m.motorName}' corner",
                    "Loose encoder cable or faulty motor/encoder channel",
                    "Persistent chassis weight imbalance or obstacle contact",
                ),
                verificationSteps = listOf(
                    "Disable the robot and spin the '${m.motorName}' wheel by hand against the other three corners to check for drag",
                    "Inspect the '${m.motorName}' gearbox, shaft collars, bearings, and encoder wiring",
                    "Run a short low-power wheels-off-the-ground spin test and compare all four currents and velocities",
                ),
                topic = "Hardware/Motors/${m.motorName}/CurrentAmps",
            )
        )
    }

    if (pinpoint != null) {
        val hasFailover = pinpoint.fallbackSamples > 0 || pinpoint.fallbackTransitions > 0
        val hasFaults = pinpoint.faultSamples > 0 || pinpoint.reportedI2cErrorCount > 0
        val hasSlowReads = pinpoint.peakPinpointMs >= PINPOINT_SLOW_REVIEW_MS
        if (hasFailover || hasFaults || hasSlowReads) {
            val urgent = hasFailover || pinpoint.faultSamples >= 3 || pinpoint.peakPinpointMs >= PINPOINT_SLOW_URGENT_MS
            val parts = buildList {
                if (pinpoint.faultSamples > 0) add("${pinpoint.faultSamples} non-healthy Pinpoint status sample(s)")
                if (pinpoint.reportedI2cErrorCount > 0) add("${pinpoint.reportedI2cErrorCount} logged Pinpoint I2C error(s)")
                if (hasFailover) add("${pinpoint.fallbackTransitions.coerceAtLeast(1)} fallback transition(s) (${pinpoint.fallbackSamples} fallback samples)")
                if (hasSlowReads) add("Pinpoint read latency peaked at ${fmt(pinpoint.peakPinpointMs, 1)} ms (p95 ${fmt(pinpoint.p95PinpointMs, 1)} ms, ${pinpoint.slowPinpointSamples} samples >= ${PINPOINT_SLOW_REVIEW_MS.toInt()} ms)")
            }
            add(
                DiagnosticFinding(
                    id = "pinpoint-i2c-health",
                    title = "Pinpoint odometry I2C or failover events need review",
                    severity = if (urgent) DiagnosticSeverity.URGENT else DiagnosticSeverity.REVIEW,
                    timestampSeconds = pinpoint.firstFaultUs / 1_000_000.0,
                    observation = parts.joinToString("; ") + ".",
                    thresholdContext = "ARES screens non-healthy Pinpoint status samples, DRIVETRAIN_FALLBACK periods, and Pinpoint I2C reads >= ${PINPOINT_SLOW_REVIEW_MS.toInt()} ms. Recorded I2C interruptions do not isolate wiring vs EMI vs firmware without physical inspection.",
                    possibleCauses = listOf(
                        "Unseated or intermittent 4-pin JST-PH I2C connector at the Pinpoint or Control Hub",
                        "I2C bus EMI/noise from nearby motor power leads or ESD discharge",
                        "Pinpoint firmware older than v3 or missing trimmed bulk-read scope and CRC",
                        "Transient Pinpoint power brownout or mid-match reboot",
                    ),
                    verificationSteps = listOf(
                        "Inspect and firmly reseat both ends of the Pinpoint I2C cable and add strain relief",
                        "Route the I2C cable away from high-current motor leads and confirm chassis ESD grounding",
                        "Verify Pinpoint firmware v3 with ARES trimmed 8-register scope and CRC enabled",
                    ),
                    topic = "Drive/Pinpoint_Status",
                )
            )
        }
    }

    if (loopProfile != null && loopProfile.sampleCount >= MIN_LOOP_PROFILE_SAMPLES) {
        val topStage = loopProfile.stages.maxByOrNull { it.p95Ms }
        val highLatency = loopProfile.p50Ms >= LOOP_P50_REVIEW_MS || loopProfile.p99Ms >= LOOP_P99_REVIEW_MS
        val stageBottleneck = topStage != null && topStage.p95Ms >= STAGE_P95_REVIEW_MS
        if (highLatency || stageBottleneck) {
            val hz = if (loopProfile.p50Ms > 0.1) 1_000.0 / loopProfile.p50Ms else 0.0
            val stageDetail = topStage?.let {
                " Largest profiled stage was ${it.stageName} (mean ${fmt(it.meanMs, 1)} ms, p95 ${fmt(it.p95Ms, 1)} ms, peak ${fmt(it.peakMs, 1)} ms)."
            }.orEmpty()
            add(
                DiagnosticFinding(
                    id = "loop-timing-profile",
                    title = "Control loop timing distribution showed elevated latency",
                    severity = if (loopProfile.p99Ms >= DiagnosticCoachService.LOOP_TIME_URGENT_MS) DiagnosticSeverity.URGENT else DiagnosticSeverity.REVIEW,
                    timestampSeconds = loopProfile.firstOverrunUs / 1_000_000.0,
                    observation = "Across ${loopProfile.sampleCount} recorded loops, period was p50 ${fmt(loopProfile.p50Ms, 1)} ms (${fmt(hz, 0)} Hz), p90 ${fmt(loopProfile.p90Ms, 1)} ms, p99 ${fmt(loopProfile.p99Ms, 1)} ms, peak ${fmt(loopProfile.peakMs, 1)} ms.$stageDetail",
                    thresholdContext = "ARES profiles loop distributions when p50 >= ${LOOP_P50_REVIEW_MS.toInt()} ms, p99 >= ${LOOP_P99_REVIEW_MS.toInt()} ms, or any profiled stage exceeds ${STAGE_P95_REVIEW_MS.toInt()} ms at p95.",
                    possibleCauses = listOf(
                        "Synchronous Lynx motor/sensor I2C or RS485 transactions blocking the control thread",
                        "Unparallelized motor writes (ARES_PHOTON disabled) or uncached hardware reads",
                        "Pinpoint I2C retries or full-register reads inflating sensor latency",
                        "Excessive GC allocations or heavy telemetry formatting inside the control loop",
                    ),
                    verificationSteps = listOf(
                        "Inspect Profiling/HardwareInputs_ms, Profiling/Pinpoint_ms, and Profiling/BulkCacheClear_ms in Replay",
                        "Confirm ARES_PHOTON hub transport and Pinpoint v3 trimmed 8-register scope are active",
                        "Check for per-loop I2C retries or uncached sensor reads in user OpMode code",
                    ),
                    topic = topStage?.topic ?: loopProfile.loopTopic,
                )
            )
        }
    }

    if (spinEstimate != null) {
        val offsetMagMm = hypot(spinEstimate.deltaXOffsetMm, spinEstimate.deltaYOffsetMm)
        val significantOffset = offsetMagMm >= SPIN_OFFSET_REVIEW_MM &&
            spinEstimate.varianceReductionFraction >= MIN_SPIN_VARIANCE_REDUCTION
        if (significantOffset) {
            add(
                DiagnosticFinding(
                    id = "pinpoint-spin-offset-estimate",
                    title = "Offline TeleOp spin analysis suggests Pinpoint pod-offset calibration",
                    severity = DiagnosticSeverity.REVIEW,
                    timestampSeconds = spinEstimate.firstTimestampUs / 1_000_000.0,
                    observation = "From ${spinEstimate.sampleCount} clean pure-spin samples (${fmt(spinEstimate.sweptDegrees, 0)} deg total rotation), estimated residual Pinpoint offset delta is dX = ${fmtSigned(spinEstimate.deltaXOffsetMm, 1)} mm (Y-pod fore/aft), dY = ${fmtSigned(spinEstimate.deltaYOffsetMm, 1)} mm (X-pod left/right), reducing apparent spin orbit radius from ${fmt(spinEstimate.orbitRadiusBeforeMm, 1)} mm to ${fmt(spinEstimate.orbitRadiusAfterMm, 1)} mm (${fmt(spinEstimate.radiusReductionFraction * 100.0, 1)}% collapse, ${fmt(spinEstimate.varianceReductionFraction * 100.0, 1)}% variance explained).",
                    thresholdContext = "Estimated deltas add to the offsets that were active during this recorded run (PinpointIO.setOffsets convention: pinpointXOffsetMm = Y-pod fore/aft, pinpointYOffsetMm = X-pod left/right). TeleOp spin estimates are screening recommendations, not a replacement for a controlled in-place spin verification.",
                    possibleCauses = listOf(
                        "Pinpoint pod offsets still at 0 mm or shifted after chassis/pod mechanical changes",
                        "Swapped X/Y pod offset signs or axes in tuning profile",
                        "Odometry pod wheel slip or chassis scrubbing during turns",
                    ),
                    verificationSteps = listOf(
                        "Add (${fmtSigned(spinEstimate.deltaXOffsetMm, 1)} mm, ${fmtSigned(spinEstimate.deltaYOffsetMm, 1)} mm) to your run's configured pinpointXOffsetMm / pinpointYOffsetMm in Tuning Studio",
                        "Verify physical pod tape-measure distances match the resulting offsets within ~10 mm",
                        "Run a 3-turn CCW + 3-turn CW in-place spin check and confirm reported (X, Y) stays near (0, 0)",
                    ),
                    topic = spinEstimate.poseTopic,
                )
            )
        } else if (spinEstimate.orbitRadiusBeforeMm < SPIN_OFFSET_REVIEW_MM) {
            add(
                DiagnosticFinding(
                    id = "pinpoint-spin-offset-estimate",
                    title = "Offline TeleOp spin check observed small residual Pinpoint orbit",
                    severity = DiagnosticSeverity.INFORMATION,
                    timestampSeconds = spinEstimate.firstTimestampUs / 1_000_000.0,
                    observation = "Across ${spinEstimate.sampleCount} pure-spin samples (${fmt(spinEstimate.sweptDegrees, 0)} deg), residual Pinpoint offset delta was small (dX = ${fmtSigned(spinEstimate.deltaXOffsetMm, 1)} mm, dY = ${fmtSigned(spinEstimate.deltaYOffsetMm, 1)} mm; apparent orbit ${fmt(spinEstimate.orbitRadiusBeforeMm, 1)} mm).",
                    thresholdContext = "Small residual orbit during TeleOp spins is consistent with calibrated pod offsets, though controlled in-place spin verification remains recommended after mechanical changes.",
                    possibleCauses = listOf("Current Pinpoint pod offsets are close to the robot's rotation center"),
                    verificationSteps = listOf("Re-run a quick in-place spin test after any odometry pod remount"),
                    topic = spinEstimate.poseTopic,
                )
            )
        }
    }
}

/** Bounded DuckDB SQL reader for FTC TeleOp log health & Pinpoint spin-offset estimation. */
internal class DiagnosticCoachFtcTeleOpReader(
    private val query: suspend (String, List<Any>) -> QueryResult,
) {
    suspend fun analyze(sessionId: String): FtcTeleOpAnalysisResult {
        val motorDrag = runCatching { readMotorDrag(sessionId) }.getOrDefault(emptyList())
        val motorPresent = motorDrag.isNotEmpty() || runCatching { hasFourWheelDriveMotors(sessionId) }.getOrDefault(false)
        val pinpoint = runCatching { readPinpointHealth(sessionId) }.getOrNull()
        val loopProfile = runCatching { readLoopProfile(sessionId) }.getOrNull()
        val spinEstimate = runCatching { readSpinStats(sessionId)?.let(::solvePinpointSpinOffsets) }.getOrNull()
        val recordedOffsets = runCatching { readRecordedPinpointOffsets(sessionId) }.getOrNull()
        val snapshot = FtcTeleOpHealthSnapshot(
            motorDrag = motorDrag,
            motorTelemetryPresent = motorPresent,
            pinpoint = pinpoint,
            loopProfile = loopProfile,
            spinEstimate = spinEstimate,
            recordedPinpointXOffsetMm = recordedOffsets?.first,
            recordedPinpointYOffsetMm = recordedOffsets?.second,
        )
        val findings = buildFtcTeleOpFindings(motorDrag, pinpoint, loopProfile, spinEstimate)
        return FtcTeleOpAnalysisResult(snapshot = snapshot, findings = findings)
    }

    private suspend fun hasFourWheelDriveMotors(sessionId: String): Boolean {
        val res = query(FOUR_WHEEL_MOTOR_PRESENT_SQL, listOf(sessionId))
        val count = res.rows.firstOrNull()?.firstOrNull()?.toLongOrNull() ?: 0L
        return count >= 4L
    }

    private suspend fun readRecordedPinpointOffsets(sessionId: String): Pair<Double, Double>? {
        val res = query(RECORDED_PINPOINT_OFFSET_SQL, listOf(sessionId))
        val row = res.rows.firstOrNull() ?: return null
        if (row.size < 2) return null
        val x = row[0].toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null
        val y = row[1].toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null
        return x to y
    }

    private suspend fun readMotorDrag(sessionId: String): List<FtcMotorDragStats> {
        val res = query(MOTOR_DRAG_SQL, listOf(sessionId))
        return res.rows.mapNotNull { row ->
            if (row.size < 10 || row[0] == "NULL") return@mapNotNull null
            val dragSamples = row[2].toLongOrNull() ?: return@mapNotNull null
            val firstUs = row[8].toLongOrNull() ?: 0L
            val lastUs = row[9].toLongOrNull() ?: firstUs
            if (dragSamples < MIN_MOTOR_DRAG_SAMPLES && (lastUs - firstUs) < MIN_MOTOR_DRAG_DURATION_US) return@mapNotNull null
            FtcMotorDragStats(
                motorName = row[0],
                activeSamples = row[1].toLongOrNull() ?: dragSamples,
                dragSamples = dragSamples,
                avgDragAmps = row[3].toDoubleOrNull() ?: return@mapNotNull null,
                avgPeerAmps = row[4].toDoubleOrNull() ?: return@mapNotNull null,
                avgDragVel = row[5].toDoubleOrNull() ?: return@mapNotNull null,
                avgPeerVel = row[6].toDoubleOrNull() ?: return@mapNotNull null,
                peakAmps = row[7].toDoubleOrNull() ?: return@mapNotNull null,
                firstDragUs = firstUs,
                lastDragUs = lastUs,
            )
        }
    }

    private suspend fun readPinpointHealth(sessionId: String): PinpointHealthStats? {
        val res = query(PINPOINT_HEALTH_SQL, listOf(sessionId))
        val row = res.rows.firstOrNull() ?: return null
        if (row.size < 9) return null
        val statusSamples = row[0].toLongOrNull() ?: 0L
        val fallbackSamples = row[2].toLongOrNull() ?: 0L
        val peakMs = row[5].toDoubleOrNull() ?: 0.0
        val reportedErrors = row[8].toLongOrNull() ?: 0L
        if (statusSamples == 0L && fallbackSamples == 0L && peakMs <= 0.0 && reportedErrors == 0L) return null
        return PinpointHealthStats(
            statusSamples = statusSamples,
            faultSamples = row[1].toLongOrNull() ?: 0L,
            fallbackSamples = fallbackSamples,
            fallbackTransitions = row[3].toLongOrNull() ?: 0L,
            firstFaultUs = row[4].toLongOrNull() ?: 0L,
            peakPinpointMs = peakMs,
            p95PinpointMs = row[6].toDoubleOrNull() ?: 0.0,
            slowPinpointSamples = row[7].toLongOrNull() ?: 0L,
            reportedI2cErrorCount = reportedErrors,
        )
    }

    private suspend fun readLoopProfile(sessionId: String): LoopProfileStats? {
        val res = query(LOOP_PROFILE_SQL, listOf(sessionId))
        if (res.rows.isEmpty()) return null
        var summary: LoopProfileStats? = null
        val stages = mutableListOf<LoopStageStats>()
        for (row in res.rows) {
            if (row.size < 8) continue
            when (row[0]) {
                "loop" -> {
                    val count = row[2].toLongOrNull() ?: continue
                    val p50 = row[3].toDoubleOrNull() ?: continue
                    val p90 = row[4].toDoubleOrNull() ?: continue
                    val p99 = row[5].toDoubleOrNull() ?: continue
                    val peak = row[6].toDoubleOrNull() ?: continue
                    summary = LoopProfileStats(
                        sampleCount = count,
                        p50Ms = p50,
                        p90Ms = p90,
                        p99Ms = p99,
                        peakMs = peak,
                        firstOverrunUs = row[7].toLongOrNull() ?: 0L,
                        loopTopic = row[1],
                        stages = emptyList(),
                    )
                }
                "stage" -> {
                    val mean = row[3].toDoubleOrNull() ?: continue
                    val p95 = row[4].toDoubleOrNull() ?: continue
                    val peak = row[5].toDoubleOrNull() ?: continue
                    val topic = row[1]
                    val name = topic.substringAfterLast('/')
                    stages += LoopStageStats(name, topic, mean, p95, peak)
                }
            }
        }
        return summary?.copy(stages = stages)
    }

    private suspend fun readSpinStats(sessionId: String): PinpointSpinSufficientStats? {
        val res = query(SPIN_OFFSET_SQL, listOf(sessionId))
        val row = res.rows.firstOrNull() ?: return null
        if (row.size < 13) return null
        val n = row[0].toLongOrNull() ?: return null
        if (n < MIN_SPIN_SAMPLES) return null
        return PinpointSpinSufficientStats(
            sampleCount = n,
            sweptRadians = row[1].toDoubleOrNull() ?: return null,
            firstTimestampUs = row[2].toLongOrNull() ?: 0L,
            sHh = row[3].toDoubleOrNull() ?: return null,
            sHt = row[4].toDoubleOrNull() ?: return null,
            sTt = row[5].toDoubleOrNull() ?: return null,
            sHDxr = row[6].toDoubleOrNull() ?: return null,
            sTDxr = row[7].toDoubleOrNull() ?: return null,
            sDxr2 = row[8].toDoubleOrNull() ?: return null,
            sHDyr = row[9].toDoubleOrNull() ?: return null,
            sTDyr = row[10].toDoubleOrNull() ?: return null,
            sDyr2 = row[11].toDoubleOrNull() ?: return null,
            poseTopic = row[12],
        )
    }
}

private fun fmt(value: Double, decimals: Int): String = String.format(Locale.US, "%.${decimals}f", value)
private fun fmtSigned(value: Double, decimals: Int): String = String.format(Locale.US, "%+.${decimals}f", value)

private const val MIN_MOTOR_DRAG_SAMPLES = 15L
private const val MIN_MOTOR_DRAG_DURATION_US = 500_000L
private const val PINPOINT_SLOW_REVIEW_MS = 15.0
private const val PINPOINT_SLOW_URGENT_MS = 50.0
private const val MIN_LOOP_PROFILE_SAMPLES = 20L
private const val LOOP_P50_REVIEW_MS = 15.0
private const val LOOP_P99_REVIEW_MS = 30.0
private const val STAGE_P95_REVIEW_MS = 12.0
private const val MIN_SPIN_SAMPLES = 25L
private const val MIN_SPIN_SWEPT_RADIANS = 2.0
private const val SPIN_OFFSET_REVIEW_MM = 15.0
private const val MIN_SPIN_VARIANCE_REDUCTION = 0.40
private const val MAX_PLAUSIBLE_OFFSET_MM = 800.0

private val MOTOR_DRAG_SQL = """
    WITH raw AS (
        SELECT timestamp_us, ltrim(key, '/') AS topic, value
        FROM telemetry_frames
        WHERE session_id = ? AND string_value IS NULL AND isfinite(value)
          AND ltrim(key, '/') IN (
            'Hardware/Motors/fl/CurrentAmps','Hardware/Motors/fr/CurrentAmps','Hardware/Motors/rl/CurrentAmps','Hardware/Motors/rr/CurrentAmps',
            'Hardware/Motors/fl/Velocity','Hardware/Motors/fr/Velocity','Hardware/Motors/rl/Velocity','Hardware/Motors/rr/Velocity',
            'Hardware/Motors/fl/Power','Hardware/Motors/fr/Power','Hardware/Motors/rl/Power','Hardware/Motors/rr/Power'
          )
    ),
    pivoted AS (
        SELECT timestamp_us,
            max(CASE WHEN topic = 'Hardware/Motors/fl/CurrentAmps' THEN value END) AS fl_a,
            max(CASE WHEN topic = 'Hardware/Motors/fr/CurrentAmps' THEN value END) AS fr_a,
            max(CASE WHEN topic = 'Hardware/Motors/rl/CurrentAmps' THEN value END) AS rl_a,
            max(CASE WHEN topic = 'Hardware/Motors/rr/CurrentAmps' THEN value END) AS rr_a,
            max(CASE WHEN topic = 'Hardware/Motors/fl/Velocity' THEN abs(value) END) AS fl_v,
            max(CASE WHEN topic = 'Hardware/Motors/fr/Velocity' THEN abs(value) END) AS fr_v,
            max(CASE WHEN topic = 'Hardware/Motors/rl/Velocity' THEN abs(value) END) AS rl_v,
            max(CASE WHEN topic = 'Hardware/Motors/rr/Velocity' THEN abs(value) END) AS rr_v,
            max(CASE WHEN topic = 'Hardware/Motors/fl/Power' THEN abs(value) END) AS fl_p,
            max(CASE WHEN topic = 'Hardware/Motors/fr/Power' THEN abs(value) END) AS fr_p,
            max(CASE WHEN topic = 'Hardware/Motors/rl/Power' THEN abs(value) END) AS rl_p,
            max(CASE WHEN topic = 'Hardware/Motors/rr/Power' THEN abs(value) END) AS rr_p
        FROM raw
        GROUP BY timestamp_us
    ),
    unpivoted AS (
        SELECT timestamp_us, 'fl' AS motor, fl_a AS amps, fl_v AS vel, fl_p AS pwr,
            (fr_a + rl_a + rr_a - least(fr_a, rl_a, rr_a) - greatest(fr_a, rl_a, rr_a)) AS peer_a,
            (fr_v + rl_v + rr_v - least(fr_v, rl_v, rr_v) - greatest(fr_v, rl_v, rr_v)) AS peer_v
        FROM pivoted WHERE fl_a IS NOT NULL AND fr_a IS NOT NULL AND rl_a IS NOT NULL AND rr_a IS NOT NULL
          AND fl_v IS NOT NULL AND fr_v IS NOT NULL AND rl_v IS NOT NULL AND rr_v IS NOT NULL
          AND fl_p IS NOT NULL AND fr_p IS NOT NULL AND rl_p IS NOT NULL AND rr_p IS NOT NULL
          AND (CASE WHEN fl_p >= 0.35 THEN 1 ELSE 0 END + CASE WHEN fr_p >= 0.35 THEN 1 ELSE 0 END + CASE WHEN rl_p >= 0.35 THEN 1 ELSE 0 END + CASE WHEN rr_p >= 0.35 THEN 1 ELSE 0 END) >= 3
        UNION ALL
        SELECT timestamp_us, 'fr', fr_a, fr_v, fr_p,
            (fl_a + rl_a + rr_a - least(fl_a, rl_a, rr_a) - greatest(fl_a, rl_a, rr_a)),
            (fl_v + rl_v + rr_v - least(fl_v, rl_v, rr_v) - greatest(fl_v, rl_v, rr_v))
        FROM pivoted WHERE fl_a IS NOT NULL AND fr_a IS NOT NULL AND rl_a IS NOT NULL AND rr_a IS NOT NULL
          AND fl_v IS NOT NULL AND fr_v IS NOT NULL AND rl_v IS NOT NULL AND rr_v IS NOT NULL
          AND fl_p IS NOT NULL AND fr_p IS NOT NULL AND rl_p IS NOT NULL AND rr_p IS NOT NULL
          AND (CASE WHEN fl_p >= 0.35 THEN 1 ELSE 0 END + CASE WHEN fr_p >= 0.35 THEN 1 ELSE 0 END + CASE WHEN rl_p >= 0.35 THEN 1 ELSE 0 END + CASE WHEN rr_p >= 0.35 THEN 1 ELSE 0 END) >= 3
        UNION ALL
        SELECT timestamp_us, 'rl', rl_a, rl_v, rl_p,
            (fl_a + fr_a + rr_a - least(fl_a, fr_a, rr_a) - greatest(fl_a, fr_a, rr_a)),
            (fl_v + fr_v + rr_v - least(fl_v, fr_v, rr_v) - greatest(fl_v, fr_v, rr_v))
        FROM pivoted WHERE fl_a IS NOT NULL AND fr_a IS NOT NULL AND rl_a IS NOT NULL AND rr_a IS NOT NULL
          AND fl_v IS NOT NULL AND fr_v IS NOT NULL AND rl_v IS NOT NULL AND rr_v IS NOT NULL
          AND fl_p IS NOT NULL AND fr_p IS NOT NULL AND rl_p IS NOT NULL AND rr_p IS NOT NULL
          AND (CASE WHEN fl_p >= 0.35 THEN 1 ELSE 0 END + CASE WHEN fr_p >= 0.35 THEN 1 ELSE 0 END + CASE WHEN rl_p >= 0.35 THEN 1 ELSE 0 END + CASE WHEN rr_p >= 0.35 THEN 1 ELSE 0 END) >= 3
        UNION ALL
        SELECT timestamp_us, 'rr', rr_a, rr_v, rr_p,
            (fl_a + fr_a + rl_a - least(fl_a, fr_a, rl_a) - greatest(fl_a, fr_a, rl_a)),
            (fl_v + fr_v + rl_v - least(fl_v, fr_v, rl_v) - greatest(fl_v, fr_v, rl_v))
        FROM pivoted WHERE fl_a IS NOT NULL AND fr_a IS NOT NULL AND rl_a IS NOT NULL AND rr_a IS NOT NULL
          AND fl_v IS NOT NULL AND fr_v IS NOT NULL AND rl_v IS NOT NULL AND rr_v IS NOT NULL
          AND fl_p IS NOT NULL AND fr_p IS NOT NULL AND rl_p IS NOT NULL AND rr_p IS NOT NULL
          AND (CASE WHEN fl_p >= 0.35 THEN 1 ELSE 0 END + CASE WHEN fr_p >= 0.35 THEN 1 ELSE 0 END + CASE WHEN rl_p >= 0.35 THEN 1 ELSE 0 END + CASE WHEN rr_p >= 0.35 THEN 1 ELSE 0 END) >= 3
    ),
    flagged AS (
        SELECT *,
            (pwr >= 0.35 AND amps >= 3.0 AND amps >= peer_a * 1.6 AND peer_v >= 450.0 AND vel < peer_v * 0.75) AS is_drag
        FROM unpivoted
    )
    SELECT motor,
        count(*) AS active_samples,
        sum(CASE WHEN is_drag THEN 1 ELSE 0 END) AS drag_samples,
        avg(CASE WHEN is_drag THEN amps END) AS avg_drag_amps,
        avg(CASE WHEN is_drag THEN peer_a END) AS avg_peer_amps,
        avg(CASE WHEN is_drag THEN vel END) AS avg_drag_vel,
        avg(CASE WHEN is_drag THEN peer_v END) AS avg_peer_vel,
        max(CASE WHEN is_drag THEN amps END) AS peak_amps,
        min(CASE WHEN is_drag THEN timestamp_us END) AS first_drag_us,
        max(CASE WHEN is_drag THEN timestamp_us END) AS last_drag_us
    FROM flagged
    GROUP BY motor
    HAVING sum(CASE WHEN is_drag THEN 1 ELSE 0 END) > 0
    ORDER BY motor
    LIMIT 8
""".trimIndent()

private val PINPOINT_HEALTH_SQL = """
    WITH src AS (
        SELECT timestamp_us, ltrim(key, '/') AS topic, value, string_value
        FROM telemetry_frames
        WHERE session_id = ? AND ltrim(key, '/') IN (
            'Drive/Pinpoint_Status', 'Drive/Odometry_Source', 'Profiling/Pinpoint_ms', 'Diagnostics/Pinpoint/I2cErrorCount'
        )
    ),
    status_seq AS (
        SELECT timestamp_us, upper(coalesce(string_value, '')) AS st
        FROM src WHERE topic = 'Drive/Pinpoint_Status'
    ),
    first_healthy AS (
        SELECT coalesce(min(timestamp_us), 9223372036854775807) AS ts FROM status_seq WHERE st = 'HEALTHY'
    ),
    faults AS (
        SELECT timestamp_us FROM status_seq, first_healthy
        WHERE st NOT IN ('', 'HEALTHY', 'STARTING')
          AND NOT (st = 'CALIBRATING' AND timestamp_us < first_healthy.ts)
    ),
    odom_seq AS (
        SELECT timestamp_us, upper(coalesce(string_value, '')) AS odom,
            lag(upper(coalesce(string_value, ''))) OVER (ORDER BY timestamp_us) AS prev_odom
        FROM src WHERE topic = 'Drive/Odometry_Source'
    ),
    pp_ms AS (
        SELECT timestamp_us, value FROM src WHERE topic = 'Profiling/Pinpoint_ms' AND string_value IS NULL AND isfinite(value) AND value >= 0
    ),
    i2c_err AS (
        SELECT max(value) AS max_err FROM src WHERE topic = 'Diagnostics/Pinpoint/I2cErrorCount' AND string_value IS NULL AND isfinite(value) AND value >= 0
    )
    SELECT
        (SELECT count(*) FROM status_seq),
        (SELECT count(*) FROM faults),
        (SELECT count(*) FROM odom_seq WHERE odom = 'DRIVETRAIN_FALLBACK'),
        (SELECT count(*) FROM odom_seq WHERE odom = 'DRIVETRAIN_FALLBACK' AND coalesce(prev_odom, '') <> 'DRIVETRAIN_FALLBACK'),
        coalesce(
            least(
                coalesce((SELECT min(timestamp_us) FROM faults), 9223372036854775807),
                coalesce((SELECT min(timestamp_us) FROM odom_seq WHERE odom = 'DRIVETRAIN_FALLBACK'), 9223372036854775807),
                coalesce((SELECT min(timestamp_us) FROM pp_ms WHERE value >= 15.0), 9223372036854775807)
            ), 0
        ),
        coalesce((SELECT max(value) FROM pp_ms), 0.0),
        coalesce((SELECT quantile_cont(value, 0.95) FROM pp_ms), 0.0),
        (SELECT count(*) FROM pp_ms WHERE value >= 15.0),
        coalesce(cast((SELECT max_err FROM i2c_err) AS BIGINT), 0)
""".trimIndent()

private val LOOP_PROFILE_SQL = """
    WITH src AS (
        SELECT timestamp_us, ltrim(key, '/') AS topic, value
        FROM telemetry_frames
        WHERE session_id = ? AND string_value IS NULL AND isfinite(value) AND value >= 0
          AND ltrim(key, '/') IN (
            'Profiling/LoopTime_ms', 'Robot/LoopTimeMs',
            'Profiling/BulkCacheClear_ms', 'Profiling/HardwareInputs_ms', 'Profiling/Pinpoint_ms', 'Profiling/Vision_ms'
          )
    ),
    chosen_loop_topic AS (
        SELECT topic FROM src WHERE topic IN ('Profiling/LoopTime_ms', 'Robot/LoopTimeMs')
        GROUP BY topic ORDER BY CASE WHEN topic = 'Profiling/LoopTime_ms' THEN 0 ELSE 1 END LIMIT 1
    ),
    loop_rows AS (
        SELECT 'loop' AS kind, s.topic, count(*) AS cnt,
            quantile_cont(s.value, 0.50) AS m1, quantile_cont(s.value, 0.90) AS m2,
            quantile_cont(s.value, 0.99) AS m3, max(s.value) AS m4,
            coalesce(min(CASE WHEN s.value >= 25.0 THEN s.timestamp_us END), min(s.timestamp_us)) AS ts_us
        FROM src s JOIN chosen_loop_topic c ON s.topic = c.topic
        GROUP BY s.topic
    ),
    stage_rows AS (
        SELECT 'stage' AS kind, topic, count(*) AS cnt,
            avg(value) AS m1, quantile_cont(value, 0.95) AS m2,
            max(value) AS m3, 0.0 AS m4, 0::BIGINT AS ts_us
        FROM src
        WHERE topic IN ('Profiling/BulkCacheClear_ms', 'Profiling/HardwareInputs_ms', 'Profiling/Pinpoint_ms', 'Profiling/Vision_ms')
        GROUP BY topic
        HAVING count(*) >= 10
    )
    SELECT kind, topic, cnt, m1, m2, m3, m4, ts_us FROM loop_rows
    UNION ALL
    SELECT kind, topic, cnt, m1, m2, m3, m4, ts_us FROM stage_rows
    LIMIT 10
""".trimIndent()

private val SPIN_OFFSET_SQL = """
    WITH src AS (
        SELECT timestamp_us, ltrim(key, '/') AS topic, value, string_value
        FROM telemetry_frames
        WHERE session_id = ? AND ltrim(key, '/') IN (
            'Drive/Odom_X', 'Drive/Odom_Y', 'Drive/Odom_Heading',
            'Drive/Pose_X', 'Drive/Pose_Y', 'Drive/Pose_Heading',
            'Drive/Odometry_Source', 'Drive/Pinpoint_Status',
            'Gamepad1/LeftStick_X', 'Gamepad1/LeftStick_Y'
        )
    ),
    has_odom AS (
        SELECT count(*) > 0 AS use_odom FROM src WHERE topic = 'Drive/Odom_X' AND string_value IS NULL AND isfinite(value)
    ),
    pivoted AS (
        SELECT s.timestamp_us,
            max(CASE WHEN (SELECT use_odom FROM has_odom) AND s.topic = 'Drive/Odom_X' AND s.string_value IS NULL AND isfinite(s.value) THEN s.value
                     WHEN NOT (SELECT use_odom FROM has_odom) AND s.topic = 'Drive/Pose_X' AND s.string_value IS NULL AND isfinite(s.value) THEN s.value END) AS x,
            max(CASE WHEN (SELECT use_odom FROM has_odom) AND s.topic = 'Drive/Odom_Y' AND s.string_value IS NULL AND isfinite(s.value) THEN s.value
                     WHEN NOT (SELECT use_odom FROM has_odom) AND s.topic = 'Drive/Pose_Y' AND s.string_value IS NULL AND isfinite(s.value) THEN s.value END) AS y,
            max(CASE WHEN (SELECT use_odom FROM has_odom) AND s.topic = 'Drive/Odom_Heading' AND s.string_value IS NULL AND isfinite(s.value) THEN s.value
                     WHEN NOT (SELECT use_odom FROM has_odom) AND s.topic = 'Drive/Pose_Heading' AND s.string_value IS NULL AND isfinite(s.value) THEN s.value END) AS h,
            max(CASE WHEN s.topic = 'Drive/Odometry_Source' THEN upper(s.string_value) END) AS odom_src,
            max(CASE WHEN s.topic = 'Drive/Pinpoint_Status' THEN upper(s.string_value) END) AS pp_status,
            max(CASE WHEN s.topic = 'Gamepad1/LeftStick_X' AND s.string_value IS NULL AND isfinite(s.value) THEN s.value END) AS lsx,
            max(CASE WHEN s.topic = 'Gamepad1/LeftStick_Y' AND s.string_value IS NULL AND isfinite(s.value) THEN s.value END) AS lsy
        FROM src s
        GROUP BY s.timestamp_us
    ),
    stepped AS (
        SELECT timestamp_us,
            (timestamp_us - lag(timestamp_us) OVER (ORDER BY timestamp_us)) / 1000000.0 AS dt,
            x - lag(x) OVER (ORDER BY timestamp_us) AS dx,
            y - lag(y) OVER (ORDER BY timestamp_us) AS dy,
            lag(h) OVER (ORDER BY timestamp_us) AS prev_h,
            atan2(sin(h - lag(h) OVER (ORDER BY timestamp_us)), cos(h - lag(h) OVER (ORDER BY timestamp_us))) AS dh,
            odom_src, pp_status, lsx, lsy
        FROM pivoted
        WHERE x IS NOT NULL AND y IS NOT NULL AND h IS NOT NULL
    ),
    robot_frame AS (
        SELECT timestamp_us, dt, dh,
            cos(prev_h + 0.5 * dh) * dx + sin(prev_h + 0.5 * dh) * dy AS dxr,
            -sin(prev_h + 0.5 * dh) * dx + cos(prev_h + 0.5 * dh) * dy AS dyr
        FROM stepped
        WHERE dt BETWEEN 0.002 AND 0.15
          AND abs(dh / dt) >= 0.45
          AND abs(dh) < 0.5
          AND (odom_src IS NULL OR odom_src = 'PINPOINT')
          AND (pp_status IS NULL OR pp_status = 'HEALTHY')
          AND (lsx IS NULL OR abs(lsx) < 0.08)
          AND (lsy IS NULL OR abs(lsy) < 0.08)
    ),
    clean AS (
        SELECT * FROM robot_frame WHERE sqrt(dxr * dxr + dyr * dyr) / dt < 2.0
    )
    SELECT
        count(*) AS n,
        coalesce(sum(abs(dh)), 0.0),
        coalesce(min(timestamp_us), 0),
        coalesce(sum(dh * dh), 0.0),
        coalesce(sum(dh * dt), 0.0),
        coalesce(sum(dt * dt), 0.0),
        coalesce(sum(dh * dxr), 0.0),
        coalesce(sum(dt * dxr), 0.0),
        coalesce(sum(dxr * dxr), 0.0),
        coalesce(sum(dh * dyr), 0.0),
        coalesce(sum(dt * dyr), 0.0),
        coalesce(sum(dyr * dyr), 0.0),
        CASE WHEN (SELECT use_odom FROM has_odom) THEN 'Drive/Odom_X' ELSE 'Drive/Pose_X' END
    FROM clean
""".trimIndent()

private val FOUR_WHEEL_MOTOR_PRESENT_SQL = """
    SELECT count(DISTINCT ltrim(key, '/'))
    FROM telemetry_frames
    WHERE session_id = ? AND string_value IS NULL AND isfinite(value)
      AND ltrim(key, '/') IN (
        'Hardware/Motors/fl/CurrentAmps', 'Hardware/Motors/fr/CurrentAmps',
        'Hardware/Motors/rl/CurrentAmps', 'Hardware/Motors/rr/CurrentAmps'
      )
""".trimIndent()

private val RECORDED_PINPOINT_OFFSET_SQL = """
    WITH latest AS (
        SELECT ltrim(key, '/') AS topic, value,
            row_number() OVER (PARTITION BY ltrim(key, '/') ORDER BY timestamp_us DESC, sample_order DESC) AS rn
        FROM telemetry_frames
        WHERE session_id = ? AND string_value IS NULL AND isfinite(value)
          AND ltrim(key, '/') IN ('Diagnostics/Pinpoint/ConfiguredXOffsetMm', 'Diagnostics/Pinpoint/ConfiguredYOffsetMm')
    )
    SELECT
        max(CASE WHEN topic = 'Diagnostics/Pinpoint/ConfiguredXOffsetMm' AND rn = 1 THEN value END),
        max(CASE WHEN topic = 'Diagnostics/Pinpoint/ConfiguredYOffsetMm' AND rn = 1 THEN value END)
    FROM latest
""".trimIndent()
