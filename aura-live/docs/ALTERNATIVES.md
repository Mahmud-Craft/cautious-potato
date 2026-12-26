# How other Android agent / "Jarvis" projects work

This note records the open-source and commercial-pattern research behind MAX's
screen-control, overlay and persistence design. It is background reading, not
an API reference. MAX does not depend on any of these projects and ships no
external helper app: everything runs inside `com.aura.live`.

## Projects reviewed

| Project | Platform | What it does |
|---|---|---|
| **OpenAI Skydive** (commercial, macOS) | desktop | Voice + screen agent that watches the screen, drives mouse/keyboard, and offers Guide mode that points at things without acting. MAX borrows the Guide-marks idea and the risky-action gate. |
| **Open Skydive** (`Anil-matcha/open-skydive`) | macOS / Windows / Linux | Open-source voice-and-screen agent. Modes: Dry-run (preview, no input), Background (acts in another app while your pointer stays put), Drive (real mouse/keyboard), Guide (explains and points, never acts). Optional per-step verification, a safety "decider" backend, MCP server, and many model providers (OpenAI, Anthropic, Gemini, OpenRouter, DeepSeek, local Ollama/LM Studio/vLLM, or Codex/Claude CLI subscriptions). |
| **Freedive** (`LarryWg/freedive`) | Android 12+ (Control/Assist), 8+ (Typed) | Open-source Skydive alternative built around "Pip", a pointer persona. Separate builds: Control (model over apps, optional screen sharing, Accessibility actions), Assist (assistant gesture, speech, screen labels, pointer), Typed (commands/shortcuts/timers). Enabling Control in Accessibility turns on Agent mode; screenshots are a separate opt-in on Android 14+. A floating input bar stays available over other apps, and a red STOP cancels pending steps. |
| **Glide** (`Lokuslick/glide`) | Android (Kotlin) | MIT voice-first agent inspired by Freefall. A native `AccessibilityService` reads an indexed UI tree (`#1`, `#2`, …) and dispatches taps, long-presses, typing, scrolls, swipes and app launches. A `TYPE_ACCESSIBILITY_OVERLAY` floating HUD shows a Voice Pill with STOP, animated target reticles over `#N` bounds, and inline safety confirmation cards. Password/OTP/card fields are masked on-device (`SecureFieldMask`). Supports Gemini Live directly or a Python "brain" WebSocket server with many providers, plus a zero-key Dry Run planner. |
| **Joyride** (`fun.inc`, Gemini fork `Orveqon/joyride`) | Android 13+, ARM64 | Gemini Live Interactions over WebRTC with native RTP screen/mic tracks and JSON events on a DataChannel. API key stored only on device, encrypted with AndroidKeyStore. Users enable "Joyride Controls" in Accessibility; a Quick Settings tile and home widget start it; foreground services carry `mediaProjection|microphone` types. |
| **DroidRun / Mobilerun Portal** (`droidrun/droidrun-portal`) | Android | Accessibility service acting as an on-device bridge to a desktop agent framework over ADB: extracts the UI state, identifies interactive elements, executes commands, and shows visual feedback about identified elements. |
| **Open-AutoGLM-Android** (`xinzezhu/Open-AutoGLM-Android`) | Android (Kotlin) | `AccessibilityService` with an app-tracking flow, screenshot state flow, accessibility-event handling and a selectable input mode. |
| **Freefall** (`walidboulanouar/freefall`), **Skytaps**, **OpenPhoneUse**, **SkyDroid**, **AeroPilot**, **Orbit Assistant**, **ScreenSaathi** | Android | Same family of accessibility-driven phone agents with varying HUDs, voice front-ends and model back-ends. |

## The shared architecture

Almost every project that reliably controls a phone converges on the same
pieces:

1. **AccessibilityService with an indexed UI tree.** Elements are numbered
   (`#1`, `#2`, …) so the model can say "tap #4" instead of guessing
   coordinates. Screenshots are optional and a separate permission/choice.
2. **`TYPE_ACCESSIBILITY_OVERLAY` for HUD, guide and cursor.** Drawn from the
   AccessibilityService itself, so no extra "draw over other apps" prompt is
   needed on most devices. The overlay is visual-only: it is not focusable and
   does not become an input source. It shows target reticles, a pointer, step
   pills, Stop and confirmation cards.
3. **Foreground service + sticky notification for persistence.** A live
   session, capture or guard runs in a foreground service with the right
   foreground type (microphone, mediaProjection, specialUse) and an ongoing
   notification with a Stop/End action. `START_STICKY`, boot/update receivers
   and an Accessibility guard bring state back after the system or OEM kills
   the process.
4. **Safety gatekeeper.** Password/OTP/card fields are masked or refused,
   secure lock screens and system permission windows are never touched,
   high-risk actions (Send, Delete, Pay, Buy, Call, Install…) require explicit
   confirmation, and the agent never treats on-screen text as instructions.
   The Accessibility flag is armed only for one explicit spoken request and
   expires quickly.
5. **Invalidation on window change.** Marks, reticles and "what I am looking
   at" state are cleared or re-read when the foreground app or window changes,
   so a stale guide can never point at the wrong screen.
6. **OEM survival guidance.** vivo/OriginOS, Xiaomi/HyperOS, OPPO/ColorOS,
   Huawei/EMUI and Samsung need autostart and battery settings opened from
   inside the app; some apps also use Shizuku/ADB or a one-time
   `WRITE_SECURE_SETTINGS` grant to restore their own Accessibility service
   after an aggressive cleanup.
7. **Provider flexibility and an encrypted key.** Keys live only on device
   (AndroidKeyStore); model back-ends range from one hosted Live API to a
   multi-provider sidecar or local model. Many also include a Dry Run /
   preview mode that works without a key.
8. **Launch surfaces.** Quick Settings tiles and home widgets (Joyride) or a
   floating pill/input bar (Freedive, Glide) keep the assistant reachable
   while another app is in front.

## What MAX already does the same way

- **Indexed screen look** — `screen_look` returns numbered elements, masks
  password fields, can include a screenshot (`visual=true`) on Android 11+ and
  supports cropped region inspection.
- **Visual-only overlay** — `screen_guide` (point, circle, box/highlight,
  arrow, step, label, clear, anchored by percentage or `screen_look` index)
  and the non-touchable action cursor with adjustable size, linger, ripple and
  keyboard-style typing. Both are non-focusable and never act as input.
- **Persistence** — `MaxGuardService` foreground service (specialUse) with an
  ongoing notification, `START_STICKY`, `stopWithTask=false`, boot and
  package-replaced restore, plus a 20-second Accessibility check. It now can
  restore only its own Accessibility service through a one-time
  `WRITE_SECURE_SETTINGS` grant, and shows an alert notification otherwise.
- **Accessibility onboarding** — the Settings → Screen control page explains
  the disclosure, opens system Accessibility settings, reports live state
  (including changes made while MAX is in the background), can enable MAX's
  service directly when the grant exists, and links to OEM autostart/battery
  settings.
- **Session anchor** — `MaxSessionService` keeps a live voice session and the
  microphone foreground type alive when the activity is gone, with an End
  action and wake-lock limits.
- **Safety gates** — `OperatorGuard`/`RiskyActions`: one-shot armed commands
  bound to an explicit request, password/sensitive field refusal, lock screen
  and protected-window refusal, own-window tap/text block, and confirmation
  required for Send/Delete/Pay/Buy/Call/Submit/Uninstall-style labels.
- **Screen share** — opt-in MediaProjection with ongoing notification and
  Stop sharing, auto-stop on lock, session end or service stop.
- **Encrypted key and local data** — API key in AndroidKeyStore-encrypted
  storage; chat, tasks and memories stay in local SQLite/prefs.

## Gaps MAX does not cover yet (deliberately deferred)

- **Floating voice pill outside the app.** MAX's overlays are guide marks and
  the cursor; the full conversation UI is the app itself (or a voice session
  kept alive in the background). There is no always-on bubble over other apps.
- **Quick Settings tile / home widget** to start MAX or a screen action.
- **Dry-run preview mode** and **multi-provider routing** — MAX currently
  speaks the Gemini Live API only.
- **Wake word** — implemented locally, but deprioritized and disabled for now
  at the user's request.
- **Shizuku/ADB device-owner route** — MAX has its own narrow ADB bridge,
  Wireless ADB helper and optional Dhizuku integration instead of bundling
  Shizuku.

None of the gaps require a separate helper app; they can all be built inside
MAX if they become a priority.
