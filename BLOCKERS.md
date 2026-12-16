# BLOCKERS.md

## B-1 "Captus Compute" API could not be verified (OPEN, worked around)

**Goal:** confirm Captus Compute's base URL, auth scheme, `/models` shape and whether it is OpenAI-compatible.

**Approach 1: web search.** Queries `"Captus Compute" API`, `Captus Compute AI inference platform LLM models API key docs`,
`Captus Compute API OpenAI-compatible base URL models`. Results: *CAPTUS* the phylogenomics pipeline (bioinformatics), *Captus SDK* (ID-document capture by FRS Labs),
and nothing describing an LLM inference service called "Captus Compute". Closest *name* hit: **Capy Compute** (`capycompute.com`, "OpenAI-shaped", `https://capycompute.com/v1`,
Bearer `capy_...` keys, upstream model ids like `anthropic/claude-haiku-4.5`, HTTP 402 when out of balance). That is a different name and I cannot tell if it is what you meant.

**Approach 2: probing likely hosts** from the build machine: `captuscompute.com`, `compute.captus.ai`, `docs.captus.ai` (no DNS / no connection); `captus.ai` (a construction-risk
AI product site, no developer API); `api.captus.ai/v1/models` returns an HTML single-page app, not JSON; `capycompute.com/v1/models` is unreachable from the sandbox, and `web_fetch` of it failed.

**Approach 3: look for docs through the fetch tool / alternative domains.** Same result; no OpenAPI/docs page for "Captus Compute" found anywhere.

**Workaround (what shipped):**
* The app speaks the de-facto standard OpenAI-compatible protocol (`GET /models`, `POST /chat/completions`, SSE, `Authorization: Bearer`) through a single `LlmProvider`
  implementation (`provider/OpenAiCompatibleProvider.kt`). If Captus Compute is OpenAI-compatible, enter its base URL (usually ending in `/v1`) and key in **Settings** and it works.
* The base URL is **empty by default** on purpose. I did not pre-fill `capycompute.com`: sending your Captus key to a host nobody confirmed is a credential-leak risk.
* If Captus uses a different protocol (custom auth header, non-SSE streaming, different `/models` shape), only `OpenAiCompatibleProvider` (HTTP) and `ModelCatalog.parse` (list shape) need
  changing; the agent, UI, retry and safety layers depend on the `LlmProvider` interface only.
* Build-time default for the base URL: `./gradlew assembleDebug -Pcaptus.baseUrl=https://.../v1` or env `CAPTUS_BASE_URL` (non-secret only).

**What I need from you to close this:** the real base URL (or docs link). Everything else is already wired.

## B-2 No hardware-accelerated emulator and no physical device in the build sandbox (OPEN)
Approaches tried: (1) hardware-accelerated emulator: `/dev/kvm` does not exist, and the emulator refuses `-accel off`; (2) forced software emulation
(`ANDROID_I_WANT_MY_TCG=yes`) with `-gpu swiftshader_indirect`, `-gpu guest`, `-gpu off`: the emulator binary segfaulted because X11/GL libraries were missing; (3) installed the missing libs
with apt: the AVD (API 30 x86_64) then booted and the APK installed, launched and rendered, but software emulation is so slow that System UI stopped responding and the Android watchdog restarted
`system_server`, so real flows (screenshot, gestures, voice) could not be exercised. Workaround: JVM tests of the whole agent loop against a fake device (59 tests) and a documented on-device checklist
in TESTING.md. Closing this needs a physical phone or a KVM-capable runner (e.g. a GitHub-hosted runner with `reactivecircus/android-emulator-runner`).
