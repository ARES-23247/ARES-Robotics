package com.ares.analytics.di

import com.ares.analytics.service.*
import com.ares.analytics.service.log.*
import com.ares.analytics.shared.models.WorkspaceConfig
import com.ares.analytics.ui.components.dashboard.DashboardWidgetRegistry
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.jvm.isAccessible

/** Stop owned robot processes first; import cleanup must still join before storage closes. */
internal suspend fun awaitAutoImportBeforeClosingDependencies(
    stopOwnedProcesses: suspend () -> Unit = {},
    stopAutoImport: suspend () -> Unit,
    closeDependencies: suspend () -> Unit
) {
    stopOwnedProcesses()
    stopAutoImport()
    closeDependencies()
}

/**
 * Centralized service registry that lazy-initializes all application services
 * in correct dependency order. Replaces the 20 separate `remember {}` blocks
 * that previously lived in Main.kt.
 *
 * The application owner must call [disposeAndJoin] from a background coroutine before exit.
 */
class ServiceRegistry {
    private val autoImportConfig = AtomicReference<WorkspaceConfig?>(null)
    private val autoImportTransitionMutex = Mutex()
    private val disposed = AtomicBoolean(false)

    // ── Tier 0: No dependencies ──────────────────────────────────────────────
    val databaseService by lazy { DatabaseService() }
    val environmentService by lazy { EnvironmentService() }
    private val projectProcessGate by lazy { ProjectProcessGate() }
    val projectBuildService by lazy { ProjectBuildService(operationGate = projectProcessGate) }
    val robotDeploymentService by lazy { RobotDeploymentService(projectProcessGate) }
    val simulatorProcessService by lazy { SimulatorProcessService() }
    val adbService by lazy { AdbService() }
    val targetScannerService by lazy { TargetScannerService() }
    val keybindingParserService by lazy { KeybindingParserService() }
    val eventApiService by lazy { EventApiService() }
    val eventScheduleStore by lazy { EventScheduleStore() }
    val eventScoutingStore by lazy { EventScoutingStore() }
    val layoutPreferenceService by lazy { LayoutPreferenceService(widgetCatalog = DashboardWidgetRegistry) }
    val updateCheckerService by lazy { UpdateCheckerService() }
    val windowsUpdateService by lazy {
        val client = io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO) {
            followRedirects = true
            engine { requestTimeout = 60_000 }
        }
        WindowsUpdateService(
            downloadClient = KtorWindowsUpdateDownloadClient(client),
            trustedSignerThumbprints = com.ares.analytics.BuildConfig.WINDOWS_UPDATE_SIGNER_THUMBPRINTS
                .split(',')
                .filter(String::isNotBlank)
                .toSet(),
        )
    }
    val learningProgressService by lazy { LearningProgressService() }
    val academyPracticePackService by lazy { com.ares.analytics.service.AcademyPracticePackService() }
    val importArchiveService by lazy { ImportArchiveService() }
    val robotProjectTemplateService by lazy { com.ares.analytics.service.project.RobotProjectTemplateService() }
    val projectIdeLauncher by lazy { com.ares.analytics.service.project.ProjectIdeLauncher() }
    val managedToolchainService by lazy { ManagedToolchainService() }
    val githubAuthenticationService by lazy {
        com.ares.analytics.service.versioncontrol.GitHubAuthenticationService()
    }
    val projectBackupAutoSyncService: com.ares.analytics.service.versioncontrol.ProjectBackupAutoSyncService by lazy {
        com.ares.analytics.service.versioncontrol.ProjectBackupAutoSyncService(
            inspectProject = { projectPath -> projectVersionControlService.inspect(projectPath) },
            pushBackup = { projectPath -> projectRemoteBackupService.pushBackup(projectPath) },
        )
    }
    val projectVersionControlService: com.ares.analytics.service.versioncontrol.ProjectVersionControlService by lazy {
        com.ares.analytics.service.versioncontrol.ProjectVersionControlService(
            onBackupRelevantChange = { projectPath -> projectBackupAutoSyncService.schedule(projectPath) },
        )
    }
    val projectRemoteBackupService: com.ares.analytics.service.versioncontrol.ProjectRemoteBackupService by lazy {
        com.ares.analytics.service.versioncontrol.ProjectRemoteBackupService(
            githubAuthentication = githubAuthenticationService,
            inspectProject = { projectPath -> projectVersionControlService.inspect(projectPath) },
            onBackupRelevantChange = { projectPath -> projectBackupAutoSyncService.schedule(projectPath) },
            onBackupSynchronized = { projectPath -> projectBackupAutoSyncService.markSynchronized(projectPath) },
        )
    }
    val projectRecoveryService: com.ares.analytics.service.versioncontrol.ProjectRecoveryService by lazy {
        com.ares.analytics.service.versioncontrol.ProjectRecoveryService(
            githubAuthentication = githubAuthenticationService,
            inspectProject = { projectPath -> projectVersionControlService.inspect(projectPath) },
        )
    }
    val projectArchiveExporter by lazy { com.ares.analytics.service.versioncontrol.ProjectArchiveExporter() }
    val hardwareSetupService by lazy { com.ares.analytics.service.hardware.HardwareSetupService() }
    val integrationSettingsService by lazy { com.ares.analytics.service.integration.IntegrationSettingsService() }
    val tuningProposalInbox by lazy { com.ares.analytics.service.tuning.TuningProposalInbox() }
    val drivebaseProjectRepository by lazy { com.ares.analytics.service.drivebase.DrivebaseProjectRepository() }
    val tuningProfileRepository by lazy { com.ares.analytics.service.tuning.TuningProfileRepository() }
    val guidedTuningExperimentRepository by lazy { com.ares.analytics.service.tuning.GuidedTuningExperimentRepository() }
    val projectSession by lazy {
        com.ares.analytics.service.project.ProjectSession(
            drivebaseRepository = drivebaseProjectRepository,
            tuningRepository = tuningProfileRepository,
        )
    }

    val mcpBridgeServer by lazy {
        com.ares.analytics.desktop.McpBridgeServer(
            projectSession = projectSession,
            readRun = { identity, id -> databaseService.recordedRunResource(identity, id) },
        )
    }
    val projectExecutionCoordinator by lazy {
        com.ares.analytics.service.project.ProjectExecutionCoordinator(
            projectSession,
            com.ares.analytics.service.project.StudioProjectProcessGateway(
                projectBuildService,
                simulatorProcessService,
                robotDeploymentService,
            ),
        )
    }
    val projectGenerator by lazy {
        com.ares.analytics.service.project.SessionProjectGenerator(
            projectSession,
            projectExecutionCoordinator,
            projectBuildService,
        )
    }

    // ── Tier 1: Depend on Tier 0 ─────────────────────────────────────────────
    val nt4ClientService by lazy {
        Nt4ClientService(databaseService) { session ->
            val summary = summaryEngineService.generateSummary(session)
            session.copy(tags = summary.tags)
        }
    }
    val xrpLinkService by lazy { XrpLinkService(nt4ClientService) }
    val logParserService by lazy { LogParserService(databaseService, summaryEngineService) }
    val replayEngineService by lazy { ReplayEngineService(databaseService, nt4ClientService) }
    val sysIdService by lazy { SysIdService(databaseService) }
    val autoTunerService by lazy { AutoTunerService(nt4ClientService, sysIdService, tuningProposalInbox) }
    val calibrationService by lazy { CalibrationService(databaseService) }
    val oauthService by lazy { OAuthService(environmentService) }
    val exportService by lazy { ExportService(databaseService) }
    val advancedAnalyticsService by lazy { AdvancedAnalyticsService(databaseService) }
    val notificationIntegrationService by lazy {
        com.ares.analytics.service.integration.NotificationIntegrationService(
            databaseService,
            integrationSettingsService,
            googleDriveService,
        )
    }
    val integrationCenterService by lazy {
        com.ares.analytics.service.integration.IntegrationCenterService(
            settingsService = integrationSettingsService,
            store = databaseService.integrations,
            eventRecorder = databaseService.integrationEvents,
            reloadIntegrations = notificationIntegrationService::reload,
            configurationErrors = notificationIntegrationService::configurationErrors,
        )
    }
    val engineeringNotebookDraftService by lazy {
        com.ares.analytics.service.integration.EngineeringNotebookDraftService(
            databaseService = databaseService,
            aiProvider = com.ares.analytics.service.integration.JsonStructuredDraftProvider(
                providerId = "gemini.configured",
                model = com.ares.analytics.shared.DEFAULT_GEMINI_MODEL,
                requestJson = generativeAiService::requestStructuredJson,
            ),
        )
    }
    val engineeringNotebookCaptureService by lazy {
        com.ares.analytics.service.integration.EngineeringNotebookCaptureService(
            databaseService = databaseService,
            exportService = exportService,
        )
    }

    // ── Tier 2: Depend on Tier 0 + Tier 1 ────────────────────────────────────
    val academyPracticeWorkflowService by lazy {
        com.ares.analytics.service.AcademyPracticeWorkflowService(
            academyPracticePackService,
            databaseService,
            logParserService,
        )
    }
    val alertEngineService by lazy { AlertEngineService(databaseService, nt4ClientService) }
    val driverAnalysisService by lazy { DriverAnalysisService(databaseService, sysIdService) }
    val diagnosticCoachService by lazy { DiagnosticCoachService(databaseService) }
    val runComparisonService by lazy { RunComparisonService(databaseService) }
    val guidedTuningExperimentEvaluator by lazy {
        com.ares.analytics.service.tuning.GuidedTuningExperimentEvaluator(runComparisonService)
    }
    val guidedRunAnalysisService by lazy {
        GuidedRunAnalysisService(
            databaseService = databaseService,
            importArchiveService = importArchiveService,
            advancedAnalyticsService = advancedAnalyticsService,
            diagnosticCoachService = diagnosticCoachService,
            driverAnalysisService = driverAnalysisService,
        )
    }
    val robotProjectReadinessService by lazy {
        RobotProjectReadinessService(
            databaseService = databaseService,
            projectSession = projectSession,
            hardwareSetupService = hardwareSetupService,
        )
    }
    private val automaticNotebookDraftService by lazy {
        com.ares.analytics.service.integration.EngineeringNotebookDraftService(databaseService)
    }
    val summaryEngineService by lazy {
        SummaryEngineService(databaseService, sysIdService, driverAnalysisService) { summary, alerts ->
            automaticNotebookDraftService.createSessionDraft(
                summary = summary,
                alerts = alerts,
                authorId = null,
                useAi = false,
            )
        }
    }
    val hootDecoderService by lazy { HootDecoderService(databaseService, summaryEngineService, sysIdService) }
    val autoImportService by lazy {
        AutoImportService(
            logParserService = logParserService,
            hootDecoderService = hootDecoderService,
            adbConnected = adbService.connected,
            configProvider = autoImportConfig::get
        )
    }
    val robotLogIngestionService by lazy {
        RobotLogIngestionService(databaseService, logParserService, autoImportService)
    }
    val manualLogImportService by lazy {
        ManualLogImportService(databaseService, logParserService, hootDecoderService, autoImportService)
    }
    val googleDriveService by lazy { GoogleDriveService(oauthService, environmentService) }
    val generativeAiService by lazy { GenerativeAiService(environmentService) }
    val robotDesignAssistantService by lazy { RobotDesignAssistantService(generativeAiService) }
    val aiDiagnosticsService by lazy { AiDiagnosticsService(generativeAiService, databaseService) }
    val syncEngineService by lazy { SyncEngineService(databaseService, environmentService, summaryEngineService, googleDriveService) }
    val phoenixDiagnosticsService by lazy { PhoenixDiagnosticsService(nt4ClientService) }
    val dashboardHealthService by lazy {
        DashboardHealthService(nt4ClientService.telemetryStore, databaseService.metrics, nt4ClientService, replayEngineService)
    }

    /**
     * Opens DuckDB before [MainScreen] resolves database-backed services.
     *
     * The caller owns dispatcher selection. Desktop startup invokes this on [Dispatchers.IO] so
     * a cold native-library load, WAL recovery, or a large database cannot block the AWT event
     * thread before Compose creates a visible window.
     */
    private val disposalStarted = AtomicBoolean(false)

    internal suspend fun prepareForMainScreen() {
        if (disposed.get()) throw CancellationException("Studio is shutting down")
        databaseService
        currentCoroutineContext().ensureActive()
        if (disposed.get()) throw CancellationException("Studio is shutting down")
        notificationIntegrationService.start()
        currentCoroutineContext().ensureActive()
        if (disposed.get()) throw CancellationException("Studio is shutting down")
        try {
            mcpBridgeServer.start()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            org.slf4j.LoggerFactory.getLogger(ServiceRegistry::class.java)
                .warn("Failed to start local MCP bridge server", error)
        }
    }

    /** Reject new workspace work and neutralize input before waiting for Compose cancellation. */
    internal fun beginShutdown() {
        disposed.set(true)
        if (lazyFieldInitialized(::keyboardDriveState)) keyboardDriveState.disarm()
        if (lazyFieldInitialized(::xrpLinkService)) xrpLinkService.disarmLiveControl()
    }

    /** May run while UI cancellation is waiting on a native query; owns no database teardown. */
    internal suspend fun stopOwnedProcessesAndJoin() {
        if (lazyFieldInitialized(::keyboardDriveState)) keyboardDriveState.disarm()
        var failure: Throwable? = null
        suspend fun stop(block: suspend () -> Unit) {
            try { block() } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        if (lazyFieldInitialized(::simulatorProcessService)) stop { simulatorProcessService.shutdownAndJoin() }
        if (lazyFieldInitialized(::projectBuildService)) stop { projectBuildService.shutdownAndJoin() }
        if (lazyFieldInitialized(::robotDeploymentService)) stop { robotDeploymentService.shutdownAndJoin() }
        failure?.let { throw it }
    }

    /** Applies a workspace transition only after the prior scanner generation has joined. */
    suspend fun transitionAutoImport(
        config: WorkspaceConfig?,
        onImportSuccess: () -> Unit
    ) = withContext(NonCancellable) {
        autoImportTransitionMutex.withLock {
            if (disposed.get()) return@withLock
            autoImportService.stop()
            autoImportConfig.set(config)
            if (config != null) autoImportService.start(onImportSuccess)
        }
    }

    /** Releases every project-scoped runtime owner before another workspace becomes observable. */
    internal suspend fun releaseWorkspaceOwnership() = withContext(NonCancellable) {
        if (lazyFieldInitialized(::keyboardDriveState)) keyboardDriveState.disarm()
        if (lazyFieldInitialized(::xrpLinkService)) {
            runCatching { xrpLinkService.revokeLiveControl() }
            xrpLinkService.stop()
        }
        if (lazyFieldInitialized(::nt4ClientService)) nt4ClientService.stop()
        if (lazyFieldInitialized(::replayEngineService)) replayEngineService.clearSession()
        if (lazyFieldInitialized(::phoenixDiagnosticsService)) phoenixDiagnosticsService.stop()
        if (lazyFieldInitialized(::projectBuildService)) projectBuildService.killActiveBuildAndJoin()
        if (lazyFieldInitialized(::robotDeploymentService)) robotDeploymentService.cancelAndJoin()
        if (lazyFieldInitialized(::simulatorProcessService)) simulatorProcessService.stopAndJoin()
    }

    /** Tears down services that hold coroutine scopes or background jobs, in dependency order. */
    internal suspend fun disposeAndJoin() {
        beginShutdown()
        if (!disposalStarted.compareAndSet(false, true)) return
        var telemetryPersisted = true
        var alertsPersisted = true
        var firstCleanupFailure: Throwable? = null
        suspend fun runIsolated(block: suspend () -> Unit) {
            try {
                block()
            } catch (error: Throwable) {
                if (firstCleanupFailure == null) firstCleanupFailure = error
                else firstCleanupFailure.addSuppressed(error)
            }
        }
        if (lazyFieldInitialized(::updateCheckerService)) runIsolated { updateCheckerService.dispose() }
        if (lazyFieldInitialized(::windowsUpdateService)) runIsolated { windowsUpdateService.close() }
        if (lazyFieldInitialized(::integrationCenterService)) runIsolated { integrationCenterService.close() }
        if (lazyFieldInitialized(::targetScannerService)) runIsolated { targetScannerService.disposeAndJoin() }
        // Native summary queries can delay import cancellation beyond the desktop watchdog.
        // Stop owned processes first so that delay cannot orphan a running simulator. Imports
        // retain their ADB and storage dependencies until cancellation cleanup has joined.
        awaitAutoImportBeforeClosingDependencies(
            stopOwnedProcesses = ::stopOwnedProcessesAndJoin,
            stopAutoImport = {
                autoImportTransitionMutex.withLock {
                    disposed.set(true)
                    autoImportConfig.set(null)
                    if (lazyFieldInitialized(::autoImportService)) autoImportService.stop()
                }
            },
            closeDependencies = {
                // Terminal disposal cancels and joins the WebSocket client job, then rejects
                // Compose-driven restarts while later process shutdown updates UI state.
                if (lazyFieldInitialized(::xrpLinkService)) runIsolated { xrpLinkService.disposeAndJoin() }
                if (lazyFieldInitialized(::nt4ClientService)) {
                    runIsolated { telemetryPersisted = nt4ClientService.disposeAndJoin() }
                }
                if (lazyFieldInitialized(::adbService)) runIsolated { adbService.shutdownAndJoin() }
                if (lazyFieldInitialized(::projectBackupAutoSyncService)) {
                    runIsolated { projectBackupAutoSyncService.closeAndJoin() }
                }
                if (lazyFieldInitialized(::replayEngineService)) runIsolated { replayEngineService.disposeAndJoin() }
                if (lazyFieldInitialized(::alertEngineService)) {
                    runIsolated { alertsPersisted = alertEngineService.disposeAndJoin() }
                }
                if (lazyFieldInitialized(::phoenixDiagnosticsService)) runIsolated { phoenixDiagnosticsService.dispose() }
                if (lazyFieldInitialized(::dashboardHealthService)) runIsolated { dashboardHealthService.dispose() }
                if (lazyFieldInitialized(::oauthService)) runIsolated { oauthService.dispose() }
                if (lazyFieldInitialized(::generativeAiService)) runIsolated { generativeAiService.close() }
                if (lazyFieldInitialized(::notificationIntegrationService)) {
                    runIsolated { notificationIntegrationService.closeAndJoin() }
                }
                if (lazyFieldInitialized(::mcpBridgeServer)) runIsolated { mcpBridgeServer.close() }
                if (lazyFieldInitialized(::robotLogIngestionService)) runIsolated { robotLogIngestionService.close() }
                if (lazyFieldInitialized(::googleDriveService)) runIsolated { googleDriveService.dispose() }
                if (lazyFieldInitialized(::eventApiService)) runIsolated { eventApiService.close() }
                if (telemetryPersisted && alertsPersisted && lazyFieldInitialized(::databaseService)) {
                    runIsolated { databaseService.closeAndJoin() }
                }
                if (lazyFieldInitialized(::gamepadService)) runIsolated { gamepadService.dispose() }
            }
        )
        if (!telemetryPersisted || !alertsPersisted) {
            val persistenceFailure = java.io.IOException(
                "Shutdown aborted before closing DuckDB because pending telemetry or alerts could not be persisted"
            )
            firstCleanupFailure?.let(persistenceFailure::addSuppressed)
            throw persistenceFailure
        }
        firstCleanupFailure?.let { throw it }
    }

    // ── Global Keyboard Drive State ──────────────────────────────────────────
    val keyboardDriveState by lazy { KeyboardDriveState() }

    // ── Gamepad Service ──────────────────────────────────────────────────────
    val gamepadService by lazy {
        GamepadService().apply { start() }
    }

    private fun lazyFieldInitialized(prop: kotlin.reflect.KProperty0<*>): Boolean {
        return try {
            // Public service properties still have private delegate fields. Without access,
            // getDelegate throws and the conservative fallback starts every cold service.
            prop.isAccessible = true
            (prop.getDelegate() as? Lazy<*>)?.isInitialized() == true
        } catch (t: Throwable) {
            true // Fallback to true so we dispose the service rather than leaking resources/jobs
        }
    }
}

class KeyboardDriveState {
    private val enabledState = androidx.compose.runtime.mutableStateOf(false)
    @Volatile
    internal var enabledAtomic: Boolean = false
        private set
    var enabled: Boolean
        get() = enabledState.value
        set(value) {
            enabledAtomic = value
            enabledState.value = value
        }
    var useGamepad by androidx.compose.runtime.mutableStateOf(false)

    // Left Stick (W/A/S/D)
    var isWPressed by androidx.compose.runtime.mutableStateOf(false)
    var isSPressed by androidx.compose.runtime.mutableStateOf(false)
    var isAPressed by androidx.compose.runtime.mutableStateOf(false)
    var isDPressed by androidx.compose.runtime.mutableStateOf(false)

    // Right Stick (Arrow Keys)
    var isUpPressed by androidx.compose.runtime.mutableStateOf(false)
    var isDownPressed by androidx.compose.runtime.mutableStateOf(false)
    var isLeftPressed by androidx.compose.runtime.mutableStateOf(false)
    var isRightPressed by androidx.compose.runtime.mutableStateOf(false)

    // Face Buttons (J, L, U, I)
    var isJPressed by androidx.compose.runtime.mutableStateOf(false)
    var isLPressed by androidx.compose.runtime.mutableStateOf(false)
    var isUPressed by androidx.compose.runtime.mutableStateOf(false)
    var isIPressed by androidx.compose.runtime.mutableStateOf(false)

    // Bumpers (Q, E)
    var isQPressed by androidx.compose.runtime.mutableStateOf(false)
    var isEPressed by androidx.compose.runtime.mutableStateOf(false)

    // Trigger (Shift)
    var isShiftPressed by androidx.compose.runtime.mutableStateOf(false)

    // Hold Space for fine keyboard positioning; mechanism buttons keep their normal meaning.
    var isSpacePressed by androidx.compose.runtime.mutableStateOf(false)

    fun releaseAll() {
        isWPressed = false
        isSPressed = false
        isAPressed = false
        isDPressed = false
        isUpPressed = false
        isDownPressed = false
        isLeftPressed = false
        isRightPressed = false
        isJPressed = false
        isLPressed = false
        isUPressed = false
        isIPressed = false
        isQPressed = false
        isEPressed = false
        isShiftPressed = false
        isSpacePressed = false
    }

    fun disarm(preserveInputSource: Boolean = false) {
        enabled = false
        if (!preserveInputSource) useGamepad = false
        releaseAll()
    }
}
