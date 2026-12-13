# Engineering & Test Work Log

Active work log for the Digital Instrument Cluster BLE subsystem. Detailed logs for **Steps 0–4D** (2026-11-25 to 2026-12-01) are archived verbatim in [WORK_LOG_STEPS_0_TO_4.md](archive/WORK_LOG_STEPS_0_TO_4.md); remaining work and open audit items live in [BACKLOG.md](BACKLOG.md).

## Milestone Index

| Milestone | Date | Commits | Summary |
|---|---|---|---|
| **Step 0 — Baseline & Toolchain** | 2026-11-25 | `addab69` | Verified ESP32-S3 bench + target Waveshare hardware, pinned `pioarduino 55.03.313` & `NimBLE 2.5.2` |
| **Step 1 — Minimal NimBLE** | 2026-11-25 | `addab69` | BLE advertise/connect/disconnect loop verified OTA on `/dev/ttyACM0` |
| **Step 2 — Custom `Nav Frame`** | 2026-11-26 | `7be6e85` | `14..74 B` packed LE `Nav Frame` (`9f1c...0002`), Core 0→Core 1 FreeRTOS queues, verified via nRF Connect |
| **Step 3 — Telemetry (`0x180F` + Custom)** | 2026-11-26 | `2c92c4a`, `ddfd769` | `8 B` `Cluster Telemetry` + SIG `0x2A19`, `<= 1 Hz` notifications, serial CLI (`batt`/`fuel`/`preset`) |
| **Step 4A — Android Companion & Hardening** | 2026-11-26 | `e214f8d`, `28e8528` | Kotlin app (`BleGattQueue`, `ClusterBleService`, 6-leg `DemoRouteSimulator`, `ManeuverView`), `14/14` tests |
| **Step 4B — OsmAnd AIDL & Hardening** | 2026-11-26 | `742b82a`, `19a489e` | `OsmAnd~ 5.4.10` V2 AIDL + `NavSourceCoordinator` + `/interrogate` fixes (`32/32` Android tests) |
| **Step 4C — GATT Ownership & Scheduler** | 2026-11-28 | `e59095f`, `b933ed5`, `472640d`, `ee849f3` | `BleGattQueue` session/timeout recovery, C++ `TelemetryScheduler`, `NavStatePublisher` (`43/43` Android, `7/7` C++) |
| **Step 4D — Full Codebase Audit Fixes** | 2026-12-01 | `c4875ac` | Closed all 25 Gemini audit findings across firmware, Android, and bridge (`56/56` Android, `14/14` C++) |
| **Step 5A — Waveshare 5" RGB LCD** | 2026-12-01 | `9c0db0f` | `800×480` RGB565 dashboard (`target_esp32s3_lcd5`), vendored libs in `lib_target/`, live OsmAnd~ OTA verified |
| **Android `BleLink` Seam Refactor** | 2026-12-02 | `4f0eea1`, `b3692e6`, `9342038`, `7bf3dfd`, `d7709fc` | Isolated Android BLE behind `BleLink`/`AndroidBleAdapter.kt` (`71/71` Android tests, `0` lint errors) |

---

## Step 5A — Waveshare `ESP32-S3-Touch-LCD-5` Bring-up & Android Companion Update (2026-12-01)

### Goal & Hardware Integration
- **Board Verified (`/dev/ttyACM0`):** `Waveshare ESP32-S3-Touch-LCD-5 Rev 1.1` (`MCN16R8`, `16 MB` Flash, `8 MB` OPI PSRAM, USB-Serial/JTAG `303A:1001`, BLE MAC `dc:b4:d9:26:23:bd`).
- **Stock LCD Sanity Check:** Flashed `09_lvgl_Porting_800x480_NO_Touch.bin` at `0x0`; confirmed clean `800×480` backlight + LVGL display bring-up.
- **Target Firmware Integration (`target_esp32s3_lcd5`):**
  - Vendored minimal Waveshare libraries (`ESP32_Display_Panel` `1.0.0`, `ESP32_IO_Expander` `1.0.1`, `esp-lib-utils` `0.1.2`) into `lib_target/`, scoped exclusively to `[env:target_esp32s3_lcd5]` in `platformio.ini` (`lib_extra_dirs = lib_target`, `-DCLUSTER_HAS_LCD=1`, `-Iinclude`).
  - Added `include/esp_panel_board_custom_conf.h` (`800×480` `ST7262` RGB565 at `16 MHz`, `800 * 10` bounce buffer, `CH422G` `0x20` on `I2C0` `SDA=8`/`SCL=9` driving `EXIO2` `LCD_BL` + `EXIO3` `LCD_RST`, `ESP_OPEN_TOUCH 0`).
  - Added `include/cluster_display.h` and `src/cluster_display.cpp` (`768 KB` PSRAM RGB565 canvas rendering BLE state, Nav maneuver/distance/street/ETA, Battery/Fuel telemetry, and bottom `R/G/B/W` strip) and wired `cluster_display::init()` / `syncDisplay()` into `src/main.cpp` on Core 1.
  - Updated `bridge-sync.sh` to exclude `lib_target/*` from `SNAPSHOT.txt`.

### Build, Flash, Serial & Phone Update Results
- **Host C++ (`./tests/run_host_tests.sh`):** `14/14` passed.
- **PlatformIO Builds:** `bench_esp32s3` `SUCCESS` (`RAM 10.3%`, `Flash 17.2%`, `583,293 B` image); `target_esp32s3_lcd5` `SUCCESS` (`RAM 10.7%`, `Flash 10.0%`, `668,173 B` image).
- **Target Flash & Boot (`/dev/ttyACM0`):** Uploaded `668,320 B` (`0x00010000`) + bootloader/partitions, hash verified; confirmed `[LCD] Ready: 800x480 RGB565 (PSRAM total=8388608 B, free=6847400 B)`, `[BLE] Advertising started as 'Cluster-BLE'` (`dc:b4:d9:26:23:bd`), and photo-verified live `DIGITAL CLUSTER` UI on the 5-inch LCD.
- **Android Companion Update (`I2404`, `10BF5Z158200345`):** Built `app-debug.apk`, installed via `adb install -r` (`Success`), and launched `com.visteon.cluster.companion/.MainActivity`.
- **Live OsmAnd~ OTA + Video Verification & Display Label Fix:**
  - Verified live OsmAnd~ navigation streaming over BLE onto the 5-inch LCD (`ROUNDABOUT EX 3` `21 m -> 2 m` -> `RIGHT` `705 m -> 360 m`, `ETA 3 -> 2 min`, `REM 1.4 -> 1.0 km`, `RX 54 -> 69` in video; disconnect `reason=0x213` -> `IDLE` -> clean reconnect `MTU=256`, `rx_ok=74 rx_err=0`).
  - Fixed `src/cluster_display.cpp` empty-street fallback so `NAVIGATING` shows `"Unnamed road"`, `REROUTING` shows `"Recalculating..."`, `ARRIVED` shows `"Destination reached"`, and `IDLE` shows `"Waiting for route..."` / `"Connect Android Companion"`. Rebuilt (`bench_esp32s3`: `583,293 B`; `target_esp32s3_lcd5`: `668,253 B`), flashed `target_esp32s3_lcd5` (`668,400 B` verified) to `/dev/ttyACM0`, and verified clean boot.

---

## Android Refactor — One Seam for the Bluetooth Link (2026-12-02)

### Goal & Design
- Completed Improvement 1 from [HANDOFF_ANDROID_IMPROVEMENT_1.md](archive/HANDOFF_ANDROID_IMPROVEMENT_1.md): isolated all Android Bluetooth code behind a single `BleLink` / `BleLinkEvent` seam without changing app behavior or `ClusterBleManager`'s public API (`ClusterBleService.kt` and `MainActivity.kt` unchanged).
- All 5 BLE timers (scan 12 s, connect 10 s, MTU 3.5 s, discovery 8 s, GATT op 4 s) moved behind the seam.

### Changes (`4f0eea1`, `b3692e6`, `9342038`, `7bf3dfd`, `d7709fc`)
- **`4f0eea1`:** Removed unused `BleGattQueue` members (`attachGatt()`, `currentSessionId()`, public `Handler` constructor, `onDescriptorWrite()`, test-only getters); made `clear()` private.
- **`b3692e6`:** Moved Android Bluetooth classes verbatim into `AndroidBleAdapter.kt`.
- **`9342038`:** Added `BleLink.kt` (`BleLink`, `BleLinkEvent`, `BleTransport`, `BleClock`, `BleLinkController` with single `onTransportEvent` stale-link gate), slimmed `ClusterBleManager.kt` (`1087` -> `220` lines), stripped Android types from `BleGattQueue.kt`, and rebuilt `ClusterBleManagerTest` (`9`) + added `BleLinkTest` (`17`).
- **`7bf3dfd`:** Logged milestone & live phone verification on `I2404`.
- **`d7709fc` (review fixes):** Reset `negotiatedMtu = 23` inside `BleLinkController.detachAndCloseLink()`, updated `BleLinkTest` to cover MTU-timeout fallback on reconnect after MTU 256, inlined single-caller `AndroidGattSession` into `AndroidGattLink`, removed test-only `BleGattQueue.isSessionWedged()`, and refreshed `codebase-memory-mcp`.

### Verification
- **Android Gradle (`d7709fc`):** `:app:testDebugUnitTest` `71/71` passed across `10` classes (`BleGattQueueTest` `5`, `BleLinkTest` `17`, `ClusterBleManagerTest` `9`, other `7` files unchanged at `40`); `lintDebug` `0` errors; `assembleDebug` `BUILD SUCCESSFUL`.
- **Live phone check on `I2404` (`9342038`):** All 6 checks passed (MTU 256 connect, telemetry read/refresh, demo route TX/seq, disconnect/reconnect replay, Bluetooth off/on recovery, zero crashes in `logcat`).
- **Not re-run:** Host C++ tests, PlatformIO builds (firmware unchanged), and post-`d7709fc` live phone check.
