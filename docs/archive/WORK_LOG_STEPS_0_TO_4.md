# Engineering & Test Work Log — Archive (Steps 0–4D)

> Archived detailed logs for Steps 0 through 4D (2026-11-25 to 2026-12-01). For the milestone index and recent/active work, see [WORK_LOG.md](../WORK_LOG.md).
---

## Step 0 — Board Identification, Requirements & Toolchain Setup (2026-11-25)

### Hardware Baseline
- **Bench BLE Test Board (on `/dev/ttyACM0`):**
  - SoC: `ESP32-S3 (QFN56)` (revision `v0.2`), 40 MHz crystal, native USB-Serial/JTAG (`303a:1001`)
  - Memory: `8 MB` Quad SPI Flash (JEDEC `c8:4017`), `8 MB` Embedded PSRAM (`AP_3v3`)
  - Base MAC: `1c:db:d4:44:58:14`
- **Target Instrument Cluster Board (verified from PCB photos):**
  - Board: Waveshare `ESP32-S3-Touch-LCD-5` `Rev 1.1` (`800×480` RGB LCD; touch unused)
  - Module: `ESP32-S3-WROOM-1` (`MCN16R8`) — `16 MB` Flash, `8 MB` PSRAM
  - External ADC (FR-2): `7Semi ADS1115` 16-bit 4-Channel I2C ADC connected via onboard `SDA`/`SCL` terminals
- **Compatibility Note:** Both bench and target boards use the ESP32-S3 SoC (BLE 5.0 / LE only), so BLE firmware transfers directly.

### Toolchain & Decisions
- **Framework:** PlatformIO (`6.2.0.post1`) + Arduino framework via `pioarduino` release `55.03.313` (`framework-arduinoespressif32 @ 3.3.13`, `ESP-IDF 5.5.6`)
  - *Why `pioarduino 55.03.313` instead of legacy `espressif32`:* Waveshare's `ESP32_Display_Panel` library for the 5-inch RGB LCD requires Arduino ESP32 Core `3.0.6+`, while official PlatformIO `espressif32` remains on `2.0.17`. Release `55.03.313` avoids bleeding-edge Core `4.0.0` (`61.04.00`) while staying compatible with both `ESP32_Display_Panel` and `NimBLE-Arduino v2.x`.
- **BLE Stack:** `h2zero/NimBLE-Arduino @ 2.5.2` (lower internal SRAM/Flash usage than Bluedroid, leaving headroom for the 800×480 RGB display framebuffers/DMA).
- **CLI Tools Installed:** `pio` (`/home/pratham/.local/bin/pio`), `esptool v5.7.0` (`/home/pratham/.local/bin/esptool`), `toolchain-xtensa-esp-elf @ 14.4.0+20261030`.
- **Docs Updated:** [requirements.md](../requirements.md) updated to match the photographed board (`MCN16R8`) and `7Semi ADS1115` I2C ADC decision.

---

## Step 1 — Minimal NimBLE Advertise & Connect Test (2026-11-25)

### Goal
Verify the ESP32-S3 bench board boots, initializes `NimBLE`, advertises cleanly over BLE, accepts phone connections, logs MTU/connection events over USB-CDC serial, and automatically restarts advertising on disconnect.

### Files Created
- `platformio.ini` — `bench_esp32s3` (`esp32-s3-devkitc1-n8r8`, default) and `target_esp32s3_lcd5` (`esp32-s3-devkitc1-n16r8`) environments with USB-CDC serial flags
- `include/ble_config.h` — Device name (`Cluster-BLE`), preferred MTU (`256`), heartbeat interval (`5000 ms`)
- `src/main.cpp` — Minimal `NimBLE` server with `ClusterServerCallbacks` (`onConnect`, `onDisconnect`, `onMTUChange`), auto-re-advertising on disconnect, and non-blocking 5s `[STATUS]` heartbeat
- `README.md`, `.gitignore`, `docs/requirements.md`

### Build & Test Results
- **Build (`bench_esp32s3`):** `SUCCESS`
  - Image size: `566,405 bytes`
  - RAM: `10.2%` (`33,368 / 327,680 bytes`)
  - Flash: `16.7%` (`558,653 / 3,342,336 bytes`)
- **Flash (`pio run -t upload --upload-port /dev/ttyACM0`):** `SUCCESS`
- **Serial Verification (`115200` baud on `/dev/ttyACM0`):**
  - Observed `NimBLE Started!`, `NimBle host synced.`, `[BLE] Advertising started as 'Cluster-BLE'`, `Address: 1c:db:d4:44:58:15 | Preferred MTU: 256`, and `[STATUS] uptime=5s | peers=0 | advertising=yes`.
- **Over-the-Air Phone Verification:**
  - User connected and disconnected from phone while monitoring via `pio device monitor`; connect and disconnect events verified in terminal logs.

---

## Step 2 — Custom Navigation GATT Service & Packed Binary `Nav Frame` (2026-11-26)

### Goal & Design Decisions
- **Phone OS Locked to Android Only:** Updated [requirements.md](../requirements.md) Open Item #2 to `Decided: Android only`.
- **Navigation Architecture Research ([nav_ble_research.md](../nav_ble_research.md)):**
  - Confirmed Bluetooth SIG `Location and Navigation Service` (`0x1819`) lacks turn maneuver icons, next-turn distance, and street names (and uses the wrong GATT direction), requiring a custom 128-bit GATT service (`FR-5`).
  - Selected **Option A: Single Atomic Packed Little-Endian Binary `Nav Frame`** (`14..74` bytes) rather than 4 separate characteristics, avoiding Android `BluetoothGatt` single-in-flight write queueing conflicts (`ERROR_GATT_WRITE_REQUEST_BUSY`) and torn UI frames.
  - Decoupled all NimBLE Core 0 callbacks (`4096`-byte `host_task` stack) from `Serial` I/O, heavy heap allocation, and UI work using FreeRTOS queues (`1`-slot `xQueueOverwrite` mailbox for `NavState` and decode errors; `8`-slot queue for link events) to keep target `800×480` RGB LCD DMA safe.

### Files Created & Updated
- [requirements.md](../requirements.md) — Locked Open Item #2 to `Decided: Android only`
- [nav_ble_research.md](../nav_ble_research.md) — Primary-source research on Android BLE GATT serialization, Android 13–15 restrictions, OsmAnd AIDL + built-in demo simulator strategy, and NimBLE `v2.5.2` internals
- `include/ble_config.h` — Added custom 128-bit `kClusterServiceUuid` (`9f1c0001-6b3e-4d7a-9c21-8e5a7c000001`) and `kNavFrameCharUuid` (`9f1c0001-6b3e-4d7a-9c21-8e5a7c000002`)
- `include/nav_protocol.h` & `src/nav_protocol.cpp` — POD `NavState`, `NavStatus`, `NavManeuver`, `DecodeError`, strict bounds-checked `decode()` (`14..74` bytes), `encodeIdleFrame()`, and string helpers
- `include/ble_nav_service.h` & `src/ble_nav_service.cpp` — NimBLE GATT server hosting `Nav Frame` (`READ | WRITE | WRITE_NR`, max `74` bytes, `0x2901` `"Nav Frame"` descriptor, default 14-byte `IDLE` frame) with `enableScanResponse(true)` set prior to `setName()` so the 128-bit UUID and device name fit legacy 31-byte ADV + scan response packets
- `src/main.cpp` — Core 1 `loop()` polling `ble_nav::pollLinkEvent()`, `pollNavUpdate()`, and `pollNavError()`, plus `[NAV]` and 5s `[STATUS]` serial logging

### Build & Test Results
- **Build (`bench_esp32s3`):** `SUCCESS` (zero compiler warnings in project sources)
  - Image size: `574,205 bytes`
  - RAM: `10.2%` (`33,464 / 327,680 bytes`)
  - Flash: `16.9%` (`565,365 / 3,342,336 bytes`)
- **Build (`target_esp32s3_lcd5`):** `SUCCESS`
  - Image size: `574,285 bytes`
  - RAM: `10.2%` (`33,464 / 327,680 bytes`)
  - Flash: `8.6%` (`565,445 / 6,553,600 bytes`)
- **Flash (`pio run -e bench_esp32s3 -t upload --upload-port /dev/ttyACM0`):** `SUCCESS`
- **Serial Verification (`115200` baud on `/dev/ttyACM0`):**
  - Observed `Instrument Cluster - BLE Step 2 Test`, `NimBLE Started!`, `NimBle host synced.`, `[BLE] Service UUID : 9f1c0001-6b3e-4d7a-9c21-8e5a7c000001`, `[BLE] Nav Frame    : 9f1c0001-6b3e-4d7a-9c21-8e5a7c000002 (14..74B, R/W/WNR)`, `[BLE] Advertising started as 'Cluster-BLE'`, `Address: 1c:db:d4:44:58:15 | Preferred MTU: 256`, and `[STATUS] uptime=5s | peers=0 | adv=yes | nav=IDLE (NONE, 0m, "") | rx_ok=0 rx_err=0`.
- **Over-the-Air Phone Verification:**
  - Verified by user from Android **nRF Connect** (`Nav Frame` read/write confirmed).

---

## Step 3 — Bidirectional Cluster Telemetry (`0x180F`/`0x2A19` + Custom `Cluster Telemetry`) (2026-11-26)

### Goal & Design Decisions
- **Standard + Custom Telemetry Split ([nav_ble_research.md](../nav_ble_research.md) §1.2, §4.2):**
  - Added standard Bluetooth SIG **Battery Service** (`0x180F`) / **Battery Level** (`0x2A19`, `READ | NOTIFY`, `1` byte `uint8` `0–100%`, `0x2904` Presentation Format `FORMAT_UINT8` + unit `0x27AD` percentage, auto `0x2902` CCCD).
  - Added custom **Cluster Telemetry** characteristic (`9f1c0001-6b3e-4d7a-9c21-8e5a7c000003`, `READ | NOTIFY`, `8` bytes packed LE, `0x2901` `"Cluster Telemetry"`, auto `0x2902` CCCD) inside `kClusterServiceUuid`:
    - `batt_mv` (`uint16` LE), `batt_pct` (`uint8`), `fuel_mv` (`uint16` LE), `fuel_pct` (`uint8`), `flags` (`uint8`: `0x01=LOW_BATT` `<=20%`, `0x02=LOW_FUEL` `<=15%`, `0x04=SIM`), `rsv` (`uint8` `0`).
  - Added `0x180F` alongside `kClusterServiceUuid` in legacy ADV (25/31 bytes) while keeping `"Cluster-BLE"` in scan response.
- **Rate-Limited Notifications & Serial-Triggered Bench Input:**
  - `ble_nav::updateTelemetry()` + `ble_nav::tickTelemetry()` immediately update GATT attributes on every change (so `READ` is always current) and rate-limit `NOTIFY` to `<= 1 Hz` (`1000 ms`) when peers are connected (`0x2A19` only notifies when `batt_pct` changes).
  - Core 0 `onSubscribe` callbacks push `SubscribeEvent` onto an 8-slot FreeRTOS queue for safe Core 1 serial logging.
  - Added non-blocking serial commands in `src/main.cpp` (`batt <0..100>`, `fuel <0..100>`, `set <batt%> <fuel%>`, `bmv <mV>`, `fmv <mV>`, `preset <full|ok|low|crit>`, `status`, `help`).

### Files Created & Updated
- `include/ble_config.h` — Added `kTelemetryCharUuid`, `kBatteryServiceUuid16` (`0x180F`), `kBatteryLevelCharUuid16` (`0x2A19`), and `kTelemetryMinNotifyIntervalMs` (`1000`).
- `include/telemetry_protocol.h` & `src/telemetry_protocol.cpp` — POD `TelemetryState`, scaling helpers (`11000..12800 mV` battery, `500..4500 mV` fuel), warning flags, `encode()`, and `formatFlags()`.
- `include/ble_nav_service.h` & `src/ble_nav_service.cpp` — Registered `Cluster Telemetry` + `0x180F`/`0x2A19`, `onSubscribe` queue reporting, `updateTelemetry()`, `tickTelemetry()`, and `txNotifyCount()`.
- `src/main.cpp` — Added serial command parser, subscribe/telemetry logging, and updated `[STATUS]` heartbeat with `batt`, `fuel`, `flags`, and `tx_ntf`.

### Build & Test Results
- **Build (`bench_esp32s3`):** `SUCCESS` (zero compiler warnings)
  - Image size: `580,337 bytes`
  - RAM: `10.3%` (`33,592 / 327,680 bytes`)
  - Flash: `17.1%` (`571,049 / 3,342,336 bytes`)
- **Build (`target_esp32s3_lcd5`):** `SUCCESS`
  - Image size: `580,417 bytes`
  - RAM: `10.3%` (`33,592 / 327,680 bytes`)
  - Flash: `8.7%` (`571,129 / 6,553,600 bytes`)
- **Flash (`pio run -e bench_esp32s3 -t upload --upload-port /dev/ttyACM0`):** `SUCCESS`
- **Serial Verification (`115200` baud on `/dev/ttyACM0`):**
  - Observed `Instrument Cluster - BLE Step 3 Test`, `NimBLE Started!`, `NimBle host synced.`, `[BLE] Telemetry    : 9f1c0001-6b3e-4d7a-9c21-8e5a7c000003 (8B, R/N)`, `[BLE] Battery Svc  : 0x180F / 0x2A19 (1B, R/N)`, `[TEL] Initial: batt=85% (12530 mV) | fuel=72% (3380 mV) | flags=0x04 [SIM]`.
  - Tested serial triggers `help`, `batt 45`, `fuel 12` (`flags=0x06 [LOW_FUEL|SIM]`), `preset low` (`18%/14%`, `flags=0x07 [LOW_BATT|LOW_FUEL|SIM]`), `bmv 11540` (`30%`), `fmv 4100` (`90%`), invalid-input rejections (`batt 150`, `foo`), `set 85 72`, and `status`.
- **Over-the-Air Phone Verification:**
  - Verified by user via terminal + Android **nRF Connect** screenshot on `Cluster-BLE` (`1C:DB:D4:44:58:15`):
    - `Battery Service` (`0x180F`) / `Battery Level` (`0x2A19`): `Notifications enabled` (`0x2902`), `0x2904` Presentation Format present, displaying `100%`.
    - `Cluster Telemetry` (`9f1c0001-6b3e-4d7a-9c21-8e5a7c000003`): `Notifications enabled` (`0x2902`), `0x2901` User Description `"Cluster Telemetry"`, live payload `(0x) 00-32-64-94-11-64-04-00` (`12800 mV`, `100%` batt, `4500 mV`, `100%` fuel, `flags=0x04 [SIM]`).

---

## Step 4A — Android Companion App (Route Simulator + Live Telemetry UI) (2026-11-26)

### Goal & Design Decisions
- **Kotlin BLE Companion (`android/`):** Implemented an Android companion app (`com.visteon.cluster.companion`, `minSdk 26`, `compileSdk 34`, `targetSdk 34`, AGP `8.7.3`, Kotlin `2.0.21`, Gradle `8.11.1`) aligned with [nav_ble_research.md](../nav_ble_research.md) §3–4.
- **Serialized Single-In-Flight GATT Queue (`BleGattQueue`):** Enforces Android's one-pending-operation rule (`ReadCharacteristic`, `WriteCharacteristic` with `WRITE_TYPE_DEFAULT`, `WriteDescriptor` for `0x2902`), handles API 33+ stateless `writeCharacteristic`/`writeDescriptor` and `onCharacteristicRead`/`onCharacteristicChanged` alongside API `< 33` compatibility branches, coalesces queued `NAV_FRAME` writes (`tag`-matched ACK accounting), and includes a `4000 ms` watchdog timeout.
- **Android 12–16 Permissions & Foreground Service (`ClusterBleService`):** Uses `FOREGROUND_SERVICE_CONNECTED_DEVICE` (`android:foregroundServiceType="connectedDevice"`), `BLUETOOTH_SCAN` (`neverForLocation`), `BLUETOOTH_CONNECT`, `POST_NOTIFICATIONS` (prompted without blocking BLE if declined), and `maxSdkVersion="30"` for legacy Bluetooth/Location permissions.
- **Deterministic 6-Leg Route Simulator (`DemoRouteSimulator`):** Emits `1 Hz` `Nav Frame` updates (`STRAIGHT` → `RIGHT` → `ROUNDABOUT` exit 2 → `SHARP_LEFT` → `KEEP_RIGHT` → `ARRIVE` (`ARRIVED`)) with Start/Pause, Next Step, and Reset Idle controls plus custom `ManeuverView` canvas icons for all 17 maneuvers.

### Files Created & Updated
- `.gitignore`, `README.md`, `AGENTS.md`, `docs/WORK_LOG.md`
- `android/settings.gradle.kts`, `android/build.gradle.kts`, `android/gradle.properties`, `android/gradlew*`, `android/gradle/wrapper/*`, `android/app/build.gradle.kts`, `android/app/proguard-rules.pro`, `android/app/src/main/AndroidManifest.xml`
- `android/app/src/main/java/com/visteon/cluster/companion/protocol/` — `NavProtocol.kt`, `TelemetryProtocol.kt`
- `android/app/src/main/java/com/visteon/cluster/companion/ble/` — `BleConstants.kt`, `BlePermissions.kt`, `BleGattQueue.kt`, `ClusterBleManager.kt`, `ClusterBleService.kt`
- `android/app/src/main/java/com/visteon/cluster/companion/sim/` — `DemoRouteSimulator.kt`
- `android/app/src/main/java/com/visteon/cluster/companion/ui/` & `MainActivity.kt` & `res/` — `ManeuverView.kt`, `MainActivity.kt`, `activity_main.xml`, `colors.xml`, `strings.xml`, `themes.xml`, `ic_cluster_link.xml`
- `android/app/src/test/java/com/visteon/cluster/companion/` — `NavProtocolTest.kt`, `TelemetryProtocolTest.kt`, `DemoRouteSimulatorTest.kt`

### Build, Unit Test & Live OTA Verification
- **Gradle (`./gradlew testDebugUnitTest assembleDebug --no-daemon`):** `BUILD SUCCESSFUL`
  - Unit tests: `9` passed, `0` failed, `0` skipped (`NavProtocolTest`: 5, `TelemetryProtocolTest`: 3, `DemoRouteSimulatorTest`: 1).
  - Debug APK: `android/app/build/outputs/apk/debug/app-debug.apk` (`5.5M`).
- **Live Phone + Bench ESP32-S3 Verification (`I2404`, Android 16 / API 36 via USB `adb` + `/dev/ttyACM0`):**
  - Connected to `Cluster-BLE` (`1C:DB:D4:44:58:15`), negotiated `MTU = 256` (`253 B` ATT payload), and subscribed to `0x2902` notifications on both `Cluster Telemetry` and SIG `0x2A19`.
  - Verified full 6-leg demo route transmission (`seq=33..48`, ESP32 `rx_ok=44 rx_err=0`, ending in `ARRIVED "Test Lab Destination"`), plus a fresh post-reset `Next Step` / `Reset Idle` run (`seq=1..2`, `rx_ok=2 rx_err=0`; note `resetToIdle()` increments `seq` cleanly).
  - Verified 10-second live telemetry preset sweep (`preset full` `100%/100%` `12800mV/4500mV` `SIM` → `preset ok` `85%/72%` → `preset low` `18%/14%` `LOW_BATT|LOW_FUEL|SIM` → `preset crit` `5%/3%` `LOW_BATT|LOW_FUEL|SIM` → `preset ok` `85%/72%`), confirming live `LOW BATT` / `LOW FUEL` badges and matching `0x2A19` updates on the phone UI (`tx_ntf=10`, `RX: 6`).

---

## Step 4A Hardening — Swarm Audit Fixes (Android Lint, Lifecycle, GATT Queue & ESP32 Telemetry/CLI) (2026-11-26)

### Fixes Applied
- **Android Manifest & Permissions (`AndroidManifest.xml`, `BlePermissions.kt`, `MainActivity.kt`):**
  - Added `ACCESS_COARSE_LOCATION` (`maxSdkVersion="30"`) alongside `ACCESS_FINE_LOCATION` to fix the `CoarseFineLocation` Android Lint error.
  - Fixed `btnGrantPermissions` so tapping `"Enable Bluetooth"` opens Bluetooth settings when BLE permissions are already granted even if optional `POST_NOTIFICATIONS` was declined, and preserved prompt state across activity recreation (`onSaveInstanceState`).
- **Android BLE Service, Queue & Manager (`ClusterBleService.kt`, `BleGattQueue.kt`, `ClusterBleManager.kt`):**
  - Fixed `ClusterBleService` foreground-service start/stop contract (`promoteToForegroundIfPermitted()` before early exit, `stopSelf()` on disconnect/scan-timeout after active session), added `FOREGROUND_SERVICE_IMMEDIATE` for Android 14–16 immediate notification display, deduplicated unchanged notification updates, and removed the obsolete `< O` SDK check.
  - Added typed `(OpKind, UUID)` callback matching and API 33+ error status logging to `BleGattQueue` so late callbacks after a `4000 ms` timeout cannot pop the next in-flight GATT operation.
  - Guarded `ClusterBleManager.onMtuChanged` against duplicate service discovery, preserved discovery error messages instead of overwriting with `"Disconnected by user"`, and cleared stale telemetry/nav state on disconnect.
- **Android UI & Simulator (`ManeuverView.kt`, `activity_main.xml`, `DemoRouteSimulator.kt`, `*Test.kt`):**
  - Reset `mutedPaint.alpha` in `ManeuverView.onDraw()`, reused pre-allocated `Path`/`RectF` objects (eliminating all 6 `DrawAllocation` lint warnings), respected view padding, updated TalkBack `contentDescription`, aligned `MERGE`/`KEEP_*` strokes, set `48dp` `minHeight` on `btnRefreshTelemetry`, aligned the 3 simulator buttons onto one row (`132 px` height), and added `require(legs.isNotEmpty())` to `DemoRouteSimulator`.
  - Expanded JVM unit tests from `9` to `14` (`NavProtocolTest`: 7, `TelemetryProtocolTest`: 4, `DemoRouteSimulatorTest`: 3).
- **ESP32 Firmware (`include/telemetry_protocol.h`, `src/telemetry_protocol.cpp`, `src/nav_protocol.cpp`, `src/ble_nav_service.cpp`, `src/main.cpp`):**
  - Tracked per-characteristic `0x2902` CCCD subscribed handles (`portMUX_TYPE` protected across Core 0/Core 1) and sent explicit stack-buffered `notify(frame, len, handle)` frames so `tx_ntf` counts only real subscribed deliveries and pre-CCCD updates are not dropped.
  - Added `bool simulated = true` to `telemetry_protocol` setters (preparing for `ADS1115`), clamped percentages inside `recomputeFlags()`, formatted unknown flag bits safely, added UTF-8 sequence validation/sanitization in `nav_protocol::decode()`, and hardened `src/main.cpp` serial CLI parsing (trailing-token rejection, `>63`-char overflow rejection, `ERANGE` check, non-printable filtering, and `g_bleReady` loop guard).

### Fresh Build, Lint, Unit Test & Live OTA Verification
- **PlatformIO Builds (`bench_esp32s3` & `target_esp32s3_lcd5`):** `SUCCESS` (`0` warnings; `bench_esp32s3`: `581,609 B` image, `33,632 B` / `10.3%` RAM, `572,293 B` / `17.1%` Flash; `target_esp32s3_lcd5`: `581,689 B` image, `33,632 B` / `10.3%` RAM, `572,373 B` / `8.7%` Flash).
- **Android Gradle (`./gradlew lintDebug testDebugUnitTest assembleDebug --no-daemon --rerun-tasks`):** `BUILD SUCCESSFUL` (`lintDebug`: `0 errors`, `60 warnings`; unit tests: `14` passed, `0` failed, `0` skipped; `app-debug.apk`: `5.5M`).
- **Live Hardware OTA (`/dev/ttyACM0` + Android 16 `I2404`):**
  - Verified serial CLI validation (`batt 50 99`, `status foo`, `>63`-char command rejection) and full BLE lifecycle (`MTU 256`, immediate foreground notification `active_notification=True`, 6-leg Demo Route + `Next Step` + `Reset Idle` `rx_ok=18 rx_err=0`, telemetry sweep + 150 ms `batt 60`/`65` `queued(<=1Hz)` → `Flushed` `tx_ntf=14` / phone `RX: 8`, clean disconnect `reason=0x213` restoring `adv=yes` and clearing UI telemetry + `startRequested=false`).

---

## Step 4B — OsmAnd AIDL Live Navigation Provider (2026-11-26)

### Goal & Design Decisions
- **OsmAnd V2 AIDL Integration (`net.osmand:android-aidl-lib:5.5`):**
  - Added OsmAnd's Ivy repository (`https://builder.osmand.net`) in `android/settings.gradle.kts`, `net.osmand:android-aidl-lib:5.5` in `android/app/build.gradle.kts`, and `<queries>` entries in `AndroidManifest.xml` for `net.osmand.plus` (F-Droid `OsmAnd~` / OsmAnd+), `net.osmand` (Play Store), `net.osmand.dev`, `net.osmand.aidl.OsmandAidlServiceV2`, and `net.osmand.aidl.REQUEST_PERMISSIONS`.
  - Verified `IOsmAndAidlInterface.Stub` transaction IDs 1–99 match between `5.4` and `5.5`.
  - Combined `registerForNavigationUpdates()` push callbacks (`ADirectionInfo`: `distanceTo`, `turnType`, `isLeftSide`) with 1 Hz `getAppInfo()` polling (`AppInfoParams`: `leftTime`, `leftDistance`, `turnInfo` bundle keys `next_turn_type`, `next_turn_distance`, `next_turn_name`, `current_turn_name`) on a dedicated `HandlerThread("OsmAndAidlIpc")` so Binder IPC never blocks the UI thread.
  - Handled OsmAnd `<= 5.4.x` (`OsmAnd~ 5.4.10`, which lacks OsmAnd 5.5's `AidlPermissionRequestActivity`) cleanly by probing `resolveActivity` first and falling back to launching OsmAnd (`Menu › Plugins`) with automatic reconnect on return.
- **TDD Seams & Source Coordination (`com.visteon.cluster.companion.nav`):**
  - `OsmAndTurnMapper.kt`: Maps OsmAnd string turn codes (`C`, `TL`, `TSLL`, `TSHL`, `TR`, `TSLR`, `TSHR`, `KL`, `KR`, `TU`, `TRU`, `RNDB<n>`, `RNLB<n>`, `OFFR`) and integer fallbacks (`1..14`) to `NavFrame`, converts `leftTime` → `etaMin` (ceil min) and `leftDistance` → `remDist100m` (`0.1 km` units), preserves final-leg `ARRIVE`, and maps route completion inside `150 m` to `ARRIVED`.
  - `NavSourceCoordinator.kt`: Arbitrates exclusively between `DemoRouteSimulator` (`DEMO`) and OsmAnd (`OSMAND`), pauses demo ticks when switching to `OSMAND`, deduplicates identical OsmAnd frames, keeps `ARRIVED` sticky across idle polls until reset/next route, and maintains a monotonic `0..255` `seq`.
  - Updated `ClusterBleService.kt`, `MainActivity.kt`, `activity_main.xml`, and `strings.xml` with a `Demo | OsmAnd` toggle, OsmAnd status/action row, and automatic BLE sync on `ConnectionState.READY`.

### Build, Lint, Unit Test & Live OTA Verification
- **Android Gradle (`./gradlew lintDebug testDebugUnitTest assembleDebug --no-daemon`):** `BUILD SUCCESSFUL`
  - `lintDebug`: `0 errors`, `53 warnings`.
  - Unit tests: `20` passed, `0` failed, `0` skipped (`NavSourceCoordinatorTest`: 3, `OsmAndTurnMapperTest`: 3, `NavProtocolTest`: 7, `TelemetryProtocolTest`: 4, `DemoRouteSimulatorTest`: 3).
  - Debug APK: `android/app/build/outputs/apk/debug/app-debug.apk` (`6.5M`).
- **Live Phone + OsmAnd~ + Bench ESP32-S3 Verification (`I2404`, Android 16 + `OsmAnd~ 5.4.10` `net.osmand.plus` + `/dev/ttyACM0`):**
  - Authorized `Cluster BLE Companion` in `OsmAnd~` (`enabled: true` in `OsmandAidlService` logs), confirmed 1 Hz `getAppInfo()` polling and `OSMAND IDLE` readiness.
  - Ran a simulated navigation route in `OsmAnd~` while `OsmAnd~` stayed in the foreground (`net.osmand.plus/.activities.MapActivity`) and `Cluster BLE Companion` streamed in the background via its `connectedDevice` foreground service (`id=401`):
    - Verified live turn frames on `/dev/ttyACM0` (`rx_ok=91 rx_err=0`): `[NAV] seq=63..67 | status=NAVIGATING | maneuver=LEFT | dist=425..366 m | eta=1 min | rem=0.5..0.4 km | street="SH73 Sir M Vishweshwarayya Marg"` advancing onto `[NAV] seq=81 | status=NAVIGATING | maneuver=STRAIGHT | dist=25 m | eta=0 min | rem=0.0 km`.
    - Verified simultaneous bidirectional telemetry over the active OsmAnd BLE link (`preset low` → `batt=18%/11324mV`, `fuel=14%/1060mV`, `flags=0x07 [LOW_BATT|LOW_FUEL|SIM]`, `tx_ntf=2` → `preset ok` `85%/72%`).

---

## Step 4B Hardening — `/interrogate` Swarm Audit Fixes (Lifecycle, OsmAnd IPC & Navigation State) (2026-11-26)

### Fixes Applied
- **Lifecycle & State Persistence (`ClusterBleService.kt`, `MainActivity.kt`):**
  - Cleared `bleService = null` and `collectorJob = null` inside `MainActivity.onStop()` so destroyed service references cannot survive unbinding.
  - Persisted the selected `NavSourceMode` per application context in `ClusterBleService.savedNavModes` (`Collections.synchronizedMap(WeakHashMap<Context, NavSourceMode>())`) and restored `OSMAND` mode + `osmAndClient.connect()` in `ClusterBleService.onCreate()`, plus saved `KEY_NAV_SOURCE_MODE` and `KEY_PENDING_OSMAND_RECONNECT` across `MainActivity` recreation.
  - Replaced `pendingConnectAfterPrompt` boolean with an explicit `PendingConnectStep` state machine (`NONE`, `AWAITING_PERMISSIONS`, `AWAITING_BLUETOOTH_ENABLE`, `READY_TO_RESUME`, `READY_AFTER_BLUETOOTH`) so Activity rotation during permission or Bluetooth prompts resumes cleanly in `onServiceConnected()` without dropping or duplicating dialogs.
- **OsmAnd IPC Concurrency & Bundle Boundary (`OsmAndAidlClient.kt`, `OsmAndAidlClientExtractTest.kt`):**
  - Added `sessionToken` compare-and-set / token checks across `handleRemoteDrop()`, `initializeSession()`, `pollAndEmit()`, and `emitState()`, plus `isBindingPending` tracking so stale remote drops or blocked RPCs never unbind a newer `connect()` session, emit stale `PERMISSION_REQUIRED`, or schedule orphan `pollRunnable` ticks.
  - Unified teardown via `teardownSession(emitDisconnected, unbindSynchronously)` so normal `disconnect()` runs `unregisterCallbackQuietly()` on `ipcHandler` before unbinding on `mainHandler`, while `shutdown()` and `NOT_INSTALLED` unbind synchronously without leaking bindings.
  - Extracted pure `OsmAndAidlClient.extractNavSample()` validating `next_turn_distance` with `as? Int` so `null`/non-`Int` bundle values preserve `OsmAndTurnMapper`'s `leftDistanceM` fallback.
- **Mapper & Coordinator State Machine (`OsmAndTurnMapper.kt`, `NavSourceCoordinator.kt`):**
  - Widened `etaMin` and `remDist100m` calculations to `Long` before clamping to `0xFFFF` (preventing signed `Int` overflow).
  - Normalized ASCII control characters inside `pickStreet()` before checking non-emptiness so control-char-only street names fall back to `currentTurnName`.
  - Replaced raw `wasRouteActive` / `prevLeftDistanceM` with `wasNavigating` (`false` during `REROUTING`) and `approachDistanceM()` (`0..150 m`) so final-leg `0 m` `leftDistanceM` routes still emit `ARRIVE` and `ARRIVED` while cancelling during `REROUTING` returns `IDLE`.
  - Cleared `latestOsmAndFrame` via `clearOsmAndRouteState()` when switching back to idle `OSMAND` mode, and routed `startOrResumeDemo()` and `resetDemoToIdle()` through `emitIfChanged()` for deduplication.

### Fresh Build, Lint, Unit Test, Adversary Repro & Device Verification
- **Android Gradle (`./gradlew lintDebug testDebugUnitTest assembleDebug --no-daemon`):** `BUILD SUCCESSFUL`
  - `lintDebug`: `0 errors`, `53 warnings`.
  - Unit tests: `32` passed, `0` failed, `0` skipped (`NavSourceCoordinatorTest`: 7, `OsmAndAidlClientExtractTest`: 5, `OsmAndTurnMapperTest`: 6, `NavProtocolTest`: 7, `TelemetryProtocolTest`: 4, `DemoRouteSimulatorTest`: 3).
  - Debug APK: `android/app/build/outputs/apk/debug/app-debug.apk` (`6.5M`).
- **Adversarial Repro Suites Against Fixed Code:**
  - Lifecycle & IPC harness (`./android/adversary-repro/run.sh`): `OK (15 tests)` (`0` failures).
  - Protocol & integration repro probes: `18/18` in-scope checks passed (`AdversarialInterrogationTest`, excluding dropped legacy `"EXIT2"`) and `probe1..3` + C++ `nav_protocol` cross-checks passed.
- **Live Phone Check (`I2404`, Android 16 + `OsmAnd~ 5.4.10`):**
  - Verified toggling `OsmAnd`, pressing `KEYCODE_HOME` (`onStop()` unbind/destroy while BLE disconnected), and returning to `MainActivity` preserves `OSMAND IDLE` (`Connected to net.osmand.plus • Start a route in OsmAnd`).

---

## Step 4C — GATT Write Ownership, Telemetry Retry Scheduler & Nav Publication Consolidation (2026-11-28)

### Fixes Applied
- **Android GATT Queue Write Ownership & Option A Timeout Recovery (`e59095f`):**
  - Updated `BleGattQueue.kt` with monotonic `sessionId` and operation tokens plus `TimeoutScheduler` / `GattSession` / `WriteOutcome` seams; once a GATT operation hits `4000 ms` (`GATT_OP_TIMEOUT_MS`), the wedged session stops dispatching pending writes, ignores late callbacks from timed-out or prior sessions, and invokes timeout recovery.
  - Updated `ClusterBleManager.kt` (`BlePlatform` / `GattLinkHandle` seam preserving public API compatibility with `ClusterBleService.kt`) so `lastSentNav` and `txNavAckCount` update solely on `WriteOutcome.Acknowledged` (never on unmatched or failed callbacks), and timeout recovery closes the wedged `BluetoothGatt`, resets the queue, logs recovery, and triggers clean auto-reconnect (`startScanInternal()`, falling back to `DISCONNECTED` and guarded by `MAX_CONSECUTIVE_TIMEOUT_RECOVERIES = 3`).
  - Added `BleGattQueueTest.kt` (`4` tests) and `ClusterBleManagerTest.kt` (`3` tests) covering frame A timeout with frame B pending, late A callback never acknowledging B, unmatched/failed callback suppression, and Bluetooth-off / loop-guard fallback.
- **ESP32 Telemetry Notification Retry & Rate-Limit State Machine (`b933ed5`):**
  - Extracted pending, retry, and `<= 1 Hz` (`1000 ms`) rate-limit logic into a pure C++ `TelemetryScheduler` module (`include/telemetry_scheduler.h`, `src/telemetry_scheduler.cpp`) wired into `src/ble_nav_service.cpp`.
  - Keeps GATT characteristic values updated immediately on every state change for `READ`, separates `lastAttemptMs_` (enforcing the 1 s retry interval) from `lastAcceptedTel_` / `lastAcceptedBattPct_` (updated only when NimBLE `notify()` returns `true`), and handles `0` peers, `0` subscribers, and `0x2A19`-only unchanged `batt_pct` cases without dropping pending retries.
  - Added host C++ unit test suite `tests/test_telemetry_scheduler.cpp` (`7` assertions/cases covering failed first `notify()`, steady reading retention, `< 1000 ms` rate-limit enforcement, and `>= 1000 ms` accepted retry).
- **Consolidated Navigation State Publication (`472640d`):**
  - Added internal `NavStatePublisher` in `ClusterBleService.kt` with a single `publish()` path for UI `StateFlow` updates and conditional BLE writes, preserving `NavSourceCoordinator` sequence-number and deduplication ownership, pause updates without BLE writes (`sendToBle = false`), and `ConnectionState.READY` single replay preserving original `seq`.
  - Added `ClusterBleServiceTest.kt` (`4` tests) covering pause without BLE write, duplicate OsmAnd sample suppression, `READY` single replay with original `seq` / `IDLE` no-op, and `sendToBle = false` restore.

### Verification Results (Merged `main`)
- **Host C++ Unit Tests (`g++ -std=gnu++17 -Wall -Wextra -Werror -Iinclude src/telemetry_protocol.cpp src/telemetry_scheduler.cpp tests/test_telemetry_scheduler.cpp -o /tmp/test_telemetry_scheduler && /tmp/test_telemetry_scheduler`):** `All telemetry_scheduler host tests passed (7/7).`
- **PlatformIO Builds (`bench_esp32s3` & `target_esp32s3_lcd5`):** `SUCCESS` (`bench_esp32s3`: `RAM 10.3%` `33,640 B`, `Flash 17.1%` `572,581 B`; `target_esp32s3_lcd5`: `RAM 10.3%` `33,640 B`, `Flash 8.7%` `572,661 B`).
- **Android Gradle (`./gradlew lintDebug testDebugUnitTest assembleDebug --no-daemon`):** `BUILD SUCCESSFUL` (`lintDebug`: `0` errors / `53` warnings; `testDebugUnitTest`: `43` passed across 9 suites, `0` failed, `0` skipped; `assembleDebug`: succeeded).
- **Live Hardware OTA (`/dev/ttyACM0` + `I2404` Android 16):**
  - Flashed `bench_esp32s3` to `/dev/ttyACM0` and installed `app-debug.apk` on `I2404`; connected to `Cluster-BLE` (`MTU: 256`) and subscribed to `Cluster Telemetry` + `0x2A19` `NOTIFY`.
  - Verified `Next Step` (`seq=1`), `Start` (`seq=2..3`), `Pause` (`Resume` UI state with `0` `[NAV]` BLE frames emitted while paused), and `Disconnect` (`reason=0x213`) → `Reconnect` replaying exactly 1 frame with original `seq=3`.
  - Verified `preset low` → `150 ms` later `batt 12` (`queued(<=1Hz)` → `Flushed` `12%`/`14%` `LOW_BATT|LOW_FUEL|SIM`, `tx_ntf=6`, phone `TX: 4 RX: 4`), `preset ok`, `Reset Idle` (`seq=4`, `IDLE`), clean disconnect (`rx_ok=19 rx_err=0 tx_ntf=6`), and zero `AndroidRuntime:E` crashes.

---

## Step 4D — Full Codebase Bug Audit Hardening (Tasks 1–5) (2026-12-01)

### Fixes Applied
- **Task 1 (`BUG-T1-01`..`05` — Protocols & Scheduler):**
  - `src/telemetry_scheduler.cpp`, `include/telemetry_scheduler.h`: Added `onAllPeersDisconnected()`, set `status.deferred = hasDeliverablePending(...)` so partial notify failures report `deferred = true`.
  - `src/telemetry_protocol.cpp`, `include/telemetry_protocol.h`: Normalized `buf[7] = 0` in `encode()`, formatted unknown flag bits as `0x%02X`, prevented trailing `|` truncation in `formatFlags()`, and removed `= true` defaults on `simulated` setters.
  - `src/nav_protocol.cpp`: Sanitized UTF-8 C1 control characters (`0xC2 0x80..0x9F`) to spaces with accurate `street_len`.
  - Added host test suites `tests/test_telemetry_protocol.cpp` (`3/3`), `tests/test_nav_protocol.cpp` (`3/3`), `tests/run_host_tests.sh`, and updated `tests/test_telemetry_scheduler.cpp` (`8/8`).
- **Task 2 (`BUG-T2-01`..`05` — ESP32 BLE Service & `main.cpp`):**
  - `src/ble_nav_service.cpp`, `include/ble_nav_service.h`: Moved zero-peer `IDLE` reset (`g_lastValidNavRaw`, `g_navChar`, `g_navQueue`) into Core 0 `onDisconnect()` before `startAdvertising()`, added atomic `g_zeroPeerEpoch` + Core 1 `syncZeroPeerEpoch()`, removed Core 1 `resetNavToIdle()`, enforced single-peer policy (`kMaxSubscribedPeers = 1`, `advertiseOnDisconnect(false)`), restored `g_lastValidNavRaw` on rejected writes, added `cleanupInitFailure()` on all `init()` error paths, and forwarded `MTU` directly in `onMTUChange()`.
  - `src/main.cpp`: Fixed `logTelemetry()` labels for battery-only and partial-deferred sends, capped `pollSerialCommands()` to 64 bytes/loop, ignored backspace while `g_cmdOverflow`, passed `simulated = true` explicitly, and updated boot banner.
- **Task 3 (`BUG-T3-01`..`05` — Android BLE Client, Queue & Codecs):**
  - `BleGattQueue.kt`: Marked `sessionWedged` `@Volatile`, added `DescriptorWriteOutcome` and `WriteDescriptor.retry()`.
  - `ClusterBleManager.kt`: Guarded stale `ScanCallback` (`activeScanCallback !== self` + `!isScanning`), called `stopScanInternal()` in `closeActiveGatt()`, caught `SecurityException` in `connectGatt()`, marked `activeLink`/`hasNavChar` `@Volatile` and moved `NavProtocol.encode()` inside `runOnMain`, ignored transient `STATE_CONNECTING`, guarded duplicate `onConnected`/`onServicesDiscovered`, added `MAX_CCCD_WRITE_ATTEMPTS = 3` retries, fixed `"attempt 4/3"` log order, logged invalid `0x2A19` lengths, and made `AndroidGattLinkHandle.close()` idempotent.
  - `TelemetryProtocol.kt`, `NavProtocol.kt`: Added `0x%02X` unknown flag formatting, strict `bytes.size == 1` check on `0x2A19`, and `0x80..0x9F` C1 control sanitization.
- **Task 4 (`BUG-T4-01`..`05` — Service, OsmAnd AIDL & MainActivity):**
  - `OsmAndAidlClient.kt`: Added `lastDirectionAtMs` + `isDirectionInfoStale()` (`1.5 s` idle grace, `4.0 s` TTL), per-bind `activeServiceConnection`, `!forceRebind` guard (`shouldSkipExistingProxy()`), `5 s` `bindTimeoutRunnable` watchdog, and `SecurityException`/`RuntimeException` IPC catches.
  - `ClusterBleManager.kt`: Switched `disconnect()` and `shutdown()` from `postMain` to `runOnMain` for FIFO execution and synchronous `onDestroy()` close.
  - `ClusterBleService.kt`: Tracked `lastStartId` + `stopSelfResult(lastStartId)`, gated scanning on `promoteToForegroundIfPermitted()`, and added `pendingUnsentFrame` retry in `NavStatePublisher`.
  - `OsmAndTurnMapper.kt`: Reused `NavProtocol.sanitizeControlChars()`.
  - `MainActivity.kt`, `BlePermissions.kt`: Added `!isBound` guard in `onServiceConnected()`, `NOT_INSTALLED` auto-reconnect, `BluetoothAdapter.ACTION_STATE_CHANGED` receiver + `onResume()` refresh, and API `< 31` `isLocationEnabledForBle()` readiness check.
- **Task 5 (`BUG-T5-01`..`05` — Bridge, Hygiene, ProGuard, Build & Docs):**
  - Updated `bridge-sync.sh` (`SNAPSHOT.txt` prioritizes production sources), `.gitignore` (`.agents/`, `docs/reports/*.html`), `android/app/proguard-rules.pro` (OsmAnd AIDL keep rules), `platformio.ini` (`NimBLE-Arduino@2.5.2`), `README.md`, and `AGENTS.md`.

### Verification Results (Host + Builds; Live OTA Pending)
- **Host C++ (`./tests/run_host_tests.sh`):** `14/14` passed (`8/8` telemetry_scheduler, `3/3` telemetry_protocol, `3/3` nav_protocol).
- **PlatformIO Builds (`NimBLE-Arduino@2.5.2`):** `bench_esp32s3` `SUCCESS` (`RAM 10.3%`, `Flash 17.2%`, `582,785 B` image); `target_esp32s3_lcd5` `SUCCESS` (`RAM 10.3%`, `Flash 8.7%`, `582,865 B` image).
- **Android Gradle (`./gradlew lintDebug testDebugUnitTest assembleDebug --no-daemon`):** `BUILD SUCCESSFUL` (`lintDebug`: `0` errors; `56/56` unit tests passed across 9 suites; `assembleDebug`: succeeded).

---
