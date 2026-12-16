# TESTING.md: what was tested, and what was NOT

Environment: 4-core / 3.9 GB Linux x86_64 sandbox, JDK 17, Android SDK 34, Gradle 8.7 / AGP 8.5.2 / Kotlin 1.9.24. **No `/dev/kvm`, no physical Android device.**

## Verified (with evidence)

| What | How | Result |
|---|---|---|
| Debug APK builds reproducibly | `cd android && ./gradlew assembleDebug` | OK, `app-debug.apk` 2.7 MB |
| APK metadata | `aapt2 dump badging` | `dev.freefall.mobile` 0.1.0, minSdk 30, targetSdk 34, 6 permissions (INTERNET, RECORD_AUDIO, SYSTEM_ALERT_WINDOW, FOREGROUND_SERVICE(+SPECIAL_USE), POST_NOTIFICATIONS), launcher activity `ui.MainActivity` |
| APK signature | `apksigner verify --print-certs` | valid, CN=Freefall Debug (public debug key) |
| Unit tests | `./gradlew testDebugUnitTest` | **59 tests, 0 failures, 0 errors, 0 skipped** |
| Lint | `./gradlew lintDebug` (`abortOnError=true`) | passes |
| Grammar/parser | `CommandParserTest` | lenient forms, element table validation, bounds checks, incremental streaming, limits |
| Instant commands | `InstantCommandsTest` | navigation, open app, scroll, type; task-like phrases fall through to the model |
| Safety gate + kill switch | `SafetyGateTest`, `KillSwitchTest` | risky labels (EN/HI/TE), cancel exemption, password hard-confirm, shell deny, link-scheme deny, guide-mode refusal, confirmations-off still asks for hard cases, Volume-Down×2 window |
| Model catalog | `ModelCatalogTest` | vision via metadata vs name heuristic, non-chat filtering, **latest = newest vision model**, fallback to latest text model, version-number ordering when no dates, ISO dates, bare arrays |
| Provider over real HTTP | `ProviderHttpTest` (local socket server) | Bearer auth, `/models`, SSE streaming incl. image payload, non-stream JSON, silent retry 429→success (3 calls), retries exhausted → clear 503 error, 401 not retried and key not leaked, 402 message, mid-stream failure never replayed, config errors |
| Full agent loop on the JVM | `AgentFlowTest` (real controller/parser/gate, scripted model + fake phone) | live run executes streamed lines, six clocks written to history, dry-run touches nothing, risky tap asks → decline stops / allow runs, dangerous text refused and the model is told why, guide mode refuses, instant commands skip the model, **emergency stop halts a hung model in <2 s**, one task at a time, user touch → pause → resume replans, provider failure → clear error, 6-action cap, no accessibility service → refusal |
| Installs and launches on Android | API 30 x86_64 AOSP system image in the emulator, software-emulated (TCG), `adb install` + `am start` | `Success`; **no crash in logcat for `dev.freefall.mobile`**; Home screen rendered (`docs/screenshots/emulator-launch.png`); the accessibility service was enabled through `settings put secure` and `dumpsys accessibility` listed it as **Enabled and Bound**; the floating overlay pill rendered on top of the app. |

## NOT verified (be careful before trusting these)

* **Anything on a real phone.** Not run on hardware, so OEM quirks (aggressive battery killers, custom accessibility policies, Samsung/Xiaomi overlay rules) are unknown.
* **Screenshots via `takeScreenshot`, gesture injection, `ACTION_SET_TEXT`, `open "App"`, key filtering (Volume-Down×2), confirmation card, pause-on-touch, notification Stop.** These Android-API paths compile and the logic around them is unit-tested with a fake device, but I did **not** observe them working on a system image. The emulator was software-emulated (no KVM) and so slow that System UI hit "isn't responding" and the Android watchdog restarted `system_server` once; I stopped there rather than claim results. Pause-on-touch in particular relies on `TYPE_TOUCH_INTERACTION_START`/click events being delivered to the service; that delivery is the least certain part.
* **Voice.** Emulator has no audio; `SpeechRecognizer` code path never ran.
* **Real Captus Compute.** The endpoint could not be identified (BLOCKERS B-1). Provider code is tested against a local OpenAI-compatible server, not against Captus.
* **Model quality.** No real model drove the phone, so prompt quality across models is unmeasured, and latency numbers in History are from fakes only.
* **Foreground service on Android 14+ background start**, Android 15/16 behaviour: untested.
* Upstream Python/Swift test suites were not run (not needed for the port).

## How to repeat

```bash
cd android
./gradlew testDebugUnitTest lintDebug assembleDebug
# on a device with USB debugging:
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
Suggested first on-device checks, in order: Setup tab goes green → type `go home` in Dry-run (marker appears, nothing happens) → Live + `go home` (home screen opens, no model/key needed) → configure provider and fetch models → Live `open Settings` → press Volume-Down twice during a task.
