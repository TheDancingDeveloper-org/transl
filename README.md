# Transl — online-first German ↔ English conversation translator

An Android-only German ↔ English translator designed for long-running, multi-speaker room and two-person conversations.

```text
Fast local room mode (Architecture 2 — recommended, works with OpenRouter, DeepSeek, Custom & Offline):
  silent AudioRecord (MIC + AGC) → Silero VAD v5 → 3D-Speaker CAM++ neural embeddings + Parakeet-TDT-0.6B-v3-int8 DE/EN ASR (on-device)
    → instant transcript + speaker badge (~300–450 ms) → fast text translation (OpenRouter / DeepSeek / Custom / ML Kit)

Fallback room audio mode (OpenRouter native audio, before Parakeet download):
  silent AudioRecord → adaptive VAD + WAV clip → OpenRouter (google/gemini-3.1-flash-lite) → diarized DE ↔ EN turns + optional TTS

Single-turn / hold-to-speak mode:
  microphone → Android speech recognizer (API 33+ locale matching & download) → translation service / ML Kit backup → text + device TTS
```

The application has no bundled API key and must never contain one. Online translation is a deliberately separate interface that calls an authenticated service you operate. The device falls back to its local ML Kit translator for text turns when that service is unavailable, times out, or returns an error.

## What it does today

- Kotlin + Jetpack Compose Android app (Android 8 / API 26 or newer).
- **Fast on-device room front-end (`sherpa-onnx`, Architecture 2):**
  - **Silero VAD v5** (bundled in APK): rejects music, applause, and room noise while detecting clean speech boundaries silently via `AudioRecord` (zero system beeps).
  - **3D-Speaker CAM++ neural speaker embeddings** (bundled in APK) + online cosine-similarity clustering: tracks multiple speakers (`Speaker 1`, `Speaker 2`, …) locally on-device with short-clip protection and **tap-to-rename speaker chips**.
  - **Parakeet-TDT-0.6B-v3-int8 multilingual DE/EN ASR** (~464 MB one-tap in-app download): transcribes German and English on-device in ~300–450 ms, showing the source transcript immediately while fast text-only translation (~0.8–1.1 s, ~10× cheaper than audio-LLM REST) fills in the translation. Works across **OpenRouter**, **DeepSeek**, **Custom**, and **Offline only**.
  - **Overlap deduplication & live growing bubbles:** trims repeated words across chunk boundaries and coalesces same-speaker continuations into clean bubbles.
- **Fallback live room audio mode (OpenRouter native audio):** before downloading the local Parakeet model, OpenRouter users still get automatic DE ↔ EN multi-speaker room audio via `google/gemini-3.1-flash-lite`.
- **Single-turn / push-to-talk mode:** Android `SpeechRecognizer` with Android 13+ `checkRecognitionSupport` / `triggerModelDownload`, regional locale matching, and partial-transcript rescue.
- A scrollable conversation timeline with source and translated text grouped into attributed speaker turns (up to 100 session-only turns).
- Optional **Auto voice** mode that speaks each translation and pauses microphone capture until playback finishes.
- Direction switch, editable transcript, online-first or offline-only routing, and result replay/copy.
- ML Kit on-device German/English translation backup. Its language-pair model downloads on first use.
- Android Text-to-Speech, with `de-DE` or `en-US` selected to match the result language.
- Runtime API key storage encrypted by Android Keystore; no key is packaged with the app.

## Install and set up

1. Download the latest `app-debug.apk` from [GitHub Releases](https://github.com/TheDancingDeveloper-org/transl/releases).
2. On the phone, allow the browser or file manager that downloaded it to install unknown apps, then install the APK. New versions can be installed over earlier versions from this project.
3. Open **Settings**, choose a provider preset (**DeepSeek**, **OpenRouter**, or **Custom**), enter your API key, and tap **Test connection** to verify before saving.
   - **DeepSeek (default):** calls `https://api.deepseek.com/v1` with `deepseek-chat` directly using your DeepSeek API key.
   - **OpenRouter:** calls `https://openrouter.ai/api/v1`, defaulting to `google/gemini-3.1-flash-lite` (fast, low-latency European language translation). Other good low-latency options on OpenRouter include `deepseek/deepseek-v4-flash` and `tencent/hy-mt2-30b-a3b`.
   - **Custom:** any OpenAI-compatible `/v1` Chat Completions endpoint and model ID.
4. For a single turn, hold **Hold to speak**, review or edit the transcript, then press **Translate**.
5. For a flowing two-person exchange, choose the first speaker and press **Start live conversation**. The app translates after each natural pause, keeps the screen awake while live, and alternates between German and English. Turn on **Auto voice** to read each result aloud.

## Live conversation behaviour

Live mode is hands-free after it starts, but is still turn-based rather than simultaneous. Android's speech recognizer decides when an utterance has ended. Transl then translates that completed text and starts a new recognition turn in the other language. When Auto voice is enabled, microphone recognition stays paused while Text-to-Speech is playing so the app does not transcribe its own output.

Use **Swap speaker** if the next person is not the automatically selected language side. The conversation remains in memory only and can be cleared from the main screen.

## Speaker names and voice identity

Settings allows a name to be assigned to each language side, for example Anna for German and Ben for English. Each conversation turn captures that label when it is created.

This is deterministic attribution, not biometric voice identification. Android's current `SpeechRecognizer` API returns transcript text but does not expose speaker embeddings or diarized audio segments to this app. Reliable recognition of a particular enrolled person would require a different audio pipeline with speaker diarization plus voice enrollment/verification, explicit consent, secure embedding storage, and an Unknown/ambiguous result. That is feasible as a later feature, but it should not be presented as reliable identity from the current phone recognizer—especially in noisy rooms, with overlapping speech, or with replayed/imitated voices.

The application requests microphone permission the first time it starts. If permission was denied, enable it under the Android app permissions screen and reopen the app.

## Speech recognition setup and troubleshooting

Android’s language list and its on-device speech-recognition models are separate system features. Adding German or English as a phone language does **not** guarantee the phone provides an offline recognizer for it.

The default recognition mode uses Android’s dedicated on-device recognizer. If tapping the microphone immediately reports that on-device speech recognition is unavailable, or that the language is not installed:

1. Look in the phone’s **Language & input**, **Speech services**, or **On-device speech recognition** settings and download German and English recognition data if the phone provides this option.
2. If your phone does not offer compatible on-device recognition, open the app’s **Settings** and enable **Use phone speech service instead of on-device recognition**.
3. Save Settings and try again. This option intentionally selects the phone’s normal recognizer; depending on the manufacturer and service, that recognizer may use the network and may send microphone audio to its provider.

If speech recognition still fails, the error message includes the Android cause where the platform exposes it. Typing directly into the transcript box remains a fully supported fallback.

## Conversation recording and upload (tuning data)

Off by default. In **Settings → Conversation recording**, turn on **Record conversations** to save every live utterance for replaying and tuning ASR and translation. Only record people who have agreed to it. The live bar shows **● REC** (and the number of queued items) while a recorded conversation is running.

- **What is saved:** one 16 kHz mono 16-bit WAV per utterance plus a JSON sidecar (`schema: transl.utterance.v1`). The sidecar holds the conversation ID, utterance index, timestamps, capture mode, speaker, the ASR engine, transcript, detected language and latency, every translation turn (languages, text, online/offline origin, fallback reason), the processing mode, model and provider host, mic sensitivity, VAD threshold and input gain, and the app version. In local Parakeet mode the WAV is the VAD segment that went to ASR. In OpenRouter room mode it is the clip that was sent.
- **Durable queue:** items are written to `filesDir/recordings/queue/` (the WAV first, then the sidecar, each through an atomic rename), so a crash or being offline loses nothing. A sidecar marks the item as complete.
- **Upload:** turn on **Upload to S3 storage**. A background loop PUTs `<prefix><conversation-id>/<nnnnn>.wav` and then `.json` with AWS SigV4 signing (no SDK). After a failure it retries with exponential backoff (15 s doubling to 15 min); it also retries every minute and right after a new recording or **Upload now**. An item counts as uploaded once both objects are confirmed. It is then deleted, or moved to `recordings/uploaded/` when **Delete from phone after upload** is off. **Delete local data** removes all recordings and resets these settings.
- **Defaults** match the homelab Garage (ops `apps/garage`): endpoint `http://winrarhost1:30887` (NodePort on winrarhost1, reached over Tailscale), region `garage`, bucket `transl-recordings`, prefix `conversations/`, path-style addressing. Cleartext HTTP is allowed only for `winrarhost1` and `*.ts.net` (see `res/xml/network_security_config.xml`), because WireGuard already encrypts tailnet traffic. Use the MagicDNS name, not the tailnet IP. The secret key is stored encrypted with an Android Keystore key.

## Build

```bash
ANDROID_HOME=/opt/android-sdk ./gradlew assembleDebug
```

The release asset is a debug-signed APK intended for direct sideloading. It is not distributed through Google Play.

## Provider choices

| Concern | First implementation | Why |
| --- | --- | --- |
| Voice activity detection | Android speech recognizer | The platform service currently owns utterance boundaries. |
| ASR | Android on-device recognizer, with explicit phone-service fallback | Gives the first release microphone input without embedding a large model. |
| Translation | ML Kit on-device translation (`de` / `en`) | Simple Android delivery and downloadable language models. |
| TTS | Android `TextToSpeech` with offline downloaded voices | No bundled voice model initially; works with phone accessibility settings. |
| Online translation | Configured OpenAI-compatible gateway | Preferred path; the credential is entered after installation, not bundled. |

ML Kit translation is intentionally the initial local translator, not a claim of best linguistic quality. We will measure it with actual family phrases before adding a larger local NMT model.

## Privacy and cloud behaviour

- Default is **Online first, offline backup**. Users can choose **Offline only** before translating.
- When using **OpenRouter** with an audio-capable model (default `google/gemini-3.1-flash-lite`) in **Live conversation** mode, short VAD-segmented spoken WAV clips (plus known speaker labels and recent conversation context) are sent to OpenRouter for automatic DE ↔ EN transcription, diarization, and translation.
- When using **DeepSeek** (`deepseek-chat`), **Hold to speak**, or typed turns, online translation sends only each finished source transcript and direction—not microphone audio.
- On-device speech recognition keeps microphone audio on-device to the extent guaranteed by the installed Android recognition service. Enabling the explicit **phone speech service** fallback may send audio to that service’s provider.
- Do not log transcripts on the proxy by default.
- The app visibly labels online results and local fallback results, and remains usable without a network connection once offline models are installed.
- Conversation turns and speaker profiles are kept only in memory for the current app session. **Delete all local app data** clears the encrypted provider credential, settings, transcript, result, speakers, and session history.

## Online gateway

The app calls an OpenAI-compatible Chat Completions endpoint (`POST <baseUrl>/chat/completions`). Its base URL is configurable in **Settings** with presets for **DeepSeek** (`https://api.deepseek.com/v1`, default `deepseek-chat`), **OpenRouter** (`https://openrouter.ai/api/v1`, default `google/gemini-3.1-flash-lite`), or any **Custom** OpenAI-compatible gateway. The API key is entered after install in **Settings** and encrypted with an Android Keystore key; it is not kept in source code, Gradle configuration, Android resources, or the APK.

The endpoint must accept `POST /chat/completions` with a bearer credential, `model`, and chat `messages`, returning the standard `choices[0].message.content` response. Use **Test connection** in Settings to check latency and credentials before saving.

See [PLAN.md](PLAN.md) for the staged implementation plan and acceptance criteria.
