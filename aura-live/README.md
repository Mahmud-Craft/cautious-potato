# AURA

**A real-time voice companion built on Gemini 3.8 Live.**

AURA is a single-screen Android app: a living orb in the middle, one button to
start or stop, and a conversation that appears as you speak. It streams your
microphone to Gemini Live, plays the model's voice back with low latency, and
saves a transcript of both sides on the device.

```
        ╭──────────────────────────────╮
        │  AURA                        │
        │  GEMINI 3.8 LIVE             │
        │                              │
        │            ◉                 │   ← animated orb reacts to
        │         (  orb  )            │     voice and session state
        │            ◉                 │
        │                              │
        │      Listening · 00:42       │
        │                              │
        │   You: …   AURA: …           │   ← live transcript card
        │                              │
        │        [  ⏹  End  ]          │
        │   Chat      Voice    Settings│
        ╰──────────────────────────────╯
```

---

## What it does

| | |
|---|---|
| **Live voice** | Bidirectional audio over the Gemini Live WebSocket API. 16 kHz PCM in, 24 kHz PCM out. |
| **Barge-in** | Speaking over AURA stops playback immediately and returns to listening. |
| **Live transcript** | Input and output audio transcription stream into a live card, then are saved as chat messages when the turn completes. |
| **Persistent history** | Every completed turn is stored in SQLite. Chat history survives restarts and is grouped by day. |
| **Settings** | A home hub with a dedicated page for identity, behaviour, interface, wake-up, wake word, API key, memory vault, browser, screen control, Android environment, safe free Wi-Fi, ADB, Wireless ADB, Device Owner, diagnostics and about. |
| **Safe free Wi-Fi** | Off-by-default master switch that scans nearby open networks, rejects risky candidates with concrete reasons, asks Android to approve a connection, and keeps it only after captive-portal, proxy, DNS and HTTPS/TLS live checks. Never claims guaranteed safety. |
| **Live screen sharing** | Off until you tap Share screen during a live session and approve Android's MediaProjection dialog. Shows an ongoing notification with Stop sharing, sends about one frame per second (720 px JPEG) to Gemini, and stops on lock, session end, or Stop. Screen frames are untrusted and never saved. |
| **Explicit-request tool guard** | MAX only runs a tool for a spoken request it just heard. `open_app` launches at most one app per request, duplicate tool-call IDs are ignored, each request has a configurable action limit (default 30, set in Settings → Plans & tasks), and a launch throttle blocks rapid repeated app switches. Settings → Screen control has a separate **Allow direct app opening** switch (on by default); `open_app` reports success only after the named app is observed in the foreground, otherwise it says the launch is unconfirmed. |
| **Persistent planning & tasks** | For larger requests MAX can create a local multi-step plan with `plan_task`, advance each step with `update_task_step` as real results confirm it, pause/resume/edit with `update_task`, and read saved plans with `task_status`. Plans are stored in a local SQLite database on the phone, survive sessions and reconnects, appear in Settings → Plans & tasks (with delete/clear controls), and open tasks are injected into the live prompt as labelled old reference data. Task tools only track state; every real phone action still passes the normal spoken-request and safety gates. |
| **Autonomous missions (1.10.0)** | For long jobs such as "book this and finish the whole thing", `start_mission` creates and arms a saved task as a time-boxed mission (5–60 minutes, default 30 from Settings; action budget = 10 tool calls per minute, capped at 600). While it is active, MAX's tool gate extends the user's one spoken request to that mission's saved steps, and an internal `[MISSION PILOT]` cue keeps it working through the plan. `mission_status` reports remaining time, actions and step progress; `stop_mission` pauses it. Only one mission can be active; expiry or budget exhaustion pauses the task and sends one stop notice, and a risk confirmation wait pauses pilot nudges until the user speaks again. Safety gates — risky-action confirmation, password fields, lock screen, protected/system windows — are unchanged, and pilot cues are explicitly never user speech or consent. |
| **Agent loop & visual grid** | The live prompt teaches a plan → execute → verify → adapt loop: observe with `screen_look`, act once, read the returned "Screen after action" or look again, then adapt. For custom-drawn, canvas, game or visual-only screens, `screen_look grid=true` (with `visual=true`) overlays a labeled 10% coordinate grid on the attached screenshot: cyan lines at every 10%, red lines at 50%, labels in full-screen x/y percentages even when the snapshot is cropped. `coords=true` covers accessible elements; a visual grid plus x,y gestures covers screens with no readable elements, and the prompt requires verifying each visual action before repeating or claiming success. |
| **Searchable, grouped Settings** | The Settings hub is grouped into Assistant, Wake-up, Privacy, Agent & data, Web, Device and System, with a live search box that filters rows by title, summary and keywords. Every page has a one-line summary in the hub, and new Cursor, Plans & tasks and History & data pages expose size/linger/ripple, planning/action limit/task list and chat context/count/key management. |
| **Wireless ADB helper** | Independent keep-alive/control for Android's Wireless debugging: switch on/off, automatic keep-alive only on trusted encrypted non-captive Wi-Fi, a timer (up to 24 h) that turns it off even after a reboot, and passive loopback endpoint discovery. No pairing, no key writing, no shell. |
| **Device Owner / Dhizuku** | Optional, narrow integration with an already-active Dhizuku Device Owner or Profile Owner: shows status, opens Dhizuku's own permission prompt, and grants only MAX's five allowlisted runtime permissions to `com.aura.live`. No shell, no other apps, no policy changes. |
| **Action cursor & keyboard-style typing** | MAX fully controls a non-touchable mouse-like cursor overlay: `screen_cursor` can show and pin it visible at chosen percentage positions, hide it, move it, enable it, disable it or report status. Size (60–140%), linger time (600–4000 ms) and tap ripple are adjustable in Settings → Mouse cursor; saving applies live, and rotation/resize re-anchors the cursor. The overlay and the touch gestures share one real display-size source, and the arrow tip is drawn at the actual touch point so the pointer matches what Android receives. A pinned cursor stays visible across actions, hides on screen-off/lock and returns after unlock or service reconnect, while staying non-focusable, non-clickable and visual only. `screen_write` waits for and types one character at a time through the Android 13+ accessibility keyboard connection, revalidating the focused field for every character, and falls back honestly to one verified whole-text edit when the connection stays unavailable; `screen_key` also accepts `space` and single printable characters. |
| **Guide marks & region inspection** | `screen_guide` draws visual-only point, circle, box/highlight, arrow, step, label and clear marks over the current screen, anchored by percentage coordinates or a `screen_look` element index. Marks are kept only while the same app window is in front, clear on screen-off/lock/interruption/service stop, and are never focusable, touchable, clickable or an input source. `screen_look visual=true` accepts `region_x`, `region_y`, `region_width` and `region_height` percentages to attach a cropped snapshot for a closer look at a small area. |
| **Accessibility recovery & in-app enable** | Settings → Screen control shows live MAX Accessibility state, opens a clear disclosure and, when the one-time `WRITE_SECURE_SETTINGS` grant is present, can turn on only MAX's own service directly ("Turn on Accessibility") without leaving the app. The foreground guard (on by default) checks every 20 seconds and restores only MAX's own service if Android or an OEM cleanup turns it off after it was previously on, preserving every other enabled service; without the grant it posts an alert that opens system Accessibility settings. The card also reports auto-recovery readiness, opens OEM autostart/battery settings, and refreshes when Accessibility changes in the background. |
| **Risky-action confirmation** | Adapted from Open Skydive's safety gate: `screen_tap`, `screen_long_press`, `screen_double_tap`, `tap`, `long_press` and `press_text` check the visible target label. A high-risk label such as Send, Delete, Pay, Buy, Submit, Call, Log out or Uninstall returns `CONFIRMATION REQUIRED` without acting. MAX must ask the user; only after a new spoken reply may it retry with `confirm=true`. A self-confirmation without a new user request is refused. |
| **Grounded taps & completion checks** | `screen_tap` and `screen_long_press` try a real accessibility gesture with a non-zero tap path first, using node click or long-click only as a fallback when gesture dispatch cannot start. Both accept a numbered element, a visible label, or explicit `x`/`y` percentages (never mixed). Every action returns a fresh screen labeled "Screen after action — verify before claiming done"; if recapture fails it says UNVERIFIED, and the system prompt forbids claiming a task is finished without confirming the result. |
| **Reconnects** | Automatic reconnect with session resumption and context-window compression for longer conversations. |
| **English UI** | English-only interface resources; the assistant can still reply in Bengali, Hindi, or another language when you speak it. |
| **Private by default** | The API key is encrypted with an Android Keystore key; transcripts stay in local storage; no analytics or third-party SDKs. |

**Default model:** `gemini-3.8-live` · **Default voice:** Zephyr · **Min Android:** 8.0 (API 26) · **Target:** Android 14 (API 34)

---

## Install

The signed release APK is at:

```
dist/MaxLive-1.10.0.apk
```

Install it on a phone (Android 8.0 or newer, with a microphone):

```bash
adb install -r dist/MaxLive-1.10.0.apk
```

Or copy the APK to the device and open it, allowing installs from that source
if prompted. The APK is signed with APK Signature Scheme v2 and v3, so it
installs normally on modern Android.

> The app is **portrait only**. Microphone permission is required for voice
> sessions and the optional wake word. Contacts are requested only for the
> WhatsApp tool. Nearby Wi-Fi / precise Location permissions are requested only
> after you turn on Settings → Safe free Wi-Fi.
>
> **Optional advanced setup.** Changing Android's Wireless debugging switch
> needs a one-time grant that Android cannot show as a normal dialog:
> `adb shell pm grant com.aura.live android.permission.WRITE_SECURE_SETTINGS`.
> Without it the Wireless ADB page still shows status but every switch change
> fails honestly. The same one-time grant also lets the Accessibility card in
> Settings → Screen control enable MAX's own Accessibility service directly
> after its disclosure, and lets the guard re-enable only that service if it
> was previously on and Android or the phone maker turns it off (every other
> enabled service is preserved). Without the grant the guard posts a
> notification that opens Android Accessibility settings, and it never
> changes Accessibility while the guard switch is off.
> The Device Owner page only works when Dhizuku is installed
> and active as Device Owner/Profile Owner and you approve MAX in Dhizuku's own
> prompt. Neither feature is needed for normal MAX use.

### First run

1. Open **Settings** (bottom-right).
2. Paste a Gemini API key from
   [Google AI Studio](https://aistudio.google.com/app/apikey).
3. Optionally choose a model, voice, spoken language, and system prompt.
4. Tap **Save changes**, then **Start** and talk.

The key is stored encrypted. It is only sent to
`generativelanguage.googleapis.com` as part of the WebSocket URL, exactly as the
Gemini Live API requires.

---

## How to use it

- **Start** opens the microphone and the Live session. The orb moves from idle
  to connecting, listening, hearing, thinking, and speaking.
- **Talk naturally.** MAX detects when you finish (about 650 ms of silence) and
  answers. While MAX is speaking it gates the microphone to silence so it never
  hears and interrupts itself. Wait for its reply to finish (or tap End to stop
  the session); MAX resumes listening as soon as the speaker is quiet.
- **End** closes the session and keeps the transcript.
- **Chat** opens the full history, including a live "now" card while a session
  is running. Long-press a message to copy or delete it; use **Clear** to erase
  all saved transcripts.
- **Voice** jumps straight to the voice picker.
- **Settings** opens a searchable hub where every feature has its own detailed
  page; Save applies changes from every page at once. **Safe free Wi-Fi** has
  its own switch and saves immediately.
- **Plans & tasks** lets MAX break a larger spoken request into persistent
  steps, track honest progress, and continue the same plan after a reconnect or
  app restart. You can review, delete or clear saved tasks in Settings → Plans
  & tasks, and turn persistent planning off there (reading saved tasks still
  works). **History & data** controls how many recent messages are included as
  old context at session start and lets you clear chat history or the saved API
  key.
- **Mouse cursor** settings control the visual pointer's size, linger, ripple
  and on/off state. It remains visual-only and never becomes an input source.
- **Safe free Wi-Fi** (off by default): turn it on, allow Nearby Wi-Fi and
  precise Location, and keep Location and Wi-Fi on. MAX scans nearby open
  networks, rejects risky candidates with reasons (WEP, hidden/malformed names,
  ad-hoc, spoofed/vendor mismatch evil-twin signals, weak signal, lure-name
  combinations), asks Android for approval to connect to the best remaining one
  (the system dialog appears on Android 10+), then rejects captive portals,
  forced proxies, DNS hijacks and TLS/hostname failures. Results say “passed
  pre-checks” or “no obvious risk found”, never “guaranteed safe”; open Wi-Fi is
  still unencrypted at the link layer.

A live session started on screen is user-intended work and keeps running behind
MAX's visible foreground notification when you press Home or turn the screen
off; Back, task removal, the End notification action, or an unrecoverable error
ends it. Safe free Wi-Fi runs only while the feature is switched on and is
released on Disconnect or when you finish the app.

---

## Build from source

This project deliberately avoids Gradle and AndroidX. It builds with the
Android SDK command-line tools and Kotlin directly, which keeps the artifact
small and the build transparent.

### Requirements

- JDK 17+ (`javac`, `keytool`)
- Kotlin compiler 2.x at `/opt/kotlinc/bin/kotlinc`
- Android SDK platform `android-34` at `/root/sdk/android-34/android.jar`
- Debian `aapt2`, `zipalign`, `apksigner`
  (`/usr/lib/android-sdk/build-tools/debian/`)
- D8 from build-tools 30.0.2
  (`/root/android-sdk/build-tools/30.0.2/lib/d8.jar`)
- The two jars already vendored in `libs/`

Then:

```bash
cd aura-live
./build.sh             # release build, signed with the project keystore
./build.sh --debug     # same pipeline, debug key
```

Output: `dist/MaxLive-<versionName>.apk` (also copied to `MAX.apk`).

The script is reproducible: resources → R.java → Kotlin → D8 → zip → zipalign →
apksigner. It does not touch the network, and the dex timestamp is pinned, so
two consecutive builds produce byte-identical APKs.

### Overriding tool paths

Every tool path can be overridden with an environment variable:

```bash
ANDROID_JAR=/path/to/android.jar \
AAPT2=/path/to/aapt2 \
KOTLINC=/path/to/kotlinc \
D8_JAR=/path/to/d8.jar \
./build.sh
```

Other variables: `ZIPALIGN`, `APKSIGNER`, `KOTLIN_STDLIB`, `AURA_KEYSTORE`,
`AURA_KEY_ALIAS`, `AURA_KEYSTORE_PASS`, `AURA_KEY_PASS`.

### Versioning

Version code and name live at the top of `build.sh`:

```bash
VERSION_CODE=1
VERSION_NAME="1.0.0"
```

Bump both for every release. Android will not install an update with the same
version code over an existing install unless `-r` is used during development.

---

## Project layout

```
aura-live/
├── build.sh                     one-command reproducible build
├── README.md
├── docs/
│   ├── ARCHITECTURE.md          layers, state machine, threading, persistence
│   ├── GEMINI_LIVE_API.md       exact protocol used, with JSON examples
│   ├── ANDROID_OPERATOR.md      screen-control, guard and safety design
│   ├── ALTERNATIVES.md          how other open-source phone agents work
│   └── CUSTOMIZE.md             rename, re-theme, extend, release-sign
├── libs/
│   ├── okhttp-4.12.0.jar
│   └── okio-jvm-3.6.0.jar
├── keystore/
│   └── aura-release.jks         development signing key (see below)
├── dist/
│   └── MaxLive-1.10.0.apk      signed, installable release
└── app/src/main/
    ├── AndroidManifest.xml
    ├── assets/fonts/Manrope.ttf
    ├── res/
    │   ├── layout/              activity_main, sheet_chat, sheet_settings
    │   ├── drawable/            ~27 shapes + 20 vector icons
    │   ├── values/              colors, dimens, strings, styles
    │   ├── values-bn/           Bengali strings
    │   └── mipmap-anydpi-v26/   adaptive launcher icon
    └── kotlin/com/aura/live/
        ├── AuraApp.kt           application + small dependency graph
        ├── MainActivity.kt      composition and lifecycle
        ├── core/SettingsStore.kt    settings + Keystore-encrypted key
        ├── data/                ChatMessage, SQLite helper, repository
        ├── live/                protocol, socket, audio, session state machine
        └── ui/                  orb renderer, sheets, small UI helpers
```

See [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) for the full map and the
reasoning behind it.

---

## Signing

`keystore/aura-release.jks` is a **development** key committed with the project
so the checked-in APK is reproducible. Credentials:

| Field | Value |
|---|---|
| Keystore | `keystore/aura-release.jks` |
| Alias | `aura` |
| Store password | `aura-live-release` |
| Key password | `aura-live-release` |
| Key | RSA 4096, valid 10,000 days |

For a real distribution, generate your own key, keep it out of version control,
and sign with environment variables:

```bash
keytool -genkeypair -v -keystore ~/aura-upload.jks -alias aura \
  -keyalg RSA -keysize 4096 -validity 10000

AURA_KEYSTORE="$HOME/aura-upload.jks" \
AURA_KEYSTORE_PASS='…' AURA_KEY_PASS='…' ./build.sh
```

Use the **same** signing key for every update of an installed app. Android
rejects updates signed with a different key, so back the key up before
publishing. The release certificate fingerprint for this build is:

```
SHA-256  C4:38:F9:66:C2:2A:40:A2:E0:2D:CA:33:AF:B2:11:76:
         B9:E4:36:AE:D6:FF:7D:D1:58:98:68:C6:D2:F1:DC:BE
```

The keystore is intentionally *not* suitable for Play Store distribution. See
[`docs/CUSTOMIZE.md`](docs/CUSTOMIZE.md#release-signing) for the replacement
steps.

---

## Artifact

```
File        dist/MaxLive-1.10.0.apk
Size        5,248,533 bytes
Package     com.aura.live
Version     1.10.0 (versionCode 55)
minSdk      26        targetSdk 34
SHA-256     5b6c2d0e6b74de7e68e26794d15a8eccc0b47dfa9d5cf58909c1c4f91a61747e
```

Contents include `classes.dex` stored uncompressed (required for startup
performance), `resources.arsc`, and `assets/fonts/Manrope.ttf`.

Verify a build at any time:

```bash
apksigner verify --verbose dist/MaxLive-1.10.0.apk
aapt2 dump badging dist/MaxLive-1.10.0.apk | head
sha256sum dist/MaxLive-1.10.0.apk
```

---

## Status and honest limitations

- **Built, tested and verified on a real phone.** The APK compiles, signs
  (v2 + v3), aligns, and its manifest, resources, dex, and font were inspected.
  The Guide, risk-gate and region-crop additions borrow the ideas of Open
  Skydive (`Anil-matcha/open-skydive`); the comparison with other phone-agent
  projects is in [`docs/ALTERNATIVES.md`](docs/ALTERNATIVES.md). JVM tests cover
  the task and mission tools/formatting, mission policy (time windows, budget,
  pilot cues), visual-grid math, `clientContent` protocol encoding, bounded
  chat transcript and prompt injection, cursor/operator argument parsing, guide
  safety, risky-label rules and the ADB shell allowlist (**350 checks passing**).
- **On-device verification (vivo V2352GA, Android 16).** The 1.9.x
  accessibility changes and screen tools were exercised over ADB on a real
  phone: direct in-app "Turn on Accessibility" after the disclosure, the live
  Settings state change when Accessibility is turned off in the background, the
  guard restoring only MAX's service on its next 20-second tick, indexed
  `screen_look` on system Settings, anchored guide marks, pinned cursor
  show/move/hide, tap by index, keyboard-style typing with backspace deletion,
  scroll and swipe, and restoring cursor settings. For 1.10.0 the signed APK was
  installed over 1.9.1 on the same phone (versionCode 55), the accessibility
  service stayed bound, and Settings → search "mission" → Plans & tasks was
  checked: the Autonomous missions card, Long-running missions switch and
  Default mission time slider render and are staged with the rest of Settings.
  Live Gemini mission runs, the pilot cue loop and the annotated grid screenshot
  were **not** exercised end-to-end on the phone (no live API session was
  started during that check); they are covered by JVM tests and compilation
  only. Other features still depend on device/OEM conditions: voice session
  quality, screen sharing, safe free Wi-Fi, Wireless ADB keep-alive/discovery,
  OEM autostart screens, the Dhizuku owner flow, and Android 12-and-older
  typing fallbacks should be re-checked on each target phone. Safe free Wi-Fi
  checks are best-effort heuristics, not a safety guarantee, and open Wi-Fi
  remains unencrypted at the link layer.
- **ADB shell limits.** `adb_shell` uses a strict allowlist: only
  `getprop <property>` with a property name made of letters, digits, dot,
  underscore or hyphen is accepted (for example `getprop ro.product.model`).
  Shell metacharacters (`;`, `&`, `|`, `$`, backtick, `>`, `<`, parentheses,
  newlines) and every other command are refused before anything reaches the
  adb server, and each rejection is logged with its reason. Device listing,
  connect and disconnect use fixed adb host commands rather than shell.
- **Wireless ADB limits.** The switch write needs the one-time
  `WRITE_SECURE_SETTINGS` grant through adb. Keep-alive and the timer are
  mutually exclusive, trusted Wi-Fi is keyed per SSID+BSSID, and Android can
  hide Wi-Fi identity (in which case keep-alive fails closed and turns the
  switch off). Keep-alive needs Android 12+ for a reliable Wi-Fi security type
  and fails closed on older versions. Endpoint discovery only probes loopback
  ports and never pairs or authorizes a computer. KeepADB-style self-pairing, SPAKE2, fixed-port key
  pairing, webhook sync, automation broadcasts and widgets/QSTiles are not
  included.
- **Dhizuku limits.** The Device Owner page requires Dhizuku to be installed,
  active as Device Owner/Profile Owner, and MAX to be approved in Dhizuku's own
  permission prompt. Only `POST_NOTIFICATIONS`, `RECORD_AUDIO`,
  `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` and `READ_CONTACTS` can be
  granted, and only to `com.aura.live`. MAX does not use Dhizuku for shell
  commands, other apps, lock task mode, users, or ownership changes. Dhizuku is
  a separate third-party app and is not affiliated with MAX.
- **Live API behavior can change.** The protocol is centralized in
  `LiveProtocol.kt`, so field changes are one-file fixes. Model availability
  depends on your Google AI Studio account.
- **Audio only.** Gemini 3.8 Live returns audio; this app does not render video
  or images. Text transcription is used for the transcript, not as a chat model.
- **Background sessions.** A live session continues behind a visible
  microphone foreground notification (with an End action) until the user ends
  it or an unrecoverable error occurs.
- **Screen sharing is user-started and visible.** MAX opens Android's own
  MediaProjection consent dialog only from the in-app Share screen pill while a
  session is live, keeps a separate ongoing notification with Stop sharing,
  sends at most about one JPEG frame per second as Live `realtimeInput.video`,
  and stops on lock, projection revocation, task removal, session end, or Stop.
  It never starts from a tool call or restarts on its own. Capture is rendered
  at the display size and scaled in-app to 720 px wide; frames are not saved.

---

## Docs

- [Architecture](docs/ARCHITECTURE.md) — layers, state machine, threads, data.
- [Gemini Live API](docs/GEMINI_LIVE_API.md) — the exact wire protocol and events.
- [Customize](docs/CUSTOMIZE.md) — rename, re-theme, extend, and release-sign.

## License

No license file is included yet. The vendored OkHttp and Okio jars retain their
own Apache 2.0 licenses; the Manrope font is licensed under the SIL Open Font
License. Add a project license before distributing.

The Wireless ADB helper and Dhizuku bridge are independent implementations.
No source code or images from KeepADB (AGPL-3.0) or Dhizuku (GPL-3.0) are
included; the MIT-licensed Dhizuku-API documentation was used only to verify
the raw Binder wire layout. Dhizuku itself is an optional external app that the
user installs separately.
