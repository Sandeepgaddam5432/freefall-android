# Freefall for Android

Talk or type, and your Android phone does it. An Android port of the open-source
[Freefall](https://github.com/walidboulanouar/freefall) voice-and-screen agent (MIT; see [NOTICE.md](NOTICE.md)).

* **Sees** the screen through the Accessibility service (screenshot + element table).
* **Plans** with any OpenAI-compatible model: base URL, key and model are configured in the app (built for Captus Compute; see [BLOCKERS.md](BLOCKERS.md) B-1).
* **Acts** with taps, swipes, typing, app launch and system keys, one command per line, **while the model is still writing**.
* **Stays safe**: dry-run by default, explicit Live arming, ask-before-risky, one-tap/any-time emergency stop.

| Doc | What |
|---|---|
| [ANALYSIS.md](ANALYSIS.md) | How upstream works, what was reusable vs rewritten |
| [DECISIONS.md](DECISIONS.md) | Every architecture/assumption decision and its reason |
| [BLOCKERS.md](BLOCKERS.md) | What could not be verified and the workaround |
| [TESTING.md](TESTING.md) | What was tested, what was not (honest) |

> **Status, honestly:** the APK builds, is signed, passes 59 unit tests and Android lint, and the full agent loop is tested on the JVM against a fake phone and a real local HTTP server. See TESTING.md for exactly what was or was not exercised on an Android system image or a real phone.

## 1. Get the APK

* **From this repo's web preview:** open `/` on your phone and tap *Download* (file: `public/downloads/freefall-debug.apk`, SHA-256 shown on the page).
* **From CI:** GitHub Actions workflow `android` uploads artifact `freefall-debug-apk` (`.github/workflows/android.yml`; manual run accepts an optional default base URL).
* **Build yourself** (needs JDK 17 + Android SDK with `platforms;android-34`, `build-tools;34.0.0`):

```bash
cd android
echo "sdk.dir=$ANDROID_HOME" > local.properties
./gradlew testDebugUnitTest lintDebug assembleDebug
# -> android/app/build/outputs/apk/debug/app-debug.apk
# optional, non-secret default base URL:
./gradlew assembleDebug -Pcaptus.baseUrl=https://YOUR-HOST/v1      # or env CAPTUS_BASE_URL
```

Requirements on the phone: **Android 11 (API 30) or newer**. The APK is debug-signed with the public `android/debug.keystore` (so builds from CI and from your machine upgrade each other). It is for personal use, not Play Store.

## 2. Install and permissions

1. Open the APK, allow "install unknown apps" for your browser/file manager once, tap Install (Play Protect may warn about an unknown debug app).
2. **Android 13+ restricted settings:** Settings → Apps → Freefall → ⋮ (top right) → **Allow restricted settings**. Otherwise the accessibility toggle is greyed out. (The in-app *Setup* tab has an "Open App info" button.)
3. Open Freefall → **Setup** tab. Each card explains why and jumps to the exact screen:

| Permission | Why | Required |
|---|---|---|
| Accessibility service "Freefall" | read the screen, take screenshots, tap/swipe/type, Volume-Down×2 stop | yes |
| Display over other apps | floating Stop/mic button, "ask first" card, start voice from anywhere | yes |
| Notifications | persistent notification with STOP / Pause / Speak while a task runs | recommended |
| Microphone | push-to-talk voice | only for voice |

No root, no ADB, no screen-recording consent, no `QUERY_ALL_PACKAGES`, no storage/contacts/location permissions.

## 3. Configure Captus Compute (or any OpenAI-compatible provider)

Settings tab → **Model provider**:

1. **Base URL**: the provider's OpenAI-compatible base, normally ending in `/v1` (HTTPS only). *I could not verify Captus Compute's URL from here, so the field is empty by default; paste the one from your Captus dashboard.*
2. **API key**: stored encrypted with the Android Keystore, never logged, never baked into the APK.
3. **Save & fetch models.** The app calls `GET {base}/models`, lists every chat model with badges **LATEST**, **VISION** (reported by the API), **VISION?** (guessed from the name) or **TEXT ONLY**, and auto-selects the newest vision-capable one (by release date, then version number). Turn off *Always use the latest model* to pin one by tapping it.
4. Failures retry silently (default 3×, short backoff); afterwards you get one clear sentence (key rejected / out of credit / endpoint or model not found / unreachable).

If your Captus endpoint is not OpenAI-compatible, only `provider/OpenAiCompatibleProvider.kt` and `ModelCatalog.parse` need adapting.

## 4. Use it

Home tab: pick a mode, type a task or tap **Speak**, then **Run**.

| Mode | Behaviour |
|---|---|
| **Dry-run** (default) | Plans one step on your real screen, shows an amber ring where it *would* act, touches nothing |
| **Live** | Really acts. Asks for a one-time "Arm Live mode" confirmation per app launch. Asks again before sending/deleting/paying/passwords |
| **Guide** | Explains and points at the right control, never taps or types |

* **Instant commands run without any model or key:** `go back`, `go home`, `recent apps`, `open notifications`, `open Chrome`, `scroll down 3`, `type hello`.
* **Voice:** the mic button (app, floating pill, or notification *Speak*) opens a small listening card, shows live partial text, and starts the task. Set the language (e.g. `te-IN`, `hi-IN`) in Settings. *Prefer on-device* keeps audio local when a language pack is installed.
* **Floating pill** (over every app): ● state · 🎤 · ⏸ · ■ **STOP**. Drag it by its label.
* **History tab:** every run, per-action latency in six clocks (observation, transport, inference, dispatch, app response, feedback). Typed text is never stored.

### Safety and stopping (any of these, any time)

* red **■** on the floating pill · **STOP** in the notification · **Stop** in the app · **Volume-Down twice within 1 s** · turning the accessibility service off.
* Touching the screen while Freefall works **pauses** it (Resume replans from a fresh screen).
* One task at a time, max 6 actions per model turn, 12 steps per task by default, refused: dangerous typed shell text, non-web links, anything in Guide mode.

## 5. Troubleshooting

| Symptom | Fix |
|---|---|
| Accessibility toggle greyed out | Allow restricted settings (step 2 above) |
| "The Freefall accessibility service is not running" | Re-enable it in Settings → Accessibility → Freefall (some OEMs kill it; also exclude Freefall from battery optimisation) |
| "Add the provider base URL and API key" | Settings → fill both → Save & fetch models |
| 401 / "key rejected" | wrong key or wrong provider for this base URL |
| 402 / "out of credit" | top up the provider account |
| 404 / "endpoint or model not found" | base URL should end in `/v1`; refetch models and pick one that exists |
| "Could not reach the provider" | network/URL typo; plain `http://` is blocked by Android, use HTTPS |
| Models list shows everything TEXT ONLY | the API does not report modalities and names look text-only; set *Screenshots to the model* to **Always** if the model can see images |
| Screenshot is black / "protected" | the app uses FLAG_SECURE (banking, some password screens); Freefall falls back to the element table |
| Voice: "no speech recognition service" | install/enable the Google app (or your OEM recogniser); or type instead |
| Voice error about network | no on-device pack for that language; download one in system settings or allow online recognition |
| Floating button missing | Settings → *Floating Stop / mic button* on; accessibility service must be enabled |
| Nothing happens in Live mode | arm Live mode on Home; check History for `REFUSED` / `declined` |

## 6. Layout

```
android/                       Gradle project (Kotlin, no AndroidX, zero runtime deps)
  app/src/main/java/dev/freefall/mobile/
    core/      grammar parser, safety gate, kill switch, six clocks, instant commands, redaction
    provider/  OpenAI-compatible client (SSE), model catalog (latest + vision), retry
    agent/     prompt, observation model, AgentController (turn loop, pause, stop)
    android/   AccessibilityService, device (screenshot/gestures), overlay, foreground service
    data/      Keystore secret store, settings, JSONL run log + history reader
    ui/        Home / History / Settings / Setup pages, push-to-talk card
  app/src/test/  59 JVM unit tests
src/app/page.tsx, public/downloads/   download page + the built APK served by the web preview
.github/workflows/android.yml          CI: test, lint, build, upload APK
```

## License

MIT. Based on [walidboulanouar/freefall](https://github.com/walidboulanouar/freefall), © 2026 Freefall contributors (MIT). See [NOTICE.md](NOTICE.md).
