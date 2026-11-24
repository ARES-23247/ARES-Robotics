package com.ares.analytics.ui.components.runanalysis

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.ares.analytics.service.FtcMotorDragStats
import com.ares.analytics.service.FtcTeleOpHealthSnapshot
import com.ares.analytics.service.GuidedRunAnalysisReport
import com.ares.analytics.service.GuidedRunAnalysisRepository
import com.ares.analytics.service.GuidedRunConfidence
import com.ares.analytics.service.GuidedRunEvidenceContext
import com.ares.analytics.service.LoopProfileStats
import com.ares.analytics.service.LoopStageStats
import com.ares.analytics.service.PinpointHealthStats
import com.ares.analytics.service.PinpointSpinEstimate
import com.ares.analytics.service.RunEvidenceSourceKind
import com.ares.analytics.service.RunSourceEvidence
import com.ares.analytics.service.tuning.ExternalTuningProposal
import com.ares.analytics.service.tuning.TuningParameterKeys
import com.ares.analytics.service.tuning.TuningProposalInbox
import com.ares.analytics.shared.models.League
import com.ares.analytics.shared.models.Session
import com.ares.analytics.shared.models.WorkspaceConfig
import com.ares.analytics.ui.theme.AresTheme
import com.ares.analytics.viewmodel.runanalysis.GuidedRunAnalysisViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class FtcHardwareCalibrationSummaryCardTest {
    private val sampleSnapshot = FtcTeleOpHealthSnapshot(
        motorDrag = listOf(
            FtcMotorDragStats(
                motorName = "fr",
                activeSamples = 60,
                dragSamples = 40,
                avgDragAmps = 4.4,
                avgPeerAmps = 1.2,
                avgDragVel = 360.0,
                avgPeerVel = 1400.0,
                peakAmps = 5.1,
                firstDragUs = 1_000_000L,
                lastDragUs = 1_800_000L,
            ),
        ),
        motorTelemetryPresent = true,
        pinpoint = PinpointHealthStats(
            statusSamples = 80,
            faultSamples = 5,
            fallbackSamples = 5,
            fallbackTransitions = 1,
            firstFaultUs = 1_400_000L,
            peakPinpointMs = 42.0,
            p95PinpointMs = 42.0,
            slowPinpointSamples = 5,
            reportedI2cErrorCount = 5,
        ),
        loopProfile = LoopProfileStats(
            sampleCount = 80,
            p50Ms = 18.0,
            p90Ms = 22.0,
            p99Ms = 55.0,
            peakMs = 55.0,
            firstOverrunUs = 1_400_000L,
            loopTopic = "Profiling/LoopTime_ms",
            stages = listOf(LoopStageStats("Pinpoint_ms", "Profiling/Pinpoint_ms", 5.5, 42.0, 42.0)),
        ),
        spinEstimate = PinpointSpinEstimate(
            deltaXOffsetMm = -15.8,
            deltaYOffsetMm = -176.6,
            orbitRadiusBeforeMm = 200.6,
            orbitRadiusAfterMm = 20.0,
            radiusReductionFraction = 0.90,
            varianceReductionFraction = 0.99,
            sweptDegrees = 720.0,
            sampleCount = 120,
            firstTimestampUs = 1_000_000L,
            poseTopic = "Drive/Odom_X",
        ),
        recordedPinpointXOffsetMm = -2.0,
        recordedPinpointYOffsetMm = -10.0,
    )

    @Test
    fun `summary card renders health tiles, switches baselines, and stages proposed offsets`() = runComposeUiTest {
        var stagedX: Double? = null
        var stagedY: Double? = null
        var stagedLabel: String? = null

        setContent {
            AresTheme {
                FtcHardwareCalibrationSummaryCard(
                    snapshot = sampleSnapshot,
                    projectPinpointXOffsetMm = -15.8,
                    projectPinpointYOffsetMm = -176.6,
                    proposalMessage = null,
                    onStagePinpointProposal = { x, y, label ->
                        stagedX = x
                        stagedY = y
                        stagedLabel = label
                    },
                )
            }
        }

        onNodeWithText("FTC Hardware Health & Pinpoint Calibration").assertIsDisplayed()
        onNodeWithText("CHECK FR").assertIsDisplayed()
        onNodeWithText("REVIEW I2C").assertIsDisplayed()
        onNodeWithText("p50 18.0 ms (56 Hz)").assertIsDisplayed()

        // Default baseline is "Logged from run (-2.0, -10.0 mm)" -> proposed = (-17.8, -186.6)
        onNodeWithText("Stage Pinpoint Offsets in Tuning Studio").performClick()
        assertEquals(-17.8, stagedX!!, 0.05)
        assertEquals(-186.6, stagedY!!, 0.05)
        assertEquals("logged run baseline", stagedLabel)

        // Switching to "Run used 0 mm baseline" proposes raw delta (-15.8, -176.6)
        onNodeWithText("Run used 0 mm baseline").performClick()
        onNodeWithText("Stage Pinpoint Offsets in Tuning Studio").performClick()
        assertEquals(-15.8, stagedX!!, 0.05)
        assertEquals(-176.6, stagedY!!, 0.05)
        assertEquals("0 mm baseline", stagedLabel)
    }

    @Test
    fun `GuidedRunAnalysisViewModel submits ExternalTuningProposal with archived evidence and SHA256`() = runBlocking {
        val workspace = WorkspaceConfig(
            teamId = "23247",
            seasonId = "2025",
            robotId = "swyft",
            league = League.FTC,
            projectPath = "",
        )
        val session = Session(
            sessionId = "session-spin-1",
            teamId = "23247",
            seasonId = "2025",
            robotId = "swyft",
            createdAt = 1_000L,
            durationMs = 30_000L,
        )
        val report = GuidedRunAnalysisReport(
            session = session,
            source = RunSourceEvidence(
                kind = RunEvidenceSourceKind.IMPORTED_FILE,
                explanation = "Imported log",
                sourceName = "teleop_1916.csv.gz",
                decoder = "csv-gzip",
                sha256 = "a".repeat(64),
                archivedLogPath = "logs/imported/teleop_1916.csv.gz",
            ),
            evidenceContext = GuidedRunEvidenceContext("Historical", 1_000L, 31_000L, GuidedRunConfidence.MODERATE, "ok"),
            summary = null,
            metrics = emptyList(),
            alerts = emptyList(),
            findings = emptyList(),
            comparison = null,
            regressions = emptyList(),
            driverReview = null,
            missingSignals = emptyList(),
            limitations = emptyList(),
            nextActions = emptyList(),
            ftcTeleOpHealth = sampleSnapshot,
        )
        val repo = object : GuidedRunAnalysisRepository {
            override suspend fun listWorkspaceSessions(workspace: WorkspaceConfig) = listOf(session)
            override suspend fun analyze(workspace: WorkspaceConfig, sessionId: String) = report
            override suspend fun exportMarkdown(report: GuidedRunAnalysisReport, destination: File) = Unit
        }
        val inbox = TuningProposalInbox()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val vm = GuidedRunAnalysisViewModel(
                service = repo,
                scope = scope,
                tuningProposalInbox = inbox,
            )
            vm.load(workspace)
            withTimeout(5_000) { vm.state.first { it.report != null } }

            var navigated = false
            val queued = vm.stagePinpointOffsetProposal(
                proposedXOffsetMm = -15.84,
                proposedYOffsetMm = -176.62,
                baselineDescription = "0 mm baseline",
                onStaged = { navigated = true },
            )
            assertTrue(queued)
            assertTrue(navigated)
            assertEquals(1, inbox.pendingCount.value)

            var delivered: ExternalTuningProposal? = null
            assertTrue(inbox.deliverNext { proposal -> delivered = proposal; true })
            assertNotNull(delivered)
            assertEquals(-15.8, delivered!!.values[TuningParameterKeys.PINPOINT_X_OFFSET]!!, 1e-6)
            assertEquals(-176.6, delivered!!.values[TuningParameterKeys.PINPOINT_Y_OFFSET]!!, 1e-6)
            assertEquals("logs/imported/teleop_1916.csv.gz", delivered!!.evidencePath)
            assertEquals("a".repeat(64), delivered!!.evidenceSha256)
        } finally {
            scope.cancel()
        }
    }
}
