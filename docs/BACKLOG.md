# Active Backlog & Open Items

Single source of truth for remaining firmware, Android, and documentation work. Items stay here until completed and logged in [WORK_LOG.md](WORK_LOG.md).

---

## 1. Next Hardware Milestone (Target Board)

- **`7Semi ADS1115` I2C ADC Integration (`FR-2` on `target_esp32s3_lcd5`):**
  - Wire `ADS1115` (`0x48`) on shared `I2C0` (`SDA=8`, `SCL=9`), coordinate bus initialization with `CH422G` (`0x20`) in `lib_target/`, implement non-blocking battery/fuel voltage reads with mV deadband (`simulated = false`), and test live telemetry presets / LCD updates.
- **Remaining Cluster Features & §5 Deliverables ([requirements.md](requirements.md)):**
  - Team creative extras (§4), project name & team member metadata, and final §5 consolidated report + project photo after full target integration.

---

## 2. Open Firmware Audit Findings (Awaiting Go-Ahead)

From the earlier 4-task firmware audit (no source changes applied yet):

- **[HIGH] `src/main.cpp`:** HWCDC USB-CDC blocking (~2 s per `Serial.printf` when host stops reading); permanent `loop()` lockout + unreachable CLI when `!g_bleReady`.
- **[HIGH] `src/cluster_display.cpp`:** UTF-8 non-ASCII street bytes rendered as blank spaces (`drawChar`), single-framebuffer live `memcpy` scanout tear risk (`drawBitmap`), and `fillRect()` UB if `x1 < x0` when offscreen.
- **[HIGH] `src/ble_nav_service.cpp`:** Partial `cleanupInitFailure()` leaves NimBLE active; `onConnect()` does not enforce `kMaxSubscribedPeers = 1`.
- **[MEDIUM] `src/telemetry_scheduler.cpp`, `src/cluster_display.cpp`, `lib_target/`:** `onAllPeersDisconnected()` clears pending telemetry; `cluster_display` leaks canvas/board on `init()` failure and hardcodes `800×480`; `CH422G` shares legacy `i2c_driver_install` on `SDA=8`/`SCL=9` (coordinate with `ADS1115`).
- **[LOW] `src/main.cpp` (`POLISH-01` from Gemini review):** `if (nav.status == NavStatus::IDLE && nav.seq == 0)` logs `"Peer disconnected; NavState reset to IDLE"` if a phone sends an `IDLE` frame whose wrapped `seq` lands on `0` (state update is still right).

---

## 3. Open Android Architecture & Polish Items (Awaiting Go-Ahead)

Visual before-and-after diagrams live in [architecture-review-android-2026-12-02.html](reports/architecture-review-android-2026-12-02.html) (Improvement 1 is **complete** in `4f0eea1..d7709fc`).

| # | Item | Rating | Main Files | Notes |
|---|---|---|---|---|
| 2 | **Collapse the navigation relay:** `NavStatePublisher` has 10 pass-through methods for `NavSourceCoordinator`; merge them and move the demo ticker inside. | Strong | `ble/ClusterBleService.kt`, `nav/NavSourceCoordinator.kt` | Touches `ClusterBleService.kt`; `ClusterBleServiceTest.kt` only tests `NavStatePublisher`. |
| 3 | **Give the OsmAnd link one testable seam:** ~550 lines of bind/poll/reconnect code have no test; put a Binder adapter seam + fake OsmAnd in front. | Worth exploring | `nav/OsmAndAidlClient.kt` | `ADirectionInfo` cannot be constructed directly in plain JVM tests, which sets the seam boundary. |
| 4 | **Answer "has the route ended?" in one place:** Arrival logic is split across 4 places. | Worth exploring | `nav/OsmAndAidlClient.kt`, `nav/NavSourceCoordinator.kt`, `nav/OsmAndTurnMapper.kt` | — |
| 5 | **Decide "ready to connect?" once:** Same 3 checks appear 5 times, and banner refreshes from 8 places. | Worth exploring | `MainActivity.kt`, `ble/ClusterBleService.kt`, `ble/ClusterBleManager.kt` | — |
| — | **`POLISH-02` (Low):** Unregister old callback ID on `ipcHandler` before unbinding in `OsmAndAidlClient.connect(forceRebind = true)`. | Low | `nav/OsmAndAidlClient.kt` | Harmless to client state (`sessionToken` guards it), avoids leaving an extra callback in OsmAnd across manual reconnects. |

---

## 4. Android Live Phone Smoke-Check Checklist (`I2404` + Target/Bench Board)

Run only with user confirmation (`adb install -r`):

1. **Scan & Connect:** Reaches `Connected` with `Ready (MTU 256)`.
2. **Telemetry:** Battery and fuel values appear and update on `Refresh` (`RX` increments).
3. **Demo route:** `Next Step` increments `TX` by 1 with matching `seq`.
4. **Disconnect & Reconnect:** Disconnect resets MTU to `23`; reconnect replays exactly 1 navigation frame with its original `seq`.
5. **Bluetooth toggled off:** Transitions to `Disconnected` + Bluetooth-off banner; recovers to `Connected (MTU 256)` after Bluetooth turns back on.
6. **Stability:** No crash in `adb logcat`.
