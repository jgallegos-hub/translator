/**
 * Turn-detection bench (2026-12-10, step 2 "translate while speaking"): does AssemblyAI's own end-of-turn check
 * (STT-3.7-Realtime-Agent, mode balanced / max_accuracy / min_latency) beat our VAD rule (end after 500 ms of
 * silence) on Abraham's real phrases?
 *
 * Builds one continuous "conversation" from phrase WAVs: each phrase trimmed to its speech, half of them with an
 * artificial pause inserted mid-sentence (at the quietest point between 35 % and 65 % of the speech, so between
 * words), phrases separated by a gap. The pauses and gaps are filled with the phrase's own noise floor, not
 * digital silence. The stream is sent in real time over one session and every final turn is recorded.
 *
 * Per phrase: turns that ended inside it (a "split" = more than one), and latency = final turn arrival - end of
 * the phrase's speech. Our VAD rule for comparison: latency ~= 500 ms + final-text wait, and every mid pause
 * longer than 500 ms splits the phrase.
 *
 * Usage (keys from the user env via asr_turns_run.ps1, never printed):
 *   deno run --allow-net --allow-env --allow-read --allow-write asr_turns_bench.ts <list> out.json
 *     [--mode balanced] [--min-silence ms] [--max-silence ms] [--pause 700] [--gap 1500] [--limit 20] [--min-dur 3]
 */

const SR = 16000;
const FRAME_MS = 100;

function readWav(path: string): Int16Array {
  const b = Deno.readFileSync(path);
  const dv = new DataView(b.buffer, b.byteOffset, b.byteLength);
  let p = 12;
  while (p + 8 <= b.length) {
    const id = new TextDecoder().decode(b.subarray(p, p + 4));
    const size = dv.getUint32(p + 4, true);
    if (id === "fmt ") {
      const ch = dv.getUint16(p + 10, true), sr = dv.getUint32(p + 12, true), bits = dv.getUint16(p + 22, true);
      if (ch !== 1 || sr !== SR || bits !== 16) throw new Error(`${path}: need 16 kHz mono 16-bit`);
    }
    if (id === "data") {
      const n = Math.floor(Math.min(size, b.length - p - 8) / 2);
      const out = new Int16Array(n);
      for (let i = 0; i < n; i++) out[i] = dv.getInt16(p + 8 + 2 * i, true);
      return out;
    }
    p += 8 + size + (size % 2);
  }
  throw new Error(`${path}: no data chunk`);
}

const WIN = 320; // 20 ms
function frameRms(x: Int16Array): number[] {
  const r: number[] = [];
  for (let i = 0; i + WIN <= x.length; i += WIN) {
    let s = 0;
    for (let k = 0; k < WIN; k++) s += x[i + k] * x[i + k];
    r.push(Math.sqrt(s / WIN));
  }
  return r;
}

type Phrase = { file: string; pcm: Int16Array; floor: number; pauseAt: number | null };

/** Speech span by energy: frames above max(250, 15 % of the loud frames' level). */
function prepare(file: string, withPause: boolean): Phrase | null {
  const x = readWav(file);
  const r = frameRms(x);
  if (r.length < 20) return null;
  const sorted = [...r].sort((a, b) => a - b);
  const floor = sorted[Math.floor(sorted.length * 0.1)];
  const loud = sorted[Math.floor(sorted.length * 0.9)];
  const thr = Math.max(250, loud * 0.15);
  const first = r.findIndex((v) => v > thr);
  let last = r.length - 1;
  while (last > 0 && r[last] <= thr) last--;
  if (first < 0 || last <= first) return null;
  const a = Math.max(0, (first - 5) * WIN), b = Math.min(x.length, (last + 3) * WIN); // keep 100 ms / 60 ms margins
  const pcm = x.slice(a, b);
  let pauseAt: number | null = null;
  if (withPause) {
    const rr = frameRms(pcm);
    const lo = Math.floor(rr.length * 0.35), hi = Math.floor(rr.length * 0.65);
    let best = lo;
    for (let i = lo; i < hi; i++) if (rr[i] < rr[best]) best = i;
    pauseAt = best * WIN + WIN / 2;
  }
  return { file, pcm, floor: Math.max(floor, 20), pauseAt };
}

function noise(n: number, rms: number): Int16Array {
  const out = new Int16Array(n);
  for (let i = 0; i < n; i++) {
    // Box-Muller, scaled to the phrase's floor
    const g = Math.sqrt(-2 * Math.log(Math.random() + 1e-12)) * Math.cos(2 * Math.PI * Math.random());
    out[i] = Math.max(-32768, Math.min(32767, Math.round(g * rms)));
  }
  return out;
}

type Seg = { file: string; start: number; end: number; pauseMs: number }; // speech span in stream samples

function build(phrases: Phrase[], pauseMs: number, gapMs: number): { pcm: Int16Array; segs: Seg[] } {
  const parts: Int16Array[] = [noise(SR, phrases[0].floor)];
  let pos = SR;
  const segs: Seg[] = [];
  for (const p of phrases) {
    const start = pos;
    if (p.pauseAt !== null) {
      parts.push(p.pcm.subarray(0, p.pauseAt), noise(Math.round(SR * pauseMs / 1000), p.floor), p.pcm.subarray(p.pauseAt));
      pos += p.pcm.length + Math.round(SR * pauseMs / 1000);
    } else {
      parts.push(p.pcm);
      pos += p.pcm.length;
    }
    segs.push({ file: p.file, start, end: pos, pauseMs: p.pauseAt !== null ? pauseMs : 0 });
    parts.push(noise(Math.round(SR * gapMs / 1000), p.floor));
    pos += Math.round(SR * gapMs / 1000);
  }
  parts.push(noise(SR * 3, phrases[phrases.length - 1].floor));
  const out = new Int16Array(parts.reduce((a, b) => a + b.length, 0));
  let o = 0;
  for (const p of parts) { out.set(p, o); o += p.length; }
  return { pcm: out, segs };
}

type TurnEv = { atMs: number; text: string; partials: number; firstPartialMs: number | null };
/** Every Turn message, for the live-text study (--dump): arrival time, order, end flag, text, words' final flags. */
const rawTurns: { atMs: number; order: number; eot: boolean; formatted: boolean; text: string; finalWords: number; words: number }[] = [];

async function run(pcm: Int16Array, q: Record<string, string>): Promise<TurnEv[]> {
  const rr = await fetch("https://token.assemblyai.com/v1/token", {
    method: "POST",
    headers: { Authorization: Deno.env.get("ASSEMBLYAI_API_KEY") ?? "", "Content-Type": "application/json" },
    body: JSON.stringify({ product: "streaming", expires_in_seconds: 600 }),
  });
  if (!rr.ok) throw new Error(`token ${rr.status}`);
  const token = (await rr.json()).token as string;
  const params = new URLSearchParams({
    speech_model: "assemblyai-stt-3-7-realtime-agent", sample_rate: String(SR), encoding: "pcm_s16le",
    voice_focus: "near-field", language_codes: JSON.stringify(["es"]), ...q, token,
  });
  const ws = new WebSocket(`wss://streaming.assemblyai.com/v3/ws?${params}`);
  ws.binaryType = "arraybuffer";
  const turns: TurnEv[] = [];
  let t0 = 0, partials = 0, firstPartial: number | null = null, lastOrder = -1;
  let closed: () => void = () => {};
  const done = new Promise<void>((r) => (closed = r));
  ws.onmessage = (ev) => {
    const m = JSON.parse(ev.data as string);
    const now = performance.now() - t0;
    if (m.type === "Error") console.error("  error", m.error_code, m.error);
    if (m.type !== "Turn") return;
    const ws_ = (m.words ?? []) as { word_is_final?: boolean }[];
    rawTurns.push({ atMs: Math.round(now), order: m.turn_order, eot: !!m.end_of_turn, formatted: !!m.turn_is_formatted,
      text: (m.transcript ?? "").trim(), finalWords: ws_.filter((w) => w.word_is_final).length, words: ws_.length });
    if (!m.end_of_turn) {
      if ((m.transcript ?? "").trim()) { partials++; firstPartial ??= now; }
      return;
    }
    if (m.turn_order <= lastOrder) return; // formatted copy of a turn already counted
    lastOrder = m.turn_order;
    turns.push({ atMs: now, text: (m.transcript ?? "").trim(), partials, firstPartialMs: firstPartial });
    partials = 0; firstPartial = null;
  };
  ws.onclose = () => closed();
  await new Promise<void>((res, rej) => { ws.onopen = () => res(); ws.onerror = () => rej(new Error("ws error")); });
  const step = SR * FRAME_MS / 1000;
  const bytes = new Uint8Array(pcm.buffer, pcm.byteOffset, pcm.byteLength);
  t0 = performance.now();
  for (let i = 0, k = 0; i < pcm.length; i += step, k++) {
    const wait = t0 + k * FRAME_MS - performance.now();
    if (wait > 0) await new Promise((r) => setTimeout(r, wait));
    ws.send(bytes.subarray(2 * i, 2 * Math.min(i + step, pcm.length)));
  }
  await new Promise((r) => setTimeout(r, 2500));
  ws.send(JSON.stringify({ type: "Terminate" }));
  await Promise.race([done, new Promise((r) => setTimeout(r, 5000))]);
  return turns;
}

if (import.meta.main) {
  const [src, out, ...rest] = Deno.args;
  const opt = (n: string, d?: string) => { const i = rest.indexOf(n); return i >= 0 ? rest[i + 1] : d; };
  const pauseMs = Number(opt("--pause", "700")), gapMs = Number(opt("--gap", "1500"));
  const minDur = Number(opt("--min-dur", "3")), limit = Number(opt("--limit", "20"));
  const q: Record<string, string> = { mode: opt("--mode", "balanced")! };
  if (opt("--min-silence")) q.min_turn_silence = opt("--min-silence")!;
  if (opt("--max-silence")) q.max_turn_silence = opt("--max-silence")!;
  const files = Deno.readTextFileSync(src).split(/\r?\n/).map((l) => l.split("\t")[0].trim().replaceAll("\\", "/"))
    .filter((l) => l && !l.startsWith("path") && !l.startsWith("#"));
  const phrases: Phrase[] = [];
  for (const f of files) {
    if (phrases.length >= limit) break;
    const p = prepare(f, phrases.length % 2 === 1);
    if (p && p.pcm.length / SR >= minDur) phrases.push(p);
  }
  const { pcm, segs } = build(phrases, pauseMs, gapMs);
  console.error(`${phrases.length} phrases, stream ${(pcm.length / SR).toFixed(0)} s, ${JSON.stringify(q)} pause=${pauseMs} gap=${gapMs}`);
  const turns = await run(pcm, q);
  const rows = segs.map((s, i) => {
    const from = s.start / SR * 1000, to = i + 1 < segs.length ? segs[i + 1].start / SR * 1000 : Infinity;
    const mine = turns.filter((t) => t.atMs > from && t.atMs <= to && t.text);
    const endMs = s.end / SR * 1000;
    const last = mine[mine.length - 1];
    return {
      file: s.file.split("/").slice(-2).join("/"), pause: s.pauseMs, turns: mine.length,
      latencyMs: last ? Math.round(last.atMs - endMs) : null,
      firstPartialBeforeEndMs: mine[0]?.firstPartialMs != null ? Math.round(endMs - mine[0].firstPartialMs!) : null,
      texts: mine.map((t) => t.text),
    };
  });
  const lat = rows.map((r) => r.latencyMs).filter((v): v is number => v !== null).sort((a, b) => a - b);
  const pct = (p: number) => lat[Math.min(lat.length - 1, Math.floor(lat.length * p))];
  const withP = rows.filter((r) => r.pause), noP = rows.filter((r) => !r.pause);
  const summary = {
    config: { ...q, pauseMs, gapMs }, phrases: rows.length,
    split_with_pause: `${withP.filter((r) => r.turns > 1).length}/${withP.length}`,
    split_without_pause: `${noP.filter((r) => r.turns > 1).length}/${noP.length}`,
    missed: rows.filter((r) => r.turns === 0).length,
    latency_p50: pct(0.5), latency_p90: pct(0.9),
  };
  console.error(JSON.stringify(summary));
  Deno.writeTextFileSync(out, JSON.stringify({ summary, rows }, null, 2));
  if (opt("--dump")) {
    const spans = segs.map((s) => ({ file: s.file.split("/").slice(-2).join("/"), startMs: Math.round(s.start / SR * 1000),
      endMs: Math.round(s.end / SR * 1000), pause: s.pauseMs }));
    Deno.writeTextFileSync(opt("--dump")!, JSON.stringify({ spans, turns: rawTurns }, null, 1));
  }
}
