package com.ares.analytics.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.*
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ares.analytics.service.*
import com.ares.analytics.service.ImportArchiveEntry
import com.ares.analytics.service.hardware.HardwareSetupService
import com.ares.analytics.service.project.persistence.ProjectMetadataRepository
import com.ares.analytics.service.tuning.TuningProfileRepository
import com.ares.analytics.shared.*
import com.ares.analytics.shared.models.*
import com.ares.analytics.ui.components.dashboard.*
import com.ares.analytics.ui.components.icon
import com.ares.analytics.ui.theme.*
import com.ares.analytics.ui.theme.AresAmber
import com.ares.analytics.ui.theme.AresBackground
import com.ares.analytics.ui.theme.AresBorder
import com.ares.analytics.ui.theme.AresCyan
import com.ares.analytics.ui.theme.AresError
import com.ares.analytics.ui.theme.AresGreen
import com.ares.analytics.ui.theme.AresOnAccent
import com.ares.analytics.ui.theme.AresSurface
import com.ares.analytics.ui.theme.AresSurfaceElevated
import com.ares.analytics.ui.theme.AresTextPrimary
import com.ares.analytics.ui.theme.AresTextSecondary
import com.ares.analytics.ui.theme.AresTextTertiary
import com.ares.analytics.ui.util.AresFormatters
import com.ares.analytics.ui.util.DesktopFileChoosers
import com.ares.analytics.viewmodel.DashboardIntent
import com.ares.analytics.viewmodel.DashboardViewModel
import com.ares.analytics.viewmodel.ImportCenterIntent
import com.ares.analytics.viewmodel.ImportCenterViewModel
import com.areslib.project.requireXrpRuntimeOptions
import com.areslib.tuning.TuningParameterDeclaration
import java.io.File
import kotlinx.coroutines.launch

/**
 * Primary telemetry analytics dashboard screen displaying real-time robot visualization cards.
 *
 * Coordinates live telemetry streams over NT4 (`ARES/EstimatedPose`, `Drive/Pose_X`, `Drive/Pose_Y`, `Drive/Pose_Heading`),
 * rendering Mecanum drive motor currents ($A$) / powers ($-1.0 \dots 1.0$), 2D field canvas trajectories, system alerts, and AI strategy advice.
 *
 * ### Field Canvas Axis Coordinate Transform:
 * - $\text{canvasX} = \left(-\frac{\text{fieldY}}{\text{fieldWidth}} + 0.5\right) \times \text{canvasWidth}$
 * - $\text{canvasY} = \left(-\frac{\text{fieldX}}{\text{fieldHeight}} + 0.5\right) \times \text{canvasHeight}$
 * - Robot icon heading angle rotation offset: $-90^\circ$
 *
 * @param viewModel State manager [DashboardViewModel] for dashboard actions.
 * @param services Typed dependencies owned by the dashboard feature.
 * @param currentConfig Active workspace configuration settings.
 *
 * @see FieldViewerViewModel
 * @see MecanumVisualizer
 */
import com.ares.analytics.domain.navigation.NavigationTarget
import com.ares.analytics.ui.components.dashboard.DashboardMissionHeader
import com.ares.analytics.ui.components.dashboard.DashboardMissionSnapshot

internal data class DashboardFeatureServices(
    val widgets: DashboardWidgetServices,
    val simulator: SimulatorProcessService,
    val tuningProfiles: TuningProfileRepository,
)

@Composable
internal fun DashboardScreen(
    viewModel: DashboardViewModel,
    services: DashboardFeatureServices,
    currentConfig: WorkspaceConfig,
    isRobotLinkConnected: Boolean,
    isLocalSimulatorSelected: Boolean,
    isSimulatorLaunchPreparationRunning: Boolean,
    simulatorLaunchRequiresVerification: Boolean,
    canLaunchSimulator: Boolean,
    simulatorLaunchDisabledReason: String?,
    onLaunchSimulator: () -> Unit,
    matches: List<MatchInfo>,
    onForensicsCompleted: (ForensicsResponse) -> Unit,
    onSelectMatch: (MatchInfo, String) -> Unit,
    reloadTrigger: Int,
    onImportSuccess: () -> Unit,
    onRunRecorded: () -> Unit,
    onNavigate: (NavigationTarget) -> Unit = {},
    onOpenKeybindings: () -> Unit = {},
    onOpenRunHistory: () -> Unit = {},
    onOpenHelp: () -> Unit = {},
    onMissionSnapshotChanged: (DashboardMissionSnapshot) -> Unit = {},
    liveRobotIp: String = "127.0.0.1",
    hardwareSetupService: HardwareSetupService? = null,
) {
    val state by viewModel.state.collectAsState()
    val scope = rememberCoroutineScope()
    val liveServices = services.widgets.live
    val gamepad1State by liveServices.gamepadService.gamepad1State.collectAsState()
    val replayServices = services.widgets.replay
    var newLayoutName by remember { mutableStateOf("") }
    var offlineGuideDismissed by remember { mutableStateOf(false) }
    val simulatorState by services.simulator.state.collectAsState()
    val isSimRunning = simulatorState.running
    val isLocalSimulator = isLocalSimulatorSelected
    val healthSnapshot by liveServices.dashboardHealthService.health.collectAsState()
    val frameRateHz = healthSnapshot.ingestFramesPerSecond
    val isReplayActive by liveServices.nt4ClientService.isReplayActive.collectAsState()
    val replayEngine = replayServices.replayEngineService
    val replayState by replayEngine.state.collectAsState()
    val replayFrame by replayEngine.currentFrame.collectAsState()
    val replaySessionStart by replayEngine.sessionStartTimestampMs.collectAsState()
    val liveRecording by liveServices.nt4ClientService.currentSession.collectAsState()
    val liveSessionId = liveRecording?.sessionId ?: Nt4ClientService.LIVE_SESSION_ID
    val isReplayMode = state.primarySessionId != null || isReplayActive
    val displayedReplayFrame = selectDashboardReplayFrame(replayFrame, state.primarySessionId, isReplayActive)
    val tuningDeclarations by produceState<List<TuningParameterDeclaration>>(emptyList(), currentConfig.projectPath) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            services.tuningProfiles.load(currentConfig.projectPath).getOrNull()?.catalog.orEmpty()
        }
    }
    val xrpBrownoutThresholdVolts by produceState<Double?>(null, currentConfig.league, currentConfig.projectPath) {
        value = if (currentConfig.league == League.XRP) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    ProjectMetadataRepository().load(currentConfig.projectPath).getOrNull()
                        ?.requireXrpRuntimeOptions()
                        ?.brownoutThresholdVolts
                }.getOrNull()
            }
        } else {
            null
        }
    }

    val controllerHealth = rememberControllerHealth(
        liveServices.nt4ClientService, displayedReplayFrame, isReplayMode, isRobotLinkConnected,
    )

    // Replay integration
    val selectedSessionForDisposal by rememberUpdatedState(state.primarySessionId)
    val alertPopups = rememberDashboardAlertPopups(
        state.alerts, liveSessionId, isRobotLinkConnected && !isReplayMode,
    )

    // Load replay session when primarySessionId changes
    LaunchedEffect(state.primarySessionId, state.replayEvidenceTarget?.requestId) {
        val sessionId = state.primarySessionId
        if (sessionId != null) {
            liveServices.nt4ClientService.isReplayActive.value = true
            if (replayEngine.sessionInfo.value?.sessionId != sessionId || replayEngine.currentFrame.value == null) {
                replayEngine.loadSession(sessionId)
            }
            state.replayEvidenceTarget
                ?.takeIf { it.sessionId == sessionId }
                ?.let { target ->
                    replayEngine.seekToTimestamp(target.timestampMs)
                    viewModel.onIntent(DashboardIntent.ConsumeReplayEvidenceTarget(target.requestId))
                }
        } else {
            replayEngine.stop()
            if (state.sessionMode != SessionMode.LIVE_REWIND) {
                liveServices.nt4ClientService.isReplayActive.value = false
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            // Replay state survives navigation, but non-dashboard screens return to live UI data.
            // Coming back reselects the same immutable snapshot without reloading or losing place.
            if (selectedSessionForDisposal != null) {
                liveServices.nt4ClientService.isReplayActive.value = false
            }
        }
    }

    LaunchedEffect(state.importSuccess) {
        if (state.importSuccess) {
            onImportSuccess()
            viewModel.onIntent(DashboardIntent.ClearImportSuccess)
        }
    }

    val missionSnapshot = DashboardMissionSnapshot(
        workspace = currentConfig,
        isConnected = isRobotLinkConnected,
        isLocalSimulator = isLocalSimulator,
        isSimulatorRunning = isSimRunning,
        isReplayActive = isReplayActive || isReplayMode,
        primarySessionId = state.primarySessionId,
        loopTimeMs = controllerHealth.snapshot.loopTimeMs,
        batteryVoltage = controllerHealth.snapshot.batteryVoltage,
        brownoutCount = controllerHealth.snapshot.brownoutCount,
        loopOverruns = controllerHealth.snapshot.loopOverruns,
        xrpBrownoutThresholdVolts = xrpBrownoutThresholdVolts,
        activeAlerts = state.alerts,
        liveSessionId = liveSessionId,
        frameRateHz = frameRateHz,
        lastUpdateAgeMs = controllerHealth.lastUpdateAgeMs,
        hostIp = if (isLocalSimulator) "127.0.0.1" else liveRobotIp
    )

    LaunchedEffect(missionSnapshot) {
        onMissionSnapshotChanged(missionSnapshot)
    }
    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {

        if (currentConfig.league == League.XRP) {
            XrpSimulatorControlBar(
                xrpLink = liveServices.xrpLinkService,
                keyboardDriveState = liveServices.keyboardDriveState,
                projectPath = currentConfig.projectPath,
                isConnected = isXrpHostConnectedForMode(
                    isRobotLinkConnected = isRobotLinkConnected,
                    isLocalSimulator = isLocalSimulator,
                    xrpServerHost = liveServices.xrpLinkService.serverHost,
                ),
                isSimulatorProcessRunning = isSimRunning,
                isLaunchPreparationRunning = isSimulatorLaunchPreparationRunning,
                canLaunchSimulator = canLaunchSimulator,
                simulatorLaunchDisabledReason = simulatorLaunchDisabledReason,
                onLaunchSimulator = onLaunchSimulator,
                isLocalSimulator = isLocalSimulator,
                liveHostIp = liveRobotIp,
                gamepadConnected = gamepad1State.connected,
                hardwareSetupService = hardwareSetupService,
                onOpenHardwareSetup = { onNavigate(NavigationTarget.HARDWARE_SETUP) },
                modifier = Modifier.fillMaxWidth(),
            )
        } else if (isLocalSimulator) {
            LocalSimulatorControlBar(
                nt4Client = liveServices.nt4ClientService,
                keyboardDriveState = liveServices.keyboardDriveState,
                league = currentConfig.league,
                teamId = currentConfig.teamId,
                seasonId = currentConfig.seasonId,
                robotId = currentConfig.robotId,
                projectPath = currentConfig.projectPath,
                isConnected = isRobotLinkConnected && isLoopbackDriveControlHost(liveServices.nt4ClientService.serverIp),
                isSimulatorProcessRunning = isSimRunning,
                isLaunchPreparationRunning = isSimulatorLaunchPreparationRunning,
                launchRequiresVerification = simulatorLaunchRequiresVerification,
                canLaunchSimulator = canLaunchSimulator,
                simulatorLaunchDisabledReason = simulatorLaunchDisabledReason,
                onLaunchSimulator = onLaunchSimulator,
                onRecordingSaved = onRunRecorded,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (shouldShowDashboardOfflineGuide(isRobotLinkConnected, state.primarySessionId, offlineGuideDismissed)) {
            DashboardOfflineGuide(
                onOpenRunHistory = onOpenRunHistory,
                onOpenHelp = onOpenHelp,
                onDismiss = { offlineGuideDismissed = true },
                onLaunchLocalSimulator = onLaunchSimulator,
                isLocalSimulatorSelected = isLocalSimulator,
                canLaunchSimulator = canLaunchSimulator,
                isLaunchPreparationRunning = isSimulatorLaunchPreparationRunning,
            )
        }

        // Configurable widgets area
        val layout = state.currentLayout
        if (layout != null) {
            DashboardWidgetHost(
                layout = layout,
                services = services.widgets,
                workspace = currentConfig,
                isRobotLinkConnected = isRobotLinkConnected,
                xrpBrownoutThresholdVolts = xrpBrownoutThresholdVolts,
                dashboardState = state,
                replayFrame = displayedReplayFrame,
                controllerHealth = controllerHealth,
                replaySessionStartMs = replaySessionStart,
                matches = matches,
                tuningDeclarations = tuningDeclarations,
                reloadTrigger = reloadTrigger,
                onForensicsCompleted = onForensicsCompleted,
                onSelectMatch = onSelectMatch,
                onSelectPrimarySession = { viewModel.onIntent(DashboardIntent.SelectPrimarySession(it)) },
                onSelectCompareSession = { viewModel.onIntent(DashboardIntent.SelectCompareSession(it)) },
                onOpenKeybindings = onOpenKeybindings,
                onUpdateProperties = { widget, newProperties ->
                    viewModel.onIntent(DashboardIntent.UpdateLayout(layout.widgets.map {
                        if (it.id == widget.id) it.copy(properties = newProperties) else it
                    }))
                },
                onLayoutChanged = { viewModel.onIntent(DashboardIntent.UpdateLayout(it)) },
                onRemoveWidget = { viewModel.onIntent(DashboardIntent.RemoveWidget(it)) },
                onNavigateToTuning = { onNavigate(NavigationTarget.TUNING) },
                onSeekReplayTimestamp = { targetMs ->
                    scope.launch { replayEngine.seekToTimestamp(targetMs) }
                },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }

        // Timeline Scrubber Bar

        if (state.primarySessionId != null || isRobotLinkConnected) {
            ReplayTimelineScrubber(
                replayEngine = replayEngine,
                replayState = replayState,
                isLiveConnection = state.primarySessionId == null && isRobotLinkConnected,
                isReplayActive = isReplayActive,
                sessionMode = state.sessionMode,
                sessionId = state.primarySessionId,
                alerts = state.alerts,
                onSnapToRealtime = {
                    scope.launch {
                        liveServices.nt4ClientService.isReplayActive.value = false
                        viewModel.onIntent(DashboardIntent.SetSessionMode(SessionMode.LIVE_STREAMING))
                        replayEngine.stop()
                    }
                },
                onScrubLive = { pct ->
                    scope.launch {
                        liveServices.nt4ClientService.isReplayActive.value = true
                        viewModel.onIntent(DashboardIntent.SetSessionMode(SessionMode.LIVE_REWIND))
                        replayEngine.loadSession("live-telemetry")
                        replayEngine.scrubTo(pct)
                    }
                },
                onPauseLive = {
                    scope.launch {
                        liveServices.nt4ClientService.isReplayActive.value = true
                        viewModel.onIntent(DashboardIntent.SetSessionMode(SessionMode.LIVE_REWIND))
                        replayEngine.loadSession("live-telemetry")
                        replayEngine.scrubTo(1.0)
                        replayEngine.pause()
                    }
                },
                onPlayLive = {
                    scope.launch {
                        liveServices.nt4ClientService.isReplayActive.value = true
                        viewModel.onIntent(DashboardIntent.SetSessionMode(SessionMode.LIVE_REWIND))
                        replayEngine.loadSession("live-telemetry")
                        replayEngine.play()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                league = currentConfig.league,
                databaseService = services.widgets.analysis.databaseService,
            )
        }
    }

    if (state.isPickerOpen) {
        WidgetPicker(
            onDismiss = { viewModel.onIntent(DashboardIntent.SetPickerOpen(false)) },
            onSelectWidget = { type ->
                viewModel.onIntent(DashboardIntent.AddWidget(type))
            }
        )
    }

    DashboardCriticalAlertStack(
        alerts = alertPopups.alerts,
        onDismiss = alertPopups.dismiss,
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(16.dp),
    )
    }
}
internal fun shouldShowDashboardOfflineGuide(
    isConnected: Boolean,
    primarySessionId: String?,
    dismissed: Boolean
): Boolean = !isConnected && primarySessionId == null && !dismissed

internal fun isXrpHostConnectedForMode(
    isRobotLinkConnected: Boolean,
    isLocalSimulator: Boolean,
    xrpServerHost: String,
): Boolean = isRobotLinkConnected && (isLocalSimulator == isLoopbackDriveControlHost(xrpServerHost))
