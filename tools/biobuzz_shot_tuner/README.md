# FTC BIOBUZZ — Autonomous Vision-Guided AI Shot Auto-Calibrator

Standalone Python orchestrator that connects to BIOBUZZ over ARES NT4 (`:5810`), issues leased
high-level calibration missions (`ARES/Calib/commandFrame`), grades shots using a hybrid
OpenCV + Gemini multimodal VLM pipeline (with offline local-CV fallback), and exports calibrated
`BiobuzzShotTable`, `cameraYawOffsetRadians`, `sotmLeadScale`, and `feederLaunchDelaySeconds`.

## Architecture
- **Robot-side (`ARES-FTC/biobuzz/`):** `BiobuzzAutoCalibOpMode` + `BiobuzzAutoCalibController`
  enforce the 250 ms receiver lease watchdog, neutral handshake, hard software field & Hive
  geofence, velocity/RPM/yaw bounds, dual-flywheel sync lockout, front **Limelight 3A**
  (`"limelight_intake"`) ball homing, and flywheel RPM-dip shot detection locally at 50–100 Hz.
- **Laptop-side (`tools/biobuzz_shot_tuner/`):**
  - `nt4_client.py`: Pure-Python NT4 4.1 WebSocket + MessagePack client with 50 Hz CLI heartbeat.
  - `optimizer.py`: Physics-prior Stationary (Stage 1A/1B) + Shoot-on-the-Move (Stage 2) optimizer.
  - `vision.py`: `SimVisionAdapter` (for sim validation) and `LiveCameraVisionAdapter` (Arducam
    `B0495C` global-shutter goal ring buffer + `B0497C` 4K overhead homography mapper + Gemini
    Flash structured JSON grader + offline local-CV ROI fallback).
  - `exporter.py`: Writes `session_summary.json`, `calibrated_biobuzz_config.json`, and
    drop-in `BiobuzzCalibrationExport.kt`.

## Offline verification

Use Python 3.11 or newer in a local environment. From the monorepo root, install the
camera dependencies for the synthetic tests. Tests never open a camera or contact a robot.

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r tools/biobuzz_shot_tuner/requirements-live.txt
.\.venv\Scripts\python.exe -m unittest discover -s tools/biobuzz_shot_tuner/tests
```

Launch the headless simulator from an exported BIOBUZZ example. The overlay directory
alone does not contain the full standalone Gradle project.

```powershell
.\gradlew.bat :simulator:runCalibSim "-PcalibArgs=--port=5810 --tick-ms=20 --batch=10"
```

From the monorepo root in another shell, run the client against loopback.

```powershell
.\.venv\Scripts\python.exe -m tools.biobuzz_shot_tuner.orchestrator --mode sim --host 127.0.0.1 --port 5810 --output calib_sim_out
```

Treat exported simulation parameters as simulation data. Do not apply them to a physical chassis.

## Command and feedback checks

Each connection starts a new session. An increasing mission ID identifies one immutable
command. A fresh neutral acknowledgement precedes each mission. A completion must match
the session, a sequence sent for this request, and its mission ID. Only an advancing
acknowledgement of a recently sent command counts as fresh.

A timeout, cancellation or lost return path stops the batch and selects neutral. A
neutral interruption reports `CANCELLED` (8). The robot uses its own 250 ms receiver
lease and checks measured motion age on each active tick (100 ms maximum). Neither
limit guarantees physical stopping distance or motor response time. The refill prompt
requires successful parking and a subsequent neutral status retaining that same result.
The auto-dump command is confined to simulation.

## Live vision prerequisites

**Physical operation remains disabled pending bench validation.** The live adapter requires
a measured transform via `--overhead-homography <file.json>`. Supply a JSON array of three
rows of three finite numbers. The matrix maps overhead pixels at 3840 × 2160 to field
meters. Multiply by `[u, v, 1]`, then divide the first two components by the third.
Use independently measured points to check axis directions, scale, origin and error
across the field. Recalibrate after a camera move, rotation, crop or resolution change.
No field-specific calibration is bundled.

Both cameras must open and return frames at the configured resolutions. The goal camera
profile is 1920 × 1200. Verify the goal region and pixel scale against the actual mounting.
A missing transform, failed camera read or mismatched image size stops processing. An
empty observation requires a valid frame. Use `--offline` for local grading. Optional cloud
grading requires `google-genai`, a configured key and permission to share the images.

## Restrained validation record

All rows remain pending. Keep `allowPhysicalHardware = false` and use the team's
dedicated pit diagnostic for the initial checks. Record the build, controller identity,
operator, date and a log or measurement for each result. Review any failure before
continuing. Do not use a successful simulation as sign-off.

| Check | Evidence required | Status |
| --- | --- | --- |
| Pit setup | Confirm the chassis is restrained, the test area is clear, the test operator controls STOP and the hardware configuration matches the reviewed build. | Pending |
| Drive and odometry | Compare individual wheel directions and measured field axes at 0°, +90°, −90° and 180°. Record stationary and turning headings across loss and return of the IMU. | Pending |
| Feedback | Verify measured pose age, velocity, encoder readings, turret feedback, and camera pipeline and timestamps against the actual devices. Record neutral outputs for invalid inputs. | Pending |
| Cameras | Save independent pixel-to-field residuals and goal region measurements. Confirm stale, missing and empty images give distinct outcomes. | Pending |
| Stop and restart | Under the approved restrained test procedure, record actual output and stop timing for STOP, loss of either communication direction, stale feedback, reset and reconnect. Verify that a retained command cannot restart motion. | Pending |
| Operator handoff | Confirm a rejected park, stale result or missing neutral acknowledgement blocks the prompt. Check the physical stop independently before any field access. | Pending |

A qualified on-site operator must review the recorded results before any separate change
to hardware enablement. No APK installation or physical operation is part of the offline checks.
