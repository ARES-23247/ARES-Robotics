# Fresh Monorepo Audit & Cleanup Report — December 7–8, 2026

- **Date:** December 7–8, 2026
- **Baseline:** `origin/main` (`46d7bb4b4`, ARES `20.0.8` / Studio `7.0.83`)
- **Release Target:** ARES `20.0.9` / Studio `7.0.84` (`ftcStarter=20.0.9`, `frcStarter=20.0.9`, `xrpStarter=3.0.73`, `lightbotExample=3.0.78`, `biobuzzExample=1.1.16`)
- **Validation Candidate:** `20.0.9-rc.audit` (isolated local repository under `ARESLib-Kotlin/build/release-repository`)
- **Toolchain:** Kotlin `2.4.21` (24 aligned pins), JDK `17` across all JVM/Android/simulator builds, Python `3.11+`

## Scope & Methodology

Four parallel read-only fresh audits inspected all seven monorepo products (`ARESLib-Kotlin`, `ares-micro`, `ARES-XRP-Starter`, `ARES-FRC`, `ARES-FRC-Starter`, `ARES-FTC` including `biobuzz`, `ARES-FTC-Starter`, and `ARES-Analytics` `app`/`shared`/`gateway`/`mcp`) plus GitHub workflows, Dependabot configuration, release scripts, documentation, and the review/maintainability ledgers. Confirmed P0/P1 safety, correctness, security, and release-engineering defects were remediated alongside high-value P2 maintainability and test hardening.

## Key Remediations

### 1. ARESLib-Kotlin, `ares-micro`, & ARES-XRP-Starter
- **Codegen safety (`SubsystemFtcIoRenderer`, `SubsystemFrcIoRenderer`, `SubsystemControllerRenderer`, `SubsystemContractRenderer`, `SubsystemIoRenderingSupport`):**
  - Fixed generated `close()` in both FTC and FRC IO adapters to invoke `safe()` before setting `closed = true`, guaranteeing hardware neutralization on shutdown.
  - Updated generated FRC TalonFX IO to cache `StatusSignal` handles (`position`, `velocity`, `statorCurrent`), enforce `setUpdateFrequency(50.0).isOK` before `optimizeBusUtilization()`, batch-refresh via `BaseStatusSignal.refreshAll(motorStatusSignals).isOK`, and verify `status.isOK && timestamp.isValid` per measurement.
  - Changed absent optional FTC numeric motor/analog sensor readings to default to `Double.NaN` instead of silent `0.0`.
  - Fixed `SERVO_POSITION` fallback to use declared `actuator.safeOutput` clamped to `loop.minimumOutput..loop.maximumOutput`.
  - Wired brownout power `scale` into both automatic jam recovery (`$recoveryOutput * scale`) and homing (`commandHoming(scale: Double = 1.0)`).
  - Extracted recovery/feedforward rendering helpers into `SubsystemControllerHelpers.kt`, dropping `SubsystemControllerRenderer.kt` below 500 lines and retiring it from `ARESLib-Kotlin/config/maintainability/large-production-kotlin-baseline.txt` (`15 -> 14` grandfathered files).
- **Core, Hardware, & Simulator:**
  - `DriveReducer`: `SetDriveMode` now clears `isXLock = false` whenever leaving `DriveMode.X_BRAKE`.
  - `FtcLimelightIO` & `FrcLimelightIO`: bounded/finite latency and orientation validation (respecting FTC Control Hub uptime clock domain), clock-rewind guard on FRC heartbeat, and zero-boxing array indexing.
  - `PinpointIO`: finite validation in `initialize()` and same-timestamp jump plausibility guard.
  - `SuperstructureDocument`: seeded `disabledStateId` in reachability BFS when `disabledPolicy == FORCE_SAFE_AND_REJECT_REQUESTS`.
  - `NT4Server`: synchronized `createInstance`/`stop` with `@Volatile serverInstance` and `lifecycleLock`.
  - `FrcBaseRobot` & `FrcSwerveRobot`: DriverStation exception fails closed to `"Disabled"`, and removed duplicate `FrcPowerManager` allocation while preserving binary API (`frc-hardware.api`).
  - `SimGamepadManager`: fixed dead repaint comparison ordering.
  - `ARESLib-Kotlin/build.gradle.kts` & `AllocationTrackingTestSupport.kt`: wired `-ParesRequireAllocationTracking=true` into all subproject `Test` tasks and eliminated silent-pass skips in `ZeroGcRegressionTest`, `RoutineManagerTest`, and `SuperstructureRuntimeTest`.
  - `tools/sim-launcher-daemon/daemon.js`: bound servers to `127.0.0.1`, restricted NT4 proxy target to loopback, bounded `messageQueue` (256), and removed `shell: true` / auto-`npm install`.
- **`ares-micro` & `ARES-XRP-Starter`:**
  - Fixed tick-1 `dt = 0.0` immediate fault in `xrp_simulator.py` and `main.py`.
  - Added fail-closed `else` disarm on `START_TELEOP` when faulted, finite checks before updating odometry baselines plus `resync_odometry_baseline()` on `INIT`, and a bounded FIFO command queue (cap 8) preserving single-call compatibility.
  - Updated `deploy/xrp_device.py` to activate the verified slot before installing `/main.py` and clean up failed staging slots.
  - Hardened `tools/ares_project.py` to reject unsupported routine fields, report `hardwareId` on port collisions, and verify `_invert_output(...)` in generated neutral safety tests.
  - Added portable `ARES-XRP-Starter/AGENTS.md` and synced `ares-micro/pyproject.toml` (`20.0.9`) and `device/xrp-runtime-manifest.json` (`3.0.73`).

### 2. ARES-FRC, ARES-FRC-Starter, ARES-FTC (Lightbot & BioBuzz), & ARES-FTC-Starter
- **ARES-FRC:**
  - Exposed `FRCTeleOpDriveController.isFaultLatched` and inhibited/cancelled generated controls and drive emission whenever a teleop fault is latched.
  - Decomposed `ARESRobot.kt` (`806 -> 486` lines) into `FrcFieldContract.kt`, `FrcMarvinTopologyAndTelemetry.kt`, `FrcMarvinTuningAndSubsystems.kt`, and `FrcSwerveOffsetCalibrationHandler.kt`, and enforced a 500-line `verifyProductionKotlinFileSizes` Gradle ratchet (and matching ledger limit in `scripts/generate_codebase_ledger.py`).
  - Fixed `FRCIntakeHardwareIO` / `FRCFlywheelHardwareIO` to command neutral `0.0` voltage instead of closed-loop `VelocityVoltage(0.0)`, aligned `SimulatedFlywheelIO` to forward-only `0..maxVoltage` matching real hardware, added `ENABLE_AUTONOMOUS` to `FrcDashboardDriveInput`, silenced idle disabled `SysId/Error` spam, removed tracked empty `networktables.json`, and updated `ARES-FRC/build.gradle` generated paths.
- **ARES-FRC-Starter:**
  - Fixed `StarterRobotRuntime.physicalHardwareReady` flag retention, derived `StarterDriveSimulation` half-extents from `GeneratedAresProject` dimensions, added `studioOwnsDriverStation` guard in `FrcStudioSimulationBridge`, extracted `StarterFrcDriveTasks.kt`, fixed `Locale.ROOT` formatting, and added pre-start autonomous bounds validation.
- **Templates, ARES-FTC, BioBuzz, & ARES-FTC-Starter:**
  - `FtcGeneratedProjectRuntime`: added `requiredResources` (`TaskResources.DRIVE` plus nested `NamedCommands.registeredResources`) to `FtcRoutineDriveTask` & `FtcRotateToHeadingTask`, added `POINT_TOWARDS` `lookAtPoint != null` validation, and enforced `Locale.ROOT` formatting.
  - `AresTeleOpDSL`: added `allowGeneratedControls` opt-out for `ARESRemoteDriveOpMode` and `ARESLocalizationCalibration` and gated `emitDriveCommand = allowGeneratedDrive && !robot.base.isCalibrationModeArmed` so calibration inhibits drive without breaking held-stick disarm continuity.
  - Aligned `ARES-FTC-Starter` and `ARES-FTC/biobuzz` `driver.arescontrols` to canonical FTC field-centric axes (`left_stick_y` inverted -> `vy`, `left_stick_x` -> `vx`), verified by `StarterFieldDrivePerspectiveTest` and `BiobuzzTagClustersTest`.
  - Decoupled BioBuzz simulator game-piece physics enablement from TeleOp `sessionNonce`, scoped R8 Maven repositories, aligned all FTC/simulator toolchains to JDK 17, configured Android `lint` + `:TeamCode:lintDebug` wiring, and removed tracked empty `networktables.json` files.

### 3. ARES-Analytics (Studio, Gateway, & MCP)
- **Physical XRP & Driver Station (`DashboardScreen`, `XrpLinkService`, `DesktopDriveInputPublisher`, `ServiceRegistry`, `MainScreen`):**
  - Fixed physical XRP Wi-Fi lockout via `isXrpHostConnectedForMode(...)` (`isLocalSimulator == isLoopbackDriveControlHost(serverHost)`).
  - Eliminated Disarm/E-Stop `"STOP"` drop race on concurrent `requestStop()`, added bounded 250 ms `"STOP"` flush in `XrpLinkService.stop()`, bounded socket line reads (`64 KiB`), cleared live target telemetry on `start()`/`disconnectSocket()`, added `@Volatile enabledAtomic` on `KeyboardDriveState`, and routed `onStopAll`/`onEscapeEmergencyStop` through `disarm(preserveInputSource = true)`.
- **Studio Services (`Nt4ClientService`, `McpBridgeServer`, `GoogleDriveService`, `RobotProjectTemplateService`, `ProjectArchiveExporter`, `ProfileViewModel`, `DesktopStartupMachine`):**
  - Replaced unbounded per-line DB coroutines in `Nt4ClientService` with bounded `Nt4ConsoleRecorder` (`capacity = 2,048`) drained during `flushPendingFrames()`.
  - Hardened `McpBridgeServer` with bounded streaming reads from `call.receiveChannel()` (rejecting chunked payloads `> 16 KiB` with `413 Payload Too Large`).
  - Added `HttpTimeout` to `GoogleDriveService`, removed unused token payload from `ProfileIntent.PerformDeltaSync`, removed dead `DesktopStartupMachine.setState`, preserved `+x` on both `gradlew` and `ares`, and fixed precedence in `DashboardValidationTest`.
- **Gateway (`Application`, `DiagnosticsRoutes`, `GoogleOAuthBrokerRoutes`, `gateway/build.gradle.kts`):**
  - Extracted `Application.configureGateway(...)`, mapped `TimeoutCancellationException -> 504`, `PayloadTooLargeException -> 413`, `BadRequestException`/`ContentTransformationException -> 400`, upstream OAuth transport errors `-> 502`, added `HttpTimeout` + `AutoCloseable` closed on `ApplicationStopping`, and removed dead `DEV_MODE` config.
- **ARES Project MCP (`JGitSnapshotSafety`, `SafetyAndCoordinateRules`, `ProjectGradleVerifier`, `ProjectCodegenConventions`, `StudioBridgeClient`, `AresMcpMain`, `HardwareBringupEngine`, `TemplateAndPatchSupport`, & tool/resource handlers):**
  - Hardened `safeResolveChild` against symlink escapes and dangling symlinks; validated snapshot refs with `Repository.isValidRefName` and `..` rejection.
  - Scoped `ARES-SAF-004` to require neutral reset tokens strictly inside `disable()/stop()/close()` bodies (excluding declaration signatures themselves).
  - Destroyed process-tree descendants on Gradle verifier timeout/cancellation, added bounded zip-bomb extraction protection, removed `runBlocking` from all suspend MCP tool/resource handlers, pooled `StudioBridgeClient`'s `HttpClient` with `AutoCloseable`, pruned `logs/mcp-*.log` to the newest 10 files, normalized `HardwareBringupEngine` `opKey` paths, and guarded `_delete` primitive checks in `TemplateAndPatchSupport`.

### 4. CI, Dependabot, Release Scripts, & Docs
- Updated `.github/dependabot.yml` with explicit cohort `exclude-patterns` (preventing Ktor split PRs), Docker (`/ARES-Analytics/gateway`), and starter `github-actions` directories.
- Applied verified GitHub Action SHA updates (`actions/attest-build-provenance@v3.2.0`, `github/codeql-action@v4.39.5`), hardened starter workflows (`ARES-FTC-Starter` & `ARES-FRC-Starter`) to SHA-pinned actions with `persist-credentials: false`, `[main]`, JDK `17`, and `release/ares-versions.properties`.
- Fixed `verify-autos.ps1` / `verify-autos.sh` to split `:core:test`, `:project-schema:test`, and `:codegen:test` so all 10 ARESLib tests run instead of skipping 6.
- Hardened `scripts/publish-immutable-maven-repository.ps1` with `maven-metadata.xml` SemVer merge/rollback protection, companion checksum regeneration, transient `GIT_CONFIG_*` auth env passing, `$LASTEXITCODE` checks, and unit tests (`scripts/tests/test_publish_immutable_maven.py`).
- Patched `scripts/build-starter-archives.ps1` Central Directory `version_made_by` upper byte to `3` (Unix) so macOS/Linux `unzip` preserves `+x` on `gradlew`, `ares`, and `*.sh`, verified by `scripts/tests/test_starter_export.py`.
- Added root `.dockerignore` and `.gcloudignore` scoped to gateway Docker/Cloud Build inputs, retired obsolete `ARESLib-Kotlin/jitpack.yml`, pruned orphaned records from `docs/audits/file-reviews.json`, and updated active documentation.

## Observed Verification Evidence (Software / Host / CI Only)

All Gradle verification ran serially (`--no-daemon --no-parallel`) against isolated candidate `20.0.9-rc.audit` on Windows x64, JDK 17, Python 3.11+:

| Product / Suite | Command / Gate | Observed Result |
|---|---|---|
| `ARESLib-Kotlin` | `test apiCheck publishReleaseValidation -ParesVersion=20.0.9-rc.audit -ParesRequireAllocationTracking=true` | **PASS** — 3,198 tests (0 failed, 0 skipped), `apiCheck` clean, 14 grandfathered files |
| `ares-micro` | `py_compile` + `unittest discover -s tests` | **PASS** — 140 tests (0 failed) |
| `ARES-XRP-Starter` | `ares.bat generate` + `py_compile` + `ares.bat verify` | **PASS** — 130 tests (0 failed, including generated safety tests) |
| `ARES-FRC` | `verifyProductionKotlinFileSizes verifyAresProject test` | **PASS** — 309 tests (0 failed), 500-line ratchet clean |
| `ARES-FRC-Starter` | `verifyAresProject test` | **PASS** — 210 tests (0 failed) |
| `ARES-FTC` (Lightbot) | `:TeamCode:verifyAresProject :TeamCode:testDebugUnitTest :TeamCode:lintDebug :simulator:test :TeamCode:assembleDebug` | **PASS** — 186 TeamCode + 13 simulator tests (0 failed), Android lint clean, debug APK assembled |
| `ARES-FTC-Starter` | `:TeamCode:verifyAresProject :TeamCode:testDebugUnitTest :TeamCode:lintDebug :simulator:test :TeamCode:assembleDebug` | **PASS** — 18 TeamCode + 1 simulator tests (0 failed), Android lint clean, debug APK assembled |
| Exported `ARES-BIOBUZZ-Example` | `export-starter-mirrors.ps1` -> `generateAresProject :TeamCode:verifyAresProject :TeamCode:testDebugUnitTest :TeamCode:lintDebug :simulator:test :TeamCode:assembleDebug` | **PASS** — unit tests, Android lint, simulator tests, and debug APK assembled |
| `ARES-Analytics` | `studioReleaseVerification` (`:shared`, `:mcp`, `:gateway`, `:app`, `:app:consumerRoundtripTest`, `:app:dashboardPerformanceBaseline`, Kover gates) | **PASS** — 38 shared + 43 mcp + 25 gateway + 2,993 app (6 skipped) + 4 consumerRoundtrip + 60 dashboardSmoke = 3,163 tests (0 failed), all 4 Kover gates passed, 0 grandfathered files |
| Monorepo Policy & Scripts | `verify_agent_guidance.py`, `verify_kotlin_toolchain.py`, `verify-doc-links.ps1`, `verify-monorepo-policy.ps1`, `generate_codebase_ledger.py --verify`, `scripts/tests`, `export-starter-mirrors.ps1 -Check` | **PASS** — executed on committed tree prior to PR creation |

## Explicit Limitations (Not Validated Here)

- **Physical robot hardware was NOT exercised:** FTC Control Hub / REV Hubs, FRC roboRIO / CANivore / TalonFX / Limelight hardware, and physical SparkFun XRP boards over USB/Wi-Fi were not connected during this audit. All robot safety and hardware IO validations are host-side unit, mock, codegen, and simulator tests only.
- **Live cloud & desktop packaging endpoints were NOT exercised locally:** Google Cloud Run gateway deployment, live Google OAuth/Drive exchanges, native Windows MSI / macOS DMG installers, and signed Authenticode promotion remain validated only through unit/mock tests and GitHub Actions release workflows.
