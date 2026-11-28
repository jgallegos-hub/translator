"""Profile bench (2026-11-28): runs the tests carried by every profile layer file (backend/profiles/) against the
exact prompt the relay builds for that layer, and measures what the profile costs in latency.

Each test: {"id", "text", "history", "contains_any"?, "not_contains"?, "nonempty"?}. Trade tests run with the
default user and place "work"; place tests with the default user and trade; user tests with the default trade and
place "work". Speaker-verified prompt (the normal path when the voice gate is on).

Usage: .venv-cascade/Scripts/python -I profile_bench.py [reps]           tests
       .venv-cascade/Scripts/python -I profile_bench.py latency [n] OLD.ts   time to first text, old prompt vs new
"""
import json
import subprocess
import sys
import time
from pathlib import Path

import anthropic

sys.path.insert(0, str(Path(__file__).parent))
from english_bench import translate  # noqa: E402
from relay_bench import key  # noqa: E402

HERE = Path(__file__).parent
PROFILES = HERE.parent / "backend" / "profiles"
TRADE, PLACE = "datacenter-maintenance", "work"


def default_user() -> str:
    return "abraham" if (PROFILES / "user" / "abraham.json").exists() else "example"


def prompts(combos: list[str]) -> dict:
    out = subprocess.run(["deno", "run", "--allow-read", str(HERE / "profile_prompt.ts"), *combos],
                         capture_output=True, check=True).stdout
    return json.loads(out.decode("utf-8"))


def collect() -> list[tuple[str, str, dict]]:
    user = default_user()
    cases = []
    for kind in ("trade", "place", "user"):
        for f in sorted((PROFILES / kind).glob("*.json")):
            layer = json.loads(f.read_text(encoding="utf-8"))
            if kind == "user" and layer["id"] != user:
                continue
            combo = {"trade": f"{user}/{layer['id']}/{PLACE}", "place": f"{user}/{TRADE}/{layer['id']}",
                     "user": f"{layer['id']}/{TRADE}/{PLACE}"}[kind]
            for t in layer.get("tests", []):
                cases.append((f"{kind}:{layer['id']}", combo, t))
    return cases


def check(t: dict, out: str) -> list[str]:
    low = out.lower()
    bad = []
    if t.get("contains_any") and not any(w.lower() in low for w in t["contains_any"]):
        bad.append("missing " + "/".join(t["contains_any"]))
    for w in t.get("not_contains", []):
        if w.lower() in low:
            bad.append(f"has '{w}'")
    if t.get("nonempty") and not out.strip():
        bad.append("silenced")
    return bad


def run_tests(reps: int):
    client = anthropic.Anthropic(api_key=key("ANTHROPIC_API_KEY"), max_retries=1)
    cases = collect()
    texts = prompts(sorted({c for _, c, _ in cases}))
    total = fails = 0
    for layer, combo, t in cases:
        outs = [translate(client, texts[combo], t["text"], t.get("history", [])) for _ in range(reps)]
        bads = [check(t, o) for o in outs]
        n_bad = sum(1 for b in bads if b)
        total += reps
        fails += n_bad
        mark = "OK " if n_bad == 0 else "BAD"
        print(f"{mark} {n_bad}/{reps} {layer:32} {t['id']:18} {outs[0][:70]!r}", flush=True)
        for o, b in zip(outs, bads):
            if b:
                print(f"      {b}: {o[:90]!r}")
    print(f"== profile tests: {total - fails}/{total} pass")


def run_latency(n: int, old_ts: str):
    """Median time to first streamed text with each prompt (cache warmed first), same utterances."""
    client = anthropic.Anthropic(api_key=key("ANTHROPIC_API_KEY"), max_retries=1)
    code = f'import {{ SYSTEM_VERIFIED }} from "{Path(old_ts).resolve().as_uri()}"; await Deno.stdout.write(new TextEncoder().encode(SYSTEM_VERIFIED));'
    old = subprocess.run(["deno", "eval", code], capture_output=True, check=True).stdout.decode("utf-8")
    new = prompts([f"{default_user()}/{TRADE}/{PLACE}"])[f"{default_user()}/{TRADE}/{PLACE}"]
    utts = ["hoy revisamos los generadores del cuarto dos", "¿Me puedes pasar la lista de las unidades crack?",
            "pensé que la prueba de carga era hoy", "ya llegó el paquete", "no sé si alcancemos a terminar hoy la verdad"]

    def ttft(system, text):
        t0 = time.perf_counter()
        with client.messages.stream(
            model="claude-haiku-5-5", max_tokens=300, thinking={"type": "disabled"}, output_config={"effort": "low"},
            system=[{"type": "text", "text": system, "cache_control": {"type": "ephemeral"}}],
            messages=[{"role": "user", "content": f"Previous utterances:\n(none)\n\nCurrent utterance:\n{text}"}],
        ) as s:
            for ev in s:
                if ev.type == "content_block_delta" and ev.delta.type == "text_delta":
                    return (time.perf_counter() - t0) * 1000
        return float("nan")

    res = {"old": [], "new": []}
    for name, system in (("old", old), ("new", new)):
        ttft(system, "hola")  # warm the cache
    for i in range(n):  # interleave so network drift hits both equally
        for name, system in (("old", old), ("new", new)):
            res[name].append(ttft(system, utts[i % len(utts)]))
    sizes = {"old": len(old), "new": len(new)}
    for name, v in res.items():
        v = sorted(v)
        trimmed = v[len(v) // 10: len(v) - len(v) // 10]  # drop the slowest and fastest 10 % (network spikes)
        print(f"{name}: {sizes[name]} chars prompt; time to first text median {v[len(v) // 2]:.0f} ms, "
              f"trimmed mean {sum(trimmed) / len(trimmed):.0f} ms, p90 {v[int(len(v) * 0.9)]:.0f} ms (n={len(v)})")


if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] == "latency":
        run_latency(int(sys.argv[2]) if len(sys.argv) > 2 else 15, sys.argv[3])
    else:
        run_tests(int(sys.argv[1]) if len(sys.argv) > 1 else 4)
