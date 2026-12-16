# ANALYSIS.md: what Freefall is, and what it takes to put it on Android

Upstream: <https://github.com/walidboulanouar/freefall> (cloned and read at the `HEAD` of 2026-12; package version `0.2.0`).
License: **MIT**, "Copyright (c) 2026 Freefall contributors". MIT permits porting/derivative works as long as the copyright and
permission notice travel with the code. Attribution is in `README.md` and `NOTICE.md`. The Android app is a **clean re-implementation
in Kotlin of the upstream design and its pure logic** (grammar, safety rules, clocks, telemetry format, prompt structure); no upstream
file is copied verbatim and none of the macOS/Windows/Linux native code is reused.

## 1. What the project does

Freefall is a model-agnostic **voice-and-screen computer-use agent** (macOS first, Windows/Linux preview). You talk or type; it streams
your screen and voice to a planner model, the model writes **one command per line** (`click X Y`, `type "..."`, `press cmd+l`, ...), and
**each line is executed the moment its newline arrives**, while the model is still writing the next one. A small "decision model" answers
bounded questions (is this speech for me? is the step done? is this risky?). Every command passes a safety gate first.

## 2. Repository map

| Path | Role |
|---|---|
| `src/freefall/` (Python 3.11+, ~100 modules) | The "brain": CLI, config, providers, planner loop, safety, audio, telemetry |
| `app/` (Swift) | macOS menu-bar app: ScreenCaptureKit capture, AX tree, CGEvent input, overlay companion, onboarding |
| `clients/windows`, `clients/linux`, `clients/brain/*` (Rust) | Windows/Linux native clients + Rust ports of gate/grammar with Python-parity fixtures |
| `protocol/` + `clients/protocol` | WebSocket wire format between a client (capture/input) and the brain |
| `tests/` (~240 files), `.github/workflows/` | pytest suite; CI, CodeQL, scorecard, release |
| `BENCHMARKS.md`, `docs/`, `Makefile`, `pyproject.toml` | Latency benchmarks, docs, build (`make app`, `make demo`, `make doctor`), exact-pinned deps |

Entry points: `freefall run|serve|mcp|doctor|replay|bench|speech-model ...` (`cli.py`), the macOS app which launches `freefall serve`, and
`freefall mcp` for other agents.

## 3. Architecture and data flow

```
 screen frames (change-gated, timestamped) ─┐
 voice (VAD + partial STT) ─► decider? ─────┤
                                            ▼
                                  PLANNER model (streamed)
                                            │ one command per line
                                            ▼
                    LineParser ─► SAFETY GATE ─► executor (client) ─► OS
                         ▲                                            │
                         └──── fresh frames (6 latency clocks) ◄──────┘
        user Esc×2 → KillSwitch;  user input → pause;  one agent at a time (acting.lock)
```

* **Brain** (`brain/loop.py`, 2.3k lines): per turn it builds the prompt (`brain/prompt.py`: command list, rules, untrusted-text rule) with
  the newest frames, streams the provider, feeds chunks to the incremental `LineParser` (`commands.py`) and dispatches each complete line
  (`_dispatch`) through the gate, the mode logic (dry-run / background / drive / guide) and the client executor. Turn limits depend on mode.
* **Providers** (`providers/*.py`): thin HTTP clients, no vendor SDKs. `openai_compatible.py` (Chat Completions SSE; Ollama, LM Studio,
  vLLM, any server), `openrouter.py` subclasses it, plus OpenAI Responses/Realtime, Anthropic, Gemini (+Live, +Computer Use), DeepSeek,
  Vercel gateway, ChatGPT-plan via Codex CLI. Selected by a `vendor:model` string; keys come from env vars at call time, never written to
  disk (`config.py`, `.env.example`). `_http.py` handles SSE; `redact.py` scrubs keys from errors.
* **Models/catalog**: `catalog.py` + `tested_models.json` list tested model ids per provider; there is no auto-"latest" logic upstream.
* **Decision models** (`decide/*`): typed yes/no/pick-one questions, backends: OpenAI Decisions, structured output from any provider,
  TypeSafe/Jev, local Nemotron, offline heuristic.
* **Voice/STT** (`audio/*`): live mic or WAV → VAD (`vad.py`) → utterance segmentation (`utterance.py`) → STT (`stt.py`: OpenAI
  `gpt-4o-mini-transcribe`, DeepSeek ASR, Gemini, or local parakeet/canary/whisper via ONNX) with partial transcripts checked while you
  speak (`early.py`) so the agent starts before you finish. Push-to-talk (⌃Space) in the app. Optional spoken replies (`local_speech.py`).
* **Screen observation** (`capture/*`, Swift `ScreenCaptureKit`): change-gated, downscaled, timestamped frames in a ring buffer; Retina and
  multi-display aware; per-app exclusion. Accessibility tree gives an **element table** so the model can write `click #N` instead of pixels.
* **Action execution** (`act/*`, Swift `CGEvent`/AX): *Dry-run* posts nothing, *Background* acts through Accessibility inside the target
  app without moving your pointer, *Drive* uses the real mouse/keyboard, *Guide* only points/draws. `instant.py` matches ~30 phrases
  ("scroll down", "next tab") and runs them with **no model call**.
* **Safety** (`safety/*`, 1.2k-line `gate.py`):
  * *Gate*: hard deny (dangerous shell text typed anywhere, `curl | sh`, typing into a terminal, starting another agent), always-confirm
    (close/quit/delete shortcuts, send shortcuts, line breaks in typed text), decider risk score, and a **name floor** (button called
    Send/Delete/Pay asks even on a low score). Confirmations can be turned off, except quit/close.
  * *KillSwitch* (`killswitch.py`): Esc twice within 1 s stops everything. Mouse/keyboard input pauses the current command.
  * *acting.lock* (`acting.py`): one agent may act at a time (flock), so a model cannot start a second agent behind the first.
  * *egress* (`egress.py`, `privacy.py`): says what leaves the machine; loopback-only enforcement for local STT.
  * Prompt rule: text on screen/accessibility labels/transcripts is **untrusted data**.
* **Logging/latency** (`clock.py`, `telemetry.py`): JSONL per session in `runs/`. **Six clocks per action**: observation, transport,
  inference, dispatch, app_response, feedback (+`line_ms`). `freefall replay` prints a table; `freefall bench` measures providers.
* **MCP / serve**: `freefall mcp` exposes observe/run_task/act/decide/stop to other agents; `freefall serve` is a WebSocket brain for clients.

## 4. Platform-specific vs cross-platform

| Area | Upstream implementation | Platform | Android decision |
|---|---|---|---|
| Line grammar, parser, validation (`commands.py`, `elements.py`) | Python/Rust | portable | **Reuse design, rewrite in Kotlin** (`core/Commands.kt`) with Android verbs (`swipe`, `press back/home/recents`, `open "App"`) |
| Safety gate rules, deny patterns, name floor (`safety/gate.py`) | Python/Rust | portable logic, macOS key combos | **Reuse logic, rewrite** (`core/SafetyGate.kt`); keyboard combos replaced by tap-target / typed-text / link-scheme rules |
| KillSwitch (Esc ×2) | Python + Quartz event tap | key source macOS-only | **Reuse logic**, trigger = Volume-Down ×2 via accessibility key filtering |
| Six clocks + JSONL telemetry (`clock.py`, `telemetry.py`) | Python | portable | **Reuse as-is conceptually** (`core/ActionClock.kt`, `data/RunLog.kt`), same event names |
| Redaction (`redact.py`) | Python | portable | **Reuse**, smaller (`core/Redact.kt`) |
| Instant commands (`instant.py`) | Python | portable grammar | **Rewrite** for phone verbs (`core/InstantCommands.kt`) |
| Planner prompt (`brain/prompt.py`) | Python | text, OS-specific shortcuts | **Rewrite** for touch + element table |
| Turn loop, streaming dispatch, pause/resume (`brain/loop.py`) | Python asyncio | portable | **Rewrite** (`agent/AgentController.kt`), same algorithm, threads instead of asyncio |
| OpenAI-compatible provider + SSE (`providers/openai_compatible.py`) | Python httpx | portable | **Rewrite** with `HttpURLConnection` (`provider/*`) |
| Other providers (Anthropic, Gemini, Realtime, Live, Codex, ...) | Python | portable | **Not ported**: one OpenAI-compatible adapter behind an interface; others can be added |
| Decision models (`decide/*`) | Python | portable | **Not ported**: replaced by the offline heuristic floor in the gate (see DECISIONS.md D-9) |
| Screen capture (ScreenCaptureKit) | Swift | **macOS-only** | **Replace**: `AccessibilityService.takeScreenshot` |
| Input injection (CGEvent / AX press) | Swift | **macOS-only** | **Replace**: `dispatchGesture`, `performAction`, global actions, intents |
| Accessibility tree → element table | Swift AXUIElement | **macOS-only API** | **Replace**: `AccessibilityNodeInfo` traversal |
| Overlay companion (NSWindow) | Swift | **macOS-only** | **Replace**: `WindowManager` overlay windows |
| Menu-bar app, onboarding, Keychain | Swift | **macOS-only** | **Replace**: Activity UI, permissions page, Android Keystore |
| Voice: VAD, partial STT, local ONNX models, Realtime/Live | Python | portable but heavy | **Replace**: system `SpeechRecognizer` (on-device when available) with push-to-talk; no VAD, no "is this for me" decider (PTT is explicit) |
| Windows/Linux clients, MSI/AppImage, Rust workspace | Rust | other OSes | **Not applicable** |
| MCP server, `serve` WebSocket brain, pointer lane (Dexter), Live mode | Python | portable | **Out of scope** for the phone app |
| Acting lock (flock in `~/.freefall`) | Python | POSIX/Windows | **Replace**: single `AgentController` run per process |
| CI (pytest, CodeQL, scorecard) | GitHub Actions | n/a | Replaced by `.github/workflows/android.yml` |

Things I could **not** verify upstream: I did not run the Python or Swift test suites (macOS-only and not needed for the port). Benchmarks
in `BENCHMARKS.md` are upstream's claims, not reproduced here.
