# Gemini Live API — the exact protocol AURA speaks

This document is the reference for what AURA puts on the wire and what it
expects back. The implementation lives in one file:
[`LiveProtocol.kt`](../app/src/main/kotlin/com/aura/live/live/LiveProtocol.kt).
If Google changes a field, this document and that file change together.

Verified against the Gemini Live documentation at build time (December 2026).
Always re-check the official docs when updating the model or protocol:

- Overview — <https://ai.google.dev/gemini-api/docs/live>
- WebSocket reference — <https://ai.google.dev/gemini-api/docs/live-session>
- Models — <https://ai.google.dev/gemini-api/docs/models>
- Voices — <https://ai.google.dev/gemini-api/docs/speech-generation>

---

## 1. Endpoint and authentication

```
wss://generativelanguage.googleapis.com/ws/
    google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent
    ?key=YOUR_API_KEY
```

- Transport: secure WebSocket (`wss`), one socket per session.
- Auth: Gemini API key as the `key` query parameter. This is the only supported
  auth for this endpoint.
- Payloads: JSON text frames. Audio is base64 inside JSON, not raw binary
  frames.
- The key comes from Google AI Studio: <https://aistudio.google.com/app/apikey>.

AURA assembles the URL in `GeminiLiveClient.connect()`. It never logs the URL.

> **Security note.** Because the key is in the URL, it can appear in proxy or
> crash logs on a compromised device. AURA keeps the key encrypted at rest and
> disables backups, but a root compromise is out of scope for any client. For a
> production product, proxy the socket through your own backend so the key never
> reaches the phone.

---

## 2. Session sequence

```
CLIENT                                          SERVER
  │                                                │
  │──── WebSocket open ───────────────────────────►│
  │──── {"setup": {...}} ─────────────────────────►│   exactly one setup frame
  │◄─────────────────────── {"setupComplete": {}} │
  │                                                │
  │──── realtimeInput.audio (PCM16 16 kHz) ───────►│   continuous
  │◄──── serverContent.modelTurn inlineData (24 kHz)
  │◄──── serverContent.inputTranscription ─────────│   user words
  │◄──── serverContent.outputTranscription ────────│   model words
  │◄──── serverContent.interrupted ────────────────│   barge-in
  │◄──── serverContent.turnComplete ───────────────│
  │                                                │
  │──── more audio … ─────────────────────────────►│
  │                                                │
  │◄──── sessionResumptionUpdate (handle) ─────────│   periodically
  │◄──── goAway (timeLeft) ────────────────────────│   before server close
  │                                                │
  │──── close ────────────────────────────────────►│
```

The setup frame must be the first client message. Sending audio before
`setupComplete` is rejected.

---

## 3. Setup frame

This is the exact object AURA builds (`LiveProtocol.setupMessage`), shown with
representative values:

```json
{
  "setup": {
    "model": "models/gemini-3.8-live",
    "generationConfig": {
      "responseModalities": ["AUDIO"],
      "speechConfig": {
        "voiceConfig": {
          "prebuiltVoiceConfig": { "voiceName": "Zephyr" }
        },
        "languageCode": "en-US"
      }
    },
    "systemInstruction": {
      "parts": [{ "text": "You are AURA, a warm, brilliant voice companion…" }]
    },
    "inputAudioTranscription": {},
    "outputAudioTranscription": {},
    "realtimeInputConfig": {
      "automaticActivityDetection": {
        "disabled": false,
        "prefixPaddingMs": 20,
        "silenceDurationMs": 650
      },
      "activityHandling": "NO_INTERRUPTION"
    },
    "sessionResumption": {},
    "contextWindowCompression": {
      "slidingWindow": {}
    }
  }
}
```

### Field notes

| Field | Why AURA sets it |
|---|---|
| `model` | `models/<id>`, not a bare id. Default `gemini-3.8-live`. |
| `responseModalities` | `["AUDIO"]` only. Gemini 3.8 Live is an audio model; asking for text is not the native-audio path. |
| `speechConfig.voiceConfig.prebuiltVoiceConfig.voiceName` | One of the 30 documented prebuilt voices. Zephyr by default. |
| `speechConfig.languageCode` | Optional. Omitted entirely when the user chooses "Auto-detect", so the model infers language from speech. |
| `systemInstruction` | The editable persona. Empty input is replaced with the default. |
| `inputAudioTranscription` / `outputAudioTranscription` | Empty objects enable transcription. This is what feeds the transcript UI. |
| `automaticActivityDetection.silenceDurationMs` | 650 ms of silence ends the user's turn. Lower = snappier but easier to cut off; higher = more patient. |
| `prefixPaddingMs` | 20 ms of audio retained before speech onset, so the first syllable is not clipped. |
| `activityHandling` | `NO_INTERRUPTION`: server VAD never cuts off the model on stray noise or echo. MAX's local echo guard makes the microphone half-duplex, so barge-in while MAX speaks is intentionally off. |
| `sessionResumption` | Empty on first connect; `{"handle": "…"}` on reconnect. |
| `contextWindowCompression.slidingWindow` | Lets long conversations continue past the default audio context. |

### What AURA deliberately omits

- **`thinkingLevel` / thinking config** — not valid/needed for this Live audio
  model. Adding it can make setup fail or is silently ignored depending on the
  model. Do not add it to the default path.
- **`responseModalities: ["TEXT"]`** — would trade away native audio.
- **Proactive audio config** — on Gemini 3.8 Live, proactive audio is always on;
  there is no toggle to send.
- **`mediaResolution`, camera video** — this is a voice app. Visual input is
  limited to two user-controlled paths: a single JPEG attached to the live
  session for an explicit `screen_look(visual=true)` request on Android 11+,
  and optional screen sharing that the user starts from MAX with Android's
  MediaProjection consent dialog. Both use `realtimeInput.video` with
  `mimeType: "image/jpeg"`, and no frame is ever saved by MAX.
- **`responseModalities` other than AUDIO** — the session stays audio-only;
  visual input does not change the audio response path.

---

## 4. Audio and screen input

Each microphone chunk is one JSON frame. Each screen frame uses the same
`realtimeInput.video` shape:

```json
{
  "realtimeInput": {
    "video": {
      "data": "<base64 JPEG, max 720 px wide, quality 68 for sharing>",
      "mimeType": "image/jpeg"
    }
  }
}
```

Two explicit paths produce this frame:

- **One-shot visual snapshot** — `screen_look(visual=true)` on Android 11+
  captures one screenshot (max 720 px wide, quality 72) and sends it before
  the tool response. It is a single snapshot, not a stream.
- **User-started screen sharing** — when the user taps Share screen in MAX
  during a live session and approves Android's MediaProjection dialog, a
  foreground service captures the display, scales it to 720 px wide, and sends
  JPEG frames at most about once per second (1 FPS, matching Google's
  recommendation for discrete Live video frames). The newest frame is repeated
  while the screen is static so Gemini keeps seeing the current state, and is
  resent after a reconnect once setup completes. Sharing stops on lock, session
  end, task removal, notification Stop, or Android's Stop sharing control, and
  never restarts on its own. Frames are kept in memory only while sharing.

If sending a visual snapshot fails, the tool result appended to the model says
the snapshot could not be attached.

Microphone frame:

```json
{
  "realtimeInput": {
    "audio": {
      "data": "<base64 PCM16 little-endian mono>",
      "mimeType": "audio/pcm;rate=16000"
    }
  }
}
```

| Property | Value |
|---|---|
| Encoding | 16-bit signed PCM, little-endian |
| Channels | Mono |
| Sample rate | 16,000 Hz |
| Chunk size | ~100 ms (from `AudioRecord`), no hard requirement |
| Container | None — raw samples, base64 in JSON |

MAX uses `MediaRecorder.AudioSource.VOICE_COMMUNICATION` first (echo
cancellation) and falls back to `MIC`. The AudioRecord buffer is at least
6,400 bytes so the recorder never underruns; the capture loop reads 3,200-byte
(100 ms) chunks.

Every captured frame is checked against `AudioOutput.isAudible()`. While MAX is
queued, writing, or still playing from the speaker (plus a 280 ms room tail),
the app sends zeroed PCM instead of the microphone. The Live API generates audio
faster than real time, so gating on socket arrival time or an RMS threshold let
speaker output leak back and made MAX interrupt itself; playback-head gating
closes that path completely. Voice barge-in while MAX speaks is therefore off;
tap End to stop the session.

The model performs its own voice activity detection. MAX does **not** send
`activityStart` / `activityEnd` because automatic activity detection is enabled.

---

## 5. Audio output

Server audio arrives inside `serverContent`:

```json
{
  "serverContent": {
    "modelTurn": {
      "parts": [
        {
          "inlineData": {
            "mimeType": "audio/pcm;rate=24000",
            "data": "<base64 PCM16 little-endian mono>"
          }
        }
      ]
    }
  }
}
```

| Property | Value |
|---|---|
| Encoding | 16-bit signed PCM, little-endian |
| Channels | Mono |
| Sample rate | 24,000 Hz |
| Playback | `AudioTrack` `MODE_STREAM`, speech content type |

Chunks may be any size. AURA decodes, enqueues in order, and plays on a
dedicated thread. It does not resample: Android's `AudioTrack` accepts 24 kHz
directly.

> If you change the output rate, change both the MIME string and
> `LiveProtocol.OUTPUT_SAMPLE_RATE`. A mismatch produces pitch-shifted or
> static-like audio.

---

## 6. Server events AURA handles

All parsing is in `LiveProtocol.parse()`, which returns a `List<ServerEvent>`.

| JSON | Event | AURA reaction |
|---|---|---|
| `setupComplete` | `SetupComplete` | Start microphone, state → `LISTENING`. |
| `serverContent.modelTurn.parts[].inlineData` (audio) | `Audio` | Enqueue PCM; mark turn unfinished. |
| `serverContent.modelTurn.parts[].text` | `ModelText` | Append to model draft (rare on audio models). |
| `serverContent.inputTranscription.text` | `InputText` | Append to user draft; state → `HEARING`. |
| `serverContent.outputTranscription.text` | `OutputText` | Append to model draft; state → `SPEAKING`. |
| `serverContent.interrupted` | `Interrupted` | Ignored if MAX is audible or no recent non-gated user voice was sent (logged as an echo interrupt); otherwise flush playback + model draft; state → `LISTENING`. |
| `serverContent.turnComplete` | `TurnComplete` | Mark turn finished, flush drafts to SQLite. |
| `serverContent.generationComplete` | `GenerationComplete` | Currently informational. |
| `sessionResumptionUpdate.newHandle` | `Resumption` | Store handle if `resumable`. |
| `goAway.timeLeft` | `GoAway` | Reconnect immediately (with handle if present). |

Transcription is **incremental**. Each event carries a delta; concatenating the
deltas in order yields the sentence. AURA appends them to a `StringBuilder` and
clears it only when the turn is committed.

`goAway.timeLeft` is a duration string such as `"9.5s"`. AURA parses it but
reconnects immediately rather than waiting.

---

## 7. Reconnection and resumption

Two independent lifetimes matter:

1. **The socket** can be closed by the server after roughly 10 minutes. The
   server sends `goAway` first.
2. **The session** can be resumed for up to about 2 hours using a resumption
   handle, even across sockets.

AURA's policy (`LiveSessionController`):

```
on goAway                → reconnect after 1.2 s, attach resumeHandle
on unexpected close      → backoff 1 s, 2 s, 3 s; attach resumeHandle
on 400 / 404             → fatal configuration error (no retry)
on 401 / 403 / "API key" → fatal auth error (no retry)
after 3 failed attempts  → ERROR with Retry
on setupComplete         → reset attempt counter
```

On reconnect the setup frame is identical except for:

```json
"sessionResumption": { "handle": "<last newHandle>" }
```

Context-window compression is enabled from the first connection, so a long
conversation is not cut off by the audio-context limit. Without compression,
Live audio sessions are limited to roughly 15 minutes of context.

AURA flushes drafts before reconnecting so a dropped socket cannot lose a
completed turn.

---

## 8. Model catalog

AURA exposes four models in Settings. The default is deliberately the first.

| ID | Label | Notes |
|---|---|---|
| `gemini-3.8-live` | Gemini 3.8 Live | **Default.** Native audio, low latency. |
| `gemini-4-live` | Gemini 4 Live | Newer unified Live endpoint. |
| `gemini-3.1-flash-live-preview` | Gemini 3.1 Flash Live | Preview, faster/cheaper. |
| `gemini-2.5-flash-native-audio-preview-12-2025` | Gemini 2.5 Flash Live | Native-audio preview. |

The full model string sent is always `models/<id>`.

`gemini-3.8-live-extended-thinking` was intentionally **removed** from the
picker: it requires a thinking configuration this app does not send, so it would
be a broken option. Add it back only together with the matching thinking config.

Model availability is account- and region-dependent. A `404` on setup usually
means the model is not enabled for your key.

---

## 9. Voices

The 30 documented prebuilt voices are in
[`VoiceCatalog.kt`](../app/src/main/kotlin/com/aura/live/live/VoiceCatalog.kt):

```
Zephyr (Bright)          Puck (Upbeat)           Charon (Informative)
Kore (Firm)              Fenrir (Excitable)      Leda (Youthful)
Orus (Firm)              Aoede (Breezy)          Callirrhoe (Easy-going)
Autonoe (Bright)         Enceladus (Breathy)     Iapetus (Clear)
Umbriel (Easy-going)     Algieba (Smooth)        Despina (Smooth)
Erinome (Clear)          Algenib (Gravelly)      Rasalgethi (Informative)
Laomedeia (Upbeat)       Achernar (Soft)         Alnilam (Firm)
Schedar (Even)           Gacrux (Mature)         Pulcherrima (Forward)
Achird (Friendly)        Zubenelgenubi (Casual)  Vindemiatrix (Gentle)
Sadachbia (Lively)       Sadaltager (Knowledgeable)  Sulafat (Warm)
```

Voice names are case-insensitive in AURA and resolved through
`VoiceCatalog.find()`; an unknown value falls back to Zephyr rather than sending
an invalid name.

---

## 10. Errors and diagnostics

| Symptom | Likely cause | Fix |
|---|---|---|
| Setup never completes, then `400` | Malformed setup field or invalid model id | Check `model`, `responseModalities`, voice name. |
| `403` / "API key not valid" | Bad, revoked, or restricted key | Re-enter key; check AI Studio restrictions. |
| `404` on setup | Model not available to this key/region | Choose another model in Settings. |
| `1011` / socket close right after setup | Unsupported config combination | Remove experimental fields (thinking, modalities). |
| No audio, but transcripts work | Output rate/MIME mismatch, or `AudioTrack` failure | Check device volume, output route, and `OUTPUT_SAMPLE_RATE`. |
| Echo or MAX hearing itself | Gating on socket arrival allowed queued speaker audio back into the mic | Keep playback-head half-duplex gating in `AudioIO` and `NO_INTERRUPTION` in `LiveProtocol`; do not replace it with an RMS threshold. |
| Constant reconnects | Network instability or `goAway` loop | Inspect logcat for close codes; try Wi-Fi. |

Useful filter:

```bash
adb logcat | grep -iE 'aura|okhttp|websocket|Gemini'
```

AURA intentionally does not log payloads or keys. When debugging a protocol
change, add temporary logging in `LiveProtocol` and remove it before release.

---

## 11. Where each piece lives

| Protocol concept | Code |
|---|---|
| URL, MIME types, rates | `LiveProtocol.WEBSOCKET_URL`, `INPUT_MIME`, `OUTPUT_MIME`, `*_SAMPLE_RATE` |
| Setup JSON | `LiveProtocol.setupMessage` |
| Audio frame | `LiveProtocol.audioMessage` |
| Event parsing | `LiveProtocol.parse` / `ServerEvent` |
| Socket lifecycle | `GeminiLiveClient` |
| Retry/resumption policy | `LiveSessionController.connect` / `scheduleReconnect` |
| Mic capture | `AudioInput` |
| Playback | `AudioOutput` |
| Model/voice catalogs | `LiveConfig`, `VoiceCatalog` |

---

## 12. Official references

- Live API overview — <https://ai.google.dev/gemini-api/docs/live>
- Session management (resumption, compression, `goAway`) — <https://ai.google.dev/gemini-api/docs/live-session>
- Capabilities and audio formats — <https://ai.google.dev/gemini-api/docs/live-guide>
- Models — <https://ai.google.dev/gemini-api/docs/models>
- Speech generation and voices — <https://ai.google.dev/gemini-api/docs/speech-generation>
- API keys — <https://ai.google.dev/gemini-api/docs/api-key>

Pricing, quotas, and preview status change frequently; confirm them in the
official docs before shipping.
