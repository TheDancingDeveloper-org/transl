# Build plan

## Product boundary

One Android user, German ↔ English, turn-based conversation flow. The first release is **not** simultaneous interpreting: the user taps to speak, sees the recognised source text, then hears the translated result. Online translation through the user's authenticated service is the normal path; on-device translation is the resilient backup and can be selected explicitly for offline-only use.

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

1. [x] Create the authenticated translation client, including a bounded request timeout and encrypted runtime credential storage. The gateway model default is `gpt-5.4-mini` and remains editable.
2. [x] Integrate press-and-hold speech input using Android's recognizer with an explicit offline preference. A bundled German/English Whisper model remains a quality upgrade.
3. [x] Add push-to-talk recording through the recognizer; the recognizer owns the device audio sample rate and utterance boundary.
4. [x] Replace the local translation placeholder with ML Kit downloaded German/English models.
5. [x] Add Android `TextToSpeech`, preferring installed offline voices and correctly selecting `de-DE` / `en-US`.
6. Add online/offline availability, model download state, clear failures, and retry controls.

**Done when:** when online, a user can speak a 5–15 second German or English phrase, inspect/correct its transcript, translate it through their authenticated service, and replay the result. With airplane mode enabled, the same flow uses downloaded offline models.

## Phase 2 — conversation-quality UX

1. [x] Make the microphone control press-and-hold with live listening state and cancel.
2. Pause recognition during speaker output; support headset/Bluetooth routing.
3. [x] Add transcript editing before translation, replay, copy, and a local-only recent-history list.
4. [x] Add a settings screen for speech rate, online model, and data deletion. Direction remains on the main screen.
5. Test noisy rooms, interruptions, long German compounds, and colloquial family phrases.

**Done when:** a non-technical user can hold a short two-person conversation without needing to understand app internals.

## Phase 3 — authenticated translation service

1. Create a small authenticated proxy you control; store the OpenAI key only there.
2. Define `POST /v1/translate` accepting `{ text, sourceLanguage, targetLanguage }` and returning a corrected translation plus model metadata.
3. Implement `CloudTranslationService`, timeouts, authentication, and graceful local fallback.
4. Use a text translation prompt that preserves meaning, names, tone, and uncertainty; do not invent context.
5. Add a cloud-use indicator, request size cap, and test fixture/evaluation phrases.

**Done when:** online-first translation works through the authenticated service, an offline device remains functional, and no API key appears in the APK, Git history, build logs, or Android resources.

## Phase 4 — quality gate and release

1. Establish a 100+ utterance German/English evaluation set from realistic family scenarios.
2. Compare online and offline translation for accuracy, latency, and unwanted meaning changes.
3. Test permissions, model-download recovery, background/foreground audio handling, and speaker feedback loops.
4. Add unit tests for routing and UI tests for the main translation path.
5. Sign a private release APK and install it on the target phone.

## Decisions deliberately deferred

- Auto language detection
- Always-on / simultaneous bidirectional translation
- Bundled Piper TTS voices
- Saving or syncing conversation history
- Sending audio to a cloud provider

These add complexity without being necessary to validate the core family-conversation workflow.
