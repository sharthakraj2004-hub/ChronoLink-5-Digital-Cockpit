# ChronoLink 5" Digital Cockpit — ESP32-S3 BLE Instrument Cluster & Android Companion

**Team:** Team ChronoDrive\
**Members:** Sharthak Raj, Pratham P Anandhalli, Adarsh M\
**Repository:** [github.com/sharthakraj2004-hub/ChronoLink-5-Digital-Cockpit](https://github.com/sharthakraj2004-hub/ChronoLink-5-Digital-Cockpit)\
**Demo Videos (Google Drive):** [Watch Hardware Setup & Creative Features Videos](https://drive.google.com/drive/folders/1HY-rTSSjHDoVAG7uTjXfChp7o-LjHGji?usp=sharing)

A full-stack embedded automotive dashboard and Android companion ecosystem built on the **Waveshare `ESP32-S3-No-Touch-LCD-5` (`800×480` RGB565 parallel display)** integrated with external I2C analog/digital hardware (**ADS1115 16-bit ADC** and **PCF8574T 8-bit I/O Expander**) and a native **Kotlin Android Companion App** over **Bluetooth Low Energy (BLE)**.

---

## Table of Contents

 1. [Hardware Setup, Dashboard UI & Bench Results](#1-hardware-setup-dashboard-ui--bench-results)
 2. [System Architecture Overview](#2-system-architecture-overview)
 3. [Development Phases & Engineering Roadmap](#3-development-phases--engineering-roadmap)
 4. [Complete Repository & File Hierarchy](#4-complete-repository--file-hierarchy)
 5. [Hardware Pinout, I2C Bus & Sensor Mechanics](#5-hardware-pinout-i2c-bus--sensor-mechanics)
 6. [Drivetrain, Gear-Speed Capping, RPM & Range Physics](#6-drivetrain-gear-speed-capping-rpm--range-physics)
 7. [Dual-Authority Display Theme & BLE Delta Arbitration](#7-dual-authority-display-theme--ble-delta-arbitration)
 8. [Software Stack, Toolchains & Dependencies](#8-software-stack-toolchains--dependencies)
 9. [How to Build & Flash Firmware (VS Code + PlatformIO)](#9-how-to-build--flash-firmware-vs-code--platformio)
10. [How to Build & Install the Android App (Android Studio / Gradle)](#10-how-to-build--install-the-android-app-android-studio--gradle)
11. [Serial Debug Console & Host Unit Testing](#11-serial-debug-console--host-unit-testing)
12. [Team & Contributions](#12-team--contributions)

---

## 1. Hardware Setup, Dashboard UI & Bench Results

### Video Demonstrations (`Google Drive`)

* **Folder Link:** [ChronoLink 5" Digital Cockpit — Video Demonstrations](https://drive.google.com/drive/folders/1HY-rTSSjHDoVAG7uTjXfChp7o-LjHGji?usp=sharing)
* **Video 1 — Hardware Wiring & Minimum Requirements (`01_ChronoLink_5_Hardware_Setup_and_Core_Requirements_Demo.mp4`):** End-to-end walkthrough starting from scratch—connecting the `ESP32-S3-No-Touch-LCD-5`, `ADS1115` 16-bit ADC, and `PCF8574T` I/O expander over `I2C_NUM_0`, flashing firmware, and demonstrating all minimum specifications (`5"` display, battery & fuel analog monitoring, BLE GATT connection, and turn-by-turn navigation).
* **Video 2 — Additional Creative Features & Drivetrain Simulation (`02_ChronoLink_5_Creative_Features_and_Drivetrain_Demo.mp4`):** Demonstration of the team's extended features—coupled 6-speed gearbox and `ECO`/`NORM`/`SPRT` drive-mode speed capping, Neutral `0 km/h` free-revving and mode-change safety interlock, live fuel economy (`km/L`) and estimated range (`km`), `AUTO` (LDR) vs. `MANUAL` Dark/Light theme switching, and live incoming call/message alerts.

### Full Bench Prototype (`ESP32-S3-No-Touch-LCD-5` No-Touch + `ADS1115` + `PCF8574T`)

| Full Bench Workstation Setup | Breadboard I2C Peripherals (`ADS1115` & `PCF8574T`) | Veroboard Permanent I2C Module |
| :---: | :---: | :---: |
| ![Full Bench Setup](docs/Images/hardware_bench_full_setup_breadboard.jpeg) | ![Breadboard I2C Setup](docs/Images/hardware_I2C_peripherals_setup_breadboard.jpeg) | ![Veroboard I2C Setup](docs/Images/hardware_I2C_peripherals_setup_veroboard.jpeg) |

### `800×480` RGB Cluster UI & Android BLE Companion App

| Cluster UI — Dark Theme (`AUTO` / `MAN`) | Cluster UI — Light Theme (`AUTO` / `MAN`) | Android BLE Companion App |
| :---: | :---: | :---: |
| ![Cluster Dark Theme](docs/Images/cluster_lcd_dashboard_dark.jpeg) | ![Cluster Light Theme](docs/Images/cluster_lcd_dashboard_light.jpeg) | ![Android Companion App](docs/Images/android_companion_app.jpeg) |

### End-to-End Hardware & Theme Switching Validation

| Bench Test — Dark Theme (Breadboard) | Bench Test — Light Theme (Breadboard) | Bench Test — Dark Theme (Veroboard) |
| :---: | :---: | :---: |
| ![Bench Dark Breadboard](docs/Images/hardware_bench_setup_dark_breadboard.jpeg) | ![Bench Light Breadboard](docs/Images/hardware_bench_setup_light_breadboard.jpeg) | ![Bench Dark Veroboard](docs/Images/hardware_bench_setup_dark_veroboard.jpeg) |

---

## 2. System Architecture Overview

The system operates as a real-time **two-node distributed cockpit**:

1. **Embedded Cluster Node (ESP32-S3):** Acquires physical throttle, fuel, battery, ambient light, gear, turn-signal, drive-mode, and theme-switch inputs over a shared `I2C_NUM_0` bus; executes deterministic drivetrain and fuel-economy modeling; renders an `800×480` 16-bit RGB565 HMI on the 5-inch LCD; and runs a multi-service `NimBLE` GATT server (`Cluster-BLE`).
2. **Mobile Companion Node (Android):** Runs a `connectedDevice` foreground service (`ClusterBleService`) paired with a `NotificationListenerService` (`PhoneAlertListenerService`) and `OsmAnd` V2 AIDL client to stream turn-by-turn navigation frames, live call/message alerts, and tell-tale controls to the cluster while receiving live vehicle telemetry.

```
┌───────────────────────────────────────────────────────────────────────────────────────┐
│                         PHYSICAL HARDWARE LAYER (Shared I2C_NUM_0)                    │
│                                                                                       │
│   ADS1115 16-Bit ADC (0x48)                       PCF8574T 8-Bit I/O Expander (0x20)  │
│    ├─ A0: Throttle Potentiometer (0–100%)          ├─ P0: Gear Up (+)   [Active-LOW]  │
│    ├─ A1: Fuel Level Potentiometer (0–20.0 L)      ├─ P1: Gear Down (-) [Active-LOW]  │
│    ├─ A2: Battery Voltage Potentiometer (0–12.6V)  ├─ P2: Left Turn     [Active-LOW]  │
│    └─ A3: Ambient Light LDR Divider                ├─ P3: Right Turn    [Active-LOW]  │
│                                                    ├─ P4: Hazard Lights [Active-LOW]  │
│   Onboard Display Controllers (I2C_NUM_0)          ├─ P5: Drive Mode    [Active-LOW]  │
│    ├─ CH422G I/O Expander (Backlight / Reset)      ├─ P6: SPDT Switch   [AUTO / MAN]  │
│    └─ GT911 Capacitive Touch Controller            └─ P7: Theme Toggle  [MAN Dark/Lt] │
└───────────────────────────────────────────┬───────────────────────────────────────────┘
                                            │ ESP-IDF Legacy <driver/i2c.h>
                                            ▼
┌───────────────────────────────────────────────────────────────────────────────────────┐
│                      ESP32-S3 FIRMWARE ARCHITECTURE (src/main.cpp)                    │
│                                                                                       │
│  ┌──────────────────────────┐  ┌──────────────────────────┐  ┌──────────────────────┐ │
│  │   hw_inputs::poll()      │  │ Drivetrain & Range Engine│  │   cluster_display    │ │
│  │ • 45ms ADS1115 sampling  │─▶│ • Neutral 0 km/h lock    │─▶│ • 800x480 RGB565 LCD │ │
│  │ • 35ms PCF8574 debounce  │  │ • Gear/Mode speed caps   │  │ • Steep RPM bar      │ │
│  │ • P6 level + P7 edge     │  │ • Steep RPM (1300-9500)  │  │ • TBT Nav & Alerts   │ │
│  └──────────────────────────┘  │ • Live km/L & Est. Range │  │ • Auto/Manual Theme  │ │
│                                └──────────────────────────┘  └──────────────────────┘ │
│                                            ▲                                          │
│                                            │ Per-Field Delta Arbitration              │
│                                ┌───────────┴──────────────┐                           │
│                                │   ble_nav (NimBLE GATT)  │                           │
│                                │ • Custom Telemetry NTF   │                           │
│                                │ • SIG Battery (0x2A19)   │                           │
│                                │ • Nav Frame RX (Write)   │                           │
│                                │ • AppControlFrame RX     │                           │
│                                └───────────▲──────────────┘                           │
└────────────────────────────────────────────┼──────────────────────────────────────────┘
                                             │ Bluetooth Low Energy (GATT)
                                             ▼
┌───────────────────────────────────────────────────────────────────────────────────────┐
│                    ANDROID COMPANION APP (com.visteon.cluster.companion)              │
│                                                                                       │
│  ┌──────────────────────────┐  ┌──────────────────────────┐  ┌──────────────────────┐ │
│  │     MainActivity.kt      │  │   ClusterBleService.kt   │  │ PhoneAlertListener   │ │
│  │ • Link & Telemetry Cards │◀─│ • Foreground BLE Service │◀─│ • Google Maps TBT    │ │
│  │ • Nav Source Selector    │  │ • NavStatePublisher      │  │ • Call Ringing/Missed│ │
│  │ • Dark/Light Theme Ctrl  │  │ • Clean 0-Alert Handshake│  │ • Unread Msg Counter │ │
│  └──────────────────────────┘  └──────────────────────────┘  └──────────────────────┘ │
└───────────────────────────────────────────────────────────────────────────────────────┘
```

---

## 3. Development Phases & Engineering Roadmap

The project was engineered and validated across **six structured phases**:

### Phase 1 — BLE GATT Protocol Design & Host Simulation (`FR-3`, `FR-4`)

* Designed compact binary wire protocols for navigation frames (`nav_protocol`), vehicle telemetry (`telemetry_protocol`), and mobile tell-tale controls (`AppControlFrame`).
* Built a deterministic telemetry scheduler (`telemetry_scheduler`) with rate-limiting and heartbeat intervals, validated using host-side C++ unit tests (`tests/`).
* Implemented the `NimBLE-Arduino` GATT server (`ble_nav_service`) advertising as `Cluster-BLE` alongside standard Bluetooth SIG Battery Service (`0x2A19`).

### Phase 2 — Waveshare 5-Inch `800×480` RGB LCD HMI (`FR-1`)

* Configured custom RGB parallel panel timings and `CH422G` / `GT911` expander definitions in `include/esp_panel_board_custom_conf.h` using vendored `ESP32_Display_Panel` libraries (`lib_target/`).
* Developed `cluster_display.cpp` to render speed, steep RPM bar graph, gear indicator (`N`, `1`–`6`), drive mode badge (`ECO`, `NORM`, `SPRT`), fuel/battery gauges, fuel economy (`km/L`), estimated range (`km`), turn/hazard blinkers, call/message badges, and turn-by-turn navigation graphics.

### Phase 3 — Android Companion App & Multi-Source Navigation (`FR-5`, `FR-6`)

* Built a native Kotlin Android app (`android/`) using a `connectedDevice` foreground service (`ClusterBleService`) for persistent BLE connectivity.
* Integrated three live navigation sources: **Google Maps** notification parsing, **OsmAnd V2 AIDL** IPC (`OsmAndAidlClient`), and a deterministic **Demo Route Simulator**.
* Added real-time incoming call ringing alerts, missed call tracking, unread message counting, and manual Dark/Light theme controls.

### Phase 4 — External I2C Hardware Integration & Driver Conflict Resolution (`FR-2`)

* Integrated an external **ADS1115** (`0x48`) 16-bit ADC for potentiometers/LDR and a **PCF8574T** (`0x20`) 8-bit I/O expander for physical push buttons and switches.
* **Key Engineering Resolution:** Because `ESP32_IO_Expander` in `lib_target/` initializes `I2C_NUM_0` using ESP-IDF's legacy driver (`driver/i2c.h`), including `driver/i2c_master.h` (`driver_ng`) or `Wire.h` caused a boot-time `i2c: CONFLICT!` abort. We resolved this cleanly by implementing `src/hardware_inputs.cpp` exclusively with legacy `<driver/i2c.h>` transactions (`i2c_master_write_to_device` / `i2c_master_read_from_device`) on `I2C_NUM_0`.

### Phase 5 — Vehicle Drivetrain Physics, Range Modeling & Dual-Authority Controls

* Converted `A0` from raw speed into a **Throttle Position (`0–100%`)** input coupled to selected gear (`N`, `1`–`6`) and drive mode (`ECO`, `NORM`, `SPRT`).
* Implemented **Neutral speed-lock** (`0 km/h` while free-revving RPM), **drive-mode gear/speed caps** (`ECO` capped at Gear 5 / `142 km/h`; `NORM` Gear 6 / `167 km/h`; `SPRT` Gear 6 / `180 km/h`), and a **Neutral-only mode-change safety interlock** (`trySetDriveMode`).
* Added live **Fuel Economy (`km/L`)** and **Estimated Range (`km`)** calculations driven by speed, gear efficiency curves, aerodynamic drag, RPM enrichment, drive mode, and live tank liters.
* Implemented `P6` SPDT level sensing (`AUTO` vs. `MAN`) paired with LDR hysteresis (`1800` / `2800` raw counts) and `P7` manual Dark/Light toggling.

### Phase 6 — Full-System Synchronization & Field Arbitration

* Resolved BLE packet overwrite conflicts in `applyAppControl()` via **per-field delta tracking**, ensuring physical `PCF8574T` button changes are never overwritten by unrelated mobile notifications.
* Updated `PhoneAlertListenerService` and `ClusterBleService` to filter pre-existing status-bar notifications on connect so message counts start cleanly at `0`, and removed redundant `AUTO` UI controls from the Android app.

---

## 4. Complete Repository & File Hierarchy

```text
ChronoLink-5-Digital-Cockpit/
├── .gitignore                              # Excludes .pio/, Android build/, IDE caches from Git
├── platformio.ini                          # Build configs: bench_esp32s3 & target_esp32s3_lcd5
├── README.md                               # Complete system architecture & build documentation
│
├── docs/                                   # Engineering documentation, APK & bench photos
│   ├── Cluster BLE Companion.apk           # Prebuilt Android companion APK ready for installation
│   ├── BACKLOG.md                          # Feature tracking & completion checklist
│   ├── nav_ble_research.md                 # BLE GATT & navigation protocol specification
│   ├── requirements.md                     # Functional requirements (FR-1 through FR-6)
│   ├── WORK_LOG.md                         # Chronological engineering & debugging log
│   ├── archive/                            # Historical milestone logs
│   └── Images/                             # Hardware wiring, LCD dashboard & app screenshots
│       ├── android_companion_app.jpeg
│       ├── cluster_lcd_dashboard_dark.jpeg
│       ├── cluster_lcd_dashboard_light.jpeg
│       ├── hardware_I2C_peripherals_setup_breadboard.jpeg
│       ├── hardware_I2C_peripherals_setup_veroboard.jpeg
│       ├── hardware_bench_full_setup_breadboard.jpeg
│       ├── hardware_bench_setup_dark_breadboard.jpeg
│       ├── hardware_bench_setup_dark_veroboard.jpeg
│       └── hardware_bench_setup_light_breadboard.jpeg
│
├── include/                                # ESP32-S3 C++ header interfaces & board configs
│   ├── ble_config.h                        # BLE device name ("Cluster-BLE"), UUIDs, intervals
│   ├── ble_nav_service.h                   # GATT server queues, telemetry & AppControl structs
│   ├── cluster_display.h                   # ViewState struct & LCD render API
│   ├── esp_panel_board_custom_conf.h       # Waveshare 5" 800x480 RGB panel & CH422G/GT911 pins
│   ├── hardware_inputs.h                   # ADS1115 & PCF8574T snapshot & edge structures
│   ├── nav_protocol.h                      # Navigation packet parser & maneuver enums
│   ├── telemetry_protocol.h                # Battery/Fuel binary framing & low-level flags
│   └── telemetry_scheduler.h               # Periodic notification rate-limiting scheduler
│
├── src/                                    # ESP32-S3 firmware implementation
│   ├── main.cpp                            # System orchestrator: I2C poll, drivetrain physics,
│   │                                       # Neutral mode interlock, BLE delta sync & serial CLI
│   ├── hardware_inputs.cpp                 # Legacy <driver/i2c.h> driver for ADS1115 & PCF8574T
│   ├── cluster_display.cpp                 # 800x480 RGB565 UI renderer, gauges, icons & themes
│   ├── ble_nav_service.cpp                 # NimBLE GATT server, callbacks & thread-safe queues
│   ├── nav_protocol.cpp                    # Navigation frame validation & decoding
│   ├── telemetry_protocol.cpp              # Telemetry frame encoding & flag packing
│   └── telemetry_scheduler.cpp             # Non-blocking BLE telemetry publish scheduler
│
├── lib_target/                             # Vendored Waveshare BSP libraries (target env only)
│   ├── ESP32_Display_Panel/                # RGB LCD peripheral & touch panel drivers
│   ├── ESP32_IO_Expander/                  # CH422G I2C expander driver (uses legacy driver/i2c.h)
│   └── esp-lib-utils/                      # Logging & memory utilities required by panel BSP
│
├── tests/                                  # Host-side C++ unit test suite (runs on PC/Linux/WSL)
│   ├── run_host_tests.sh                   # Compiles and executes all protocol/scheduler tests
│   ├── test_nav_protocol.cpp               # Validates navigation frame parsing & bounds checks
│   ├── test_telemetry_protocol.cpp         # Validates telemetry encoding & warning flag thresholds
│   └── test_telemetry_scheduler.cpp        # Validates periodic & on-change BLE notify timing
│
└── android/                                # Kotlin Android Companion Application
    ├── build.gradle.kts                    # Top-level Gradle build configuration
    ├── settings.gradle.kts                 # Gradle module settings
    └── app/
        ├── build.gradle.kts                # App dependencies (Coroutines, Material3, BLE)
        └── src/main/
            ├── AndroidManifest.xml         # BLE permissions, foreground service & listener decl
            ├── res/layout/
            │   └── activity_main.xml       # Companion UI layout (BLE, Telemetry, Nav, Controls)
            └── java/com/visteon/cluster/companion/
                ├── MainActivity.kt         # Activity lifecycle, permission flows & UI binding
                ├── ble/
                │   ├── AndroidBleAdapter.kt# Android BluetoothGatt & scanner platform adapter
                │   ├── BleConstants.kt     # Service & Characteristic UUID constants
                │   ├── BleGattQueue.kt     # Serialized single-in-flight GATT operation queue
                │   ├── BleLink.kt          # Connection state machine, MTU & retry handling
                │   ├── BlePermissions.kt   # Android 8–16 runtime BLE/Location permission checks
                │   ├── ClusterBleManager.kt# Maps GATT events into reactive StateFlows
                │   ├── ClusterBleService.kt# Foreground service bridging Nav, Alerts & BLE
                │   └── PhoneAlertListenerService.kt # Captures Google Maps TBT, calls & messages
                ├── nav/
                │   ├── NavSourceCoordinator.kt # Arbitrates Google Maps, OsmAnd & Demo sources
                │   └── OsmAndAidlClient.kt # AIDL IPC client for live OsmAnd turn-by-turn data
                │   └── OsmAndTurnMapper.kt # Maps OsmAnd turn types into protocol maneuver enums
                ├── protocol/
                │   ├── AppControlProtocol.kt # Encodes 6-byte AppControlFrame packets
                │   ├── NavProtocol.kt      # Encodes binary navigation frames for ESP32-S3
                │   └── TelemetryProtocol.kt# Decodes incoming battery/fuel telemetry packets
                ├── sim/
                │   └── DemoRouteSimulator.kt # Deterministic 6-leg indoor route simulator
                └── ui/
                    └── ManeuverView.kt     # Custom vector canvas rendering turn maneuver arrows
```

---

## 5. Hardware Pinout, I2C Bus & Sensor Mechanics

### I2C Bus Connections (`I2C_NUM_0`)

Both external breakout boards connect in parallel to the Waveshare ESP32-S3 board's I2C header (`SDA` = `GPIO 8`, `SCL` = `GPIO 9`, `VCC` = `3.3V`, `GND` = `GND`):

| Device | 7-Bit I2C Address | Role | Polling Rate / Timing |
| :--- | :---: | :--- | :--- |
| **CH422G** (Onboard) | `0x24`–`0x38` | LCD backlight enable & reset control | Initialized in `cluster_display::init()` |
| **GT911** (Onboard) | `0x5D` / `0x14` | Capacitive touch controller | Initialized in `cluster_display::init()` |
| **ADS1115** (External) | `0x48` (`ADDR → GND`) | 4-channel 16-bit ADC (`±4.096V` PGA) | `45 ms` cycle (`9 ms` conversion/ch) |
| **PCF8574T** (External) | `0x20` (`A0,A1,A2 → GND`) | 8-bit quasi-bidirectional I/O expander | `15 ms` loop with `35 ms` debounce |

### ADS1115 Analog Channel Mapping (`0–3.3V` → `0–26,350` Counts)

| Channel | Sensor / Input | Electrical Wiring | Firmware Scaling |
| :---: | :--- | :--- | :--- |
| **`A0`** | **Throttle Potentiometer** (`10 kΩ`) | `3.3V` – Wiper (`A0`) – `GND` | `0–100%` throttle (`< 2%` deadzone snaps to `0%`) |
| **`A1`** | **Fuel Tank Potentiometer** (`10 kΩ`) | `3.3V` – Wiper (`A1`) – `GND` | `0–100%` → `0.0–20.0 L` (`≤ 10%` low-fuel warning latch) |
| **`A2`** | **Battery Potentiometer** (`10 kΩ`) | `3.3V` – Wiper (`A2`) – `GND` | `0–100%` → `0.0–12.6 V` (`≤ 10%` low-battery warning latch) |
| **`A3`** | **LDR Light Sensor Divider** | `3.3V` → `10 kΩ` → `A3` → `LDR` → `GND` | Dark: `30–575` counts (`≤ 1800` triggers Dark); Bright: `~5441` counts (`≥ 2800` triggers Light) |

### PCF8574T Digital Input Mapping (`P0`–`P7`)

| Pin | Bit Mask (Pressed/Low) | Control Type | Function |
| :---: | :---: | :--- | :--- |
| **`P0`** | `0xFE` (`bit 0 = 0`) | Momentary Push Button (Active-LOW) | **Gear Up (`+`)**: Steps `N → 1 → 2 → 3 → 4 → 5 → 6` (capped at `5` in `ECO`) |
| **`P1`** | `0xFD` (`bit 1 = 0`) | Momentary Push Button (Active-LOW) | **Gear Down (`-`)**: Steps `6 → 5 → 4 → 3 → 2 → 1 → N` |
| **`P2`** | `0xFB` (`bit 2 = 0`) | Momentary Push Button (Active-LOW) | **Left Turn Signal**: Toggles Left blinker (`-1` ↔ `0`) |
| **`P3`** | `0xF7` (`bit 3 = 0`) | Momentary Push Button (Active-LOW) | **Right Turn Signal**: Toggles Right blinker (`+1` ↔ `0`) |
| **`P4`** | `0xEF` (`bit 4 = 0`) | Momentary Push Button (Active-LOW) | **Hazard Lights**: Toggles all-four Hazard flashers (`2` ↔ `0`) |
| **`P5`** | `0xDF` (`bit 5 = 0`) | Momentary Push Button (Active-LOW) | **Drive Mode Cycle**: Cycles `ECO → NORM → SPRT` (**locked unless in Neutral `N`**) |
| **`P6`** | `0xBF` (`bit 6 = 0`) | Latching SPDT Slide Switch | **Theme Authority**: `HIGH (1)` = `AUTO (LDR)`; `LOW (0)` = `MANUAL` |
| **`P7`** | `0x7F` (`bit 7 = 0`) | Momentary Push Button (Active-LOW) | **Manual Dark/Light Toggle**: Toggles Dark ↔ Light (**active only when `P6` is `LOW`**) |

> **Hardware Wiring Note:** Standard 4-pin breadboard tactile buttons have two internally shorted leg pairs. Always orient the buttons across the breadboard center trench so unpressed pins read `pcf=0xFF` (all `1`s via PCF8574T weak pull-ups) and pressing pulls the target pin to `GND` (`0`).

---

## 6. Drivetrain, Gear-Speed Capping, RPM & Range Physics

All drivetrain equations reside in `updateDrivetrainAndEconomy()` inside `src/main.cpp`:

### Per-Mode Gear & Top-Speed Envelope (`km/h`)

| Drive Mode | Max Gear | Neutral (`N`) | Gear 1 | Gear 2 | Gear 3 | Gear 4 | Gear 5 | Gear 6 | Throttle Shaping |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :--- |
| **`ECO` (`0`)** | **Gear 5** | `0 km/h` | `32` | `56` | `84` | `114` | **`142`** | *Locked* | $\text{eff} = \text{thr}^{1.15}$ (gentle) |
| **`NORM` (`1`)** | **Gear 6** | `0 km/h` | `35` | `62` | `92` | `124` | `148` | **`167`** | $\text{eff} = \text{thr}^{1.00}$ (linear) |
| **`SPRT` (`2`)** | **Gear 6** | `0 km/h` | `38` | `68` | `100` | `134` | `160` | **`180`** | $\text{eff} = \sqrt{\text{thr}}$ (punchy) |

### Neutral-Only Drive Mode Safety Interlock

* `trySetDriveMode()` verifies `g_cluster.gear == 0 && g_cluster.speed_kmh == 0` before permitting any transition between `ECO`, `NORM`, and `SPRT`.
* Attempts to change drive modes via `P5`, the Android app, or the serial console while in Gears `1`–`6` are rejected and logged (`[MODE] Locked: shift to Neutral (N) before changing mode`).

### Steep RPM & Live Fuel Economy / Range Equations

1. **Neutral Free-Revving (`gear == 0`):** Speed remains locked at `0 km/h` while RPM climbs steeply with throttle:

$$
\text{RPM}_{\text{neutral}} = 1300 + \text{effThrottle} \times 7200 \quad (\text{up to } 8500\text{ RPM})
$$

2. **In-Gear Steep RPM (`gear 1..6`):** RPM scales steeply from idle (`1300 RPM`) to redline (`9500 RPM`) relative to the selected gear's speed cap:

$$
\text{RPM} = \text{clamp}\!\left(1300 + \left(\frac{v}{v_{\text{gear max}}}\right) \times 8200 \times k_{\text{mode}},\ 1300,\ 9500\right)
$$

where $k_{\text{mode}} = 0.96$ (`ECO`), $1.00$ (`NORM`), and $1.03$ (`SPRT`).

3. **Instantaneous Fuel Economy (`FUEL RANGE` in `km/L`) & `EST RANGE` (`km`):**
   * In Neutral or at `0 km/h`, `fuel_economy_kmpl = 0.0` (`--.- km/L`) and `est_range_km = 0 km`.
   * In Gears `1`–`6`, each gear defines an optimal cruising speed ($v_{\text{cruise}} \in \{20, 38, 58, 78, 98, 112\}\text{ km/h}$) and base efficiency ($\eta_{\text{base}} \in \{16.5, 22.5, 27.5, 31.5, 34.5, 36.5\}\text{ km/L}$), adjusted for off-cruise deviation, aerodynamic drag above `120 km/h`, high-RPM enrichment above `6500 RPM`, and mode multiplier ($1.10\times$ `ECO`, $1.00\times$ `NORM`, $0.88\times$ `SPRT`):

$$
\eta_{\text{km/L}} = \text{clamp}\!\left((\eta_{\text{base}} - P_{\text{cruise}} - P_{\text{aero}} - P_{\text{rpm}}) \times M_{\text{mode}},\ 6.0,\ 45.0\right)
$$

$$
\text{EST RANGE (km)} = \text{round}\!\left(\text{Fuel}_{\text{liters}} \times \eta_{\text{km/L}}\right)
$$

---

## 7. Dual-Authority Display Theme & BLE Delta Arbitration

* **Theme Authority (`P6` SPDT):**
  * When `P6` is `HIGH` (`pcf=0xFF`), `theme_auto_mode = true` (`AUTO` badge on LCD): `A3` LDR readings below `1800` switch to Dark mode; readings above `2800` switch to Light mode. `P7` and mobile theme buttons are ignored.
  * When `P6` is `LOW` (`pcf=0xBF`), `theme_auto_mode = false` (`MAN` badge on LCD): LDR is ignored, and either pressing physical button `P7` or tapping **Dark / Light** in the Android app switches the display theme.
* **BLE Per-Field Delta Arbitration:** Because `AppControlProtocol.encode()` transmits all 6 control bytes whenever any phone event occurs, `applyAppControl()` caches the previous `AppControlState` and updates `turn_dir`, `drive_mode`, or `dark_mode` **only if that specific field changed** since the prior BLE packet. Physical `PCF8574T` inputs are therefore never clobbered by unrelated phone notifications.

---

## 8. Software Stack, Toolchains & Dependencies

### Embedded Firmware (VS Code + PlatformIO)

* **IDE & Build System:** Visual Studio Code + **PlatformIO IDE** extension (`espressif32` platform, Arduino + ESP-IDF hybrid framework).
* **Target Board Environment (`target_esp32s3_lcd5`):**
  * MCU: `esp32-s3-devkitc1-n16r8` (`16 MB` Flash, `8 MB` OPI PSRAM, `240 MHz`).
  * Build Flags: `-DARDUINO_USB_MODE=1 -DARDUINO_USB_CDC_ON_BOOT=1 -DCORE_DEBUG_LEVEL=3 -DCLUSTER_HAS_LCD=1 -Iinclude`.
  * External Library Dependency: `h2zero/NimBLE-Arduino @ 2.5.2` (in `platformio.ini`).
  * Local BSP Libraries: `ESP32_Display_Panel`, `ESP32_IO_Expander`, `esp-lib-utils` (in `lib_target/`).

### Android Companion App (Android Studio / Gradle)

* **IDE & SDK:** Android Studio (Ladybug / Koala or newer) or CLI Gradle Wrapper (`JDK 17+`, Android SDK `compileSdk 34` / `minSdk 26`).
* **Core Libraries:** Kotlin Coroutines (`StateFlow`), Material Components (`MaterialButtonToggleGroup`, `LinearProgressIndicator`), AndroidX Lifecycle (`repeatOnLifecycle`), Android BLE GATT APIs, `NotificationListenerService`, and OsmAnd V2 AIDL.

---

## 9. How to Build & Flash Firmware (VS Code + PlatformIO)

1. **Open the Project:** Open the root repository folder in **VS Code** and select **`env:target_esp32s3_lcd5`** on the bottom status bar.
2. **Clean Build & Driver Symbol Check:** Whenever switching environments or modifying I2C drivers, delete `.pio\build\target_esp32s3_lcd5` so no stale `driver_ng` object files remain:

```powershell
# 1. Clean stale build artifacts
Remove-Item -Recurse -Force .pio\build\target_esp32s3_lcd5 -ErrorAction SilentlyContinue

# 2. Compile firmware for the 5-inch LCD + BLE + Hardware Inputs target
pio run -e target_esp32s3_lcd5

# 3. Verify zero conflicting driver_ng symbols exist (must output nothing)
Select-String -Path ".pio\build\target_esp32s3_lcd5\firmware.map" -Pattern "i2c_new_master_bus"

# 4. Upload to COM6 (adjust COM port if needed) and open 115200-baud Serial Monitor
pio run -e target_esp32s3_lcd5 -t upload -t monitor --upload-port COM6 --monitor-port COM6 --monitor-speed 115200
```

3. **Expected Boot Output:**

```text
========================================
Instrument Cluster - BLE + LCD + HW Target
========================================
[HW] I2C inputs ready: ADS1115(0x48)=OK | PCF8574T(0x20)=OK
[BLE] Advertising 'Cluster-BLE' (xx:xx:xx:xx:xx:xx)
```

---

## 10. How to Build & Install the Android App (Android Studio / Gradle)

### Direct APK Download (Prebuilt)

* Download the prebuilt installer directly from [`docs/Cluster BLE Companion.apk`](docs/Cluster%20BLE%20Companion.apk) in this repository and install it on any Android 8.0+ (`API 26+`) smartphone.

### Option A — Build via Command Line (PowerShell / Bash)

```powershell
cd android
.\gradlew clean assembleDebug
```

The compiled APK is output to: `android\app\build\outputs\apk\debug\app-debug.apk`

Install directly onto an Android phone connected via USB (`USB Debugging` enabled):

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

### Option B — Build via Android Studio

1. Open the `android/` subdirectory in **Android Studio** (`File → Open → ChronoLink-5-Digital-Cockpit/android`).
2. Allow Gradle Sync to complete (`JDK 17`).
3. Click **Build → Build Bundle(s) / APK(s) → Build APK(s)** (or click **Run ▶** with your phone connected).

### First-Time Phone Setup

1. Launch **Cluster Companion** on your phone and grant **Nearby Devices (Bluetooth)** and **Notifications** permissions.
2. Tap **Enable Call, Message & Maps Notification Access** and enable **Cluster Call & Message Sync** in Android Settings so live Google Maps turns, incoming call ringing, and new messages forward to the cluster.
3. Tap **Scan & Connect** to connect to `Cluster-BLE`.

---

## 11. Serial Debug Console & Host Unit Testing

### Interactive USB Serial Commands (`115200` baud)

You can override or inspect any vehicle parameter over USB Serial when pots are stationary:

```text
help                     # Print command list
thr <0..100>             # Set simulated throttle percentage
speed <0..180>           # Set explicit speed (clamped to current gear & drive mode)
gear <0..6>              # Set gear (0 = Neutral, 1..6; ECO caps at 5)
mode <0..2>              # Set drive mode (0 = ECO, 1 = NORM, 2 = SPRT; requires Neutral)
fuel <0..100>            # Set fuel tank percentage (updates liters & EST RANGE)
batt <0..100>            # Set battery percentage (updates 12.6V display & BLE)
turn <-1|0|1|2>          # Set turn indicator (-1 = Left, 0 = Off, 1 = Right, 2 = Hazard)
theme <auto|dark|light>  # Override display theme mode
abs <0|1>                # Toggle ABS tell-tale
hb <0|1>                 # Toggle High Beam tell-tale
ring <0|1>               # Trigger incoming call ringing banner
alerts <calls> <msgs>    # Set missed call and unread message counters
```

### Host Protocol Unit Tests

Run the standalone C++ protocol and scheduler verification suite on Linux/macOS/WSL:

```bash
chmod +x tests/run_host_tests.sh
./tests/run_host_tests.sh
```

---

## 12. Team & Contributions

| Team Member | Role / Focus Area |
| :--- | :--- |
| **Sharthak Raj** | Embedded C++ Firmware (`ESP32-S3`), I2C Sensor I/Os and ADC Data Acquisition |
| **Pratham P Anandhalli** | BLE GATT Server |
| **Adarsh M** | Android Companion App |
