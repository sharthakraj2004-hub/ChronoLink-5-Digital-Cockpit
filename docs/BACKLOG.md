# Project Status & Future Backlog

All primary project milestones (`FR-1` through `FR-6`), external I2C hardware integration, drivetrain simulation, and Android companion features are **complete and bench-verified**. Historical execution logs are recorded in [WORK_LOG.md](WORK_LOG.md).

---

## 1. Completed Release Milestones (`v1.0.0`)

- [x] **BLE GATT Server & Protocols (`FR-3`, `FR-4`):** `NimBLE-Arduino 2.5.2` peripheral (`Cluster-BLE`) with custom 128-bit `Nav Frame`, `Cluster Telemetry`, `AppControlFrame`, and SIG Battery Service (`0x180F`/`0x2A19`).
- [x] **Waveshare 5" `800×480` No-Touch RGB LCD HMI (`FR-1`):** `ST7262` RGB565 dashboard (`src/cluster_display.cpp`, `ESP_OPEN_TOUCH 0`) with Dark/Light themes, gauges, maneuver icons, and alert badges.
- [x] **Shared-Bus `ADS1115` & `PCF8574T` Hardware Integration (`FR-2`, `FR-6`):** Non-blocking legacy `<driver/i2c.h>` driver (`src/hardware_inputs.cpp`) reading throttle, fuel, battery, LDR, 7 debounced push buttons, and SPDT `AUTO`/`MAN` switch on `I2C_NUM_0`.
- [x] **Drivetrain, Range & Safety Interlocks:** Gear-dependent speed caps (`ECO`/`NORM`/`SPRT`), Neutral `0 km/h` free-rev lock, Neutral-only drive-mode interlock (`trySetDriveMode`), and live `km/L` + `EST RANGE` calculation.
- [x] **Android Companion App (`FR-5`):** Foreground BLE link (`ClusterBleService`), Google Maps `NotificationListenerService`, OsmAnd V2 AIDL client, 6-leg Demo Route Simulator, call/message alert sync, and prebuilt APK archived in `docs/Cluster BLE Companion.apk`.
- [x] **Documentation & Bench Validation:** Complete `README.md`, bench/veroboard photos in `docs/Images/`, and all 6 bench functional checks verified.

---

## 2. Optional Future Enhancements (Post-v1.0 Backlog)

Low-priority code-quality and refactoring ideas retained for future iterations:

- **Firmware Polish:**
  - Guard `Serial.printf` heartbeat logs when USB-CDC host disconnects and allow serial CLI operation even if BLE init fails (`src/main.cpp`).
  - Add UTF-8 transliteration/fallback glyphs for non-ASCII street names and guard `fillRect()` bounds in `src/cluster_display.cpp`.
  - Distinguish remote `IDLE` frames with wrapped `seq == 0` from peer-disconnect resets in `src/main.cpp`.
- **Android Architecture Cleanup:**
  - Consolidate `NavStatePublisher` pass-through methods directly into `NavSourceCoordinator.kt`.
  - Extract a testable Binder adapter interface in front of `OsmAndAidlClient.kt` and unify route-arrival detection across `OsmAndAidlClient`, `NavSourceCoordinator`, and `OsmAndTurnMapper`.
