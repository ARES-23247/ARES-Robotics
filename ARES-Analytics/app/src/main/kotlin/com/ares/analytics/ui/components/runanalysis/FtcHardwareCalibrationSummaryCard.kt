@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.ares.analytics.ui.components.runanalysis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ares.analytics.service.FtcTeleOpHealthSnapshot
import com.ares.analytics.service.PinpointSpinEstimate
import com.ares.analytics.ui.theme.AresAmber
import com.ares.analytics.ui.theme.AresBorder
import com.ares.analytics.ui.theme.AresCyan
import com.ares.analytics.ui.theme.AresGreen
import com.ares.analytics.ui.theme.AresOnAccent
import com.ares.analytics.ui.theme.AresRed
import com.ares.analytics.ui.theme.AresSurface
import com.ares.analytics.ui.theme.AresSurfaceElevated
import com.ares.analytics.ui.theme.AresTextPrimary
import com.ares.analytics.ui.theme.AresTextSecondary
import com.ares.analytics.ui.theme.AresTextTertiary
import java.util.Locale
import kotlin.math.hypot

enum class PinpointBaselineMode {
    LOGGED_FROM_RUN,
    CURRENT_PROJECT,
    ZERO_BASELINE,
}

data class ResolvedPinpointProposal(
    val baselineMode: PinpointBaselineMode,
    val baselineLabel: String,
    val baselineXOffsetMm: Double,
    val baselineYOffsetMm: Double,
    val proposedXOffsetMm: Double,
    val proposedYOffsetMm: Double,
)

fun defaultPinpointBaselineMode(
    recordedXOffsetMm: Double?,
    recordedYOffsetMm: Double?,
    projectXOffsetMm: Double?,
    projectYOffsetMm: Double?,
): PinpointBaselineMode = when {
    recordedXOffsetMm != null && recordedYOffsetMm != null -> PinpointBaselineMode.LOGGED_FROM_RUN
    projectXOffsetMm != null && projectYOffsetMm != null -> PinpointBaselineMode.CURRENT_PROJECT
    else -> PinpointBaselineMode.ZERO_BASELINE
}

fun resolvePinpointProposal(
    spinEstimate: PinpointSpinEstimate,
    mode: PinpointBaselineMode,
    recordedXOffsetMm: Double?,
    recordedYOffsetMm: Double?,
    projectXOffsetMm: Double?,
    projectYOffsetMm: Double?,
): ResolvedPinpointProposal {
    val (label, baseX, baseY) = when (mode) {
        PinpointBaselineMode.LOGGED_FROM_RUN -> Triple(
            "logged run baseline",
            recordedXOffsetMm ?: 0.0,
            recordedYOffsetMm ?: 0.0,
        )
        PinpointBaselineMode.CURRENT_PROJECT -> Triple(
            "current .ares project baseline",
            projectXOffsetMm ?: 0.0,
            projectYOffsetMm ?: 0.0,
        )
        PinpointBaselineMode.ZERO_BASELINE -> Triple(
            "0 mm baseline",
            0.0,
            0.0,
        )
    }
    return ResolvedPinpointProposal(
        baselineMode = mode,
        baselineLabel = label,
        baselineXOffsetMm = baseX,
        baselineYOffsetMm = baseY,
        proposedXOffsetMm = baseX + spinEstimate.deltaXOffsetMm,
        proposedYOffsetMm = baseY + spinEstimate.deltaYOffsetMm,
    )
}

@Composable
fun FtcHardwareCalibrationSummaryCard(
    snapshot: FtcTeleOpHealthSnapshot,
    projectPinpointXOffsetMm: Double?,
    projectPinpointYOffsetMm: Double?,
    proposalMessage: String?,
    onStagePinpointProposal: (proposedXOffsetMm: Double, proposedYOffsetMm: Double, baselineLabel: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = AresSurface),
        border = BorderStroke(1.dp, AresBorder),
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Default.Build, contentDescription = null, tint = AresCyan, modifier = Modifier.size(20.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "FTC Hardware Health & Pinpoint Calibration",
                        color = AresTextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "Automated telemetry screening from this recorded run; verify mechanically before match use.",
                        color = AresTextSecondary,
                        fontSize = 12.sp,
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MotorHealthTile(snapshot, Modifier.weight(1f))
                PinpointHealthTile(snapshot, Modifier.weight(1f))
                LoopTimingTile(snapshot, Modifier.weight(1f))
            }

            snapshot.spinEstimate?.let { spin ->
                HorizontalDivider(color = AresBorder)
                OfflinePinpointSpinSection(
                    spin = spin,
                    recordedXOffsetMm = snapshot.recordedPinpointXOffsetMm,
                    recordedYOffsetMm = snapshot.recordedPinpointYOffsetMm,
                    projectXOffsetMm = projectPinpointXOffsetMm,
                    projectYOffsetMm = projectPinpointYOffsetMm,
                    proposalMessage = proposalMessage,
                    onStagePinpointProposal = onStagePinpointProposal,
                )
            }
        }
    }
}

@Composable
private fun MotorHealthTile(snapshot: FtcTeleOpHealthSnapshot, modifier: Modifier) {
    val worst = snapshot.motorDrag.maxByOrNull { it.avgDragAmps }
    val (statusText, accent, detail) = when {
        worst != null -> {
            val speedPct = if (worst.avgPeerVel > 1.0) (worst.avgDragVel / worst.avgPeerVel) * 100.0 else 0.0
            Triple(
                "CHECK ${worst.motorName.uppercase(Locale.US)}",
                AresRed,
                String.format(Locale.US, "%.1f A vs %.1f A peers (%.0f%% speed)", worst.avgDragAmps, worst.avgPeerAmps, speedPct),
            )
        }
        snapshot.motorTelemetryPresent -> Triple(
            "BALANCED",
            AresGreen,
            "4 drive motors tracked · no sustained drag asymmetry",
        )
        else -> Triple("N/A", AresTextTertiary, "4-wheel motor current/velocity not logged")
    }
    HealthTile("Motor Health", statusText, detail, accent, modifier)
}

@Composable
private fun PinpointHealthTile(snapshot: FtcTeleOpHealthSnapshot, modifier: Modifier) {
    val pp = snapshot.pinpoint
    val (statusText, accent, detail) = when {
        pp == null -> Triple("N/A", AresTextTertiary, "Pinpoint telemetry not recorded")
        pp.fallbackSamples > 0 || pp.faultSamples >= 3 || pp.peakPinpointMs >= 50.0 -> Triple(
            "REVIEW I2C",
            AresRed,
            String.format(
                Locale.US,
                "%d faults · %d failovers · %.1f ms peak",
                pp.faultSamples + pp.reportedI2cErrorCount,
                pp.fallbackTransitions.coerceAtLeast(if (pp.fallbackSamples > 0) 1 else 0),
                pp.peakPinpointMs,
            ),
        )
        pp.faultSamples > 0 || pp.reportedI2cErrorCount > 0 || pp.peakPinpointMs >= 15.0 -> Triple(
            "WATCH I2C",
            AresAmber,
            String.format(Locale.US, "%d glitch(es) · %.1f ms peak", pp.faultSamples + pp.reportedI2cErrorCount, pp.peakPinpointMs),
        )
        else -> Triple(
            "HEALTHY",
            AresGreen,
            String.format(Locale.US, "0 faults · 0 failovers · %.1f ms peak", pp.peakPinpointMs),
        )
    }
    HealthTile("Pinpoint I2C", statusText, detail, accent, modifier)
}

@Composable
private fun LoopTimingTile(snapshot: FtcTeleOpHealthSnapshot, modifier: Modifier) {
    val loop = snapshot.loopProfile
    val (statusText, accent, detail) = if (loop == null) {
        Triple("N/A", AresTextTertiary, "Loop profiling not recorded")
    } else {
        val hz = if (loop.p50Ms > 0.1) 1_000.0 / loop.p50Ms else 0.0
        val color = when {
            loop.p99Ms >= 50.0 -> AresRed
            loop.p50Ms >= 15.0 || loop.p99Ms >= 30.0 -> AresAmber
            else -> AresGreen
        }
        val topStage = loop.stages.maxByOrNull { it.p95Ms }
        val stageNote = topStage?.let { String.format(Locale.US, " · top %s (%.1f ms p95)", it.stageName, it.p95Ms) }.orEmpty()
        Triple(
            String.format(Locale.US, "p50 %.1f ms (%.0f Hz)", loop.p50Ms, hz),
            color,
            String.format(Locale.US, "p90 %.1f ms · p99 %.1f ms%s", loop.p90Ms, loop.p99Ms, stageNote),
        )
    }
    HealthTile("Loop Timing", statusText, detail, accent, modifier)
}

@Composable
private fun HealthTile(title: String, status: String, detail: String, accent: Color, modifier: Modifier) {
    Surface(
        modifier = modifier,
        color = AresSurfaceElevated,
        shape = RoundedCornerShape(9.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = AresTextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(
                    imageVector = if (accent == AresGreen) Icons.Default.CheckCircle else Icons.Default.Warning,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(15.dp),
                )
                Text(status, color = accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
            Text(detail, color = AresTextSecondary, fontSize = 11.sp, lineHeight = 15.sp)
        }
    }
}

@Composable
private fun OfflinePinpointSpinSection(
    spin: PinpointSpinEstimate,
    recordedXOffsetMm: Double?,
    recordedYOffsetMm: Double?,
    projectXOffsetMm: Double?,
    projectYOffsetMm: Double?,
    proposalMessage: String?,
    onStagePinpointProposal: (Double, Double, String) -> Unit,
) {
    val hasRecorded = recordedXOffsetMm != null && recordedYOffsetMm != null
    val hasProject = projectXOffsetMm != null && projectYOffsetMm != null
    var baselineMode by remember(spin.firstTimestampUs, recordedXOffsetMm, recordedYOffsetMm, projectXOffsetMm, projectYOffsetMm) {
        mutableStateOf(
            defaultPinpointBaselineMode(recordedXOffsetMm, recordedYOffsetMm, projectXOffsetMm, projectYOffsetMm)
        )
    }
    val resolved = resolvePinpointProposal(
        spinEstimate = spin,
        mode = baselineMode,
        recordedXOffsetMm = recordedXOffsetMm,
        recordedYOffsetMm = recordedYOffsetMm,
        projectXOffsetMm = projectXOffsetMm,
        projectYOffsetMm = projectYOffsetMm,
    )
    val deltaMagMm = hypot(spin.deltaXOffsetMm, spin.deltaYOffsetMm)

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Offline Pinpoint Spin-Offset Calibration",
            color = AresCyan,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            String.format(
                Locale.US,
                "Analyzed %d clean pure-spin frames (%.0f° rotation). Residual offset delta: dX = %+.1f mm, dY = %+.1f mm — collapses spin orbit from %.1f mm to %.1f mm (%.1f%% reduction).",
                spin.sampleCount,
                spin.sweptDegrees,
                spin.deltaXOffsetMm,
                spin.deltaYOffsetMm,
                spin.orbitRadiusBeforeMm,
                spin.orbitRadiusAfterMm,
                spin.radiusReductionFraction * 100.0,
            ),
            color = AresTextPrimary,
            fontSize = 12.sp,
            lineHeight = 18.sp,
        )

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (hasRecorded) {
                FilterChip(
                    selected = baselineMode == PinpointBaselineMode.LOGGED_FROM_RUN,
                    onClick = { baselineMode = PinpointBaselineMode.LOGGED_FROM_RUN },
                    label = {
                        Text(
                            String.format(Locale.US, "Logged from run (%.1f, %.1f mm)", recordedXOffsetMm, recordedYOffsetMm),
                            fontSize = 11.sp,
                        )
                    },
                )
            }
            if (hasProject) {
                FilterChip(
                    selected = baselineMode == PinpointBaselineMode.CURRENT_PROJECT,
                    onClick = { baselineMode = PinpointBaselineMode.CURRENT_PROJECT },
                    label = {
                        Text(
                            String.format(Locale.US, "Current .ares project (%.1f, %.1f mm)", projectXOffsetMm, projectYOffsetMm),
                            fontSize = 11.sp,
                        )
                    },
                )
            }
            FilterChip(
                selected = baselineMode == PinpointBaselineMode.ZERO_BASELINE,
                onClick = { baselineMode = PinpointBaselineMode.ZERO_BASELINE },
                label = { Text("Run used 0 mm baseline", fontSize = 11.sp) },
            )
        }

        Surface(
            color = AresSurfaceElevated,
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(1.dp, AresBorder),
        ) {
            Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    String.format(
                        Locale.US,
                        "pinpointXOffsetMm (Y-pod fore/aft):  %+.1f mm  →  %+.1f mm",
                        resolved.baselineXOffsetMm,
                        resolved.proposedXOffsetMm,
                    ),
                    color = AresTextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
                Text(
                    String.format(
                        Locale.US,
                        "pinpointYOffsetMm (X-pod left/right): %+.1f mm  →  %+.1f mm",
                        resolved.baselineYOffsetMm,
                        resolved.proposedYOffsetMm,
                    ),
                    color = AresTextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
            }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Button(
                onClick = {
                    onStagePinpointProposal(
                        resolved.proposedXOffsetMm,
                        resolved.proposedYOffsetMm,
                        resolved.baselineLabel,
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = AresCyan, contentColor = AresOnAccent),
            ) {
                Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    if (deltaMagMm >= 15.0) "Stage Pinpoint Offsets in Tuning Studio" else "Stage Fine-Tuned Offsets in Tuning Studio",
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        proposalMessage?.let { msg ->
            Text(msg, color = AresGreen, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
    }
}
