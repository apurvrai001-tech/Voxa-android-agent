# Voxa — Voice-First GenUI Android Assistant

Voxa is a native Android (**Kotlin + Jetpack Compose**) assistant paired with a self-hosted **FastAPI** open-source model backend (Ollama, OpenAI-compatible vLLM / llama.cpp, ensemble scoring, and deterministic rule fallback). Every request renders as the **exact interactive UI component** the intent calls for (`VoxaContract`), backed by Android `TextToSpeech` spoken summaries, first-run onboarding, and per-step consented device automation.

---

## Standalone Android APK (No LLM Download Required)

- **Download:** [`releases/voxa-android-independent.apk`](releases/voxa-android-independent.apk)
- **Independent Open-Source Use:** Installs and runs directly on Android (API 26+) with zero local LLM download required. When no self-hosted backend is connected, Voxa automatically uses its built-in on-device assistant responses and Android `TextToSpeech` fallback (`FallbackSpeechPlayer`), while optionally supporting any self-hosted FastAPI/Ollama/OpenAI-compatible endpoint in **Preferences**.

---

## Stack & Architecture

- **Android Client (`app/`, Min SDK 26 / Target SDK 35):**
  - **UI & GenUI Stage:** Jetpack Compose + Material 3 (`VoxaApp.kt`, `VoxaHome.kt`, `VoxaStage.kt`, `VoxaTheme.kt`), 7 strict `ResponseKind` views (`QUICK_ANSWER`, `PLAN`, `COMPARISON`, `DRAFT`, `FOCUS_TIMER`, `SCREEN_GUIDE`, `CLARIFY`), and `ActivationVisual` water-orb drop animation.
  - **Speech Output:** Provider-agnostic `SpeechPlayer` interface (`SpeechPlayback.kt`) backed by Android's built-in `TextToSpeech` (`AndroidTtsPlayer`), coordinated outside Compose rendering via `SpeechPlaybackCoordinator` (one summary per stable `replyId`, `QUEUE_FLUSH` interruption, stale-callback filtering).
  - **On-Device Actions:** `AgentCommands` + `AgentRunner` + `VoxaControlService` (Accessibility) + `Sender` (SMS/Contacts/Intents), strictly gated by one-step-per-*Allow* user consent and connected-app allowlisting (`ConnectionsStore`).
  - **Personalization:** `VoxaPersonalization` infers high-level categories only from apps explicitly connected by the user when opted in.
- **Backend (`backend/`, Python 3.12+ / FastAPI):**
  - **Orchestrator:** `MultiModelOrchestrator` (`providers.py`) supporting Ollama, OpenAI-compatible servers (`vLLM`, `llama.cpp`), `ensemble` scoring, and deterministic `RuleFallbackEngine` with Levenshtein-1 typo recovery and an O(1) LRU + TTL response cache.
  - **Security:** Explicit CORS allowlist, security headers (`nosniff`, `DENY`, `no-store`, `no-referrer`, `CSP`), 32 KB body cap, sliding-window rate limiter, optional `VOXA_API_TOKEN` bearer auth, SSRF scheme/redirect guards, and `<user_utterance>` prompt-injection delimiters.

---

## First-Run Onboarding & Spoken Replies

- **First-Run Onboarding:** Launches automatically for new users (`onboarded == false`), starting with `"Help me plan my study session."`, offering typed input, voice input (where supported), and **Skip**. Completion persists **only** on finish or skip. Returning users can replay it via **Preferences → Replay introduction**.
- **Spoken Replies:** `SpeechPlaybackCoordinator` speaks `spokenSummary` (or the first complete visible sentence if summary is empty, skipping raw JSON and metadata) once per completed reply ID, stops on overlay dismissal/cancellation, and interrupts cleanly on newer replies.

---

## Wake-Word Compatibility & Microphone Behavior

- **System-Managed Path Preferred (`SystemHotword.kt`):**
  - When a device grants Voxa `RoleManager.ROLE_ASSISTANT` **and** `android.permission.CAPTURE_AUDIO_HOTWORD` (`VoiceInteractionService` enrollment), Voxa uses the system-managed hotword path: zero Voxa-owned idle mic streams, zero pre-trigger audio, and command capture starts only after a verified system wake event.
- **Explicit Off-by-Default Fallback (`Always listen for “Hey Voxa”`):**
  - On devices without system-managed custom-phrase enrollment (including `VoxaPreview` `sdk_gphone64_arm64`, Android 15 / API 35), Voxa offers an explicit **off-by-default** toggle in **Preferences**. It never enables silently.
  - Enabling requires confirming an in-context disclosure and granting `RECORD_AUDIO`. While active, `VoxaWakeService` runs as a `FOREGROUND_SERVICE_MICROPHONE` with an ongoing notification and **Stop** action.
  - Idle audio is processed strictly in memory by `LocalWakeDetector` (never saved, uploaded, or passed to transcription). Wake detection pauses during command capture and spoken TTS playback, and stops immediately on opt-out, notification **Stop**, or permission revocation.
  - Android OEMs may still restrict background or lock-screen microphone capture; if denied or blocked, typed input remains available and Preferences shows that the wake phrase is inactive.

---

## Internet & Hosted Backend Requirements

- **Clean Install Behavior:** Remote backends must use `https://` (`http://` is restricted in `network_security_config.xml` and `VoxaBackendClient.validateBackendUrl` to loopback/emulator hosts `10.0.2.2`, `127.0.0.1`, `localhost`).
- **No Hosted Endpoint Bundled:** No production hosted HTTPS Voxa backend URL is currently deployed in this repository; without a reachable backend, Voxa displays an offline/backend-unavailable notice and responds using local on-device fallback data.
- **Secrets:** API keys/tokens (`VOXA_API_TOKEN`) stay server-side or in user-configured runtime headers—never committed to source control.

---

## APK Installation, Contributor Setup & Backend Config

### Install APK
```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```
*(Use `-r` to preserve existing app data.)*

### Run FastAPI Backend Locally
```bash
cd backend
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
VOXA_ENV=production VOXA_RATE_LIMIT_PER_MIN=120 uvicorn main:app --host 0.0.0.0 --port 8000
```
Or with Docker Compose:
```bash
cd backend && docker compose up --build
```
Optional environment variables:
- `OLLAMA_URL=http://localhost:11434`
- `OPENAI_COMPAT_URL=http://localhost:8001/v1`
- `VOXA_API_TOKEN=<shared-secret>`
- `VOXA_CORS_ORIGINS=http://localhost,http://127.0.0.1,http://10.0.2.2`

### Build & Test Commands
```bash
# Backend (74 deterministic tests: API, usability, A/B, personalization, Security+)
cd backend && OLLAMA_URL=http://127.0.0.1:19999 OPENAI_COMPAT_URL=http://127.0.0.1:19998/v1 .venv/bin/pytest -v

# Android JVM unit tests (32 test methods) + Debug & Signed Release APKs
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

---

## Verification Status

| Area | Verified | Pending / Device-Specific |
| :--- | :--- | :--- |
| **Backend `pytest` (74 tests)** | Passed (`test_api`, `test_usability_ab`, `test_security`, `test_personalization`) | Hosted HTTPS deployment URL pending |
| **Android JVM unit tests (32 methods)** | Passed (`AgentCommands`, `GameRules`, `IntentRouter`, `Personalization`, `SecurityHardening`, `SpeechPlayback`, `UsabilityAndRouting`, `WakeWordAndTiming`) | — |
| **Android Debug & Release R8 Builds** | Passed (`assembleDebug`, `assembleRelease` with ProGuard/R8) | — |
| **TTS Playback (`VoxaPreview`)** | `SpeechPlaybackCoordinator` lifecycle verified in unit tests & `logcat`; `GoogleTTS.apk` (`libtts_android.so`) crashes natively on Android 15 arm64 emulator image | Audible `TextToSpeech` playback on a physical Android device |
| **System `"Hey Voxa"` Wake Word** | Verified `VoxaPreview` lacks `ROLE_ASSISTANT` & `CAPTURE_AUDIO_HOTWORD`; zero idle mic when off | Physical OEM/system-privileged device verification |
| **Fallback `"Always listen"` Mode** | Off by default; explicit consent dialog, notification **Stop**, and `LocalWakeDetector` unit tests pass | Physical-device false-accept, background, and lock-screen behavior |

---

## Documentation Guides

- [Architecture Guide](docs/ARCHITECTURE.md)
- [Backend & LLM Setup](docs/BACKEND_SETUP.md)
- [Voice & Testing Guide](docs/VOICE_AND_TESTING.md)
- [Security Hardening Guide](docs/SECURITY.md)
