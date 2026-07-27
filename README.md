# TransI — online-first German ↔ English conversation translator

An Android-only, single-user translation app designed for a family conversation:

```text
microphone → local ASR → authenticated translation service → text + local TTS
                               └→ on-device German/English translation when unavailable
```

The application has no OpenAI key and must never contain one. Online translation is a deliberately separate interface that calls an authenticated service you operate. The device falls back to its local translator when that service is unavailable, times out, or returns an error.

## Current scaffold

- Kotlin + Jetpack Compose Android app (min Android 8 / API 26)
- Direction switching, online-first/offline-only selection, transcript input and result display
- Model-independent interfaces for online translation, local fallback, and speech playback
- Press-and-hold microphone input through Android speech recognition, preferring installed offline recognition models
- An ML Kit on-device translation backup, downloading its language pair on first use
- Runtime online-provider settings: the gateway URL is configured in code and the API key is encrypted with Android Keystore on the device

## Build

```bash
ANDROID_HOME=/opt/android-sdk ./gradlew assembleDebug
```

Use Android Studio's device/emulator support to install the produced debug APK. Before online translation, enter your gateway API key through **Settings**. The initial model is `gpt-5.4-mini`, and Settings keeps it editable if you prefer another supported gateway model. Speech input uses Android's dedicated on-device recognizer when it is available. If it is not, Settings offers an explicitly labelled opt-in to the phone's normal speech service, which may send microphone audio to its provider.

## Provider choices

| Concern | First implementation | Why |
| --- | --- | --- |
| Voice activity detection | Silero VAD through sherpa-onnx | Filters silence and provides usable utterance boundaries. |
| ASR | Android speech recognizer with offline preference; sherpa-onnx/Whisper remains the upgrade path | Gives the first release microphone input without embedding a large model. |
| Translation | ML Kit on-device translation (`de` / `en`) | Simple Android delivery and downloadable language models. |
| TTS | Android `TextToSpeech` with offline downloaded voices | No bundled voice model initially; works with phone accessibility settings. |
| Online translation | Your authenticated proxy → OpenAI Responses API | Preferred path; keeps the API key off the device. |

ML Kit translation is intentionally the initial local translator, not a claim of best linguistic quality. We will measure it with actual family phrases before adding a larger local NMT model.

## Privacy and cloud behaviour

- Default is **Online first, offline backup**. Users can choose **Offline only** before translating.
- Online translation sends only the finished source transcript and language direction—not continuous microphone audio—unless a future setting explicitly changes that.
- Do not log transcripts on the proxy by default.
- The app visibly labels online results and local fallback results, and remains usable without a network connection once offline models are installed.
- Recent translations are kept only in memory for the current app session. **Delete all local app data** clears the encrypted provider credential, settings, transcript, result, and session history.

## Online gateway

The app calls the OpenAI-compatible Chat Completions endpoint at `https://api.theclawbay.com/v1/chat/completions`. Its base URL is intentionally not a secret. The API key is entered after install in **Settings** and encrypted with an Android Keystore key; it is not kept in source code, Gradle configuration, Android resources, or the APK.

The gateway must accept `POST /chat/completions` with a bearer credential, `model`, and chat `messages`, returning the standard `choices[0].message.content` response. Enter the gateway's exact model ID in Settings; the base URL alone does not establish it.

See [PLAN.md](PLAN.md) for the staged implementation plan and acceptance criteria.
