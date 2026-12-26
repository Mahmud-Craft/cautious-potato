# Customize AURA

AURA is designed to be forked. Everything user-visible is either a resource or
one small catalog object, and the build is a plain shell script. This guide
covers the common changes in the order people usually make them.

After any change, rebuild:

```bash
cd aura-live
./build.sh
```

If a change is structural (package, dependency, SDK level), do a clean build
first — `build.sh` already clears generated output, but delete `build/` if
anything looks stale.

---

## 1. Rename the app (label only)

For a different display name, edit both locales:

`app/src/main/res/values/strings.xml`

```xml
<string name="app_name">NOVA</string>
<string name="app_tagline">GEMINI 3.8 LIVE</string>
```

`app/src/main/res/values-bn/strings.xml` has the same keys. The tagline is shown
under the name in the header; update it if you change the model.

You do **not** need to touch the package for a label change.

---

## 2. Change the package / application ID

The package is `com.aura.live` in `AndroidManifest.xml`. Because there is no
Gradle `applicationId`, the manifest package **is** the app ID and the generated
`R` package.

Steps for `com.example.nova`:

1. **Manifest**

   ```xml
   <manifest xmlns:android="http://schemas.android.com/apk/res/android"
       package="com.example.nova">
   ```

2. **Kotlin sources** — update every package declaration and every `R` import:

   ```bash
   cd app/src/main/kotlin
   grep -rl 'com\.aura\.live' . | xargs sed -i 's/com\.aura\.live/com.example.nova/g'
   ```

3. **Move the directories** (optional but tidy; `kotlinc` does not require it):

   ```bash
   mkdir -p com/example
   mv com/aura/live com/example/nova
   rmdir com/aura 2>/dev/null || true
   ```

4. **Clean rebuild.**

   ```bash
   rm -rf build dist
   ./build.sh
   ```

5. **Uninstall the old app** before installing the new one. Android treats a
   different package as a different app, so settings and history do not carry
   over.

The generated `R.java` lands under `build/gen/com/example/nova/R.java`
automatically; the build script reads the manifest, so no other change is
needed.

> Do not change the package after publishing to a store. The app ID is permanent
> for updates.

---

## 3. Re-theme

### Colors

`app/src/main/res/values/colors.xml` holds the palette:

| Name | Used for |
|---|---|
| `bg`, `bg_deep`, `bg_elevated` | screen and sheet backgrounds |
| `surface`, `surface_high` | cards, inputs, rows |
| `text_primary`, `text_secondary`, `text_muted` | typography |
| `indigo`, `indigo_deep` | primary accent / start glow |
| `cyan` | live accent, active controls |
| `pink` | speaking state |
| `amber` | connecting / reconnecting |
| `red` | errors and stop |
| `green` | success accents |

Most drawables reference these colors, so changing the values re-themes the
whole app. The orb has one extra hardcoded color in
`OrbView.refreshPalette()`:

```kotlin
val violet = Color.parseColor("#C08BFF")
```

Change that literal (or replace it with `context.getColor(...)`) if you want a
different thinking state.

### Typography

The app bundles Manrope at `app/src/main/assets/fonts/Manrope.ttf` and applies it
in `ui/Typefaces.kt`. To swap fonts, either:

- replace the file and keep the name `Manrope.ttf`, or
- add a new asset and change the path in `Typefaces.typefaceFor()`.

`weight:NNN` tags in XML select weights on API 28+; on older versions the app
falls back to regular/bold. Keep the tag convention if you change the font.

### Shape and spacing

- Corner radii, gaps, and sizes are in `values/dimens.xml` and the drawables.
- Sheet behavior is in `ui/SheetAnimator.kt`.
- The orb's radius and motion constants are at the top of `ui/OrbView.kt`
  (orbit speeds, spark count, waveform amplitude).

---

## 4. Change the persona

The default system instruction is in `core/SettingsStore.kt`:

```kotlin
object Defaults {
    val SYSTEM_PROMPT = """
        You are AURA, a warm, brilliant voice companion…
    """.trimIndent()
}
```

Guidelines that matter for a voice UI, kept in the default prompt:

- two to four sentences per reply,
- no markdown, bullet points, emoji, or stage directions,
- match the user's language without announcing it,
- ask at most one question at a time.

Users can already edit this in Settings → System prompt. Changing `Defaults`
only changes the starting value for fresh installs (and the reset button).
Existing installs keep their saved prompt.

To change the greeting/behavior of a specific fork, also update
`values/strings.xml` (`idle_hint`, `no_messages_hint`) so the copy matches.

---

## 5. Add or remove a model

Edit `live/LiveConfig.kt`:

```kotlin
val models = listOf(
    ModelOption(
        "gemini-3.8-live",
        "Gemini 3.8 Live",
        "Low-latency native audio · recommended"
    ),
    // add another ModelOption here
)
```

Rules:

- Use the exact model ID from the Gemini docs. AURA prefixes `models/`.
- Only audio-capable Live models belong here. A text-only model will fail
  setup because `responseModalities` is `["AUDIO"]`.
- Do not add `gemini-3.8-live-extended-thinking` unless you also send its
  required thinking config in `LiveProtocol.setupMessage`. It was removed for
  that reason.
- Keep the default first, or change `DEFAULT_MODEL` and the first entry
  together.

`modelName()` falls back to the raw ID, so an unknown saved value will not
crash the UI.

---

## 6. Add or change a voice

Edit `live/VoiceCatalog.kt`. Voices are name + one-word style:

```kotlin
Voice("Zephyr", "Bright"),
```

- The **name** must be an exact documented prebuilt voice. The server rejects
  unknown names, and AURA's `find()` silently falls back to Zephyr, which can
  look like "my voice choice is ignored".
- The **style** is display-only; it does not affect synthesis.
- Change `DEFAULT` to change the initial voice.
- The list drives the Settings picker automatically; no layout change needed.

---

## 7. Add a spoken language

Edit `LiveConfig.languages`:

```kotlin
LanguageOption("Nederlands", "nl-NL"),
```

`""` means auto-detect and omits `speechConfig.languageCode` entirely. The
language is a hint for pronunciation; the model can still answer in the
language the user speaks. Keep labels in their own language, matching the
existing list.

---

## 8. Add a setting

Settings are a normal `data class` plus three touch points.

1. **Model** — `core/Prefs.kt`

   ```kotlin
   data class AppSettings(
       val apiKey: String = "",
       val model: String = LiveConfig.DEFAULT_MODEL,
       val voice: String = VoiceCatalog.DEFAULT,
       val languageCode: String = "",
       val myOption: Boolean = false        // new, with a default
   )
   ```

2. **Persistence** — add a key and read/write it in `Prefs.load()` / `save()`.
   Use SharedPreferences for normal values; use `SecureStore` only for secrets.
   If an accessibility-service path needs it on the gesture path, add a
   lightweight getter in `Prefs` instead of calling `Prefs.load()` there (that
   would decrypt the API key).

3. **UI** — add a `HubRow` (with summary and search keywords) in
   `ui/SettingsSheetController.kt`, add its page card and `Page` entry, bind it
   from the staged `draft`, and commit on Save. Existing XML cards in
   `res/layout/sheet_settings.xml` can also be reused; new pages are usually
   built in `buildExtraCards()`.

If the session should react to it, pass it through `AppSettings` and read it in
`LiveProtocol.setupMessage()` or `LiveSession.start()`. Do not reach into
SharedPreferences from the session layer.

---

## 9. Tune the conversation feel

All timing lives in two places.

**Server-side turn detection** — `LiveProtocol.setupMessage()`:

```kotlin
.put("silenceDurationMs", 650)   // lower = snappier, easier to cut off
.put("prefixPaddingMs", 20)      // audio kept before speech onset
```

**Client-side UI timing** — `LiveSessionController`:

| Constant | Effect |
|---|---|
| `lastInputSoundAt > 900 ms` | hearing → thinking |
| `lastServerEventAt > 12_000 ms` | thinking → listening safety net |
| `lastOutputSoundAt > 900 ms` | speaking → listening after audio drains |
| `MAX_RECONNECT_ATTEMPTS = 3` | retry budget |
| delays `1_200`, `1_000 * attempt` | reconnect backoff |

Change these together with the orb copy in `values/strings.xml` if the labels
no longer match the behavior.

---

## 10. Change the orb

`ui/OrbView.kt` is a self-contained custom `View`. Useful entry points:

- `refreshPalette()` — colors per `SessionState`.
- `drawAmbient`, `drawOrbits`, `drawSphere`, `drawWaveform`, `drawSparks` — the
  five visual layers, drawn in that order.
- `setLevel()` — 0..1 energy from mic/playback; it is smoothed internally.
- `onDraw` — animation clock and invalidation.

To replace the orb entirely, keep the public surface the Activity uses:

```kotlin
orb.setState(state)
orb.setLevel(level)
```

and swap the `OrbView` class or the `<com.aura.live.ui.OrbView>` tag in
`activity_main.xml`. Nothing else depends on its internals.

---

## 11. Change layout and copy

- **Main screen** — `res/layout/activity_main.xml`. IDs consumed by
  `MainActivity.bindViews()`: `root`, `orb`, `statusPill`, `statusDot`,
  `statusText`, `idleHint`, `idleKeyHint`, `liveCard`, `liveUserText`,
  `liveModelText`, `liveTimer`, `sessionMeta`, `startButton`, `startGlow`,
  `startRing`, `actionLabel`, `voiceButtonLabel`, `chatBadge`,
  `chatButton`, `settingsButton`, `voiceButton`, `chatOverlay`,
  `settingsOverlay`.
- **Chat sheet** — `res/layout/sheet_chat.xml` +
  `ui/ChatSheetController.kt`.
- **Settings sheet** — `res/layout/sheet_settings.xml` +
  `ui/SettingsSheetController.kt`.
- **All text** — `values/strings.xml` (English) and `values-bn/strings.xml`
  (Bengali). The two files must keep the same keys; both currently have 118.

Quick key-parity check:

```bash
python3 - <<'EOF'
import re
k=lambda p: set(re.findall(r'<string name="([^"]+)"', open(p, encoding='utf-8').read()))
en=k('app/src/main/res/values/strings.xml')
bn=k('app/src/main/res/values-bn/strings.xml')
print('missing in bn:', sorted(en-bn))
print('extra in bn:', sorted(bn-en))
EOF
```

To add a third locale, copy `values-bn` to e.g. `values-hi` and translate the
values. Resource qualifiers are standard Android.

---

## 12. Version and release

Edit the top of `build.sh`:

```bash
VERSION_CODE=2
VERSION_NAME="1.0.1"
```

Then build. The output name follows `VERSION_NAME`:
`dist/AuraLive-1.0.1.apk`.

### Release signing

The checked-in `keystore/aura-release.jks` is a development key. For a real
release:

```bash
keytool -genkeypair -v \
  -keystore ~/keys/aura-upload.jks \
  -alias aura \
  -keyalg RSA -keysize 4096 -validity 10000

AURA_KEYSTORE="$HOME/keys/aura-upload.jks" \
AURA_KEY_ALIAS=aura \
AURA_KEYSTORE_PASS='your-store-pass' \
AURA_KEY_PASS='your-key-pass' \
./build.sh
```

Supported signing variables:

| Variable | Default |
|---|---|
| `AURA_KEYSTORE` | `keystore/aura-release.jks` |
| `AURA_KEY_ALIAS` | `aura` |
| `AURA_KEYSTORE_PASS` | `aura-live-release` |
| `AURA_KEY_PASS` | same as store password |

Guidance:

- Back up the keystore and passwords offline. Losing them means you can never
  update the installed app.
- Never commit a production keystore. Add `keystore/` or `*.jks` to
  `.gitignore`.
- Use the same key for every version of the same app ID.
- Consider Play App Signing if distributing through Google Play; upload with an
  upload key, not this development key.

Verify:

```bash
apksigner verify --verbose --print-certs dist/AuraLive-*.apk
aapt2 dump badging dist/AuraLive-*.apk | head -8
```

---

## 13. Add a dependency

The build has no dependency resolver. To add a library:

1. Put its jar (and transitive jars) in `libs/`.
2. Add them to **both** the `kotlinc -classpath` and the `d8` input list in
   `build.sh`.
3. Rebuild.

Prefer small, Android-compatible jars. AndroidX artifacts are AARs, not jars,
and will not work with this pipeline without extracting `classes.jar` and
resources — which is a good moment to reconsider whether the dependency is
needed. The app currently uses only OkHttp + Okio, both vendored.

---

## 14. Testing checklist

Before shipping a fork, test on a real device:

- [ ] Fresh install; Settings opens; key saves and survives an app restart.
- [ ] Wrong/short key shows the inline warning, not a crash.
- [ ] Mic permission: allow, deny once, deny permanently (settings dialog).
- [ ] Start → orb connects → speak → transcript appears → audio plays.
- [ ] Barge-in: talk over AURA; playback stops, orb returns to listening.
- [ ] End; history persists after force-stop and relaunch.
- [ ] Chat: copy, delete one, clear all; badge count updates.
- [ ] Voice/model/language changes affect the next session.
- [ ] Airplane mode mid-call: reconnect states, then error dialog; Retry works.
- [ ] Background the app mid-call: session ends cleanly, mic released.
- [ ] Both locales: switch system language to Bengali and re-check layouts.
- [ ] Long session: confirm context compression and `goAway` reconnect.
- [ ] Release APK: `apksigner verify`, install over the previous version.

Runtime voice testing needs a valid Gemini API key and network access; the build
environment used to produce this repository had neither.

---

## 15. Where to look next

- [`ARCHITECTURE.md`](ARCHITECTURE.md) — state machine, threads, persistence.
- [`GEMINI_LIVE_API.md`](GEMINI_LIVE_API.md) — exact JSON, audio formats, events.
- Source of truth for behavior:
  `LiveSessionController` (session), `LiveProtocol` (wire),
  `SettingsSheetController` (settings), `OrbView` (visuals).
