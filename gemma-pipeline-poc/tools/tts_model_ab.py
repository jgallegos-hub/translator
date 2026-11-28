"""A/B of ElevenLabs TTS models for the relay (2026-11-28): Flash v2.5 (today) vs Eleven v4 Turbo, with the relay's
exact request (voice Eric, speed 0.90, pcm_24000 streaming). Measures time to the first audio byte and total time,
interleaving models so network drift hits both; saves WAVs for a listening comparison, plus v4 Turbo audio-tag
variants ([angry] ...). Output: tools/logs/tts_ab_v4/ (gitignored).

Usage: .venv-cascade/Scripts/python -I tts_model_ab.py [rounds]
"""
import statistics
import sys
import time
import urllib.request
import wave
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
from relay_bench import key  # noqa: E402

VOICE = "cjVigY5qzO86Huf0OWal"  # Eric
MODELS = ["eleven_flash_v2_5", "eleven_v4_turbo"]
OUT = Path(__file__).parent / "logs" / "tts_ab_v4"
# Real English lines Eric said in the field (Nov 2026).
LINES = [
    "Today we're checking the generators in room two.",
    "Can you send me the list of the CRAC units?",
    "I don't know if we'll manage to finish today, honestly.",
    "The package has arrived.",
    "Okay, now I'm going to keep talking over the translation.",
    "Could you please give me a carne asada burrito?",
    "Go to hell.",
    "Damn it, the breaker tripped again.",
]
TAGGED = [  # v4 Turbo only: audio tags
    "[angry] Go to hell.",
    "[frustrated] Damn it, the breaker tripped again.",
    "[laughs] That was a good one, honestly.",
    "[excited] I got good feedback about the translator. They were very impressed.",
]


def tts(model: str, text: str):
    req = urllib.request.Request(
        f"https://api.elevenlabs.io/v1/text-to-speech/{VOICE}/stream?output_format=pcm_24000",
        data=__import__("json").dumps({"text": text, "model_id": model, "voice_settings": {"speed": 0.9}}).encode(),
        headers={"xi-api-key": key("ELEVENLABS_API_KEY"), "content-type": "application/json"},
    )
    t0 = time.perf_counter()
    first = None
    pcm = bytearray()
    with urllib.request.urlopen(req, timeout=30) as r:
        while True:
            b = r.read(4096)
            if not b:
                break
            if first is None:
                first = (time.perf_counter() - t0) * 1000
            pcm += b
    return first, (time.perf_counter() - t0) * 1000, bytes(pcm)


def save(path: Path, pcm: bytes):
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(24000); w.writeframes(pcm)


def main():
    rounds = int(sys.argv[1]) if len(sys.argv) > 1 else 3
    OUT.mkdir(parents=True, exist_ok=True)
    res = {m: {"first": [], "total": []} for m in MODELS}
    for r in range(rounds):
        for i, line in enumerate(LINES):
            for m in (MODELS if (r + i) % 2 == 0 else MODELS[::-1]):
                first, total, pcm = tts(m, line)
                res[m]["first"].append(first)
                res[m]["total"].append(total)
                if r == 0:
                    save(OUT / f"{i:02d}_{m}.wav", pcm)
    for m, v in res.items():
        f, t = sorted(v["first"]), sorted(v["total"])
        print(f"{m:20} first audio median {statistics.median(f):.0f} ms  p90 {f[int(len(f) * 0.9)]:.0f} ms   "
              f"total median {statistics.median(t):.0f} ms  (n={len(f)})")
    for i, line in enumerate(TAGGED):
        first, total, pcm = tts("eleven_v4_turbo", line)
        save(OUT / f"tag_{i:02d}_eleven_v4_turbo.wav", pcm)
        print(f"tag {first:.0f} ms  {line}")
    print(f"WAVs -> {OUT}")


if __name__ == "__main__":
    main()
