# Build plan

## Product boundary

One Android device, German ↔ English, utterance-based conversation flow. Live conversation repeatedly captures, translates, and optionally speaks natural turns, but it is **not** overlapping or simultaneous interpreting. Online translation through the user's authenticated service is the normal path; on-device translation is the resilient backup and can be selected explicitly for offline-only use.

## Phase 0 — foundation (complete)

- [x] Compose project and debug build path
- [x] Local-first provider interfaces and cloud boundary
- [x] Basic manual-input translator screen
- [x] No client-side secret configuration

## Phase 0 — scaffold cleanup (before Phase 1 starts)

- [x] Wire `SpeechSynthesizer` into the ViewModel/UI (currently declared but unused/uninjected).
- [x] Replace the plain "Hold to speak" click `Button` with an actual press-and-hold control, or rename it until Phase 2's real press-and-hold lands.
- [x] Handle a denied `RECORD_AUDIO` permission result by setting `ConversationState.Failure` instead of silently swallowing it.
- [x] Add `app/src/test` and `app/src/androidTest` scaffolding now so Phase 1+ work has somewhere to land tests, rather than bolting it on at Phase 4.
- [x] Reshape the online translation response from nullable text to a small result type (success / timeout / error) ahead of service integration, so the app routes reliably to the offline backup.

## Phase 1 — online-first vertical slice with offline backup

1. [x] Create the authenticated translation client, including a bounded request timeout and encrypted runtime credential storage. Provider base URL and model are configurable in Settings (defaulting to direct DeepSeek `deepseek-chat`, with presets for OpenRouter and custom OpenAI-compatible gateways).
2. [x] Integrate press-and-hold speech input using Android's dedicated on-device recognizer, with an explicit opt-in to the phone speech service when local recognition fails. A bundled German/English Whisper model remains a quality upgrade.
3. [x] Add push-to-talk recording through the recognizer; the recognizer owns the device audio sample rate and utterance boundary.
4. [x] Replace the local translation placeholder with ML Kit downloaded German/English models.
5. [x] Add Android `TextToSpeech`, preferring installed offline voices and correctly selecting `de-DE` / `en-US`.
6. [x] Add clear online/offline speech availability failures, an explicit privacy-labelled phone-service fallback, and retry by press-to-talk. ML Kit model download progress remains to be surfaced.

**Done when:** when online, a user can speak a 5–15 second German or English phrase, inspect/correct its transcript, translate it through their authenticated service, and replay the result. With airplane mode enabled, the same flow uses downloaded offline models.

## Phase 2 — conversation-quality UX

1. [x] Make the microphone control press-and-hold with live listening state and clear failures.
2. Pause recognition during speaker output; support headset/Bluetooth routing.
3. [x] Add transcript editing before translation, replay, copy, and a local-only recent-history list.
4. [x] Add a settings screen for speech rate, online model, and data deletion. Direction remains on the main screen.
5. Test noisy rooms, interruptions, long German compounds, and colloquial family phrases.

**Done when:** a non-technical user can hold a short two-person conversation without needing to understand app internals.

## Phase 3 — authenticated translation service

1. [x] Support configurable OpenAI-compatible gateways (defaulting to direct DeepSeek `https://api.deepseek.com/v1`, with one-tap presets for OpenRouter `https://openrouter.ai/api/v1` and custom endpoints); the provider credential is entered after install and encrypted on-device.
2. [x] Use the standard Chat Completions request/response contract with a user-selectable model.
3. [x] Implement `CloudTranslationService`, bounded connection/read timeouts, runtime authentication, and graceful local fallback.
4. [x] Use a translation-only prompt that preserves meaning, names, tone, and uncertainty.
5. [x] Add an online-result indicator and a local-fallback reason. Request size limits and a formal evaluation fixture remain future work.

**Done when:** online-first translation works through the authenticated service, an offline device remains functional, and no API key appears in the APK, Git history, build logs, or Android resources.

## Phase 4 — quality gate and release

1. Establish a 100+ utterance German/English evaluation set from realistic family scenarios.
2. Compare online and offline translation for accuracy, latency, and unwanted meaning changes.
3. Test permissions, model-download recovery, background/foreground audio handling, and speaker feedback loops.
4. Add unit tests for routing and UI tests for the main translation path.
5. Sign a private release APK and install it on the target phone.

## Phase 2.5 — continuous conversation uplift (complete)

1. [x] Replace the single-result/recent-history layout with a scrollable, 100-turn conversation timeline.
2. [x] Add language-side participant names and capture the selected identity on every turn.
3. [x] Add live mode: recognise a natural utterance, translate it, alternate direction, and resume recognition automatically.
4. [x] Add user-controlled automatic TTS and wait for playback completion before resuming the live microphone.
5. [x] Preserve manual transcript editing, push-to-talk, replay, copying, cloud/offline routing, and session-only storage.

## Decisions deliberately deferred

- Auto language detection
- Simultaneous/overlapping bidirectional interpretation
- Biometric voice enrollment, diarization, and speaker verification
- Bundled Piper TTS voices
- Saving or syncing conversation history
- Sending audio to a cloud provider

These add complexity without being necessary to validate the core family-conversation workflow.
