# Instrument Cluster: Requirements

**Project name:** ChronoLink 5" Digital Cockpit — ESP32-S3 BLE Instrument Cluster & Android Companion
**Team:** Team ChronoDrive — Sharthak Raj, Pratham P Anandhalli, Adarsh M
**Target:** Bench & Veroboard Hardware Prototype (real I2C potentiometers, LDR, push buttons & SPDT switch)

---

## 1. Objective

Design and build a digital instrument cluster that shows vehicle data on a 5-inch No-Touch display and communicates bidirectionally with an Android companion app over Bluetooth LE.

## 2. Platform

**Selected:** Waveshare `ESP32-S3-LCD-5` (`Rev 1.1`, **No-Touch** variant) — `ESP32-S3-WROOM-1` (`MCN16R8`).

| Item | Detail |
|------|--------|
| MCU | ESP32-S3 (`ESP32-S3-WROOM-1`, `MCN16R8`), dual-core LX7, 240 MHz |
| Wireless | WiFi + Bluetooth 5 (LE only) |
| Display | 5-inch RGB parallel interface, 800×480 (`ST7262`, RGB565, No-Touch `ESP_OPEN_TOUCH 0`) |
| Memory | 16 MB Flash, 8 MB OPI PSRAM |
| Onboard | CAN (`120R`), RS485 (`120R`), I2C (`SDA=8`, `SCL=9`), `CH422G` I/O expander, USB-C |
| External I2C Peripherals | `7Semi ADS1115` 16-bit 4-Channel ADC (`0x48`) + `PCF8574T` 8-bit I/O Expander (`0x20`) on shared `I2C_NUM_0` |

## 3. Minimum Functional Requirements (All Complete)

| ID | Requirement | Status | Implementation |
|----|-------------|--------|----------------|
| FR-1 | Support a 5-inch display | **Complete** | `800×480` RGB565 dashboard (`src/cluster_display.cpp`) on Waveshare `ESP32-S3-LCD-5` (No-Touch) |
| FR-2 | Support 2 analog inputs: battery and fuel monitoring | **Complete** | `ADS1115` (`0x48`) `A1` (Fuel `0–20.0 L`) & `A2` (Battery `0–12.6 V`) via legacy `<driver/i2c.h>` |
| FR-3 | Support Bluetooth LE | **Complete** | `NimBLE-Arduino 2.5.2` GATT Server (`Cluster-BLE`, MTU `256`) |
| FR-4 | Connect to a phone app | **Complete** | Kotlin Android companion (`ClusterBleService` foreground service + `BleLink` state machine) |
| FR-5 | Show turn-by-turn navigation from the phone, using a GATT profile | **Complete** | Custom 128-bit `Nav Frame` (`14..74 B`) fed by Google Maps notifications, OsmAnd V2 AIDL, or Demo Route Simulator |
| FR-6 | Show fuel level | **Complete** | Live tank level (`L` and `%`), low-fuel warning latch (`≤ 10%` enter / `≥ 13%` exit), live `km/L`, and `EST RANGE` (`km`) |

## 4. Additional Features Implemented

- **Bidirectional Cluster Telemetry (`0x180F`/`0x2A19` + `Cluster Telemetry`):** Streams live battery (`mV`, `%`), fuel (`mV`, `%`), and threshold flags back to the Android companion app with rate-limited notifications.
- **Coupled Drivetrain, Gear-Speed Capping & Economy Simulation (`src/main.cpp`):**
  - `A0` throttle potentiometer coupled to gear (`N`, `1`–`6`) and drive mode (`ECO`, `NORM`, `SPRT`).
  - Neutral locks speed at `0 km/h` while free-revving (`1300–8500 RPM`); `ECO` caps at Gear 5 (`142 km/h`), `NORM` unlocks Gear 6 (`167 km/h`), `SPRT` unlocks Gear 6 (`180 km/h`).
  - Neutral-only drive-mode safety interlock (`trySetDriveMode()`) blocks mode shifts while in gear.
  - Real-time fuel economy (`km/L`) and estimated range (`km`) computed from speed, gear efficiency curves, aerodynamic drag (`> 120 km/h`), high-RPM enrichment (`> 6500 RPM`), and live tank volume.
- **Physical Controls (`PCF8574T` @ `0x20`) & Dual-Authority Display Theme:**
  - Hardware push buttons for Gear Up/Down (`P0`/`P1`), Left/Right/Hazard indicators (`P2`–`P4`), Drive Mode (`P5`), and Manual Dark/Light toggle (`P7`).
  - Latching SPDT switch (`P6`) arbitrates `AUTO` (LDR hysteresis on `A3`: `≤ 1800` Dark / `≥ 2800` Light) vs. `MANUAL` (`P7` + Android app Dark/Light buttons).
- **Phone Call, Message & Tell-Tale Integration (`AppControlFrame`):** Live incoming call ringing banner, missed call counter, unread message counter (clean `0` baseline on connect), ABS/High-Beam tell-tales, and per-field BLE delta arbitration so phone updates never overwrite physical switch states.

## 5. Project Documentation & Deliverables

- Full architecture, pinout tables, drivetrain equations, and build instructions: [../README.md](../README.md)
- Prebuilt Android APK: [Cluster BLE Companion.apk](Cluster%20BLE%20Companion.apk)
- Hardware setup & bench test photos: [Images/](Images/)
- BLE protocol research & work logs: [nav_ble_research.md](nav_ble_research.md), [WORK_LOG.md](WORK_LOG.md)

## 6. Resolved Decisions & Engineering Challenges

| # | Item | Resolution |
|---|------|------------|
| 1 | Hardware platform | Waveshare `ESP32-S3-LCD-5` `Rev 1.1` No-Touch (`MCN16R8`: 16 MB Flash, 8 MB PSRAM, `ESP_OPEN_TOUCH 0`) + external `ADS1115` (`0x48`) & `PCF8574T` (`0x20`). |
| 2 | Shared `I2C_NUM_0` driver conflict | `ESP32_IO_Expander` (`CH422G`) installs legacy `driver/i2c.h` on `SDA=8`/`SCL=9`. Implemented `src/hardware_inputs.cpp` exclusively with legacy `<driver/i2c.h>` calls (`i2c_master_write_to_device` / `i2c_master_read_from_device`) to eliminate `driver_ng` boot aborts. |
| 3 | Navigation & alert sources | Kotlin Android companion supporting Google Maps `NotificationListenerService`, OsmAnd V2 AIDL, and built-in 6-Leg Demo Route Simulator, plus call/message alert forwarding. |
| 4 | BLE vs. hardware state arbitration | Implemented per-field delta tracking in `applyAppControl()` so unrelated mobile notification packets do not clobber local `PCF8574T` button states. |
| 5 | Project & team identity | **ChronoLink 5" Digital Cockpit** — **Team ChronoDrive** (Sharthak Raj, Pratham P Anandhalli, Adarsh M). |
