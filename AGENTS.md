# Project Agent Memory — Instrument Cluster BLE

## Role & Hardware Split
- **Purpose:** Develop and verify the Bluetooth LE (FR-3, FR-4, FR-5) subsystem independently on a bench ESP32-S3 before merging into the team's Digital Instrument Cluster firmware.
- **Bench board (`/dev/ttyACM0`):** `ESP32-S3` (QFN56 rev `v0.2`, `8 MB` Flash, `8 MB` PSRAM, native USB-Serial/JTAG `303a:1001`, BLE MAC `1c:db:d4:44:58:15`), built via PlatformIO env `bench_esp32s3`.
- **Target board (attached for local bring-up):** Waveshare `ESP32-S3-Touch-LCD-5` `Rev 1.1` (`800×480` RGB LCD, touch unused, BLE MAC `dc:b4:d9:26:23:bd`) with `ESP32-S3-WROOM-1` `MCN16R8` (`16 MB` Flash, `8 MB` PSRAM) and external `7Semi ADS1115` 16-bit I2C ADC on `SDA`/`SCL`, targeted via env `target_esp32s3_lcd5`.

## Non-Obvious Constraints
- Keep `pioarduino` release `55.03.313` (Arduino Core `3.3.13`, `ESP-IDF 5.5.6`) — Waveshare's `ESP32_Display_Panel` requires Core `3.0.6+`, while official PlatformIO `espressif32` stays on `2.0.17` and `61.04.00` (Core `4.0.0`) is bleeding-edge.
- Keep `NimBLE-Arduino` `v2.x` (`@^2.5.2`) and decouple Core 0 NimBLE callbacks (`4096`-byte `host_task` stack) from `Serial` I/O, heavy heap allocations, and UI work via FreeRTOS queues (`xQueueOverwrite` / `xQueueSend`) so the target's `800×480` RGB LCD DMA never starves. Call `enableScanResponse(true)` before `setName()` so both the 128-bit service UUID and device name fit legacy ADV + scan response.
- **Phone OS & Nav Protocol (decided Step 2):** **Android only**; single atomic packed little-endian `Nav Frame` (`14..74` bytes) under service `9f1c0001-6b3e-4d7a-9c21-8e5a7c000001` / char `9f1c0001-6b3e-4d7a-9c21-8e5a7c000002` (avoids Android `BluetoothGatt` single-in-flight write queueing issues).
- **Android Companion (`android/`):** Built against `compileSdk 34` / `targetSdk 34` / `minSdk 26` using local Android SDK at `/home/pratham/Android/Sdk` (`android/local.properties`, gitignored) and deployed to USB-connected Android 16 (`I2404`) via `adb`. Note: if `/dev/ttyACM0` TX stalls (`TIOCOUTQ > 0`) after an orphaned monitor exits, `/usr/bin/usbreset 303a:1001` clears the USB-Serial/JTAG pipe.

## Working Rules
- Execute **one small, verifiable task at a time** — for hardware flashing steps (`/dev/ttyACM0`, bench verification), build, flash, verify serial output, explain clearly what was done and how it works, then wait for user confirmation before the next hardware step. For independent software or prep tasks, proceed immediately after syncing to Drive (per the Collaboration Bridge rules below).
- Ask instead of assuming when hardware, app protocol, or integration scope is unclear.
- Keep all project files inside `/home/pratham/Documents/VISTEON_PRoject`.
- After every verified milestone: update `docs/WORK_LOG.md`, make a clean `git` commit on `main`, and refresh `codebase-memory-mcp` (`index_repository` + `manage_adr`).

## Google Drive Collaboration Bridge
- **Before starting a new task:** Run `./bridge-sync.sh` and read `.bridge/out/GEMINI_REVIEW.txt` if present. Prioritize fixing critical bugs or architectural blockers listed there before adding new features.
- **After finishing a task OR after 2 consecutive test/build failures:**
  1. Save the relevant test/build output to `.bridge/in/TEST_LOG.txt`.
  2. Update `.bridge/in/HANDOFF.txt` with 3 brief sections: `Completed`, `Needs Review / Open Questions`, and `Working On Next`.
  3. Run `./bridge-sync.sh`.
  4. Tell the user: `"Synced to Drive. Ping Gemini to review VISTEON_PRoject."` and proceed to the next independent task immediately (except hardware flashing steps, which still require user confirmation).
- **Security rule:** Never write secrets, tokens, API keys, or `.env` contents into `.bridge/in/`.

## Context Pointers
- **Current baseline:** Step 5A (`800×480` Waveshare RGB LCD, `9c0db0f`) + Android `BleLink` refactor (`d7709fc`: `71/71` unit tests, `lintDebug` `0` errors).
- **`docs/WORK_LOG.md`** — Milestone index + recent verification logs (`Step 5A`, `BleLink` refactor); older detailed logs (Steps 0–4D) are archived in `docs/archive/WORK_LOG_STEPS_0_TO_4.md`. Run `./tests/run_host_tests.sh` for host C++ checks.
- **`docs/BACKLOG.md`** — Active next steps (`7Semi ADS1115` I2C ADC on `SDA=8`/`SCL=9`, open firmware audit findings, Android Improvements 2–5, `POLISH-01`/`02`, and phone smoke-check list).
- **`docs/nav_ble_research.md`** — Android BLE rules, `Cluster Telemetry` schema, OsmAnd AIDL + demo simulator strategy, and NimBLE `v2.5.2` constraints.
- **`docs/requirements.md`** — Hardware specs, FR-1..FR-6, §4/§5 deliverables, and locked decisions (`Android only`).
- **`codebase-memory-mcp` (`home-pratham-Documents-VISTEON_PRoject`)** — Run `manage_adr(mode="get")` and `index_status` for the persisted ADR and code graph.
