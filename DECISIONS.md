# DECISIONS.md

Format: decision, reason, trade-off. I was told not to ask questions, so every ambiguity was resolved by assumption and is logged here.

## Phase 1: architecture

### D-1 Native Kotlin app, no Compose, no AndroidX, zero runtime dependencies
Options compared:

| Option | Pros | Cons |
|---|---|---|
| **Native Kotlin (chosen)** | Only way to get a real `AccessibilityService` (gestures, screenshots, node tree, key filtering), overlay windows, foreground service, Keystore, system STT. Installs as a normal APK. Smallest attack surface. | Python brain is not reusable; core had to be rewritten (the logic is small and ported 1:1 in behaviour). |
| Termux + Python brain | Would reuse `src/freefall` directly. | Termux cannot take screenshots or inject touches without ADB/root/Shizuku, cannot run an AccessibilityService, needs a second app, `pydantic-core`/`cryptography`/`pillow`/`mss` pins have no Android wheels. Not "install one APK and use it". |
| Hybrid (Kotlin shell + embedded Python via Chaquopy/BeeWare) | Reuse Python providers. | +30-60 MB, Python native deps do not build for Android (`pillow`, `cryptography`, `mss`, `pyobjc`), the macOS bits are useless anyway, and the Python code is mostly the macOS-shaped parts. Heavier, more fragile build, no real reuse. |

Views are plain framework `View`s (no Material/Compose) so the APK is 2.7 MB, the build is fast on a 3 GB machine and there are no transitive
supply-chain dependencies. Test-only deps: JUnit, `org.json`.

### D-2 Screen observation = `AccessibilityService.takeScreenshot` + accessibility node tree (not MediaProjection)
* `MediaProjection` needs a consent dialog **every session** (Android 14: per capture), a foreground service of type `mediaProjection`, and a
  persistent "recording" indicator. `takeScreenshot` (API 30+) needs only the accessibility capability `canTakeScreenshot` that the service
  already has, so no extra permission and no recurring consent.
* The node tree gives the **element table** (`#N role "label" [flags] @x,y`). Models are far more reliable with `click #N` than with pixel guesses,
  and text-only models can still drive the phone from the table alone.
* Limits: ~1 screenshot/second system limit, `FLAG_SECURE` windows (banking, some password screens) come back black (the table still works),
  `minSdk = 30` because of this API.
* Screenshots are downscaled to ≤1024 px on the long edge, JPEG q68. Our own overlay windows are hidden for ~70 ms during capture so the model never sees them.

### D-3 Action execution = AccessibilityService
`dispatchGesture` (tap, long press, double tap, swipe, scroll as swipe), `performAction(ACTION_CLICK / SET_TEXT / IME_ENTER)`, global actions
(back/home/recents/notifications/quick settings/lock), launch intents for `open "App"` / links. No root, no ADB, no Shizuku. `type "x"` appends to the
focused field (`ACTION_SET_TEXT` with current text + new), `type #N "x"` replaces. Passwords are refused by the gate unless the user confirms.

### D-4 Overlay = `TYPE_APPLICATION_OVERLAY` (with fallback to `TYPE_ACCESSIBILITY_OVERLAY`)
Floating draggable pill (state, mic, pause/resume, **STOP**), confirmation card, and a non-touchable full-screen marker that draws the
companion ring/arrow/highlight where an action will land ("DRY-RUN" label in amber). The overlay permission is requested during onboarding
because it also exempts the app from background-activity-start limits (needed to open the voice card from the floating button). If it is not
granted the same windows are created as accessibility overlays, so Stop still works.

### D-5 Voice = system `SpeechRecognizer`, push-to-talk
On-device recognizer (`createOnDeviceSpeechRecognizer`, API 33+) when available and enabled in Settings, otherwise the system recognizer (which may
use the network, and the UI says so). Language is configurable (e.g. `te-IN`, `hi-IN`). Alternative of calling an STT API was rejected: it needs
a provider STT endpoint that Captus Compute is not known to have, and it would put raw audio on the wire. Not ported: always-on VAD,
partial-transcript early start, and the "is this speech for me" decider: with push-to-talk the intent is explicit.

### D-6 Background running = foreground service of type `specialUse`
`AgentService` exists only while a task is active, holds the notification with **Stop / Pause / Speak** actions. If the OS refuses a background
`startForegroundService`, the run continues (the accessibility service keeps the process alive) and the overlay Stop remains.
`specialUse` (not `dataSync`/`mediaProjection`) because nothing else fits and it has no time limit; the manifest carries the required subtype text.

### D-7 `minSdk 30`, `targetSdk 34`, debug APK signed with a committed *public* debug keystore
30 for `takeScreenshot`; 34 keeps the app out of Android 15's edge-to-edge/other target-35 behaviour changes while remaining installable on 15/16.
`android/debug.keystore` (password `android`) is checked in **only** so that local and CI debug builds are upgrade-compatible; it is not a release
key. A Play-Store/release build needs your own keystore.

## Phase 2: provider

### D-8 One OpenAI-compatible adapter behind `LlmProvider`; nothing about models is hard-coded
`GET {base}/models`, `POST {base}/chat/completions` with SSE. Base URL, key and model come from Settings. A build-time default base URL is
possible (`-Pcaptus.baseUrl=` / `CAPTUS_BASE_URL`), but the **API key is never baked into the APK**; it is typed in the app and stored with
AES-256-GCM using a non-exportable Android Keystore key. `allowBackup=false`. Keys are registered with `Redact`, so errors, logs, notifications and the
feed never contain them. Cleartext HTTP is blocked by the platform default (HTTPS only); this is deliberate.
**Captus Compute could not be verified**, see BLOCKERS.md B-1. The adapter is the single place to change.

### D-9 Model picker: auto-fetch, "latest" by date then version, vision flagged
* Parse tolerant of OpenAI, OpenRouter-style (`architecture.input_modalities`, `created`) and bare-array shapes.
* **Latest** = max `created` (epoch/ISO/`release_date`), tie-break on the numbers in the id, among *chat-capable* models. Embedding/ASR/TTS/image-gen/
  moderation models are filtered out by metadata (`output_modalities`, `type`) and name.
* **Vision**: metadata first (`capabilities.vision`, `input_modalities`, `supports_vision`...), name heuristic only when the API is silent; the UI shows `VISION`
  (metadata), `VISION?` (guess) or `TEXT ONLY`. The default prefers the **latest vision-capable** model because screen understanding needs it; with no
  vision model the latest chat model is used in text-only mode (element table, no screenshots). Settings has Auto/On/Off to override screenshots.
* "Always use the latest" is a switch (default on); picking a model manually turns it off.

### D-10 Retries
Silent, max 3 by default (0-5 in Settings), 400 ms doubling to 4 s, only for network errors, 408/409/425/429, 5xx and malformed replies. Never for 401/403/402/404/400.
A stream is **never retried once any text was delivered**, because lines already ran as they streamed. After the last retry the user sees one plain sentence (e.g. "out of
credit (HTTP 402)", "key rejected").

## Phase 3: behaviour

### D-11 Safety port
* **Modes**: Dry-run (default, 1 planned step, nothing touched, marker shows where), **Live** (needs an explicit "Arm Live mode" dialog once per app process; voice/overlay start
  refuses until armed), **Guide** (explains + `point`, the gate refuses every acting command in code).
* **Gate**: ported rules: hard deny (dangerous shell text typed, non-web link schemes), always-confirm (line break in typed text, password field, destructive labels such as uninstall/wipe,
  changing Freefall's own permissions in Settings), name floor (Send/Delete/Pay/Buy/Submit/Post/Call... incl. Hindi/Telugu words), cancel-ish labels exempt. Confirmations can be turned off
  but "hard" ones still ask and deny rules still apply, same as upstream.
* **Deviation from upstream**: upstream asks a *decision model* for a risk score. I did not port it; it would add a second model call per action and a second provider. The offline heuristic
  (which upstream also uses as its floor) is the only risk source. Unnamed icon buttons that happen to send are therefore **not** caught. Documented limitation.
* **Deviation**: a confirmation that times out (20 s) or is cancelled means **deny**, never allow. Upstream's CLI also treats no answer as "no".
* **Emergency stop** reachable from: floating pill Stop, notification **STOP** action, in-app red Stop, **Volume-Down ×2 within 1 s** (system-wide, via accessibility key filtering, ported from Esc ×2),
  and automatically when the accessibility service is turned off.
* **Pause on user input**: a click/touch event that arrives while no gesture of ours is in flight pauses the run, cancels the model stream, and on Resume replans from a fresh screen.
* **One agent at a time**: `AgentController.start` refuses while a run is alive (port of `acting.lock`).
* Caps: 6 actions per turn, `wait` ≤ 10 s, typed text ≤ 2000 chars, coordinates must lie inside the screenshot, element ids must exist in the table, 3 consecutive refusals end the run.

### D-12 Logging
JSONL per session in app-private storage (`files/runs`), same event names/clock names as upstream. **Typed text is not stored, only its length** (a phone types passwords/messages; upstream stores it).
No screenshots stored. History screen shows outcome, per-run average of each clock and a per-action table.

### D-13 Dry-run executes one turn only
After a dry-run turn the screen does not change, so more turns would just repeat. Upstream's per-mode turn limits behave the same way in effect.

## Distribution

### D-14 APK delivery
The Android project lives in `android/`. Because this workspace is a Next.js/Postgres template, `/` serves a download page and the built debug APK is copied to
`public/downloads/freefall-debug.apk` so it can be fetched on the phone from the preview URL. `.github/workflows/android.yml` rebuilds the same APK as a CI artifact.
