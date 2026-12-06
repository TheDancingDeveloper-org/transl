#!/usr/bin/env python3
"""
Benchmark harness for Transl's live room audio pipeline against a real German YouTube conversation.

Default video: https://www.youtube.com/watch?v=hhuNW1COrSM
("14 Min. Conversation in Slow German | Super Easy German 264")

Capabilities:
  1. Downloads & caches the YouTube audio (16 kHz mono PCM16 WAV) and German captions via yt-dlp + ffmpeg.
  2. Benchmarks BOTH the legacy v0.4.0 VAD and the new minimum-statistics fast-to-live VAD across
     realistic Android phone acoustic profiles (direct, near speaker, across desk, quiet far TV -20 dB,
     very quiet room -26 dB, noisy café/fan hum, and pure silence).
  3. Measures speech coverage, clip count, time-to-first-clip, p50/p95 clip interval (live responsiveness),
     false-trigger rate on silence/hum, and alignment against the video's German captions.
  4. Optional live OpenRouter end-to-end test (--live, reading OPENROUTER_API_KEY from env or --api-key):
     sends segmented WAV clips (with peak normalization) to google/gemini-3.1-flash-lite and measures
     real HTTP round-trip latency, transcription/translation output, and multi-speaker diarization.

Usage:
  uv run --with yt-dlp --with imageio-ffmpeg tools/bench_live.py
  uv run --with yt-dlp --with imageio-ffmpeg tools/bench_live.py --seconds 120
  OPENROUTER_API_KEY=sk-or-... uv run --with yt-dlp --with imageio-ffmpeg tools/bench_live.py --live --seconds 45 --gain 0.10
"""

from __future__ import annotations

import argparse
import base64
import collections
import io
import json
import math
import os
import random
import struct
import subprocess
import sys
import time
import urllib.error
import urllib.request
import wave
from dataclasses import dataclass, field
from pathlib import Path

DEFAULT_URL = "https://www.youtube.com/watch?v=hhuNW1COrSM"
DEFAULT_VIDEO_ID = "hhuNW1COrSM"
SAMPLE_RATE = 16_000
FRAME_SAMPLES = 320  # 20 ms at 16 kHz


@dataclass
class Clip:
    emit_time_s: float
    start_time_s: float
    duration_ms: int
    speech_ms: int
    noise_floor_rms: float
    wav_bytes: bytes = field(repr=False, default=b"")


def compute_rms(samples: list[int] | tuple[int, ...]) -> float:
    if not samples:
        return 0.0
    total = 0.0
    for s in samples:
        total += s * s
    return math.sqrt(total / len(samples))


def encode_wav_pcm16_mono(
    samples: list[int],
    sample_rate: int = SAMPLE_RATE,
    normalize_target_peak: int = 0,
    max_gain: float = 10.0,
) -> bytes:
    if normalize_target_peak > 0 and samples:
        peak = max(abs(s) for s in samples)
        if 0 < peak < 12_000:
            scale = min(max_gain, normalize_target_peak / float(peak))
            if scale > 1.1:
                samples = [max(-32768, min(32767, int(round(s * scale)))) for s in samples]
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(sample_rate)
        w.writeframes(struct.pack(f"<{len(samples)}h", *samples))
    return buf.getvalue()


class LegacyV040Segmenter:
    """Exact mirror of v0.4.0 AdaptiveSpeechSegmenter for A/B comparison."""

    def __init__(self) -> None:
        self.noise_floor = 220.0
        self.min_nf = 100.0
        self.max_nf = 1200.0
        self.min_speech = 450.0
        self.min_cont = 300.0
        self.s_mult = 2.5
        self.c_mult = 1.7
        self.alpha = 0.08
        self.in_speech = False
        self.pre_roll: collections.deque[list[int]] = collections.deque(maxlen=16)
        self.onset_frames: list[list[int]] = []
        self.active_frames: list[list[int]] = []
        self.onset_ms = 0
        self.active_ms = 0
        self.speech_ms = 0
        self.trail_ms = 0
        self.flashes = 0

    def process_frame(self, frame: list[int], t_s: float) -> Clip | None:
        r = compute_rms(frame)
        dur = 20
        if not self.in_speech:
            st = max(self.min_speech, self.noise_floor * self.s_mult)
            if r >= st:
                if r <= self.max_nf:
                    self.noise_floor = max(self.min_nf, min(self.max_nf, (1 - self.alpha) * self.noise_floor + self.alpha * r))
                self.onset_frames.append(frame)
                self.onset_ms += dur
                if self.onset_ms >= 120:
                    self.in_speech = True
                    self.active_frames = list(self.pre_roll) + self.onset_frames
                    self.active_ms = len(self.active_frames) * dur
                    self.speech_ms = self.onset_ms
                    self.trail_ms = 0
                    self.pre_roll.clear()
                    self.onset_frames = []
                    self.onset_ms = 0
                    self.flashes += 1
            else:
                for f in self.onset_frames:
                    self.pre_roll.append(f)
                self.onset_frames = []
                self.onset_ms = 0
                self.noise_floor = max(self.min_nf, min(self.max_nf, (1 - self.alpha) * self.noise_floor + self.alpha * r))
                self.pre_roll.append(frame)
            return None

        self.active_frames.append(frame)
        self.active_ms += dur
        ct = max(self.min_cont, self.noise_floor * self.c_mult)
        if r >= ct:
            self.speech_ms += dur
            self.trail_ms = 0
            if r <= self.max_nf:
                self.noise_floor = max(
                    self.min_nf,
                    min(self.max_nf, (1 - self.alpha * 0.25) * self.noise_floor + (self.alpha * 0.25) * r),
                )
        else:
            self.trail_ms += dur
            if self.trail_ms >= 200:
                self.noise_floor = max(
                    self.min_nf,
                    min(self.max_nf, (1 - self.alpha * 0.5) * self.noise_floor + (self.alpha * 0.5) * r),
                )

        hit_hard = self.active_ms >= 15000
        hit_soft = self.active_ms >= 10000 and self.trail_ms >= 300
        hit_end = self.trail_ms >= 850
        if hit_hard or hit_soft or hit_end:
            clip = None
            if self.speech_ms >= 350:
                excess = max(0, self.trail_ms - 200)
                drop = excess // dur
                kept = self.active_frames[: max(1, len(self.active_frames) - drop)]
                flat = [s for fr in kept for s in fr]
                clip = Clip(
                    emit_time_s=t_s,
                    start_time_s=max(0.0, t_s - len(kept) * 0.02),
                    duration_ms=len(kept) * dur,
                    speech_ms=self.speech_ms,
                    noise_floor_rms=self.noise_floor,
                    wav_bytes=encode_wav_pcm16_mono(flat),
                )
            self.in_speech = False
            self.active_frames = []
            self.active_ms = self.speech_ms = self.trail_ms = 0
            return clip
        return None


class FastLiveSegmenter:
    """
    Minimum-statistics noise-floor VAD + fast-to-live clause chunker.
    Mirrors the v0.4.1 Kotlin AdaptiveSpeechSegmenter design.
    """

    def __init__(
        self,
        min_noise_floor_rms: float = 20.0,
        max_noise_floor_rms: float = 1200.0,
        initial_noise_floor_rms: float = 80.0,
        min_speech_rms: float = 85.0,
        min_continue_rms: float = 55.0,
        speech_mult: float = 2.2,
        continue_mult: float = 1.45,
        onset_ms: int = 80,
        min_clip_speech_ms: int = 260,
        end_silence_ms: int = 360,
        trailing_keep_ms: int = 140,
        soft_max_ms: int = 2200,
        soft_split_silence_ms: int = 120,
        max_clip_ms: int = 4000,
        overlap_keep_ms: int = 200,
        window_frames: int = 100,
    ) -> None:
        self.min_nf = min_noise_floor_rms
        self.max_nf = max_noise_floor_rms
        self.noise_floor = initial_noise_floor_rms
        self.min_speech = min_speech_rms
        self.min_cont = min_continue_rms
        self.s_mult = speech_mult
        self.c_mult = continue_mult
        self.onset_limit_ms = onset_ms
        self.min_clip_speech_ms = min_clip_speech_ms
        self.end_silence_ms = end_silence_ms
        self.trailing_keep_ms = trailing_keep_ms
        self.soft_max_ms = soft_max_ms
        self.soft_split_silence_ms = soft_split_silence_ms
        self.max_clip_ms = max_clip_ms
        self.overlap_keep_ms = overlap_keep_ms

        self.rms_window: collections.deque[float] = collections.deque(maxlen=window_frames)
        self.pre_roll: collections.deque[list[int]] = collections.deque(maxlen=15)  # 300 ms
        self.onset_frames: list[list[int]] = []
        self.active_frames: list[list[int]] = []
        self.in_speech = False
        self.onset_ms = 0
        self.active_ms = 0
        self.speech_ms = 0
        self.trail_ms = 0
        self.flashes = 0

    def _update_noise_floor(self, r: float) -> None:
        self.rms_window.append(r)
        if len(self.rms_window) == 1:
            if r <= self.max_nf:
                self.noise_floor = max(self.min_nf, min(self.max_nf, r))
            return
        if len(self.rms_window) < 15:
            # Fast startup calibration using running minimum so room hum doesn't false-trigger
            # while immediate loud speech (> max_nf) still triggers immediately.
            low = min(self.rms_window)
            if low <= self.max_nf:
                target = max(self.min_nf, min(self.max_nf, low))
                self.noise_floor = 0.7 * self.noise_floor + 0.3 * target
            return
        ordered = sorted(self.rms_window)
        p10 = ordered[int(len(ordered) * 0.10)]
        target = max(self.min_nf, min(self.max_nf, p10))
        alpha = 0.15 if target < self.noise_floor else 0.08
        self.noise_floor = max(self.min_nf, min(self.max_nf, (1.0 - alpha) * self.noise_floor + alpha * target))

    def process_frame(self, frame: list[int], t_s: float) -> Clip | None:
        r = compute_rms(frame)
        dur = 20
        self._update_noise_floor(r)

        if not self.in_speech:
            st = max(self.min_speech, self.noise_floor * self.s_mult)
            if r >= st:
                self.onset_frames.append(frame)
                self.onset_ms += dur
                if self.onset_ms >= self.onset_limit_ms:
                    self.in_speech = True
                    self.active_frames = list(self.pre_roll) + self.onset_frames
                    self.active_ms = len(self.active_frames) * dur
                    self.speech_ms = self.onset_ms
                    self.trail_ms = 0
                    self.pre_roll.clear()
                    self.onset_frames = []
                    self.onset_ms = 0
                    self.flashes += 1
            else:
                for f in self.onset_frames:
                    self.pre_roll.append(f)
                self.onset_frames = []
                self.onset_ms = 0
                self.pre_roll.append(frame)
            return None

        self.active_frames.append(frame)
        self.active_ms += dur
        ct = max(self.min_cont, self.noise_floor * self.c_mult)
        if r >= ct:
            self.speech_ms += dur
            self.trail_ms = 0
        else:
            self.trail_ms += dur

        hit_hard = self.active_ms >= self.max_clip_ms
        hit_soft = self.active_ms >= self.soft_max_ms and self.trail_ms >= self.soft_split_silence_ms
        hit_end = self.trail_ms >= self.end_silence_ms
        if hit_hard or hit_soft or hit_end:
            clip = None
            if self.speech_ms >= self.min_clip_speech_ms:
                excess = max(0, self.trail_ms - self.trailing_keep_ms)
                drop = excess // dur
                kept = self.active_frames[: max(1, len(self.active_frames) - drop)]
                flat = [s for fr in kept for s in fr]
                clip = Clip(
                    emit_time_s=t_s,
                    start_time_s=max(0.0, t_s - len(kept) * 0.02),
                    duration_ms=len(kept) * dur,
                    speech_ms=self.speech_ms,
                    noise_floor_rms=self.noise_floor,
                    wav_bytes=encode_wav_pcm16_mono(flat, normalize_target_peak=20_000),
                )
            overlap_frames = self.active_frames[-(self.overlap_keep_ms // dur) :] if hit_hard else []
            self.in_speech = False
            self.active_frames = []
            self.active_ms = self.speech_ms = self.trail_ms = 0
            self.pre_roll.clear()
            for f in overlap_frames:
                self.pre_roll.append(f)
            return clip
        return None


def ensure_audio(cache_dir: Path, url: str, video_id: str) -> tuple[Path, Path | None]:
    cache_dir.mkdir(parents=True, exist_ok=True)
    wav_path = cache_dir / f"{video_id}_16k.wav"
    sub_path = cache_dir / f"{video_id}.de-orig.json3"
    if wav_path.exists():
        return wav_path, sub_path if sub_path.exists() else None

    import imageio_ffmpeg  # type: ignore

    ffmpeg = imageio_ffmpeg.get_ffmpeg_exe()
    subprocess.run(
        [
            "yt-dlp",
            "--js-runtimes",
            "node",
            "-f",
            "140/bestaudio[ext=m4a]/bestaudio",
            "-o",
            str(cache_dir / f"{video_id}.%(ext)s"),
            url,
        ],
        check=True,
    )
    if not sub_path.exists():
        subprocess.run(
            [
                "yt-dlp",
                "--js-runtimes",
                "node",
                "--skip-download",
                "--write-auto-subs",
                "--sub-langs",
                "de-orig",
                "--sub-format",
                "json3",
                "-o",
                str(cache_dir / f"{video_id}.%(ext)s"),
                url,
            ],
            check=False,
        )
    media_files = [p for p in cache_dir.iterdir() if p.name.startswith(f"{video_id}.") and not p.name.endswith((".json3", ".wav"))]
    if not media_files:
        raise RuntimeError("Failed to download audio from YouTube")
    subprocess.run(
        [ffmpeg, "-y", "-i", str(media_files[0]), "-ac", "1", "-ar", str(SAMPLE_RATE), "-sample_fmt", "s16", str(wav_path)],
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    return wav_path, sub_path if sub_path.exists() else None


def load_pcm16(wav_path: Path, seconds: int, start_seconds: int = 0) -> tuple[int, ...]:
    with wave.open(str(wav_path), "rb") as w:
        assert w.getframerate() == SAMPLE_RATE and w.getnchannels() == 1
        start_frame = min(w.getnframes(), start_seconds * SAMPLE_RATE)
        w.setpos(start_frame)
        n = min(w.getnframes() - start_frame, seconds * SAMPLE_RATE)
        raw = w.readframes(n)
    return struct.unpack(f"<{n}h", raw)


def load_word_timings(sub_path: Path | None, start_s: float, end_s: float) -> list[tuple[float, str]]:
    if not sub_path or not sub_path.exists():
        return []
    data = json.loads(sub_path.read_text(encoding="utf-8"))
    words: list[tuple[float, str]] = []
    for ev in data.get("events", []):
        base_ms = ev.get("tStartMs", 0)
        for seg in ev.get("segs") or []:
            w = seg.get("utf8", "").strip()
            if not w or w.startswith("["):
                continue
            t_s = (base_ms + seg.get("tOffsetMs", 0)) / 1000.0
            if start_s <= t_s <= end_s:
                words.append((t_s - start_s, w))
    return words


def simulate_room(samples: tuple[int, ...], gain: float, noise_amp: float, seed: int = 42) -> list[list[int]]:
    rng = random.Random(seed)
    frames: list[list[int]] = []
    for i in range(0, len(samples) - FRAME_SAMPLES, FRAME_SAMPLES):
        if noise_amp > 0:
            fr = [
                max(-32768, min(32767, int(samples[j] * gain + rng.uniform(-noise_amp, noise_amp))))
                for j in range(i, i + FRAME_SAMPLES)
            ]
        elif gain != 1.0:
            fr = [max(-32768, min(32767, int(samples[j] * gain))) for j in range(i, i + FRAME_SAMPLES)]
        else:
            fr = list(samples[i : i + FRAME_SAMPLES])
        frames.append(fr)
    return frames


def run_segmenter(seg, frames: list[list[int]]) -> tuple[list[Clip], int, float]:
    clips: list[Clip] = []
    for idx, fr in enumerate(frames):
        t_s = (idx + 1) * 0.02
        clip = seg.process_frame(fr, t_s)
        if clip is not None:
            clips.append(clip)
    return clips, seg.flashes, seg.noise_floor


def load_captions(sub_path: Path | None, max_s: float) -> list[tuple[float, str]]:
    if not sub_path or not sub_path.exists():
        return []
    data = json.loads(sub_path.read_text(encoding="utf-8"))
    out = []
    for ev in data.get("events", []):
        t = ev.get("tStartMs", 0) / 1000.0
        if t > max_s:
            break
        txt = "".join(s.get("utf8", "") for s in (ev.get("segs") or [])).replace("\n", " ").strip()
        if txt:
            out.append((t, txt))
    return out


def call_openrouter_audio(
    base_url: str,
    api_key: str,
    model: str,
    wav_bytes: bytes,
    known_speakers: list[dict],
    recent_turns: list[dict],
) -> tuple[float, dict | str]:
    system_prompt = """You are a live German ↔ English room conversation transcriber, diarizer, and translator.
Listen carefully to the attached WAV audio clip from a shared room microphone.
For each intelligible spoken utterance in chronological order:
1. Detect whether the utterance is German ("de") or English ("en").
2. Transcribe in "source_text" (original language) and translate naturally into the other language in "translated_text".
3. Diarize speaker ("speaker_1", "speaker_2", ...) reusing known speaker IDs when the voice matches, with a brief "voice_summary".
If the clip contains only room noise or music with no speech, return {"segments":[]}.
Return ONLY valid JSON: {"segments":[{"speaker_id":"speaker_1","speaker_label":"Speaker 1","voice_summary":"...","source_language":"de","source_text":"...","translated_text":"..."}]}"""

    ctx_lines = []
    if known_speakers:
        ctx_lines.append("Known speakers:")
        for sp in known_speakers:
            ctx_lines.append(f'- {sp["id"]} | name="{sp["name"]}" | voice="{sp["voice"]}"')
    if recent_turns:
        ctx_lines.append("Recent turns:")
        for tr in recent_turns[-6:]:
            ctx_lines.append(f'- [{tr["speaker"]}] "{tr["src"]}" => "{tr["dst"]}"')
    ctx_lines.append("Transcribe, diarize, and translate the attached WAV clip into JSON.")

    payload = {
        "model": model,
        "temperature": 0.1,
        "messages": [
            {"role": "system", "content": system_prompt},
            {
                "role": "user",
                "content": [
                    {"type": "text", "text": "\n".join(ctx_lines)},
                    {
                        "type": "input_audio",
                        "input_audio": {
                            "data": base64.b64encode(wav_bytes).decode("ascii"),
                            "format": "wav",
                        },
                    },
                ],
            },
        ],
    }
    req = urllib.request.Request(
        f"{base_url.rstrip('/')}/chat/completions",
        data=json.dumps(payload).encode("utf-8"),
        headers={
            "Authorization": f"Bearer {api_key}",
            "Content-Type": "application/json",
            "Accept": "application/json",
            "X-Title": "Transl-Bench",
        },
    )
    t0 = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            dt_ms = (time.monotonic() - t0) * 1000.0
            body = json.loads(resp.read().decode("utf-8"))
            content = body["choices"][0]["message"]["content"].strip()
            if content.startswith("```"):
                content = content.split("\n", 1)[-1].rsplit("```", 1)[0].strip()
            return dt_ms, json.loads(content)
    except urllib.error.HTTPError as e:
        return (time.monotonic() - t0) * 1000.0, f"HTTP {e.code}: {e.read().decode('utf-8', 'ignore')[:250]}"
    except Exception as e:
        return (time.monotonic() - t0) * 1000.0, f"ERR: {e}"


def main() -> int:
    parser = argparse.ArgumentParser(description="Benchmark Transl live room VAD & OpenRouter audio pipeline")
    parser.add_argument("--url", default=DEFAULT_URL)
    parser.add_argument("--video-id", default=DEFAULT_VIDEO_ID)
    parser.add_argument("--start", type=int, default=0, help="Start offset in seconds")
    parser.add_argument("--seconds", type=int, default=90, help="Seconds of video to benchmark")
    parser.add_argument("--cache-dir", type=Path, default=Path(".bench-cache"))
    parser.add_argument("--live", action="store_true", help="Send segmented clips to live OpenRouter endpoint")
    parser.add_argument("--base-url", default="https://openrouter.ai/api/v1")
    parser.add_argument("--model", default="google/gemini-3.1-flash-lite")
    parser.add_argument("--api-key", default=os.environ.get("OPENROUTER_API_KEY", ""))
    parser.add_argument("--gain", type=float, default=0.18, help="Simulated mic gain for --live / subtitle lag")
    parser.add_argument("--noise", type=float, default=120.0, help="Simulated room noise amplitude")
    args = parser.parse_args()

    wav_path, sub_path = ensure_audio(args.cache_dir, args.url, args.video_id)
    samples = load_pcm16(wav_path, args.seconds, start_seconds=args.start)
    captions = load_captions(sub_path, args.start + args.seconds)
    words = load_word_timings(sub_path, args.start, args.start + args.seconds)
    print(f"Loaded {len(samples)/SAMPLE_RATE:.1f}s (from t={args.start}s) of {wav_path} ({len(words)} timestamped words)")

    profiles = [
        ("Direct studio audio (0 dB)", 1.00, 0.0),
        ("Phone near speaker (-9 dB)", 0.35, 80.0),
        ("Phone across desk (-15 dB)", 0.18, 120.0),
        ("Far TV / quiet laptop (-20 dB)", 0.10, 100.0),
        ("Very quiet far room (-26 dB)", 0.05, 50.0),
        ("Noisy café / fan hum (900 RMS)", 0.25, 900.0),
    ]

    print("\n=== Acoustic Benchmark: Legacy v0.4.0 VAD vs New FastLive VAD ===")
    print(f"{'Scenario':32s} | {'Impl':8s} | {'Clips':5s} | {'TTFC':6s} | {'AvgDur':6s} | {'SpeechCov':9s} | {'EndNF':5s}")
    print("-" * 92)
    for name, gain, noise in profiles:
        frames = simulate_room(samples, gain=gain, noise_amp=noise)
        for impl_name, seg in [("v0.4.0", LegacyV040Segmenter()), ("FastLive", FastLiveSegmenter())]:
            clips, flashes, end_nf = run_segmenter(seg, frames)
            ttfc = f"{clips[0].emit_time_s:5.1f}s" if clips else "  NONE"
            avg_dur = f"{sum(c.duration_ms for c in clips)/len(clips)/1000.0:5.1f}s" if clips else "  0.0s"
            cov = sum(c.speech_ms for c in clips) / 1000.0
            print(f"{name:32s} | {impl_name:8s} | {len(clips):5d} | {ttfc:6s} | {avg_dur:6s} | {cov:6.1f}s/{args.seconds:2d}s | {end_nf:5.0f}")

    # False-trigger test on pure room noise / café hum (30 seconds, no speech)
    silence_samples = tuple(0 for _ in range(30 * SAMPLE_RATE))
    print("\n=== False-Trigger Test (30s no-speech ambient noise) ===")
    for label, noise in [("Quiet room (60 RMS)", 100.0), ("Office AC (250 RMS)", 430.0), ("Café hum (900 RMS)", 1550.0)]:
        frames = simulate_room(silence_samples, gain=0.0, noise_amp=noise)
        for impl_name, seg in [("v0.4.0", LegacyV040Segmenter()), ("v0.4.2", FastLiveSegmenter())]:
            clips, flashes, end_nf = run_segmenter(seg, frames)
            print(f"  {label:24s} | {impl_name:8s} -> false_clips={len(clips)} (flashes={flashes}, end_nf={end_nf:.0f})")

    if words:
        print(f"\n=== Subtitle Word-Timing Delay Comparison (gain={args.gain}, noise={args.noise}, {len(words)} words) ===")
        frames = simulate_room(samples, gain=args.gain, noise_amp=args.noise)
        configs = [
            ("v0.4.1 (serial, soft=3.5s, max=6.5s)", FastLiveSegmenter(min_clip_speech_ms=280, end_silence_ms=520, trailing_keep_ms=180, soft_max_ms=3500, soft_split_silence_ms=160, max_clip_ms=6500, overlap_keep_ms=240), True, 1.8),
            ("v0.4.2 (pipelined, soft=2.2s, max=4.0s)", FastLiveSegmenter(), False, 0.75),
        ]
        for label, seg, is_serial, net_base in configs:
            clips, _, _ = run_segmenter(seg, frames)
            vad_lags, e2e_lags = [], []
            uncovered = 0
            free_at = 0.0
            clip_done = []
            for c in clips:
                net_s = net_base + 0.14 * (c.duration_ms / 1000.0)
                start_req = max(c.emit_time_s, free_at) if is_serial else c.emit_time_s
                done_at = start_req + net_s
                if is_serial:
                    free_at = done_at
                clip_done.append((c, done_at))
            for wt, _ in words:
                hit = next(((c, d) for c, d in clip_done if c.start_time_s - 0.15 <= wt <= c.emit_time_s), None)
                if hit:
                    vad_lags.append(hit[0].emit_time_s - wt)
                    e2e_lags.append(hit[1] - wt)
                else:
                    uncovered += 1
            vad_lags.sort()
            e2e_lags.sort()
            print(
                f"  {label:42s} | clips={len(clips):2d} | missed={uncovered:2d}/{len(words)} | "
                f"VAD p50={vad_lags[len(vad_lags)//2]:.2f}s p90={vad_lags[int(len(vad_lags)*0.9)]:.2f}s | "
                f"E2E p50={e2e_lags[len(e2e_lags)//2]:.2f}s p90={e2e_lags[int(len(e2e_lags)*0.9)]:.2f}s"
            )

    if args.live:
        if not args.api_key:
            print("\nERROR: --live requires OPENROUTER_API_KEY or --api-key", file=sys.stderr)
            return 2
        print(f"\n=== Live End-to-End OpenRouter Benchmark ({args.model}, gain={args.gain}, noise={args.noise}) ===")
        frames = simulate_room(samples, gain=args.gain, noise_amp=args.noise)
        clips, _, _ = run_segmenter(FastLiveSegmenter(), frames)
        print(f"Segmented {len(clips)} clips over {args.seconds}s — sending to {args.base_url} ...")
        speakers: dict[str, dict] = {}
        turns: list[dict] = []
        latencies: list[float] = []
        for idx, clip in enumerate(clips, 1):
            dt_ms, res = call_openrouter_audio(
                args.base_url, args.api_key, args.model, clip.wav_bytes, list(speakers.values()), turns
            )
            latencies.append(dt_ms)
            if isinstance(res, str):
                print(f"  [{idx:02d} @ {clip.emit_time_s:5.1f}s, {clip.duration_ms/1000:.1f}s] {dt_ms:5.0f}ms -> {res}")
                continue
            segs = res.get("segments") or []
            print(f"  [{idx:02d} @ {clip.emit_time_s:5.1f}s, {clip.duration_ms/1000:.1f}s, {len(clip.wav_bytes)//1024}KB] {dt_ms:5.0f}ms -> {len(segs)} seg(s)")
            for s in segs:
                sid = s.get("speaker_id", "speaker_1")
                slabel = s.get("speaker_label", sid)
                svoice = s.get("voice_summary", "")
                if sid not in speakers:
                    speakers[sid] = {"id": sid, "name": slabel, "voice": svoice}
                elif svoice:
                    speakers[sid]["voice"] = svoice
                src = s.get("source_text", "")
                dst = s.get("translated_text", "")
                lang = s.get("source_language", "?")
                turns.append({"speaker": speakers[sid]["name"], "src": src, "dst": dst})
                print(f"      [{speakers[sid]['name']} · {lang}] {src}")
                print(f"        → {dst}")
        if latencies:
            latencies.sort()
            p50 = latencies[len(latencies) // 2]
            p95 = latencies[int(len(latencies) * 0.95)]
            print(f"\nLive latency summary: count={len(latencies)}, p50={p50:.0f}ms, p95={p95:.0f}ms, speakers={len(speakers)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
