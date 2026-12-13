# BLE Turn-by-Turn Navigation & Bidirectional Cluster Telemetry Research

**Target Firmware:** ESP32-S3 (`NimBLE-Arduino 2.5.2`, `pioarduino 55.03.313` / Arduino Core `3.3.13` / ESP-IDF `5.5.6`)  
**Target Client:** Android-only companion app (`docs/requirements.md`, verified on Android 16 / API 36) + **nRF Connect for Mobile** for bench bring-up  
**Verification Basis:** Local repository headers/sources (`include/ble_config.h`, `include/ble_nav_service.h`, `include/nav_protocol.h`, `include/telemetry_protocol.h`, `src/ble_nav_service.cpp`, `src/main.cpp`, `.pio/libdeps/bench_esp32s3/NimBLE-Arduino/src/`) and primary specifications/documentation (Bluetooth SIG, Android Developers, Google Maps Platform, Mapbox, OsmAnd, MapLibre, OSRM, Valhalla, GraphHopper).

---

## 1. Standard vs. Custom GATT Profile (FR-5 & Cluster Telemetry)

### 1.1 Why Bluetooth SIG Location and Navigation Service (`0x1819`) Cannot Be Used for FR-5
Bluetooth SIG defines the **Location and Navigation Service (LNS)** (`0x1819`) ([Bluetooth SIG LNS 1.0](https://www.bluetooth.com/specifications/specs/location-and-navigation-service-1-0/), [Assigned Numbers](https://www.bluetooth.com/specifications/assigned-numbers/)). Its characteristics are:
- `Location and Speed` (`0x2A67`) — instantaneous speed, lat/lon, elevation, heading, total distance, UTC time
- `Navigation` (`0x2A68`) — variable-length route guidance packet:
  - `Flags` (`uint16`, 2 bytes)
  - `Bearing` (`uint16`, 2 bytes, `0.01°` resolution)
  - `Heading` (`uint16`, 2 bytes, `0.01°` resolution)
  - Optional `Remaining Distance` (`uint24`, 3 bytes)
  - Optional `Remaining Vertical Distance` (`sint24`, 3 bytes)
  - Optional `ETA` (7 bytes: Year `uint16`, Month/Day/Hours/Minutes/Seconds `uint8`)
- `Position Quality` (`0x2A69`), `LN Feature` (`0x2A6A`), `LN Control Point` (`0x2A6B`)

**Two fundamental mismatches disqualify `0x1819` for FR-5:**
1. **Missing automotive turn-by-turn fields:** `0x2A68` carries compass bearing/heading and total remaining distance/ETA for outdoor GPS trackers. It has **no** maneuver/arrow type (left, sharp right, roundabout exit, U-turn, arrive), **no** distance-to-next-turn distinct from total remaining distance, and **no** street name or instruction text.
2. **Inverted GATT direction/role:** LNS models the BLE **Peripheral (GATT Server)** as a GPS sensor *notifying* data to a Central collector. Here, the **Android phone** supplies navigation updates and acts as the **GATT Client** writing to the **ESP32-S3 Cluster GATT Server**.

**Conclusion:** A **custom 128-bit UUID GATT service** is required for Turn-by-Turn Navigation (`FR-5`).

### 1.2 Standard `Battery Service` (`0x180F` / `0x2A19`) vs. Custom Telemetry (`Battery` & `Fuel`)
- **Battery Service (`0x180F`) / Battery Level (`0x2A19`):** Standardized by Bluetooth SIG ([Battery Service 1.1](https://www.bluetooth.com/specifications/specs/battery-service-1-1/), [Assigned Numbers](https://www.bluetooth.com/specifications/assigned-numbers/)). `0x2A19` is a mandatory `Read` (optional `Notify` with `0x2902` CCCD) `uint8` representing `0–100%` remaining charge. OS UIs and nRF Connect recognize it automatically. *(Note: BAS 1.1 also added extended characteristics such as `Battery Level Status` and `Battery Information`, while `0x2A19` itself carries only integer `0–100%` — not voltage in millivolts.)*
- **Fuel Level:** **No standard Bluetooth SIG service or characteristic exists** for vehicle fuel tank level or fuel telemetry in [Bluetooth Assigned Numbers](https://www.bluetooth.com/specifications/assigned-numbers/). A **custom 128-bit UUID characteristic** is required.
- **Practical split:** Expose standard `0x180F` (`0x2A19`, `0–100%`) for off-the-shelf tool/OS compatibility **plus** a compact custom Cluster Telemetry characteristic (`Read | Notify`) carrying `battery_mv`, `battery_pct`, `fuel_mv`, `fuel_pct`, and ADC/warning flags (currently bench-simulated with `SIM` flag `0x04` until the `7Semi ADS1115` I2C driver is integrated; `docs/requirements.md`).

---

## 2. How the Android Phone Obtains Turn-by-Turn Data (Android-Only)

| Option | Data Richness & Reliability | Licensing / Cost / Access | Android 13–15 & Bench Demo Friction |
|---|---|---|---|
| **A. `NotificationListenerService` + Google Maps** | **Fragile / Lossy.** Text (`EXTRA_TITLE`, `EXTRA_TEXT`) changes by locale & Maps updates; turn arrow icons live in custom `RemoteViews`, and `getLargeIcon()` often returns null or generic app icon rather than maneuver arrow. | Free (uses Google Maps app already on phone), **but no official API contract** — layout/text scraping breaks silently. | **High sideload friction:** Android 13+ blocks `NotificationListenerService` for sideloaded APKs via **Restricted Settings** ([Android 13 Changes](https://developer.android.com/about/versions/13/behavior-changes-13), [Support Guide](https://support.google.com/android/answer/12623953)); requires manual *App Info → ⋮ → Allow restricted settings* (or ADB/session installer), plus `BIND_NOTIFICATION_LISTENER_SERVICE` manual toggle. Hard to test indoors without GPS motion. |
| **B1. Google Navigation SDK for Android** (`TurnByTurnManager`) | **Very high.** Structured `NavInfo` with maneuver enums, distances, road names ([Turn-by-Turn Data Feed](https://developers.google.com/maps/documentation/navigation/android-sdk/turn-by-turn)). | **Pay-as-you-go + ToS friction.** Requires Cloud Billing account (`Navigation Request SKU`; first 1,000 destinations/mo free, excluded from standard $200 credit per [Usage & Billing](https://developers.google.com/maps/documentation/navigation/android-sdk/usage-and-billing)). [Google Maps Platform Terms](https://cloud.google.com/maps-platform/terms) restrict use with embedded vehicle systems/non-Google maps without automotive agreements. | Requires Google Cloud billing setup, mandatory Google Navigation ToS dialog, and heavy SDK footprint for a 3-person student bench project. |
| **B2. Mapbox Navigation SDK** (`RouteProgress` / `BannerInstructions`) | **Very high.** Clean maneuver type + modifier (`turn`, `roundabout`, `left`, `right`, exit numbers) + built-in route simulation. | Free tier: **100 MAU + 1,000 trips/mo** ([Mapbox Pricing](https://docs.mapbox.com/android/navigation/pricing/)). Proprietary SDK requiring Mapbox account/billing setup. | Moderate SDK weight + account/token dependency; overkill if team just needs reliable bench demo + clean BLE link. |
| **B3. OsmAnd AIDL API** (`IOsmAndAidlInterface` / `ADirectionInfo`) | **High.** Exposes live `distanceTo`, `turnType`, `isLeftSide`, plus bundle/app info ([OsmAnd AIDL](https://github.com/osmandapp/OsmAnd/blob/master/OsmAnd-api/src/net/osmand/aidlapi/IOsmAndAidlInterface.aidl)). | **Free / Open-source** (no cloud billing or API keys). | Requires installing the OsmAnd app alongside the companion app; OsmAnd natively supports **simulated navigation** for indoor bench demos. |
| **B4. OSRM / Valhalla / GraphHopper + MapLibre Nav** | **High** (JSON `maneuver` steps: type, modifier, street name, distance, duration; [MapLibre Navigation Android](https://github.com/maplibre/maplibre-navigation-android) supports OSRM & Valhalla). | Open-source engines ([OSRM API](https://github.com/Project-OSRM/osrm-backend/blob/master/docs/http.md), [Valhalla API](https://valhalla.github.io/valhalla/api/)). **Public demo servers forbid production/burst traffic** (`429`; FOSSGIS Valhalla ~1 req/s fair-use); [GraphHopper](https://docs.graphhopper.com/) hosted free tier enforces minutely credit caps. | Best if doing **one-shot route fetch** at trip start and advancing progress locally on phone GPS (or self-hosting Docker OSRM/Valhalla), otherwise MapLibre UI adds app complexity. |
| **B5. In-App Deterministic Route Simulator** | **100% reliable** for bench demo. Emits exact maneuver enums, countdown distance, street names, and ETA on demand. | Zero cost, zero external dependencies, offline. | Zero Android restricted-settings friction; works indoors at a desk/judge table while driving the exact same BLE encoder as a live provider. |
| **C. Open-source ESP32 BLE Nav Repos** (`ManDrake-hub/Navigator`, `fbiego/ChronosESP32`) | Reference proof-of-concept for `NotificationListenerService` → custom BLE frames ([Navigator](https://github.com/ManDrake-hub/Navigator), [ChronosESP32](https://github.com/fbiego/ChronosESP32)). | Open-source references; confirm both custom GATT framing (often NUS or custom service) and ongoing breakage when Google Maps changes notification formats. | Useful only if adding an optional Google Maps listener fallback; do not depend on it as sole demo source. |

---

## 3. Android `BluetoothGatt` → ESP32-S3 (`NimBLE-Arduino 2.5.2`) Protocol & Gotchas

### 3.1 Android GATT Write Serialization & API 33+ Changes
- **Single-in-flight GATT operation rule:** Per [`BluetoothGatt`](https://developer.android.com/reference/android/bluetooth/BluetoothGatt), [`BluetoothGattCallback`](https://developer.android.com/reference/android/bluetooth/BluetoothGattCallback), and [Transfer BLE Data](https://developer.android.com/develop/connectivity/bluetooth/transfer-ble-data), Android permits **only one pending GATT operation at a time** per connection. Issuing back-to-back writes without waiting for `onCharacteristicWrite()` fails with `false` (API ≤ 32) or [`BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY`](https://developer.android.com/reference/android/bluetooth/BluetoothStatusCodes) (`201`, API 33+).
- **API 33+ stateless write overload:** Android 13 deprecated `characteristic.setValue()` + `writeCharacteristic(characteristic)` in favor of `writeCharacteristic(characteristic, payload, writeType)` returning an `int` status (`BluetoothStatusCodes.SUCCESS` = `0`).
- **Even `WRITE_TYPE_NO_RESPONSE` must await `onCharacteristicWrite()`** before issuing the next write (it fires when the local stack buffer frees up). For ~0.5–2 Hz navigation updates, **`WRITE_TYPE_DEFAULT` (Write With Response)** is safer because `onCharacteristicWrite()` confirms ESP32-S3 ATT acknowledgment with built-in backpressure.

### 3.2 Android 14 Automatic 517-Byte MTU Behavior
- Per [Android 14 Behavior Changes (`#mtu-set-to-517`)](https://developer.android.com/about/versions/14/behavior-changes-all#mtu-set-to-517), the first GATT client calling `requestMtu(...)` causes Android 14+ to request **517 bytes** regardless of the argument passed, and ignores subsequent `requestMtu()` calls on the same ACL connection.
- Our firmware sets `ble_cfg::kPreferredMtu = 256` (`include/ble_config.h:8`, applied via `NimBLEDevice::setMTU()` in `src/ble_nav_service.cpp`; stack ceiling `BLE_ATT_MTU_MAX = 527` in `ble_att.h:275`, `NimBLEDevice.cpp:588-598`). Negotiating `min(517, 256)` yields **MTU = 256** (`253` usable ATT payload bytes per packet). Android code reads the negotiated `mtu` in `onMtuChanged()` and caps payloads to `min(74, max(14, mtu - 3))`.

### 3.3 Payload Encoding Comparison
| Representation | Android GATT Serialization | MTU Efficiency | nRF Connect Bench Testing | ESP32-S3 (`NimBLE 2.5.2`) Impact |
|---|---|---|---|---|
| **Separate Typed Characteristics** (arrow, dist, street, ETA) | **Poor:** 4 serialized writes per update (`4×` latency + busy errors if unqueued) + **torn UI frames** between updates. | Small per field, high ATT overhead. | Easy to edit 1 field at a time. | 4× attribute objects & callback dispatch. |
| **Single UTF-8 JSON Characteristic** (`Write` / `WriteNR`) | **Good:** 1 atomic write per update. | Moderate (~90–160 B; fits comfortably in `253 B` at MTU 256, fails at default 23 B MTU). | **Easiest:** type plain UTF-8 text in nRF Connect. | Requires JSON parsing in `loop()` (do **not** parse with `ArduinoJson`/`String` inside `onWrite`). |
| **Single Packed Binary Characteristic** (`Write` / `WriteNR`) | **Best:** 1 atomic write per update. | **Best:** `14` bytes minimum (works even at 23 B fallback MTU!) up to `74` bytes with 60 B UTF-8 street name. | Moderate: paste short hex byte strings in nRF Connect (`BYTE ARRAY` mode). | **Optimal:** zero JSON parser, zero heap churn via `getValue<T>()` (`NimBLEValueAttribute.h:60-64`). |

### 3.4 Android 12–16 Permissions & Foreground Execution
Per [Bluetooth Permissions](https://developer.android.com/guide/topics/connectivity/bluetooth/permissions), [Foreground Service Types](https://developer.android.com/develop/background-work/services/foreground-services#service-types), and [`ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE`](https://developer.android.com/reference/android/content/pm/ServiceInfo#FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE):
- **Android 12+ (API 31+):** Request runtime `BLUETOOTH_SCAN` (with `android:usesPermissionFlags="neverForLocation"` unless also deriving location from BLE scans) and `BLUETOOTH_CONNECT`. *(Include `ACCESS_FINE_LOCATION` + `ACCESS_COARSE_LOCATION` capped with `maxSdkVersion="30"` for `minSdk 26..30`, or if the app itself reads GPS for live routing.)*
- **Android 13+ (API 33+):** Request runtime `POST_NOTIFICATIONS` so the foreground service notification is visible in the drawer.
- **Android 14–16 (API 34–36):** Declare `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_CONNECTED_DEVICE`, set `android:foregroundServiceType="connectedDevice"` on the BLE `<service>`, start it from a foreground state (`startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)`), and set `FOREGROUND_SERVICE_IMMEDIATE` on the notification so Android 16 does not defer displaying short-lived connection notifications.

### 3.5 ESP32-S3 `NimBLE-Arduino 2.5.2` Internals & Target RGB LCD DMA Safety
Verified directly in `.pio/libdeps/bench_esp32s3/NimBLE-Arduino/src/`:
1. **Exact `onWrite` signature** (`NimBLECharacteristic.h:296`, `NimBLECharacteristic.cpp:392`):
   ```cpp
   void onWrite(NimBLECharacteristic* pCharacteristic, NimBLEConnInfo& connInfo) override;
   ```
2. **Thread & 4 KB Stack Constraint:** `NimBLEDevice::host_task` (`NimBLEDevice.cpp:884-888`) runs `nimble_port_run()` pinned to **Core 0** with a **4,096-byte stack** (`nimconfig.h:213,217`). `NimBLEServer::handleGattEvent()` (`NimBLEServer.cpp:750-772`) allocates a stack VLA **`uint8_t buf[maxLen];`** (line 756) before invoking `writeEvent` → `onWrite()`.
   - **Rule 1:** Always pass an explicit, tight `maxLen` to `createCharacteristic(uuid, props, maxLen)` (e.g., `74` bytes for Nav Frame, `8` bytes for Telemetry, `1` byte for Battery %) rather than the `512`-byte `BLE_ATT_ATTR_MAX_LEN` default (`NimBLEAttValue.h:44`).
   - **Rule 2:** Never do heap allocations (`String`, `ArduinoJson`), excessive `Serial.printf` (USB-CDC blocking risk), I2C reads (`ADS1115`), or LVGL/RGB LCD calls inside `onWrite()`. Note that `NimBLEValueAttribute::getValue()` by value triggers `deepCopy()` (`NimBLEAttValue.cpp:87-103`), whereas `getValue<PodStruct>(nullptr, /*skipSizeCheck=*/true)` (`NimBLEValueAttribute.h:61-64`, `NimBLEAttValue.h:367-380`) reads `sizeof(PodStruct)` bytes directly without bounds checks — so fixed-size structs can use `getValue<PodStruct>(nullptr, false)` while variable-length `14..74 B` `Nav Frame` callbacks safely use `pCharacteristic->getValue()` (`maxLen = 74`).
   - **Rule 3 (Cross-Core Handoff):** Copy validated bytes inside `onWrite` into a fixed-size POD struct and call `xQueueOverwrite(navQueue, &frame)` (a 1-slot FreeRTOS mailbox queue) so `loop()` / LVGL on Core 1 consumes the latest navigation state cleanly without starving the `800×480` RGB LCD DMA.
3. **Descriptors & `notify()` Behavior in NimBLE 2.5.2:**
   - **CCCD (`0x2902`):** NimBLE automatically creates `0x2902` when `NIMBLE_PROPERTY::NOTIFY` or `INDICATE` is set (`ble_gatts.c:3175-3186`). Manually calling `createDescriptor("2902")` logs a warning and is hidden (`NimBLEDescriptor.cpp:49-52`).
   - **User Description (`0x2901`) & Presentation Format (`0x2904`):** Add `createDescriptor("2901", NIMBLE_PROPERTY::READ)` for human-readable nRF Connect labels, and `create2904()` (`NimBLECharacteristic.cpp:94`, `NimBLE2904.h:45`) on `0x2A19` (`FORMAT_UINT8`).
   - **Read + Notify consistency:** Update the attribute with `pChar->setValue(...)` (for `READ`) and track `onSubscribe` `0x2902` handles so `pChar->notify(buf, len, connHandle)` sends only to subscribed peers and accurately checks the send return code (`NimBLECharacteristic.cpp:272-292`).
4. **31-Byte Legacy Advertising Budget:** `NimBLEAdvertisementData::addData` caps legacy ADV & scan response at `BLE_HS_ADV_MAX_SZ` (31 bytes, `NimBLEAdvertisementData.cpp:40`). Flags (`3B`) + 128-bit Nav Service UUID (`18B`) + 16-bit Battery Service UUID `0x180F` (`4B`) = **`25/31 bytes`** in ADV data; keep `enableScanResponse(true)` (`src/ble_nav_service.cpp`) before `setName("Cluster-BLE")` so the name (`13/31 bytes`) rides in Scan Response (`NimBLEAdvertising.cpp:519-523`).

---

## 4. Concrete Architecture & GATT Schema Recommendation

### 4.1 Phased Navigation Data Source Strategy
1. **Step 2 Bench Bring-up (Immediate):** Keep **nRF Connect for Mobile** as the sole peer to validate GATT writes (`Nav Frame`) and notifications (`0x2A19` + `Cluster Telemetry`).
2. **Android Companion App — Primary Demo Path (Deterministic Built-in Route Simulator + Live OsmAnd AIDL):**
   - Build a clean Kotlin BLE client (`ForegroundService` with `connectedDevice`, serialized write queue on `onCharacteristicWrite`, `WRITE_TYPE_DEFAULT`).
   - Include a **Built-in Deterministic Route Simulator** (implemented in `DemoRouteSimulator.kt`: *Start Route/Pause/Resume*, *Next Step*, *Reset Idle* — cycling 6 legs across `STRAIGHT`, `RIGHT`, `ROUNDABOUT` exit 2, `SHARP_LEFT`, `KEEP_RIGHT`, and `ARRIVE`/`ARRIVED` with live countdown distance & ETA) so judges and teammates can demo anywhere indoors with **zero API keys, zero billing, and zero Android 13–16 sideload blocks**.
   - Add **Live Navigation via OsmAnd AIDL** (`OsmandAidlServiceV2` / `ADirectionInfo` + `AppInfoParams`, implemented & OTA-verified in Step 4B) as the real-map mode (also works with OsmAnd's built-in simulation mode, zero billing/ToS issues).
   - *(Optional fallback only)*: An opt-in `NotificationListenerService` parser for `com.google.android.apps.maps` (`EXTRA_TITLE` / `EXTRA_TEXT` + keyword-mapped direction enum), documented with the Android 13+ *Allow restricted settings* step — never relied upon as the sole demo path.

### 4.2 Implemented GATT Profile & Packet Schema
- **Device Name:** `"Cluster-BLE"` (`include/ble_config.h:7`)
- **Preferred MTU:** `256` (`include/ble_config.h:8`; yields `253`-byte max ATT payload with Android 14+'s automatic 517-byte request)

| Service / Characteristic | UUID | Properties | MaxLen | Descriptors | Payload Format |
|---|---|---|---|---|---|
| **Cluster Nav & Telemetry Service** (Primary, advertised in ADV) | `9f1c0001-6b3e-4d7a-9c21-8e5a7c000001` | — | — | — | Custom 128-bit service |
| ↳ **Nav Frame** | `9f1c0001-6b3e-4d7a-9c21-8e5a7c000002` | `READ \| WRITE \| WRITE_NR` | `74` | `0x2901` (`"Nav Frame"`) | Packed LE variable-length (`14..74` bytes, see below) |
| ↳ **Cluster Telemetry** *(Implemented Step 3)* | `9f1c0001-6b3e-4d7a-9c21-8e5a7c000003` | `READ \| NOTIFY` | `8` | `0x2901` (`"Cluster Telemetry"`), auto `0x2902` | `8` bytes packed LE (`batt_mv:u16`, `batt_pct:u8`, `fuel_mv:u16`, `fuel_pct:u8`, `flags:u8` [`0x01=LOW_BATT <=20%`, `0x02=LOW_FUEL <=15%`, `0x04=SIM`], `rsv:u8`) |
| **Battery Service** *(SIG Standard, Implemented Step 3)* | `0x180F` | — | — | — | Standard SIG BAS |
| ↳ **Battery Level** | `0x2A19` | `READ \| NOTIFY` | `1` | `0x2904` (`FORMAT_UINT8`, unit `0x27AD`), auto `0x2902` | `uint8` (`0–100`%) |

#### `Nav Frame` Packed Little-Endian Binary Layout (`14` bytes header + `0..60` bytes UTF-8)
| Offset | Size | Field | Type / Values |
|---|---|---|---|
| `0` | 1 | `version` | `uint8` (`1`) |
| `1` | 1 | `seq` | `uint8` (wrapping sequence counter `0..255`) |
| `2` | 1 | `status` | `uint8` (`0=IDLE`, `1=NAVIGATING`, `2=REROUTING`, `3=ARRIVED`) |
| `3` | 1 | `maneuver` | `uint8` (`0=NONE`, `1=STRAIGHT`, `2=SLIGHT_LEFT`, `3=LEFT`, `4=SHARP_LEFT`, `5=SLIGHT_RIGHT`, `6=RIGHT`, `7=SHARP_RIGHT`, `8=UTURN_LEFT`, `9=UTURN_RIGHT`, `10=ROUNDABOUT`, `11=MERGE`, `12=KEEP_LEFT`, `13=KEEP_RIGHT`, `14=EXIT_LEFT`, `15=EXIT_RIGHT`, `16=ARRIVE`) |
| `4` | 1 | `roundabout_exit` | `uint8` (`0` if N/A, `1..N` exit number) |
| `5` | 4 | `dist_to_turn_m` | `uint32` LE (meters to next maneuver) |
| `9` | 2 | `eta_min` | `uint16` LE (minutes remaining) |
| `11` | 2 | `rem_dist_100m` | `uint16` LE (total remaining distance in `0.1 km` units, up to `6553.5 km`) |
| `13` | 1 | `street_len` | `uint8` (`0..60`, validated `payload_len == 14 + street_len`) |
| `14` | `0..60` | `street_utf8` | UTF-8 street/instruction text (not NUL-terminated on wire; NUL-terminated into `char[61]` on ESP32) |

*Note on Step 2 nRF Connect Testing:* Minimal 14-byte test frame (e.g., `01 01 01 03 00 C8 00 00 00 0C 00 19 00 00` = Turn Left in `200 m`, ETA `12 min`, `2.5 km` left) works even on a 23-byte MTU, and street names can be appended directly as hex bytes in nRF Connect. (If the team ever wants human-typed ASCII in nRF Connect during early prototyping, a pipe-delimited string or JSON is easy to parse in `loop()`, though the 14–74 byte binary frame above is cleaner and deterministic.)

### 4.3 Bidirectional Telemetry (`Battery` & `Fuel` to Phone): Recommendation
**Verdict: Worthwhile — NOT scope creep if staged cleanly.**
- `FR-2` (`docs/requirements.md:26,35`) already reads simulated Battery & Fuel inputs via the `7Semi ADS1115`, and Section 4 (`docs/requirements.md:43`) explicitly encourages creative extras beyond the minimum requirements.
- **Staging plan:**
  1. **Step 2 (Done):** Implement the custom Nav Service + `Nav Frame` (`9f1c...0002`), lock-free `xQueueOverwrite` handoff from Core 0 `onWrite` to Core 1 `loop()`, and verify via **nRF Connect**.
  2. **Step 3 (Done):** Add `0x180F` (`0x2A19`) + `Cluster Telemetry` (`9f1c...0003`) using simulated/serial-triggered values, notifying subscribed peers on any `TelemetryState` change rate-limited to **`<= 1 Hz`** (`0x2A19` notifies only when `batt_pct` changes; once real `7Semi ADS1115` ADC polling is added, add a small mV hysteresis deadband before `updateTelemetry()`), and verify subscriptions (`0x2902`) in **nRF Connect**.
  3. **Step 4A (Done) / Step 4B (Done):** Paired with the Android Companion App (**Step 4A:** route simulator + telemetry dashboard complete & hardened; **Step 4B:** OsmAnd V2 AIDL live navigation provider integrated & OTA-verified on `OsmAnd~ 5.4.10`).

---

### Primary Sources Consulted
- Local firmware & NimBLE-Arduino v2.5.2 sources: `include/ble_config.h`, `include/ble_nav_service.h`, `include/nav_protocol.h`, `include/telemetry_protocol.h`, `src/ble_nav_service.cpp`, `src/nav_protocol.cpp`, `src/telemetry_protocol.cpp`, `src/main.cpp`, `docs/requirements.md`, `docs/WORK_LOG.md`, `.pio/libdeps/bench_esp32s3/NimBLE-Arduino/src/` (`NimBLECppVersion.h:22-28`, `NimBLECharacteristic.h:70,296`, `NimBLECharacteristic.cpp:94-98,272-337,392`, `NimBLEServer.cpp:723-779`, `NimBLEDevice.cpp:588-598,884-888,1009`, `nimconfig.h:213-222,246`, `NimBLEAttValue.h:44,48,367-380`, `NimBLEAttValue.cpp:87-155`, `NimBLEValueAttribute.h:37-64`, `NimBLEDescriptor.cpp:49-52`, `NimBLE2904.h:26-80`, `NimBLEAdvertising.cpp:410-531`, `NimBLEAdvertisementData.cpp:39-47`, `nimble/nimble/host/src/ble_gatts.c:3175-3186`, `nimble/nimble/host/include/host/ble_att.h:275`).
- Bluetooth SIG: [LNS 1.0](https://www.bluetooth.com/specifications/specs/location-and-navigation-service-1-0/), [Battery Service 1.1](https://www.bluetooth.com/specifications/specs/battery-service-1-1/), [Assigned Numbers](https://www.bluetooth.com/specifications/assigned-numbers/).
- Android Developers: [`BluetoothGatt`](https://developer.android.com/reference/android/bluetooth/BluetoothGatt), [`BluetoothGattCallback`](https://developer.android.com/reference/android/bluetooth/BluetoothGattCallback), [`BluetoothStatusCodes`](https://developer.android.com/reference/android/bluetooth/BluetoothStatusCodes), [Transfer BLE Data](https://developer.android.com/develop/connectivity/bluetooth/transfer-ble-data), [Android 14 MTU 517](https://developer.android.com/about/versions/14/behavior-changes-all#mtu-set-to-517), [BLE Permissions](https://developer.android.com/guide/topics/connectivity/bluetooth/permissions), [Foreground Service Types](https://developer.android.com/develop/background-work/services/foreground-services#service-types), [`FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE`](https://developer.android.com/reference/android/content/pm/ServiceInfo#FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE), [`NotificationListenerService`](https://developer.android.com/reference/android/service/notification/NotificationListenerService), [Android 13 Behavior Changes](https://developer.android.com/about/versions/13/behavior-changes-13), [Android Restricted Settings Help](https://support.google.com/android/answer/12623953).
- Navigation SDKs & Routing: [Google Nav SDK Turn-by-Turn](https://developers.google.com/maps/documentation/navigation/android-sdk/turn-by-turn), [Google Nav SDK Usage & Billing](https://developers.google.com/maps/documentation/navigation/android-sdk/usage-and-billing), [Google Maps Platform Terms](https://cloud.google.com/maps-platform/terms), [Mapbox Navigation Pricing](https://docs.mapbox.com/android/navigation/pricing/), [OsmAnd AIDL Interface](https://github.com/osmandapp/OsmAnd/blob/master/OsmAnd-api/src/net/osmand/aidlapi/IOsmAndAidlInterface.aidl), [MapLibre Navigation Android](https://github.com/maplibre/maplibre-navigation-android), [OSRM HTTP API](https://github.com/Project-OSRM/osrm-backend/blob/master/docs/http.md), [Valhalla API](https://valhalla.github.io/valhalla/api/), [GraphHopper Docs](https://docs.graphhopper.com/), [ManDrake-hub/Navigator](https://github.com/ManDrake-hub/Navigator), [fbiego/ChronosESP32](https://github.com/fbiego/ChronosESP32).
