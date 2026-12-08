/**
 * Cloud realtime ASR bench (2026-12-08): streams each 16 kHz mono WAV chunk in real time to
 * Soniox (stt-rt-v6), ElevenLabs Scribe v3 Live and AssemblyAI STT-3.7-Realtime-Agent (Voice Focus
 * near-field), forces the final transcript at the end of the chunk and measures the time from the last
 * audio frame sent to the final text. Same idea as the app: the client already cut the utterance.
 *
 * Output CSV is compatible with `cascade_bench.py wer` (file, dur_s, <svc>, <svc>_ms per service).
 *
 * Keys come from the environment, never printed: SONIOX_API_KEY, ELEVENLABS_STT_API_KEY, ASSEMBLYAI_API_KEY.
 * Only short-lived tokens go into WebSocket URLs / protocol lists (Deno's WebSocket cannot set headers).
 *
 * Usage:
 *   deno run --allow-net --allow-env --allow-read --allow-write asr_cloud_bench.ts <list.txt|folder> out.csv
 *     [--services soniox,scribe,aai] [--keyterms file]
 * A list file has one WAV path per line (a TSV's first column also works; header lines starting with
 * "path" are skipped).
 */

const FRAME_MS = 100;
const SR = 16000;
const FINAL_TIMEOUT_MS = 15000;

type Result = { text: string; ms: number };

function readWavPcm(path: string): Uint8Array {
  const b = Deno.readFileSync(path);
  const dv = new DataView(b.buffer, b.byteOffset, b.byteLength);
  let p = 12;
  while (p + 8 <= b.length) {
    const id = new TextDecoder().decode(b.subarray(p, p + 4));
    const size = dv.getUint32(p + 4, true);
    if (id === "fmt ") {
      const ch = dv.getUint16(p + 10, true), sr = dv.getUint32(p + 12, true), bits = dv.getUint16(p + 22, true);
      if (ch !== 1 || sr !== SR || bits !== 16) throw new Error(`${path}: need 16 kHz mono 16-bit (got ${sr}/${ch}/${bits})`);
    }
    if (id === "data") return b.subarray(p + 8, p + 8 + size);
    p += 8 + size + (size % 2);
  }
  throw new Error(`${path}: no data chunk`);
}

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

function b64(u: Uint8Array): string {
  let s = "";
  for (let i = 0; i < u.length; i += 0x8000) s += String.fromCharCode(...u.subarray(i, i + 0x8000));
  return btoa(s);
}

function key(name: string): string {
  const k = Deno.env.get(name);
  if (!k) throw new Error(`missing env ${name}`);
  return k;
}

/** Streams pcm in real time; `send(frame)` per 100 ms, then `finish()`; resolves with the final text. */
async function streamRealtime(
  ws: WebSocket,
  pcm: Uint8Array,
  start: () => void,
  send: (frame: Uint8Array) => void,
  finish: () => void,
  done: Promise<string>,
): Promise<Result> {
  done.catch(() => {}); // an early server error must not crash the run; it is re-raised below
  let early: Error | null = null;
  done.catch((e) => { early = e; });
  await new Promise<void>((res, rej) => {
    ws.onopen = () => res();
    ws.onerror = (e) => rej(new Error(`ws error ${(e as ErrorEvent).message ?? ""}`));
  });
  start();
  const step = (SR * 2 * FRAME_MS) / 1000;
  const t0 = performance.now();
  for (let i = 0, k = 0; i < pcm.length; i += step, k++) {
    const wait = t0 + k * FRAME_MS - performance.now();
    if (wait > 0) await sleep(wait);
    if (early) throw early;
    send(pcm.subarray(i, Math.min(i + step, pcm.length)));
  }
  const tLast = performance.now();
  finish();
  const timeout = new Promise<string>((_, rej) => setTimeout(() => rej(new Error("timeout")), FINAL_TIMEOUT_MS));
  const text = await Promise.race([done, timeout]);
  return { text, ms: Math.round(performance.now() - tLast) };
}

async function soniox(pcm: Uint8Array, terms: string[]): Promise<Result> {
  const r = await fetch("https://api.soniox.com/v1/auth/temporary-api-key", {
    method: "POST",
    headers: { Authorization: `Bearer ${key("SONIOX_API_KEY")}`, "Content-Type": "application/json" },
    body: JSON.stringify({ usage_type: "transcribe_websocket", expires_in_seconds: 300, single_use: true }),
  });
  if (!r.ok) throw new Error(`soniox token ${r.status}`);
  const tmp = (await r.json()).api_key as string;
  const ws = new WebSocket("wss://stt-rt.soniox.com/transcribe-websocket", ["soniox-api-key", tmp]);
  let finalText = "";
  const done = new Promise<string>((res, rej) => {
    ws.onmessage = (ev) => {
      const m = JSON.parse(ev.data as string);
      if (m.error_code) return rej(new Error(`soniox ${m.error_code} ${m.error_message}`));
      for (const t of m.tokens ?? []) {
        if (!t.is_final) continue;
        if (t.text === "<fin>") return res(finalText.trim());
        finalText += t.text;
      }
    };
  });
  const cfg: Record<string, unknown> = {
    model: "stt-rt-v6", audio_format: "pcm_s16le", sample_rate: SR, num_channels: 1,
    language_hints: ["es"], language_hints_strict: true,
  };
  if (terms.length) cfg.context = { terms };
  const out = await streamRealtime(ws, pcm, () => ws.send(JSON.stringify(cfg)), (f) => ws.send(f),
    () => ws.send(JSON.stringify({ type: "finalize" })), done);
  try { ws.send(""); } catch { /* closing */ }
  ws.close();
  return out;
}

/**
 * Soniox with its built-in one-way translation to English (2026-12-08, compare against Haiku). Returns
 * "<english> ||| <spanish>"; ms = time from the last audio frame to the end of the English text (the stream is
 * closed after finalize and read until finished:true, because translated tokens may arrive after "<fin>").
 */
async function sonioxtr(pcm: Uint8Array, terms: string[]): Promise<Result> {
  const r = await fetch("https://api.soniox.com/v1/auth/temporary-api-key", {
    method: "POST",
    headers: { Authorization: `Bearer ${key("SONIOX_API_KEY")}`, "Content-Type": "application/json" },
    body: JSON.stringify({ usage_type: "transcribe_websocket", expires_in_seconds: 300, single_use: true }),
  });
  if (!r.ok) throw new Error(`soniox token ${r.status}`);
  const tmp = (await r.json()).api_key as string;
  const ws = new WebSocket("wss://stt-rt.soniox.com/transcribe-websocket", ["soniox-api-key", tmp]);
  let es = "", en = "";
  let lastEn = 0;
  const done = new Promise<string>((res, rej) => {
    ws.onmessage = (ev) => {
      const m = JSON.parse(ev.data as string);
      if (m.error_code) return rej(new Error(`soniox ${m.error_code} ${m.error_message}`));
      for (const t of m.tokens ?? []) {
        if (!t.is_final || t.text === "<fin>") continue;
        if (t.translation_status === "translation") { en += t.text; lastEn = performance.now(); }
        else es += t.text;
      }
      if (m.finished) res("");
    };
  });
  const cfg: Record<string, unknown> = {
    model: "stt-rt-v6", audio_format: "pcm_s16le", sample_rate: SR, num_channels: 1,
    language_hints: ["es"], translation: { type: "one_way", target_language: "en" },
  };
  if (terms.length) cfg.context = { terms };
  let tLast = 0;
  const out = await streamRealtime(ws, pcm, () => ws.send(JSON.stringify(cfg)), (f) => ws.send(f),
    () => { tLast = performance.now(); ws.send(JSON.stringify({ type: "finalize" })); ws.send(""); }, done);
  ws.close();
  return { text: `${en.trim()} ||| ${es.trim()}`, ms: lastEn ? Math.round(lastEn - tLast) : out.ms };
}

async function scribe(pcm: Uint8Array, terms: string[]): Promise<Result> {
  const r = await fetch("https://api.elevenlabs.io/v1/single-use-token/realtime_scribe", {
    method: "POST", headers: { "xi-api-key": key("ELEVENLABS_STT_API_KEY") },
  });
  if (!r.ok) throw new Error(`scribe token ${r.status}`);
  const tok = (await r.json()).token as string;
  const q = new URLSearchParams({
    model_id: "scribe_v3_live", token: tok, audio_format: "pcm_16000", language_code: "es", commit_strategy: "manual",
  });
  for (const t of terms) q.append("keyterms", t);
  const ws = new WebSocket(`wss://api.elevenlabs.io/v1/speech-to-text/realtime?${q}`);
  let committed = false;
  const done = new Promise<string>((res, rej) => {
    ws.onmessage = (ev) => {
      const m = JSON.parse(ev.data as string);
      if (/error/.test(m.message_type ?? "")) return rej(new Error(`scribe ${m.message_type} ${m.error ?? m.message ?? ""}`));
      if (m.message_type === "committed_transcript" && committed) res((m.text ?? "").trim());
    };
  });
  const chunk = (f: Uint8Array, commit = false) =>
    ws.send(JSON.stringify({ message_type: "input_audio_chunk", audio_base_64: b64(f), commit, sample_rate: SR }));
  const out = await streamRealtime(ws, pcm, () => {}, (f) => chunk(f), () => { committed = true; chunk(new Uint8Array(0), true); }, done);
  ws.close();
  return out;
}

/**
 * AssemblyAI: ONE session for the whole run (the free tier refuses more than ~5 concurrent sessions and frees
 * closed ones slowly, 2026-12-08). Each chunk is streamed in real time, then ForceEndpoint closes its turn,
 * like the app would do with a long-lived connection. Call [aaiClose] at the end.
 */
let aaiWs: WebSocket | null = null;
let aaiTurn: { forced: boolean; res: (t: string) => void; rej: (e: Error) => void } | null = null;

async function aaiOpen(terms: string[]): Promise<WebSocket> {
  const rr = await fetch("https://token.assemblyai.com/v1/token", {
    method: "POST",
    headers: { Authorization: key("ASSEMBLYAI_API_KEY"), "Content-Type": "application/json" },
    body: JSON.stringify({ product: "streaming", expires_in_seconds: 600 }),
  });
  if (!rr.ok) throw new Error(`aai token ${rr.status}`);
  const tok = (await rr.json()).token as string;
  const q = new URLSearchParams({
    speech_model: "assemblyai-stt-3-7-realtime-agent", sample_rate: String(SR), encoding: "pcm_s16le",
    mode: "manual", voice_focus: "near-field", language_codes: JSON.stringify(["es"]), token: tok,
  });
  if (terms.length) q.set("keyterms_prompt", JSON.stringify(terms.slice(0, 100)));
  const ws = new WebSocket(`wss://streaming.assemblyai.com/v3/ws?${q}`);
  ws.onmessage = (ev) => {
    const m = JSON.parse(ev.data as string);
    if (m.type === "Error") { aaiTurn?.rej(new Error(`aai ${m.error_code} ${m.error}`)); return; }
    if (m.type === "Begin") console.error(`  [aai] session model: ${m.configuration?.model ?? "?"}`);
    if (m.type === "Turn" && m.end_of_turn && aaiTurn?.forced) aaiTurn.res((m.transcript ?? "").trim());
  };
  ws.onclose = (ev) => { aaiTurn?.rej(new Error(`aai closed ${ev.code} ${ev.reason}`)); aaiWs = null; };
  await new Promise<void>((res, rej) => { ws.onopen = () => res(); ws.onerror = () => rej(new Error("aai ws error")); });
  return ws;
}

async function aai(pcm: Uint8Array, terms: string[]): Promise<Result> {
  if (!aaiWs) aaiWs = await aaiOpen(terms);
  const ws = aaiWs;
  const done = new Promise<string>((res, rej) => { aaiTurn = { forced: false, res, rej }; });
  done.catch(() => {});
  // AssemblyAI rejects messages under 20 ms (error 3007): a short tail is merged into the previous frame.
  const step = (SR * 2 * FRAME_MS) / 1000;
  const frames: Uint8Array[] = [];
  for (let i = 0; i < pcm.length; i += step) frames.push(pcm.subarray(i, Math.min(i + step, pcm.length)));
  const minBytes = (SR * 2 * 20) / 1000;
  if (frames.length > 1 && frames[frames.length - 1].length < minBytes) {
    const tail = frames.pop()!, prev = frames.pop()!;
    const m = new Uint8Array(prev.length + tail.length); m.set(prev); m.set(tail, prev.length); frames.push(m);
  }
  const t0 = performance.now();
  for (const [k, f] of frames.entries()) {
    const wait = t0 + k * FRAME_MS - performance.now();
    if (wait > 0) await sleep(wait);
    ws.send(f);
  }
  const tLast = performance.now();
  aaiTurn!.forced = true;
  ws.send(JSON.stringify({ type: "ForceEndpoint" }));
  const timeout = new Promise<string>((_, rej) => setTimeout(() => rej(new Error("timeout")), FINAL_TIMEOUT_MS));
  const text = await Promise.race([done, timeout]);
  return { text, ms: Math.round(performance.now() - tLast) };
}

async function aaiClose(): Promise<void> {
  const ws = aaiWs;
  if (!ws) return;
  const closed = new Promise<void>((res) => { ws.addEventListener("close", () => res(), { once: true }); setTimeout(res, 5000); });
  try { ws.send(JSON.stringify({ type: "Terminate" })); } catch { /* closing */ }
  await closed;
}

const SERVICES: Record<string, (pcm: Uint8Array, terms: string[]) => Promise<Result>> = { soniox, sonioxtr, scribe, aai };

function listWavs(arg: string): string[] {
  const st = Deno.statSync(arg);
  if (st.isDirectory) {
    return [...Deno.readDirSync(arg)].filter((e) => e.name.endsWith(".wav")).map((e) => `${arg}/${e.name}`).sort();
  }
  return Deno.readTextFileSync(arg).split(/\r?\n/).map((l) => l.split("\t")[0].trim())
    .filter((l) => l && !l.startsWith("path") && !l.startsWith("#"));
}

const csvCell = (s: string) => (/[",\n]/.test(s) ? `"${s.replaceAll('"', '""')}"` : s);

if (import.meta.main) {
  const [src, outCsv, ...rest] = Deno.args;
  if (!src || !outCsv) {
    console.error("usage: asr_cloud_bench.ts <list|folder> out.csv [--services a,b] [--keyterms file] [--limit N]");
    Deno.exit(2);
  }
  const opt = (n: string) => { const i = rest.indexOf(n); return i >= 0 ? rest[i + 1] : undefined; };
  const svcs = (opt("--services") ?? "soniox,scribe,aai").split(/[,\s]+/).filter(Boolean);
  const bad = svcs.filter((s) => !(s in SERVICES));
  if (bad.length) { console.error(`unknown services: ${bad.join(", ")} (use soniox,scribe,aai)`); Deno.exit(2); }
  const terms = opt("--keyterms") ? Deno.readTextFileSync(opt("--keyterms")!).split(/\r?\n/).map((s) => s.trim()).filter(Boolean) : [];
  let wavs = listWavs(src);
  if (opt("--limit")) wavs = wavs.slice(0, Number(opt("--limit")));
  const lines = [["file", "dur_s", ...svcs.flatMap((s) => [s, `${s}_ms`])].join(",")];
  for (const [i, w] of wavs.entries()) {
    const pcm = readWavPcm(w);
    const dur = pcm.length / 2 / SR;
    // The services run concurrently on the same chunk (each with its own socket), so a chunk costs its length once.
    const res = await Promise.all(svcs.map((s) => SERVICES[s](pcm, terms).catch((e) => ({ text: `ERR: ${e.message}`, ms: -1 }))));
    const name = w.replace(/\\/g, "/").split("/").slice(-1)[0];
    const file = src.endsWith(".txt") || src.endsWith(".tsv") ? w.replace(/\\/g, "/") : name;
    lines.push([csvCell(file), dur.toFixed(2), ...res.flatMap((r) => [csvCell(r.text), String(r.ms)])].join(","));
    console.error(`${i + 1}/${wavs.length} ${name} ${dur.toFixed(1)}s  ` + res.map((r, k) => `${svcs[k]}=${r.ms}ms "${r.text.slice(0, 50)}"`).join("  "));
    Deno.writeTextFileSync(outCsv, lines.join("\n") + "\n");
  }
  await aaiClose();
}
