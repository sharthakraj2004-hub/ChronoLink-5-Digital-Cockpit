# Handoff: Android app architecture work

> **Status: COMPLETED** in commits `4f0eea1`, `b3692e6`, `9342038`, `7bf3dfd`, `d7709fc` (Improvement 1 finished). Remaining Android improvements (2–5) and `POLISH-02` are tracked in [BACKLOG.md](../BACKLOG.md).

**Written:** 2026-12-02, at commit `9c0db0f` on `main`.
**For:** a new chat opened in `/home/pratham/Documents/VISTEON_PRoject`.
**Written by:** the previous chat, which did a read-only architecture review of the Android app. No app code was changed in that chat.

## 1. The job in one sentence

Make improvement 1 below: bring the code that talks to Android Bluetooth together into one place, behind one small seam, without changing how the app behaves.

Improvements 2 to 5 are listed in section 8. **Do not start them until the user says so.**

## 2. Read these first

1. `AGENTS.md` at the project root. It holds the project rules. The ones that matter most here are repeated in section 3.
2. This file.
3. The picture report: `docs/reports/architecture-review-android-2026-12-02.html` (open it in a browser). It has a before-and-after diagram for each improvement.

Line numbers in this file are correct at commit `9c0db0f`. Re-check them if the code has moved on.

## 3. Project rules that apply to this work

- **Drive sync:** run `./bridge-sync.sh` before starting, and read `.bridge/out/GEMINI_REVIEW.txt` if it exists. Fix any critical bug it lists before starting new work.
- **Small steps:** change one small, verifiable piece at a time. Build and test after each piece. Tell the user what was done and how it works.
- **Hardware needs permission:** do not flash `/dev/ttyACM0` and do not install the app with `adb` without the user's confirmation.
- **After a verified milestone:** update `docs/WORK_LOG.md`, make a clean `git` commit on `main`, and refresh `codebase-memory-mcp` (`index_repository` + `manage_adr`).
- **After finishing a task, or after 2 failed builds in a row:** update `.bridge/in/TEST_LOG.txt` and `.bridge/in/HANDOFF.txt`, run `./bridge-sync.sh`, then tell the user: "Synced to Drive. Ping Gemini to review VISTEON_PRoject."
- **Never** write secrets, tokens or `.env` contents into `.bridge/in/`.
- Keep all project files inside `/home/pratham/Documents/VISTEON_PRoject`.
- **The user prefers simple English.** Explain things in plain words.

## 4. Starting point (checked on 2026-12-02)

- `git status` was clean apart from an untracked `.zcode/` folder. That folder belongs to the agent tool. Leave it alone.
- `.worktrees/` holds four `opencode/fw-review-*` worktrees from an earlier firmware review. They are not part of this job. Work in the main folder only.
- Android unit tests: **56 run, 0 failed** (9 test files). This is the number to match after every step.
- Android SDK is set up through `android/local.properties`. Builds work on this machine.

## 5. Improvement 1: bring the Bluetooth link adapter together

**Rating from the review:** Strong (the top pick).

### 5.1 What hurts

All paths are under `android/app/src/main/java/com/visteon/cluster/companion/`.

| Fact | Where |
|---|---|
| The Android Bluetooth code is split over three places: `AndroidBlePlatform`, `AndroidGattLinkHandle`, `AndroidGattSession`. The third one lives in a different file from the other two. | `ble/ClusterBleManager.kt:742`, `:997`; `ble/BleGattQueue.kt:389` |
| The connection logic is reached through three wide interfaces: `BlePlatform` (13 members), `GattLinkHandle` (7), `GattLinkListener` (8 callbacks). | `ble/ClusterBleManager.kt:105`, `:85`, `:94` |
| Every callback starts by checking `link !== activeLink`. This check appears 8 times. | `ble/ClusterBleManager.kt:185`, `:214`, `:228`, `:242`, `:289`, `:311`, `:320`, `:329` |
| `consecutiveTimeoutRecoveries = 0` is written in 8 places. | `ble/ClusterBleManager.kt:298`, `:343`, `:350`, `:409`, `:493`, `:512`, `:528`, `:534` |
| There are 5 timers on one thread: scan, connect, MTU and discovery in the manager, and one per operation in the queue. | `ble/ClusterBleManager.kt:148-181`; `ble/BleGattQueue.kt:201` |
| Callers must choose between `runOnMain` and `postMain`. Picking the wrong one caused real bugs (Gemini T3-03, T4-03). | `ble/ClusterBleManager.kt:107-109` |
| `BleGattQueue.attachGatt()`, `BleGattQueue.currentSessionId()` and its public `Handler` constructor have no callers in the app or the tests. | `ble/BleGattQueue.kt:213`, `:224`, `:30` |
| `BleGattQueue.hasInFlight()`, `pendingCount()` and `onCharacteristicRead()` are called only from tests. Its public `clear()` and `onDescriptorWrite()` have no callers at all. | `ble/BleGattQueue.kt:228`, `:230`, `:249`, `:271`, `:303` |
| The test fake of the platform has to copy all 13 functions and 8 callbacks, and several tests count calls or fire timers by delay value instead of checking behaviour. | `android/app/src/test/java/com/visteon/cluster/companion/ble/ClusterBleManagerTest.kt:69-169`, `:336-411`, `:473-505` |

Gemini's review is the evidence that this matters: 5 of its 10 Android bug reports (T3-01, T3-02, T3-03, T3-04, T4-03) were stale-callback or ordering mistakes on this seam.

### 5.2 The target

- All code that touches Android Bluetooth classes (`BluetoothLeScanner`, `BluetoothGatt`, `BluetoothGattCallback`, `BluetoothGattCharacteristic`, `BluetoothGattDescriptor`) sits in **one adapter module**.
- The connection logic in `ClusterBleManager` talks to that adapter through **one small seam**.
- Two adapters plug into the seam: the Android one in the app, and a fake one in tests. Two adapters are what make the seam worth having.
- The connection logic no longer needs to know about `runOnMain` versus `postMain`, session ids, or whether a callback came from an old link.

The exact shape of the seam is **not decided**. Settle it with the user first (see section 6, step 4).

### 5.3 What must not change

These are behaviours the app relies on today. They were found by reading the code. Confirm each one while working, and keep every one.

**Public surface used by `ClusterBleService.kt`.** Keep these names and types as they are, so `ClusterBleService.kt` and `MainActivity.kt` do not need to change:

- `ClusterBleManager(context)` constructor
- `.state` (a `StateFlow<ClusterBleUiState>`)
- `.isBluetoothEnabled()`
- `.startScanAndConnect()`
- `.disconnect()`
- `.requestTelemetryRefresh()`
- `.sendNavFrame(frame): Boolean`
- `.shutdown()`
- the types `ClusterBleUiState` and `ConnectionState`

**Bluetooth behaviour:**

- Only one GATT operation (read, write, or descriptor write) is in flight at any time.
- Navigation frames are written with Write With Response (`WRITE_TYPE_DEFAULT`).
- A late callback from a closed or replaced link is ignored. It must never complete a newer operation.
- A GATT operation that gets no answer within 4 seconds closes the link and starts a fresh scan. This stops after 3 recoveries in a row. The count resets after any successful acknowledgement.
- Phase timeouts stay: scan 12 s, connect 10 s, MTU 3.5 s, service discovery 8 s. If the MTU request times out, discovery continues with MTU 23.
- A navigation frame is encoded against the MTU in use at the moment it is queued, on the main thread.
- A pending navigation write is replaced by a newer one, so only the newest frame is sent.
- `lastSentNav` and `txNavAckCount` change only when a write is acknowledged.
- A failed subscribe request (CCCD write) is retried up to 3 times.
- Duplicate connect or service-discovered callbacks are ignored.
- Scan results are accepted only if they advertise the Cluster service UUID or the device name `Cluster-BLE`. A callback from an old scan is ignored.
- `disconnect()` and `shutdown()` take effect immediately when called on the main thread, in call order.

**Decisions already made:** one operation in flight at a time and Write With Response are written down in `docs/nav_ble_research.md`. Keep them. The UUIDs in `ble/BleConstants.kt` and the Nav Frame packing in `protocol/NavProtocol.kt` are not part of this work.

### 5.4 A starting point for the order of steps

This order is a suggestion. Each step should leave the build and all tests passing. Confirm or change it with the user.

1. **Remove dead code.** Delete `attachGatt()`, `currentSessionId()` and the public `Handler` constructor from `BleGattQueue`. Check for any other member with no caller outside tests.
2. **Move, do not change.** Put `AndroidGattSession` next to `AndroidGattLinkHandle`, so all Android GATT code is in one file. `BleGattQueue` keeps its `GattSession` seam.
3. **Move, do not change.** Put `AndroidBlePlatform` in that same file. `ClusterBleManager.kt` then holds only the connection logic.
4. **Narrow the seam.** Agree the new seam with the user, then change `ClusterBleManager` and the Android adapter to use it. This is the step that needs the most care.
5. **Rewrite the tests at the new seam.** Keep every test that checks behaviour. Replace tests that only count calls or simulate thread hops. Delete the old fakes that are no longer needed. Do not keep old and new tests for the same behaviour.

### 5.5 Tests

| Test file | Tests | What to do |
|---|---|---|
| `ble/ClusterBleManagerTest.kt` | 11 | Rebuild around the new seam. Keep the behaviour: timeouts, stale callbacks, duplicate callbacks, MTU fallback, Bluetooth turned off, disconnect then connect. |
| `ble/BleGattQueueTest.kt` | 5 | Keep if `BleGattQueue` keeps its own seam. Adjust only for step 1. |
| The other 7 files | 40 | Must not change. They cover the protocol, the simulator and the navigation code. |

## 6. What to do, step by step

1. **Start.** Run `./bridge-sync.sh`. Read `.bridge/out/GEMINI_REVIEW.txt`. Fix anything critical it lists.
2. **Check the baseline.** Run the unit tests (section 7). You should see 56 tests, 0 failed. If you do not, stop and tell the user.
3. **Load the vocabulary.** Call the `codebase-design` skill. Use its words (module, interface, seam, adapter, depth) when you talk about the design.
4. **Agree the design with the user.** Call the `grilling` skill and settle these questions:
   - Does the public surface in section 5.3 stay exactly as it is? (Recommended: yes.)
   - Where does the seam sit: at "one link" level, or lower at "one operation" level?
   - Do the 5 timers move behind the seam together, or do some stay in the connection logic?
   - Is it acceptable to rewrite the two test files in section 5.5?
   - Is a new file name such as `AndroidGattLink.kt` acceptable?
   - Stop after every step, or after step 4 only? (Recommended: after every step.)
   - When is the phone free for the live check in section 7?
5. **Make the change** in the order from section 5.4, one step at a time. After each step: run the tests, tell the user in simple English what changed, then wait for the user's OK before the next step.
6. **Check on the phone** (section 7). Ask the user before installing the app.
7. **Close out.** Follow the rules in section 3: work log, commit, `codebase-memory-mcp`, bridge notes, Drive sync.

If a design question comes up that section 6 does not answer, ask the user. Do not guess.

## 7. How to check the work

**On the computer.** Run these from the `android/` folder:

```bash
cd /home/pratham/Documents/VISTEON_PRoject/android
./gradlew :app:testDebugUnitTest --no-daemon
./gradlew lintDebug assembleDebug --no-daemon
```

- Unit tests: 56 or more run, 0 failed.
- `lintDebug`: 0 errors. Warnings are expected (about 53 to 60).

**On the phone.** This needs the user's OK and the ESP32 board powered and already running the cluster firmware. Check each of these with the app:

1. Scan & Connect reaches "Connected", with MTU 256 shown.
2. Battery and fuel values appear and update.
3. "Next Step" in the demo route makes the TX counter go up.
4. Disconnect, then connect again: exactly one navigation frame is sent again after reconnect, with its original sequence number.
5. Turn Bluetooth off during a connection: the app shows "Disconnected", and Scan & Connect works again after Bluetooth is turned back on.
6. No crash in the Android log (`adb logcat`) during all of the above.

## 8. Later improvements (wait for the user)

The picture report has a diagram for each of these.

| # | Improvement | Rating | Main files |
|---|---|---|---|
| 2 | **Collapse the navigation relay.** `NavStatePublisher` has 10 methods that only call the matching `NavSourceCoordinator` method. Merge them and move the demo ticker inside. | Strong | `ble/ClusterBleService.kt:43-107`, `nav/NavSourceCoordinator.kt` |
| 3 | **Give the OsmAnd link one testable seam.** About 550 lines of bind, poll and reconnect code have no test. Put a seam in front of the OsmAnd calls, with a Binder adapter and a fake OsmAnd. | Worth exploring | `nav/OsmAndAidlClient.kt` |
| 4 | **Answer "has the route ended?" in one place.** The arrival decision is spread over 4 places. | Worth exploring | `nav/OsmAndAidlClient.kt:668`, `:718`; `nav/NavSourceCoordinator.kt:156`; `nav/OsmAndTurnMapper.kt:82` |
| 5 | **Decide "ready to connect?" once.** The same three checks are written 5 times, and the banner is refreshed by hand from 8 places. | Worth exploring | `MainActivity.kt:252`, `:343`, `:409`; `ble/ClusterBleService.kt:188`; `ble/ClusterBleManager.kt:415` |

Notes:

- Improvement 2 touches the same files as improvement 1, so it should come after improvement 1.
- `ClusterBleServiceTest.kt` tests only `NavStatePublisher`, not `ClusterBleService`. Keep that in mind for improvement 2.
- For improvement 3, Binder objects such as `ADirectionInfo` cannot be created in the current plain JVM tests. That limits where the seam can sit.

## 9. Other open items

- Gemini note POLISH-02 (low priority, not part of this work): in `OsmAndAidlClient.connect(forceRebind = true)`, the old callback id is not unregistered before unbinding.
- `bridge-sync.sh` prints a warning that the snapshot is larger than its size cap and a trimmed copy is sent. This is known and existed before this work.

## 10. Suggested skills

Call these with the Skill tool when the step calls for it:

- `codebase-design`: at the start, for the design vocabulary.
- `grilling`: in section 6, step 4, to agree the design with the user.
- `codebase-memory`: at close-out, to refresh the code index and decisions record.
- `improve-codebase-architecture`: only if the user later asks for a fresh review.
