# ARES XRP Starter - Agent Guidance

This product is the MicroPython starter template for SparkFun XRP controllers (RP2350 and Beta RP2040), backed by `ares-micro` and ARES Robotics Studio.

## Ownership & Architecture

- `.ares/` JSON documents (`project.json`, `drivetrains/`, `subsystems/`, `controls/`, `routines/`, `autonomous-catalog.json`, `action-catalog.json`) are the source of truth for generated robot wiring.
- Run `./ares generate` (or `.\ares.bat generate`) after changing `.ares/` documents so `build/generated/generated_ares_project.py` and `build/generated_tests/test_generated_safety.py` stay synchronized. Never edit generated outputs by hand.
- Keep shared runtime behavior in `ARESLib-Kotlin/ares-micro/ares_micro/`; keep XRP starter tooling, deployment scripts, and simulation harnesses in `ARES-XRP-Starter/`.

## Safety & Protocol Invariants

- Heading is CCW-positive and radians internally (`CENTER_ORIGIN_CCW`).
- The XRP control/telemetry link (`ares-xrp/1`) uses its own versioned newline-delimited JSON TCP protocol on port `5811` (never NT4 port `5810`), with a strict `100..1000` ms deadman lease and brownout threshold (`3.0..6.0` V).
- Nonzero output requires a valid configuration, finite sensor readings, fresh deadman lease, and explicit arming. `STOP`, disconnect, timeout, brownout, or any non-finite reading must neutralize drivetrain and subsystem outputs immediately and fail closed.
- Slot deployment (`deploy/xrp_device.py`) must validate staged payloads and activate `/ares_active_slot.txt` before updating `/main.py`, cleaning up failed staging directories so flash stays healthy.

## Verification

- Run `python -m unittest discover -s tests -p "test_*.py"` and `./ares test` (or `.\ares.bat test`) for desktop/simulator validation.
- Desktop simulator and unit tests do **not** prove physical SparkFun XRP Wi-Fi, motor, servo, or battery-bus behavior; state physical hardware validation limits explicitly.
