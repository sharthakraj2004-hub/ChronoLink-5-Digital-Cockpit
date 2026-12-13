# Instrument Cluster: Requirements

**Project name:** TBD (optional, a good name is encouraged)
**Team:** up to 3 members
**Target:** generic bench demo (sensor inputs simulated, e.g. with potentiometers)

---

## 1. Objective

Design and build a digital instrument cluster that shows vehicle data on a 5 inch display and talks to a phone app over Bluetooth LE.

## 2. Platform

Brief allows: Raspberry Pi, ESP32, STM32 kit, or an equivalent kit.

**Selected:** Waveshare `ESP32-S3-Touch-LCD-5` (`Rev 1.1`) — verified from actual board photos (`ESP32-S3-WROOM-1` `MCN16R8`).

| Item | Detail |
|------|--------|
| MCU | ESP32-S3 (`ESP32-S3-WROOM-1`, `MCN16R8`), dual-core LX7, 240 MHz |
| Wireless | WiFi + Bluetooth 5 (LE only, no classic Bluetooth) |
| Display | 5 inch RGB interface, 800×480 |
| Memory | 16MB Flash, 8MB PSRAM (per `MCN16R8` module marking on board) |
| Onboard | CAN (`120R` termination switch), RS485 (`120R` termination switch), I2C (`SDA`/`SCL` terminals, `3V3`/`5V` selector), isolated `DI0`/`DI1` & `DO0`/`DO1`, TF/SD card slot, USB-C, RTC backup coin-cell holder, battery header + charger + switch |
| External ADC (FR-2) | `7Semi ADS1115` 16-bit 4-Channel ADC Board with PGA (I2C via `SDA`/`SCL`) |

Touch is not used or required.

## 3. Minimum Functional Requirements

| ID | Requirement |
|----|-------------|
| FR-1 | Support a 5 inch display |
| FR-2 | Support 2 analog inputs: battery and fuel monitoring |
| FR-3 | Support Bluetooth LE |
| FR-4 | Connect to a phone app |
| FR-5 | Show turn-by-turn navigation from the phone, using a GATT profile |
| FR-6 | Show fuel level |

## 4. Additional Features

The brief asks the team to add features beyond the minimum, using their own creativity.

**Status:** Partially defined and implemented (BLE/phone scope):
- **Bidirectional Cluster Telemetry (`0x180F`/`0x2A19` + `Cluster Telemetry`):** Streams live battery (`mV`, `%`), fuel (`mV`, `%`), and threshold/source flags (`LOW_BATT <= 20%`, `LOW_FUEL <= 15%`, `SIM`) back to the Android companion app with `<= 1 Hz` rate-limited notifications.
- **Android Companion Dashboard & Route Sources:** Provides a `connectedDevice` foreground BLE link, live battery/fuel gauges with warning badges, 17-maneuver icon canvas, deterministic 6-leg route simulator, and OsmAnd V2 AIDL live navigation streaming (`Demo | OsmAnd` toggle).
- **Target RGB Dashboard (`FR-1`, `FR-5`, `FR-6`):** `800×480` PSRAM RGB565 cluster UI on Waveshare `ESP32-S3-Touch-LCD-5` (`target_esp32s3_lcd5`, Step 5A) displaying live BLE status, navigation maneuver/distance/street/ETA, and battery/fuel telemetry.
- **Remaining:** Real `7Semi ADS1115` ADC integration (`FR-2`) and team creative extras to be finalized during full cluster integration.

## 5. Required Project Documentation

*(Consolidated final report and project photos will be compiled once full target-board integration is complete; intermediate BLE research and bench test logs are tracked in [nav_ble_research.md](nav_ble_research.md) and [WORK_LOG.md](WORK_LOG.md).)*

1. Problem Statement
2. System Requirements
3. System Architecture, with block diagram
4. Hardware Design, including hardware selection rationale
5. Software Architecture
6. Test Plan
7. Results
8. Project Photo

## 6. Open Items

| # | Item | Status |
|---|------|--------|
| 1 | Hardware platform | Decided: Waveshare `ESP32-S3-Touch-LCD-5` `Rev 1.1` (`800×480`, `ESP32-S3-WROOM-1` `MCN16R8`: 16MB Flash, 8MB PSRAM; touch unused). Bench BLE (`ESP32-S3` N8R8) and target `800×480` RGB LCD dashboard (`target_esp32s3_lcd5`, Step 5A) verified OTA. |
| 1a | 2 analog inputs for battery and fuel monitoring (FR-2) | Decided: External `7Semi ADS1115` 16-bit 4-Channel I2C ADC connected to onboard `SDA`/`SCL`. Bench-simulated over serial CLI; ADS1115 I2C driver & divider wiring pending. |
| 2 | Phone app OS (Android, iOS or both) | Decided: Android only (Kotlin companion verified on Android 16 / API 36). |
| 3 | How the phone app gets turn-by-turn data (own navigation logic or a third-party maps source) | Decided: Deterministic Built-in 6-Leg Route Simulator (Step 4A) + OsmAnd V2 AIDL live navigation provider (implemented & OTA-verified in Step 4B on `OsmAnd~ 5.4.10`; optional Google Maps `NotificationListenerService` fallback documented in [nav_ble_research.md](nav_ble_research.md) but not enabled). |
| 4 | Project name | TBD |
| 5 | Team members | TBD |
| 6 | Additional features | Partial (BLE/Android): Bidirectional Battery & Fuel Telemetry + Android Companion Dashboard & Route Simulator implemented; target display extras TBD. |
| 7 | Any challenges with the expectations above, to be reported back as the brief requests | Recorded so far: (1) Standard Bluetooth SIG LNS (`0x1819`) lacks turn maneuver icons, next-turn distance, and street names and uses the wrong GATT direction, and no SIG Fuel Level service exists → required custom 128-bit `Nav Frame` + `Cluster Telemetry` characteristics alongside `0x180F`/`0x2A19`. (2) Android `BluetoothGatt` enforces single-in-flight operation serialization, changed write/read APIs on API 33+, forces 517 B MTU requests on Android 14+, restricts sideloaded `NotificationListenerService` on Android 13+, defers short foreground-service notifications on Android 16 unless marked immediate, and can hold BLE ACL links across background apps like nRF Connect → required serialized `BleGattQueue`, dual API branches, `FOREGROUND_SERVICE_IMMEDIATE`, and simulator/OsmAnd architecture. (3) ESP32-S3 `NimBLE-Arduino v2.5.2` runs `host_task` on Core 0 with a 4 KB stack and a 31 B legacy ADV limit → required Core 0→Core 1 FreeRTOS queue decoupling, `enableScanResponse(true)` before `setName()`, and stack-buffered `notify(..., handle)` tracking `0x2902` subscribers. (4) Official PlatformIO `espressif32` stays on Arduino Core `2.0.17` while Waveshare's `ESP32_Display_Panel` needs `3.0.6+` → required pinning `pioarduino 55.03.313` (Core `3.3.13`, ESP-IDF `5.5.6`). |
