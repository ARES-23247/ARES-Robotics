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
  - `nt4_client.py`: Pure-Python NT4 4.1 WebSocket + MessagePack client with 25 Hz heartbeat.
  - `optimizer.py`: Physics-prior Stationary (Stage 1A/1B) + Shoot-on-the-Move (Stage 2) optimizer.
  - `vision.py`: `SimVisionAdapter` (for sim validation) and `LiveCameraVisionAdapter` (Arducam
    `B0495C` global-shutter goal ring buffer + `B0497C` 4K overhead homography mapper + Gemini
    Flash structured JSON grader + offline local-CV ROI fallback).
  - `exporter.py`: Writes `session_summary.json`, `calibrated_biobuzz_config.json`, and
    drop-in `BiobuzzCalibrationExport.kt`.

## 1. Simulation-First End-to-End Run (Zero Hardware Required)
1. Start the headless 3D aerodynamic-drag BIOBUZZ calibration simulator:
   ```powershell
   .\gradlew.bat :simulator:runCalibSim "-PcalibArgs=--port=5810 --tick-ms=5 --batch=10"
   ```
2. Run the Python orchestrator against the simulator:
   ```powershell
   python -m tools.biobuzz_shot_tuner.orchestrator --mode sim --port 5810 --output calib_sim_out
   ```

## 2. Live Field Run (Arducam B0495C + B0497C + Front Limelight 3A)
Install live vision optional dependencies:
```powershell
pip install websockets numpy opencv-python google-genai
```
Set `GEMINI_API_KEY` (or pass `--offline` for 100% offline local-CV grading at competitions), start
**`BIOBUZZ AI Auto-Calibrator`** on the Driver Station, and run:
```powershell
python -m tools.biobuzz_shot_tuner.orchestrator --mode live --host 192.168.43.1 --port 5810 --goal-cam 0 --overhead-cam 1 --output calib_field_out
```
Keep the Driver Station in hand at all times — pressing **STOP** or closing the Python script
immediately disarms all robot outputs within ≤250 ms.
