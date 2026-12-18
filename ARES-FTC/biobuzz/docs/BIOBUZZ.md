# BIOBUZZ Robot Builder example

Create a BIOBUZZ example from Studio's workspace selector. Open Robot Builder to edit the generated mecanum drivetrain, BIOBUZZ Intake, and BIOBUZZ Shooter. Their canonical `.ares` documents own Redux state, actions, cached motor IO, controllers, safe output handling, and controller bindings. Build outputs contain the generated Kotlin; edit the builder documents instead of generated files.

Open Dashboard and start Local Sim. Select BIOBUZZ TeleOp, INIT, START, and arm the Dashboard drive controls. Use the existing Field 2D widget; Field Editor edits the same field document and Push updates the runtime.

| Keyboard | Gamepad | Action while held |
| --- | --- | --- |
| W/S, A/D | Left stick | Field-centric translation |
| Space | Analog stick movement | Slow keyboard positioning (10% speed) |
| Left/Right | Right stick | Rotation |
| J | A | Intake, up to four balls |
| L | B | Full flywheel voltage for hive shots |
| U | X | Lower flywheel voltage for flower shots |
| Shift | Right trigger | Feed one ball per press; hold L or U at the same time |
| Q / E | Dashboard only | Release one red / blue human-player nectar |

Use one flywheel preset at a time. The Controls editor owns the gamepad actions. Simulation reads generated FTC IO's **applied motor outputs** (the normal simulator motor doubles), not desired key states. The intake interaction settings control reach and storage (the game maximum is four); the shooter interaction settings control launch speed and elevation. The lower voltage preset scales launch speed. These are simple simulation approximations, not a measured flywheel model.

Pollen is 2.8 inches and 0.055 pounds; nectar is 3.6 inches and 0.091 pounds. Flowers display P/N separately in bottom-to-top order. Pollen can leave the bottom until nectar blocks the aperture. Each hive has two cells and two stable positions. A nominal 0.440-pound detent load tips with eight pollen, five nectar, or the equivalent mixed mass. The cell spills and the other cell becomes available. The threshold matches the supplied counts; exact pivot geometry, friction, and torque are not measured.

The project ships its CAD-derived static background and canonical field document. Moving cells and balls are live overlays. One existing simulator world owns robot motion and contacts; the season interaction model owns balls, flower storage, and hive motion. Complete NT4 snapshots feed the Dashboard and replay.

This is a simulation-only reference until its hardware is reviewed and validated. Lightbot is a separate example. A score widget, 3D, web hosting, and multiplayer are deferred.

The example also configures an optional `limelight` camera for the four official BioBuzz AprilTag
clusters. Its preset uses 3.25-inch tags (82.55 mm) with IDs 30–45 and the SDK 12.0 cell-opening
offsets. Set the camera to a Classic 36h11, Full 3D pipeline. Two Limelight cluster modes are
supported and publish identical camera-relative targets into
`robot.base.store.state.vision.clusterTargets`:

- **Default single-pipeline mode (`configureTargetClusters`):** Reconstructs the shared aiming
  point from individual per-tag 3D poses across all four clusters in one pipeline.
- **Multi-pipeline MegaTag 1 joint-PnP mode (`configureMegaTagClusterPipelines`):** Maps each
  Hive cell to its own Limelight pipeline slot (`1..4`, see `BiobuzzTagClusters.pipelines` and
  `docs/limelight-fmaps/*.fmap`) with a cell-local `.fmap` centered on the cell opening, so
  Limelight's onboard MegaTag 1 solves all visible tags jointly across the 13-inch strip. Enable by
  setting `useMegaTagClusterPipelines = true` on `ARESStarterTeleOp` (or calling
  `configureMegaTagClusterPipelines(BiobuzzTagClusters.pipelinesForAlliance(isRed))`).

Configured targeting cameras cannot feed moving tags into field localization.
Check freshness and enable, select a cluster/camera, and apply measured shooter/camera mounting
offsets once before using the targets in a controller. The simulator integration tests inject
optical and MegaTag poses; real camera detection, calibration, range, and motion latency remain
hardware checkpoints.

## Autonomous routines & Axon turret support

`ARESStarterAuto` (`@Autonomous(name = "BIOBUZZ Auto")`) wires `BiobuzzAutoCapabilities` and
four field-geometry routines authored in `.ares/autonomous-catalog.json` and `.ares/routines/`:

- `biobuzz-red-scoring` — Red `-X/+Y` quadrant: shoot preloads at `(-1.49, 1.49)`, sweep Red Garden pollen (`x = -1.76`), shoot again, and park clear of the Hive frame foot.
- `biobuzz-red-audience` — Red `+X/+Y` quadrant: shoot preloads at `(1.49, 1.49)`, sweep Red wall pollen (`y = +1.75`), shoot again, and park clear of the Hive frame foot.
- `biobuzz-blue-scoring` — Blue `+X/-Y` quadrant: 180° rotational mirror of Red Scoring.
- `biobuzz-blue-audience` — Blue `-X/-Y` quadrant: 180° rotational mirror of Red Audience.

`BiobuzzAutoCapabilities` registers `biobuzz.intake.start`, `biobuzz.intake.stop`,
`biobuzz.shoot.hive`, `biobuzz.shoot.flower`, and `biobuzz.shooter.stop`. Aiming uses two-stage
odometry field-half targeting plus Limelight fine-tune (`BiobuzzAutoAimController`) and supports
either a fixed chassis or a positional-servo Axon turret with goBILDA overdrive and analog
position feedback (`AxonTurretServoController` + `BiobuzzTurretHardware`, which gates the feeder
until the turret reports close-to-position and fails closed on stale/disconnected analog feedback).
All routine paths are validated in simulation against rotated robot bounds, Hermite spline sweeps,
and all six blocking BIOBUZZ field obstacles.

## Pre-hardware configuration & Pit Bring-Up

- **Pinpoint odometry:** `.ares/drivetrains/starter-mecanum.aresdrivetrain` uses `PINPOINT`
  (`"pinpoint"`, goBILDA 4-Bar Pod default) as primary odometry with `"imu"` as optional failover.
  Enter measured X/Y pod offsets (mm) and encoder directions in `.ares/tuning/simulation.arestuning`.
- **Single calibration hub (`BiobuzzHardwareConfig`):** Centralizes Axon turret servo/analog names
  (`"turret_servo"`, `"turret_analog"`), center/span/soft-stop calibration, on-turret Limelight 3A
  mounting offsets, closed-loop flywheel PIDF + `BiobuzzShotTable`, and `allowPhysicalHardware`.
- **Dual-flywheel closed-loop sync & shot table (`BiobuzzFlywheelController` + `BiobuzzShotTable`):**
  Drives two independent opposing flywheel motors (`"flywheel"` + inverted `"flywheel2"` in
  `.ares/subsystems/biobuzz-shooter.aressubsystem`) with battery-compensated feedforward +
  proportional RPM control, cross-coupling sync trim, piecewise-linear Hive/Flower distance lookup
  tables, dual-wheel sync gating (`isReadyToFire`), and stall/divergence fault detection (`hasSyncFault`).
- **Pit Bring-Up Diagnostic (`BIOBUZZ Pit Bring-Up` / `BiobuzzBringupDiagnosticOpMode`):**
  Drivetrain disabled, deadman-gated (`left_bumper`) Axon turret jog (`dpad_left`/`dpad_right`/`dpad_up`)
  and flywheel bench test (`B`/`X`), Pinpoint zeroing (`Y`), and Limelight MegaTag slot cycling
  (`dpad_down`) with live Driver Station telemetry. Run on a restrained chassis before setting
  `BiobuzzHardwareConfig.allowPhysicalHardware = true`.
- **TeleOp Odometry Resets, Turret Tag Search & goBILDA Prism Underbody LEDs:**
  In `BIOBUZZ TeleOp`, tap `Y` for a quick heading-only reset (facing away from your driver wall) or
  square against your alliance's Scoring (`dpad_left`) / Audience (`dpad_right`) corner for a full
  `(X, Y, Heading)` reset without recalibrating the IMU. While turret-aiming, if no upright tag locks
  within `350 ms` (drifted odometry), the turret runs a slow `+/-35 deg` search sweep (cancelling on
  lock, or redirecting immediately to the opposite cell when a cell is seen `CELL_UPSIDE_DOWN`).
  A goBILDA Prism RGB driver connected over **I2C** (`"prism"`, address `0x38`) shows
  live underbody status (`SOLID_GREEN` locked & ready, `PULSE_GREEN` camera locked / spinning up,
  `PULSE_YELLOW` searching, `SOLID_YELLOW` odometry aim, `SOLID_CYAN` passive Hive in view,
  `SOLID_WHITE` reset confirmed, `EMERGENCY_LIGHTS` sync/analog fault, `SOLID_RED`/`SOLID_BLUE` idle).
