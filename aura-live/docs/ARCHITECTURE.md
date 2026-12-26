# Architecture

AURA is intentionally small: one Activity, one session controller, one socket,
one database. Every layer has a single job, and the layers only talk in one
direction. That makes it possible to change the model, the look, or the
transcript storage without touching unrelated code.

---

## 1. Principles

1. **Own the platform, not the framework.** Plain Android SDK + Kotlin. No
   AndroidX, no Compose, no dependency injection framework, no reflection.
2. **Protocol in one file.** Every JSON shape the Live API sends or receives is
   in `live/LiveProtocol.kt`. A field change is a one-file change.
3. **Main thread owns state.** Network and audio threads never touch UI or the
   session state machine directly; they post immutable events to the main
   thread.
4. **One source of truth per concern.** `SettingsStore` for settings,
   `ChatRepository` for transcripts, `LiveSessionController` for a live call.
5. **Composition over inheritance.** `MainActivity` wires views to controllers.
   Sheets and the orb are self-contained controllers.
6. **No hidden background work.** Background live sessions run only from a
   visible user start and hold a visible microphone foreground notification.
   Safe free Wi-Fi runs only while its own setting is on and is released on
   Disconnect or when the app finishes.

---

## 2. Layers

```
┌──────────────────────────────────────────────────────────────┐
│                        MainActivity                          │
│  permission flow · state visuals · sheet wiring · lifecycle  │
└───────────────┬──────────────────────────────┬───────────────┘
                │                              │
     ┌──────────▼──────────┐        ┌──────────▼───────────┐
     │  UI controllers     │        │ LiveSessionController │
     │  OrbView            │        │  state machine        │
     │  ChatSheetController│        │  reconnect / timer    │
     │  SettingsSheet      │        │  transcript assembly  │
     └──────────┬──────────┘        └──────┬────────┬───────┘
                │                          │        │
      ┌─────────▼─────────┐     ┌──────────▼──┐  ┌──▼────────────┐
      │ ChatRepository    │     │ GeminiLive  │  │ AudioInput    │
      │ (single thread)   │     │ Client      │  │ AudioOutput   │
      └─────────┬─────────┘     │ (OkHttp WS) │  │ (AudioRecord/ │
                │               └──────┬──────┘  │  AudioTrack)  │
      ┌─────────▼─────────┐            │         └───────────────┘
      │ ChatDatabase      │     ┌──────▼──────┐
      │ SQLite            │     │ LiveProtocol│
      └───────────────────┘     │ JSON codec  │
                                └─────────────┘

      SettingsStore ── SecureStore ── Android Keystore (AES/GCM)
```

### Package map

| Package / file | Responsibility |
|---|---|
| `AuraApp.kt` | `Application`, creates `AppGraph` (`prefs`, `chat`, `memory`, `mood`, `tasks`). |
| `MainActivity.kt` | Single screen. Permissions, view binding, state rendering, dialogs, lifecycle. |
| `core/SettingsStore.kt` | `AppSettings`, defaults, SharedPreferences cache, encrypted API key via `SecureStore`. |
| `data/ChatMessage.kt` | Immutable transcript row + `ChatRole`. |
| `data/ChatDatabase.kt` | `SQLiteOpenHelper`, schema, migration point. |
| `data/ChatRepository.kt` | Ordered inserts/deletes/loads on one background thread; callbacks on main; `count`, `clear` and `recentTranscriptBlock()` for history context. |
| `data/ChatTranscript.kt` | Pure bounded, newest-first chronological transcript formatter used for old-chat context. |
| `data/TaskModels.kt` | Persistent task models, `TaskStatus`, `MissionPolicy` (5–60 minute clamp, 10 actions/minute budget capped at 600, active/armed checks, pilot/expiry/budget cue text, mission prompt block), `TaskLedger` interface and `TaskFormatting` (`full`, `summary`, bounded active-first `promptBlock`). |
| `data/TaskStore.kt` | Local SQLite `aura_tasks.db` schema v2 (`tasks` with mission columns, `task_steps`) implementing `TaskLedger` with strict v1→v2 `ALTER TABLE` migration, mission start/action/pause/active/expired queries, counts, delete closed, clear and prompt block. |
| `data/TaskTools.kt` | Validated execution and gating of `plan_task`, `update_task_step`, `update_task`, `task_status`, `start_mission`, `mission_status`, `stop_mission`, including planning/missions off-switches, single active mission, expiry pause and budget-exhausted pause/resume messaging. |
| `live/LiveProtocol.kt` | WebSocket URL, audio MIME/rates, setup/audio JSON, `clientContent` text-cue JSON (`clientTextMessage`), tool response JSON, server event parser. |
| `live/GeminiLiveClient.kt` | OkHttp WebSocket wrapper: connect, send audio/image/text (`sendClientText`), close, listener callbacks. |
| `live/AudioInput.kt` | `AudioRecord` at 16 kHz, ~100 ms chunks, RMS level. |
| `live/AudioOutput.kt` | `AudioTrack` at 24 kHz, ordered queue, interrupt/flush. |
| `live/LiveSessionController.kt` | The state machine: connect, audio, drafts, persistence, reconnect, timers. |
| `live/LiveConfig.kt` | Model and language catalog. |
| `live/VoiceCatalog.kt` | The 30 documented voices + default. |
| `adb/AdbClient.kt` | ADB smart-socket bridge for an existing adb server, with an allowlist-only shell command guard (`getprop <property>`) that refuses shell metacharacters and logs every rejection with its reason. |
| `adb/WirelessAdb.kt` | Independent Wireless debugging helper: `adb_wifi_enabled` read/write with verification, trusted Wi-Fi list, keep-alive, timer with persistent switch-off obligation, cached endpoint, status text. |
| `adb/WirelessAdbDiscovery.kt` | Passive loopback-only ADB endpoint discovery with a CNXN/STLS handshake check; no pairing, auth or shell. |
| `privileged/DhizukuBridge.kt` | Raw-Binder Dhizuku client (provider binder, API permission prompt, user service bind, status, allowlisted grant); no Dhizuku/AIDL code bundled. |
| `privileged/MaxOwnerService.kt` | Owner-process Binder loaded by Dhizuku: caller check, owner status, allowlisted `setPermissionGrantState` for `com.aura.live` only. |
| `wifi/WifiRisk.kt` | Scan-result parsing, security classification, pre-connect heuristics and explained verdicts for free Wi-Fi. |
| `wifi/SafeWifiManager.kt` | Safe free Wi-Fi state machine: permission/location/Wi-Fi gates, throttling-aware scan, Android-approved connection request (`WifiNetworkSpecifier` on API 29+, temporary legacy config on API 26–28), live captive-portal/proxy/DNS/TLS checks, process binding and cleanup. |
| `operator/OperatorTools.kt` | Shared argument parser/validator for every `screen_*` and gesture tool (including `screen_guide` marks, `confirm`, and visual-snapshot region crops), used by both dispatchers. |
| `operator/RiskyActions.kt` | Conservative risky-label floor for Send/Delete/Pay/Submit/Call-like controls, paired with the service's spoken-request-serial confirmation gate. |
| `operator/AppLaunchGuard.kt` | Launch throttle at the `startActivity` boundary: blocks rapid `open_app` repeats and same-app relaunches across foreground and background dispatchers. |
| `operator/AppOpener.kt` | Shared `open_app` resolver/launcher for foreground and background dispatchers: enforces the persisted `direct_app_open` preference, resolves one app, applies `AppLaunchGuard`, launches it and confirms the package reached the foreground after launch before reporting success. |
| `operator/OperatorGuard.kt` | Allowed-window resolution; refuses off/locked screens, system or protected windows and own-app touch/text input. |
| `operator/OperatorEditor.kt` | Verified whole-text typing, keyboard-style per-character typing, editing/literal keys and submit through the accessibility InputMethod connection or verified node fallback. |
| `device/ScreenFrame.kt` | Numbered accessibility snapshot with window id/epoch, optional coordinate rendering, and a custom-drawn/visual-only hint when the tree has no elements. |
| `device/VisualGrid.kt` | Pure 10% coordinate-grid math (`lines(startPercent, spanPercent)`, `label(percent)`): full-screen percentage lines inside a crop slice and their fractions across the visible image. |
| `access/AgentCursor.kt` | MAX-controlled mouse-like accessibility overlay cursor: non-focusable, non-touchable, non-clickable, visual only; enable/disable (state in `Prefs.cursor_enabled`), show/pin, hide, move and status (position/pinned in `aura_cursor`), size/linger/ripple live refresh, rotation re-anchor, restore after unlock/reconnect. |
| `access/ScreenMetrics.kt` | Shared real display-size helper used by cursor, guide overlay and gestures. |
| `access/GuideOverlay.kt` | MAX-controlled visual-only accessibility guide layer: point/circle/box/arrow/step/label marks anchored by percentage or `screen_look` index, optional keep, transient expiry, clear on lock/window change/interruption/stop; never focusable, touchable or clickable. |
| `access/MaxAccessibilityService.kt` | Accessibility service: WhatsApp/YouTube flows, operator command execution (gesture-first node tap/long-press with non-zero tap paths and node fallback only if dispatch cannot start), risky-action confirmation floor, guide overlay control, region-cropped visual snapshot capture, 10%-grid annotation on a recycled copy of the snapshot, continued drag strokes, pinch, post-action verification framing, guarded editor and keyboard-style typing actions, cursor control/feedback and screen-state handling. |
| `live/LiveSession.kt` | Live-session controller: tool declarations (including `screen_look` `grid` and the seven task/mission tools), spoken-request and mission tool gates, mission pilot (per-second tick, idle nudge via `clientContent`, expiry/budget notice, confirmation pause, 2-idle-cue cap), pending tool-call tracking, confirmation wait and visual-JPEG ordering. |
| `ui/OrbView.kt` | Custom `View`; canvas-drawn orb, palette per state, level-reactive. |
| `ui/ChatSheetController.kt` | History rendering, live draft card, copy/delete/clear. |
| `ui/SettingsSheetController.kt` | Spec-driven grouped/searchable hub (`HubGroup`/`HubRow`), staged settings edits, cursor/tasks/history runtime pages, pickers, key reveal/clear, save. |
| `ui/SheetAnimator.kt` | Slide-up sheet open/close. |
| `ui/Typefaces.kt` | Loads Manrope from assets, applies it to a view tree. |
| `ui/Ui.kt` | dp, duration formatting, status labels/colors, toasts, URLs. |

---

## 3. Startup

```
Application.onCreate
  └── AppGraph(context)
        ├── SettingsStore  (loads prefs lazily)
        └── ChatRepository (owns ChatDatabase + one executor)

MainActivity.onCreate
  ├── configureWindow()               transparent system bars, edge-to-edge
  ├── setContentView(activity_main)
  ├── bind views
  ├── Typefaces.apply(root)           Manrope from assets
  ├── create LiveSessionController
  ├── create ChatSheetController      (preloads history)
  ├── create SettingsSheetController
  ├── refreshMeta()                   model · voice labels, key hint
  └── applyState(IDLE)                orb + pill + buttons + hints
```

`MainActivity` is the only class that knows about all the others. Replacing the
screen means rewriting one file, not the session or data layers.

---

## 4. Session state machine

`SessionState` lives in `LiveSessionController.kt`.

| State | Meaning | Orb palette |
|---|---|---|
| `IDLE` | No session. | indigo → cyan |
| `CONNECTING` | Socket opening, setup frame sent. | amber → indigo |
| `LISTENING` | Setup complete, microphone streaming. | cyan → indigo |
| `HEARING` | Local input level is above threshold. | indigo → cyan |
| `THINKING` | User stopped speaking; waiting for the model. | violet → indigo |
| `SPEAKING` | Model audio is arriving/playing. | cyan → pink |
| `RECONNECTING` | Socket lost; retry scheduled. | amber → indigo |
| `ERROR` | Fatal auth/audio/network failure. | red → indigo |

Transitions are driven by real signals, not timers alone:

```
IDLE ──start()──► CONNECTING ──setupComplete──► LISTENING
                     │                            │
                     │                  input level > 0.07
                     │                            ▼
                     │                         HEARING
                     │                            │ 900 ms silence
                     │                            ▼
                     │                         THINKING
                     │                            │ first output audio/text
                     │                            ▼
                     │                         SPEAKING
                     │                            │ turnComplete + 900 ms quiet
                     │                            ▼
                     │                         LISTENING
                     │
                     ├── socket failure ──► RECONNECTING ──retry──► CONNECTING
                     ├── auth / mic failure ──► ERROR
                     └── stop() ──► IDLE
```

Additional rules:

- **Echo guard:** the microphone is half-duplex. While `AudioOutput.isAudible()`
  is true (queued chunks, an active write, playback head still behind frames
  written, or the 280 ms room tail) `AudioInput` sends zeroed PCM. Any
  `serverContent.interrupted` that arrives during that window, or without recent
  non-gated user voice, is logged as an echo interrupt and ignored; the queued
  reply finishes and the following `turnComplete` closes the turn. A genuine
  `interrupted` with no assistant audio playing flushes the queue and model
  draft and returns to `LISTENING`.
- **Thinking timeout:** if no server event arrives for 12 s while `THINKING`,
  drop back to `LISTENING` so the UI never sticks.
- **Turn completion:** `turnComplete` marks the turn finished and schedules a
  short "is it still speaking?" check, so the orb settles when audio drains.
- **Reconnect cap:** 3 attempts with linear backoff (1 s, 2 s, 3 s). `goAway`
  triggers an immediate reconnect; normal closes use the backoff.
- **Fatal errors** tear down audio and socket, flush drafts, enter `ERROR`, and
  raise an `AlertDialog` with Retry.

### Controller contract

`SessionListener` is the entire surface between the session and the UI:

```kotlin
onStateChanged(state)
onDrafts(userText, modelText)      // streaming, unsaved
onTurnSaved(message)               // committed row
onElapsed(seconds)
onInputLevel(level)                // 0..1
onOutputLevel(level)               // 0..1
onFailure(failure, detail)
onEnded(reason)                    // USER | BACKGROUND
```

All callbacks arrive on the main thread.

---

## 5. Threading model

| Thread | Work |
|---|---|
| Main | UI, state machine, draft assembly, audio enqueueing, SQLite callbacks. |
| OkHttp reader | WebSocket frames, `LiveProtocol.parse`, dispatch to the controller (which posts to main). |
| `aura-mic` | `AudioRecord.read` loop; emits PCM chunks + smoothed RMS. |
| `aura-audio-out` | `AudioTrack.write` loop from a `LinkedBlockingQueue`. |
| `aura-chat` | All SQLite reads/writes, one at a time to preserve order. |

The only shared mutable state is `isActive`, the socket reference, and the
resumption handle, all `@Volatile`. Everything else is confined to main.

Audio is deliberately decoupled: the socket reader hands PCM to the controller
through a main-thread callback, which enqueues it and never waits for playback;
the mic thread calls `client.sendAudio` fire-and-forget.

---

## 6. Audio path

**Input**

```
Microphone
  └─ AudioRecord(VOICE_COMMUNICATION, 16 kHz, mono, PCM16)
       │  falls back to MIC if VOICE_COMMUNICATION is unavailable
       ▼
  ~100 ms chunks (buffer ≥ 6400 bytes)
       ├─► gated? zero PCM : captured PCM ──► client.sendAudio ──► Live API
       └─► RMS → smoothed level (0..1) ──► orb (0 while gated)
```

`VOICE_COMMUNICATION` enables the platform echo canceller and noise suppressor,
which are enabled independently with per-effect guards. The echo gate does not
depend on them: it is playback-driven, because the Live API sends audio faster
than real time and arrival-time gating expired while speech was still queued.
The gate is fully closed (silent PCM) while the assistant is audible, so loud
speaker bleed or weak OEM echo cancellation cannot reach the model. The tradeoff
is deliberate half-duplex: voice barge-in while MAX is speaking is off; tap
End to stop instead.

**Output**

```
Live API inlineData (audio/pcm;rate=24000)
  └─ base64 decode
       └─ AudioOutput.enqueue(pcm)
            └─ LinkedBlockingQueue
                 └─ AudioTrack(MODE_STREAM, 24 kHz, mono, PCM16)
                      └─ RMS level ──► orb
```

`AudioOutput.interrupt()` clears the queue, pauses, flushes, and resumes, so a
genuine interruption stops the current sentence immediately. Playback also
tracks `playbackHeadPosition` against frames written so `isAudible()` reflects
the speaker, not the moment a socket frame arrived.

Both directions are raw PCM16 little-endian; no codec, container, or resampling
is involved.

---

## 7. Transcript pipeline

The Live API sends transcription deltas, not full messages. The controller
accumulates them and only persists completed turns.

```
inputTranscription.text  ──append──► userDraft  ──► onDrafts() ──► live card
outputTranscription.text ──append──► modelDraft ──► onDrafts() ──► live card

turnComplete / interrupted / stop / fail
  └─ flushDrafts()
       ├─ trim, clear the builder
       └─ repository.insert(ChatMessage(sessionId, role, text, now))
              └─ onTurnSaved(row) ──► chat sheet append
```

Design choices:

- **Drafts are never persisted.** They are visible only while the turn is in
  flight. This avoids half-sentences in history and duplicate rows after a
  reconnect.
- **One `sessionId` per start().** All turns from one call share a UUID, so a
  future "session groups" feature needs no migration.
- **Ordering is guaranteed** by the single-thread repository executor.
- **Model text parts** (`modelTurn.parts[].text`) are also accepted for
  completeness, but normal audio turns use `outputTranscription`.

---

## 8. Persistence

`ChatDatabase`, database `aura_chat.db`, version 1:

```sql
CREATE TABLE messages (
    _id        INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id TEXT    NOT NULL,
    role       TEXT    NOT NULL,      -- USER | MODEL
    text       TEXT    NOT NULL,
    created_at INTEGER NOT NULL       -- epoch millis
);

CREATE INDEX idx_messages_created ON messages(created_at, _id);
```

`ChatRepository.loadRecent(limit = 800)` reads the newest 800 rows in reverse,
then reverses in memory, so the chat opens at the bottom without loading a huge
table. `onUpgrade` is the place for future migrations.

Tasks live in their own SQLite database, `aura_tasks.db` (`tasks` and
`task_steps`), managed by `data/TaskStore.kt`. Schema version is 2; the `tasks`
table adds `mission`, `mission_minutes`, `mission_started_at`,
`mission_deadline_at` and `mission_actions`, applied in `onUpgrade` with
strict `ALTER TABLE` statements. Any active task or mission can survive a
process restart. At connect and reconnect, `LiveSession` appends up to three
labelled reference blocks to the system instruction: open tasks (active-first,
bounded), the active mission block from `MissionPolicy.promptBlock()` when a
mission is armed (already authorized by the earlier `start_mission` request
while active; user speech overrides), and the last `history_context` messages
from `ChatRepository.recentTranscriptBlock()` (0–30, default 12; off at 0).
The task/history blocks state that they are old context, not a new spoken
request, and never authorize a tool call. Task tool execution is shared by
`MainActivity.onToolCall` and `SessionHost.runBackgroundTool` through
`TaskTools`; tool calls still obey the spoken-request gate (extended only to
the active mission's own saved steps), the configurable per-request action cap
(`max_actions_per_request`), and every screen/safety guard. Mission pilot cues
are `clientContent` text turns generated by `LiveSession`; the prompt and each
cue state they are app-originated and never user speech or consent.

Settings live separately in SharedPreferences (`aura_settings`) and never touch
the chat or task databases. The cursor overlay reads its enabled/size/linger/
ripple settings with lightweight `Prefs` accessors (never `Prefs.load()`) and
keeps only pinned/position state in `aura_cursor`.

---

## 9. Secrets

The API key is not a normal preference:

```
SettingsStore.save()
  └─ SecureStore.write(context, "api_key", value)
       ├─ Android Keystore key (AES-256/GCM, non-exportable)
       ├─ random 12-byte IV
       └─ Base64(iv + ciphertext) in SharedPreferences
```

- The Keystore key is created on first use with `setUserAuthenticationRequired(false)`
  and `setRandomizedEncryptionRequired(true)`.
- `allowBackup="false"` in the manifest, so the ciphertext is not copied to
  another device where the Keystore key does not exist.
- The key appears in the WebSocket URL because that is the only authentication
  the Live API accepts. It is never logged.
- `SettingsSheetController` masks the key by default and only reveals it on
  request.

This protects the key at rest. It does not defend against a rooted device or a
malicious keyboard; no client-side scheme can.

---

## 10. UI composition

**Main screen** (`activity_main.xml`)

- `OrbView` — the visual center. Its palette comes from `SessionState`; its
  scale/energy comes from input/output levels.
- Status pill — dot + localized label + color from `Ui`.
- Live transcript card — user draft on top, model draft below, timer in the
  header. Hidden when idle.
- Primary button — start ↔ stop, with a pulsing glow while live.
- Bottom bar — Chat (with unread badge), Voice, Settings.

**Chat sheet** (`sheet_chat.xml`)

- Full history grouped by day (`Today`, `Yesterday`, date).
- A live "now" card at the top while a session runs.
- Long-press menu: copy / delete. Header action: clear all (confirm dialog).
- Empty state with a start prompt.

**Settings sheet** (`sheet_settings.xml`)

- Home hub with a live search box and grouped rows (Assistant, Wake-up,
  Privacy, Agent & data, Web, Device, System). Each row shows an icon, a title
  and a live one-line summary; search also matches hidden keywords.
- One page per feature, including Mouse cursor (enabled, size, linger ripple),
  Plans & tasks (planning switch, actions per request, saved task rows with
  steps and confirmed delete/clear actions) and History & data (context count,
  saved message count, API-key state, task summary, clear chat/key).
- API key field with reveal toggle, clear-key action and a link to AI Studio;
  model, voice and language rows open single-choice dialogs.
- Edits are staged in a `draft` and committed only on Save; closing the sheet
  is Cancel. Safe free Wi-Fi keeps its own immediate switch.
- Version and docs link at the bottom.

**Animation**

`SheetAnimator` slides the panel and fades the scrim. The orb animates itself
via `postInvalidateOnAnimation`, so no external animation loop is needed.

---

## 10b. Safe free Wi-Fi flow

```
toggle on → permissions? (FINE/COARSE location; NEARBY_WIFI_DEVICES on 33+)
         → Location services on? Wi-Fi on?
         → worker: scanBlocking (startScan + scanResults, 4.5 s cap)
         → WifiRisk.parseResults + evaluate (dedupe SSID+BSSID, classify)
         → rows: SAFE / REJECTED with reasons & warnings
         → attemptConnect(top SAFE)
              API 29+: WifiNetworkSpecifier(SSID+BSSID) via requestNetwork
                       (system approval dialog; 45 s timeout)
              API 26-28: temporary WifiConfiguration addNetwork/enableNetwork
         → onAvailable → worker: validateNetwork
              reject captive portal cap, proxy, missing DNS/default route,
              .invalid DNS hijack, TLS/hostname failure, redirects, failed probes
         → pass: bind process to accepted network (API 29+), CONNECTED
           fail: release request, mark row REJECTED, try next SAFE candidate
         → Disconnect / switch off / finish: release callback, unbind, remove
           legacy profile, reset state
```

All state mutations happen on the main thread; scans, legacy wait loops and
live checks run on one daemon worker thread (`max-safe-wifi`). The Settings
card observes `UiState` through one listener while open; the persisted switch
is `Prefs.freeWifiOn()` (`safe_wifi_enabled`).

Honest limits: verdicts mean “passed pre-checks” or “no obvious risk found”,
never guaranteed safety. Heuristics can be imitated by an evil twin, and open
Wi-Fi is unencrypted at the link layer. Android requires Location services and
fine location permission for scan APIs even on Android 13+, throttles scans
(cached results are labelled), and on Android 10+ requires its own approval
dialog for the requested network; MAX never bypasses that consent.

## 10c. Wireless ADB and Dhizuku bridge

```
WirelessAdb (SharedPreferences aura_wireless_adb)
  adb_wifi_enabled (Settings.Global) ── read any app; write needs WRITE_SECURE_SETTINGS
  trusted list: "<bssid>|<base64 ssid>" per line
  keep_alive, timer (wall/mono/bootcount), off_obligation, endpoint cache

MaxGuardService check loop (20 s)
  guard off + wireless rule active → ongoing notification stays, no accessibility alert
  guard on + accessibility was on but now off → with WRITE_SECURE_SETTINGS, add MAX's
    component to ENABLED_ACCESSIBILITY_SERVICES (keep others), set ACCESSIBILITY_ENABLED=1,
    verify and log once per outage; without it, post the alert notification
  tick(): off_obligation → timer ⇄ keep_alive (mutually exclusive) → stop when idle
  WakeBootReceiver → WirelessAdb.onBoot() → tick() + ensureRunning()

WirelessAdbDiscovery
  cached endpoint handshake → /proc/net/tcp{,6} listeners → bounded 127.0.0.1 scan
  CNXN host:: greeting → accept STLS/CNXN with valid inverted magic

DhizukuBridge
  provider content://com.rosan.dhizuku.server.provider call("client", clientBinder)
    → reply binder "dhizuku_binder" → IDhizuku transactions 1,2,3,13(bind)
  permission request activity (foreground only) + listener Binder (15 s timeout)
  owner service connect → MaxOwnerService binder (ops 100 status, 101 grant)
    → DevicePolicyManager.setPermissionGrantState(admin, "com.aura.live", perm, GRANTED)
```

All Binder calls and socket scans run off the main thread in `MainActivity`'s
worker and `SessionHost`'s `adbRunner`; the Settings sheet uses its own
`privilegedExecutor`. Foreground/background dispatch share
`WirelessAdb.performAction` and `DhizukuBridge.performAction`; the permission
prompt itself is foreground-only and refuses honestly in the background.

Honest limits: the app cannot verify these paths against a live Dhizuku or
Android wireless-debugging daemon without a device. `WRITE_SECURE_SETTINGS`
must be granted once via adb; Dhizuku must be installed, active as Device
Owner/Profile Owner, and MAX must be approved in Dhizuku's prompt. Wi-Fi
identity can be hidden by Android, in which case keep-alive fails closed.

## 11. Lifecycle and permissions

- **Mic permission** is requested only when the user starts a session. If
  denied permanently, a dialog links to app settings.
- **API key missing/short** opens Settings focused on the key field instead of
  failing a connection.
- **Wi-Fi permissions** are requested only after the user turns on Safe free
  Wi-Fi; `MainActivity.onResume` re-syncs the manager with permissions,
  Location and Wi-Fi state, and a user-finish `onDestroy` shuts it down.
- **`onStop`** keeps a user-started live session alive behind the visible
  `microphone` foreground notification; Back, task removal, the End action, or
  an unrecoverable error ends it.
- **`onDestroy`** releases UI controllers; the application-scoped session host
  owns any active live session.
- **`onBackPressed`** closes an open sheet before exiting.
- **Screen stays on** only while a session is live.
- **Rotation** is disabled (`screenOrientation="portrait"`) and config changes
  are handled, so a call is never torn down by a layout change.

---

## 12. Extending it

| Goal | Start here |
|---|---|
| New Live model | `LiveConfig.models` |
| New voice | `VoiceCatalog.voices` (only documented prebuilt names) |
| New language | `LiveConfig.languages` |
| Change the persona | `Defaults.SYSTEM_PROMPT` or the Settings editor |
| New setting | `AppSettings`, `SettingsStore`, `sheet_settings.xml`, `SettingsSheetController` |
| New screen | A new `Activity` + controller; `AppGraph` already exposes shared services |
| New transcript action | `ChatSheetController.showMessageMenu` |
| Change reconnect policy | `LiveSessionController.scheduleReconnect`, `MAX_RECONNECT_ATTEMPTS` |
| Tune silence detection | `LiveProtocol.setupMessage` → `silenceDurationMs` |
| Add a schema column | `ChatDatabase.onUpgrade` + `Cursor.toMessage` |
| Re-theme | `values/colors.xml`, `styles.xml`, `OrbView.refreshPalette` |

See [`CUSTOMIZE.md`](CUSTOMIZE.md) for step-by-step recipes.

---

## 13. Known constraints

- Background live sessions are supported through `SessionHost` and the
  `MaxSessionService` microphone foreground notification; they end on Back,
  task removal, the notification End action, or an unrecoverable error.
- Safe free Wi-Fi is heuristic (scan pre-checks + live checks), not a
  guarantee; see section 10b.
- No offline mode: the Live API is required.
- Transcripts are unlimited in number but the UI loads the newest 800. Paginate
  `loadRecent` if that becomes a limitation.
- JVM tests cover task and mission tool execution/formatting, `MissionPolicy`
  time/budget/cue rules, `VisualGrid` crop math, `clientContent` protocol
  encoding, chat transcript bounding, prompt injection, cursor/operator
  parsing, guide safety and risky labels, and the ADB shell allowlist
  (**350 checks**). Key accessibility, guard recovery, guide, cursor and
  gesture paths were also checked on a vivo Android 16 phone; 1.10.0 device
  checks covered install, accessibility binding and the new Plans & tasks
  controls, while live mission runs and grid screenshots remain JVM-only. The
  state machine is deterministic and listener-based, so it is straightforward
  to unit-test with a fake `ChatRepository` and a fake socket.
