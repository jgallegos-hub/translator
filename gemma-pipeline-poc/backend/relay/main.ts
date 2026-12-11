// Own relay for the translator app: Spanish transcript in, translated English *speech* out.
// Claude Haiku 5.5 (streaming) -> clause chunker -> ElevenLabs streaming TTS (Flash v2.5),
// clauses synthesised as soon as they close and streamed back in order. Plain Deno HTTP
// server so it runs locally (adb reverse) or in any container host (Fly.io ord, AWS, Azure).
//
// POST /speak  { "text": "<spanish>", "history": ["<previous spanish>", ...] }
//   header x-app-token: <APP_TOKEN>
//   response: application/octet-stream of frames  [type u8][length u32 BE][payload]
//     1 = clause text (UTF-8)   2 = audio, PCM s16le 24 kHz mono   3 = end (JSON stats)
//     4 = error (UTF-8)
// POST /asr-token { "profile": {...} } (x-app-token) -> { "token", "expires_in", "keyterms": [...] }
//   a short-lived AssemblyAI streaming token, so the app streams audio straight to AssemblyAI without holding the key.
// GET /health -> "ok" (warm-up / liveness)
// Env: ANTHROPIC_API_KEY, ELEVENLABS_API_KEY, ASSEMBLYAI_API_KEY, APP_TOKEN, VOICE_ID (default Eric),
//      TTS_MODEL (default eleven_flash_v2_5), PORT (default 8080).
import Anthropic from "npm:@anthropic-ai/sdk@0.131.0";
import { asrKeyterms, availableLayers, buildSystem, DEFAULT_PROFILE, type Profile } from "../shared/interpreter_prompt.ts";

// Profiles (2026-11-28): the app sends the place it is in (work / store / home); user and trade default to the
// deployed profile. Each combo's prompt is built once and cached; recently used combos are kept warm.
const LAYERS = { user: availableLayers("user"), trade: availableLayers("trade"), place: availableLayers("place") };
const systems = new Map<string, string>();
const recentCombos = new Map<string, number>(); // "user/trade/place" -> last use (ms)

function resolveProfile(raw: unknown): Profile {
  const p = (raw && typeof raw === "object" ? raw : {}) as Record<string, unknown>;
  const pick = (k: keyof Profile) =>
    typeof p[k] === "string" && LAYERS[k].includes(p[k] as string) ? p[k] as string : DEFAULT_PROFILE[k];
  return { user: pick("user"), trade: pick("trade"), place: pick("place") };
}

function systemFor(p: Profile, verified: boolean): string {
  const k = `${p.user}/${p.trade}/${p.place}/${verified ? "v" : "p"}/${TTS_TAGS ? "t" : "-"}`;
  let s = systems.get(k);
  if (!s) systems.set(k, s = buildSystem(p, verified, TTS_TAGS));
  return s;
}
import { hedged, isUnfinished, openEnding, SayFilter, takeClause } from "./say.ts";

const MODEL = "claude-haiku-5-5";
const MAX_TEXT = 1000;
const MAX_HISTORY = 3;
const HEDGE_MS = Number(Deno.env.get("HEDGE_MS") ?? "1200"); // normal first token ~0.5 s
const VOICE_ID = Deno.env.get("VOICE_ID") ?? "cjVigY5qzO86Huf0OWal"; // ElevenLabs "Eric"
const TTS_MODEL = Deno.env.get("TTS_MODEL") ?? "eleven_flash_v2_5";
// Audio tags ([angry], [laughs]...) only exist in Eleven v3 / v4; with Flash they would be read aloud (2026-11-28).
const TTS_TAGS = /^eleven_v[34]/.test(TTS_MODEL);
const TAG_RE = /\[(angry|frustrated|laughs|excited|sad|surprised)\]\s*/gi;
/** Eric at 1.0 runs ~4.2 words/s and felt rushed; Abraham picked 0.90 + 200 ms by ear (2026-11-05).
 *  0.85 produced a stretched, shout-like artifact at a sentence end. */
const TTS_SPEED = Number(Deno.env.get("TTS_SPEED") ?? "0.9");
const SENTENCE_PAUSE = new Uint8Array(2 * Math.round(24_000 * 0.2)); // 200 ms of PCM s16le silence
const ELEVEN_KEY = Deno.env.get("ELEVENLABS_API_KEY") ?? "";
const APP_TOKEN = Deno.env.get("APP_TOKEN") ?? "";
const ASSEMBLYAI_KEY = Deno.env.get("ASSEMBLYAI_API_KEY") ?? "";
/** How long the app may take to *open* a session with the token (AssemblyAI max 600 s). */
const ASR_TOKEN_TTL_S = 600;

async function asrToken(profile: Profile): Promise<Response> {
  if (!ASSEMBLYAI_KEY) return new Response("asr not configured", { status: 503 });
  // Same call the bench verified (tools/asr_cloud_bench.ts, 2026-12-08).
  const r = await fetch("https://token.assemblyai.com/v1/token", {
    method: "POST",
    headers: { Authorization: ASSEMBLYAI_KEY, "Content-Type": "application/json" },
    body: JSON.stringify({ product: "streaming", expires_in_seconds: ASR_TOKEN_TTL_S }),
  });
  if (!r.ok) {
    console.error("asr token failed", r.status, (await r.text()).slice(0, 200));
    return new Response(`asr token HTTP ${r.status}`, { status: 502 });
  }
  const { token } = await r.json() as { token: string };
  return Response.json(
    { token, expires_in: ASR_TOKEN_TTL_S, keyterms: asrKeyterms(profile) },
    { headers: { "cache-control": "no-store" } },
  );
}

/** Diagnostics only: when set, every reply is also saved as a WAV there (contains no secrets,
 *  but it is the translated speech — keep the folder out of git). */
const DEBUG_WAV_DIR = Deno.env.get("DEBUG_WAV_DIR") ?? "";

async function saveWav(chunks: Uint8Array[], es: string) {
  const n = chunks.reduce((a, c) => a + c.length, 0);
  const wav = new Uint8Array(44 + n);
  const v = new DataView(wav.buffer);
  const str = (o: number, t: string) => [...t].forEach((c, i) => (wav[o + i] = c.charCodeAt(0)));
  str(0, "RIFF"); v.setUint32(4, 36 + n, true); str(8, "WAVEfmt "); v.setUint32(16, 16, true);
  v.setUint16(20, 1, true); v.setUint16(22, 1, true); v.setUint32(24, 24000, true); v.setUint32(28, 48000, true);
  v.setUint16(32, 2, true); v.setUint16(34, 16, true); str(36, "data"); v.setUint32(40, n, true);
  let o = 44;
  for (const c of chunks) { wav.set(c, o); o += c.length; }
  const slug = es.normalize("NFKD").replace(/[^a-zA-Z0-9]+/g, "_").slice(0, 40);
  await Deno.writeFile(`${DEBUG_WAV_DIR}/${new Date().toISOString().replace(/[:.]/g, "-")}_${slug}.wav`, wav);
}

const anthropic = new Anthropic({ apiKey: Deno.env.get("ANTHROPIC_API_KEY"), maxRetries: 1 });
const enc = new TextEncoder();

function sameToken(a: string, b: string): boolean {
  if (!b || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

function frame(type: number, payload: Uint8Array): Uint8Array {
  const out = new Uint8Array(5 + payload.length);
  out[0] = type;
  new DataView(out.buffer).setUint32(1, payload.length);
  out.set(payload, 5);
  return out;
}

/** How acronyms are *said* (the displayed text keeps them as written). ElevenLabs spells all-caps
 *  words; in data centers CRAC is said "crack" (device r21: Eric spelled C-R-A-C). UPS stays spelled. */
const SAY: [RegExp, string][] = [
  [/\bCRACs\b/g, "cracks"],
  [/\bCRAC\b/g, "crack"],
  [/\bCRAHs\b/g, "crahs"],
  [/\bCRAH\b/g, "crah"],
];
export const forSpeech = (t: string) => SAY.reduce((s, [re, to]) => s.replace(re, to), t);

/** Where Haiku stops translating and starts commenting on the input (device r23: "...three
 *  CRACs" — this looks like a maintenance instruction, so I..."). Returns the index or -1. */
const META = new RegExp(
  [
    String.raw`["”]\s*[—–]\s*(this|that|it)\b`,
    String.raw`[—–]\s*(this|that|it) (looks|seems|sounds|appears|is (likely|probably))\b`,
    String.raw`\b(probably|likely|possibly) (means|refers|a typo|a mis)`,
    String.raw`\btranscri(pt|ption|bed)\b`,
    String.raw`\bspeech recogni`,
    String.raw`\b(note|translation):`,
    String.raw`\(note\b`,
  ].join("|"),
  "i",
);
export const metaIndex = (s: string) => s.search(META);

/** Starts ElevenLabs synthesis now; the caller reads the body later, in clause order. */
function startTts(text: string, previous: string): Promise<Response> {
  return fetch(`https://api.elevenlabs.io/v1/text-to-speech/${VOICE_ID}/stream?output_format=pcm_24000`, {
    method: "POST",
    headers: { "xi-api-key": ELEVEN_KEY, "content-type": "application/json" },
    // previous_text keeps prosody continuous across clause requests.
    body: JSON.stringify({
      text: forSpeech(text), model_id: TTS_MODEL, voice_settings: { speed: TTS_SPEED },
      ...(previous ? { previous_text: forSpeech(previous) } : {}),
    }),
  });
}

async function speak(
  text: string,
  history: string[],
  verified: boolean,
  profile: Profile,
  out: WritableStreamDefaultWriter<Uint8Array>,
) {
  const t0 = performance.now();
  const stats: Record<string, number | string> = {
    verified: verified ? 1 : 0,
    profile: `${profile.user}/${profile.trade}/${profile.place}`,
  };
  const system = systemFor(profile, verified);
  const debugPcm: Uint8Array[] = [];
  const prev = history.length ? history.map((h) => `- ${h}`).join("\n") : "(none)";
  const pending: { clause: string; tts: Promise<Response> }[] = [];
  let spoken = "";
  let firstAudioSent = false;
  let audioSentences = 0;

  // Writer: drains clauses in order while Haiku is still generating later ones.
  let producerDone = false;
  let wake: (() => void) | null = null;
  const notify = () => { wake?.(); wake = null; };
  const writer = (async () => {
    let i = 0;
    while (true) {
      if (i >= pending.length) {
        if (producerDone) break;
        await new Promise<void>((r) => (wake = r));
        continue;
      }
      const { clause, tts } = pending[i++];
      await out.write(frame(1, enc.encode(clause)));
      const res = await tts;
      if (!res.ok || !res.body) {
        await out.write(frame(4, enc.encode(`tts HTTP ${res.status}: ${(await res.text()).slice(0, 200)}`)));
        continue;
      }
      if (audioSentences++ > 0) {
        if (DEBUG_WAV_DIR) debugPcm.push(SENTENCE_PAUSE);
        await out.write(frame(2, SENTENCE_PAUSE));
      }
      // PCM s16le: forward whole samples only.
      let carry: Uint8Array | null = null;
      for await (let chunk of res.body) {
        if (carry) { const c = new Uint8Array(carry.length + chunk.length); c.set(carry); c.set(chunk, carry.length); chunk = c; carry = null; }
        if (chunk.length % 2) { carry = chunk.slice(chunk.length - 1); chunk = chunk.slice(0, chunk.length - 1); }
        if (!chunk.length) continue;
        if (!firstAudioSent) { firstAudioSent = true; stats.firstAudioMs = Math.round(performance.now() - t0); }
        if (DEBUG_WAV_DIR) debugPcm.push(chunk);
        await out.write(frame(2, chunk));
      }
    }
  })();

  const enqueue = (raw: string) => {
    // Haiku sometimes wraps the reply in quotes; never speak quotes or punctuation-only pieces.
    const voiced = raw.replace(/^["'“”‘’«»\s]+|["'“”‘’«»\s]+$/g, "");
    // Tags go to the voice only (and only with a model that acts them); text, history and stats never show them.
    const clause = voiced.replace(TAG_RE, "").trim();
    // Which emotions were acted, for the app's session record (2026-11-28); only the tag names, never text.
    for (const m of voiced.matchAll(TAG_RE)) {
      const e = m[1].toLowerCase();
      if (TTS_TAGS) stats.emotion = stats.emotion ? `${stats.emotion},${e}` : e;
    }
    if (!/[\p{L}\p{N}]/u.test(clause)) return;
    pending.push({ clause, tts: startTts(TTS_TAGS ? voiced : clause, spoken) });
    spoken = (spoken + " " + clause).trim();
    notify();
  };

  try {
    const startHaiku = () => {
      const stream = anthropic.messages.stream({
        model: MODEL,
        max_tokens: 300,
        thinking: { type: "disabled" },
        output_config: { effort: "low" },
        // verified = the app's speaker gate confirmed the user's voice (see interpreter_prompt.ts).
        system: [{ type: "text", text: system, cache_control: { type: "ephemeral" } }],
        messages: [{ role: "user", content: `Previous utterances:\n${prev}\n\nCurrent utterance:\n${text}` }],
      });
      stream.on("error", () => {}); // an aborted loser must not surface as an unhandled rejection
      // Text deltas only: the hedge must wait for real text, not the immediate message_start.
      const items = (async function* () {
        for await (const ev of stream) {
          if (ev.type === "content_block_delta" && ev.delta.type === "text_delta") yield ev.delta.text;
        }
      })();
      return { items, abort: () => stream.abort() };
    };
    const say = new SayFilter();
    let buf = "";
    // Unfinished Spanish piece: hold a clause closed by a period until the next one shows it was not the last; the
    // last one is spoken with a comma instead (see isUnfinished).
    const unfinished = isUnfinished(text);
    let held: string | null = null;
    const emit = (clause: string) => {
      if (held !== null) { enqueue(held); held = null; }
      if (unfinished && /\.["'”)]*\s*$/u.test(clause)) held = clause;
      else enqueue(clause);
    };
    const onText = (spoken: string) => {
      buf += spoken;
      const meta = metaIndex(buf);
      if (meta >= 0) {
        stats.metaDropped = buf.slice(meta, meta + 80);
        buf = buf.slice(0, meta);
        return true;
      }
      let cut: [string, string] | null;
      while ((cut = takeClause(buf)) !== null) {
        if (stats.firstClauseMs === undefined) stats.firstClauseMs = Math.round(performance.now() - t0);
        emit(cut[0]);
        buf = cut[1];
      }
      return false;
    };
    // Leaving the loop early returns the generator, which stops reading the winning stream.
    for await (const delta of hedged(startHaiku, HEDGE_MS, () => (stats.hedged = 1))) {
      if (stats.haikuFirstMs === undefined) stats.haikuFirstMs = Math.round(performance.now() - t0);
      if (onText(say.push(delta)) || say.closed) break;
    }
    onText(say.flush());
    if (!say.sawTag) stats.noSayTag = 1;
    if (buf.trim()) emit(buf.trim());
    if (held !== null) {
      stats.openedEnd = 1;
      enqueue(openEnding(held));
      held = null;
    }
  } catch (e) {
    await out.write(frame(4, enc.encode(`haiku: ${e instanceof Error ? e.message : String(e)}`)));
  } finally {
    producerDone = true;
    notify();
  }
  await writer;
  stats.totalMs = Math.round(performance.now() - t0);
  if (DEBUG_WAV_DIR && debugPcm.length) await saveWav(debugPcm, text).catch(() => {});
  stats.english = spoken;
  console.log(JSON.stringify({ es: text, ...stats }));
  await out.write(frame(3, enc.encode(JSON.stringify(stats))));
}

/** Primes the Anthropic prompt cache and keeps HTTP connections to both APIs open, so the
 *  first phrase after Start doesn't pay cold TLS + cache write (device r20: 1.3 s vs ~0.9 s). */
let lastWarm = 0;
async function warm(): Promise<number> {
  const t0 = performance.now();
  // The default profile plus every combo used in the last 30 min, both prompt variants.
  const combos = new Set([`${DEFAULT_PROFILE.user}/${DEFAULT_PROFILE.trade}/${DEFAULT_PROFILE.place}`]);
  for (const [k, at] of recentCombos) if (Date.now() - at < 30 * 60_000) combos.add(k);
  const prompts = [...combos].flatMap((k) => {
    const [user, trade, place] = k.split("/");
    return [systemFor({ user, trade, place }, false), systemFor({ user, trade, place }, true)];
  });
  await Promise.allSettled([
    ...prompts.map((system) =>
      anthropic.messages.create({
        model: MODEL, max_tokens: 1, thinking: { type: "disabled" }, output_config: { effort: "low" },
        system: [{ type: "text", text: system, cache_control: { type: "ephemeral" } }],
        messages: [{ role: "user", content: "Previous utterances:\n(none)\n\nCurrent utterance:\nhola" }],
      })
    ),
    fetch("https://api.elevenlabs.io/", { method: "HEAD" }).then((r) => r.body?.cancel()),
  ]);
  lastWarm = Date.now();
  return Math.round(performance.now() - t0);
}
let lastSpeak = 0;
// Keep the prompt cache (5 min TTL) warm while someone used the relay in the last 30 min.
setInterval(() => {
  if (Date.now() - lastSpeak < 30 * 60_000 && Date.now() - lastWarm > 4 * 60_000) warm().catch(() => {});
}, 60_000);

Deno.serve({ port: Number(Deno.env.get("PORT") ?? 8080), hostname: "0.0.0.0" }, async (req) => {
  const url = new URL(req.url);
  if (req.method === "GET" && url.pathname === "/health") {
    // ?warm=1 only for authenticated clients (it spends a tiny Anthropic call).
    if (url.searchParams.has("warm") && sameToken(req.headers.get("x-app-token") ?? "", APP_TOKEN)) {
      lastSpeak = Date.now();
      return new Response(`warm ${await warm()} ms`);
    }
    return new Response("ok");
  }
  if (req.method === "POST" && url.pathname === "/asr-token") {
    if (!sameToken(req.headers.get("x-app-token") ?? "", APP_TOKEN)) return new Response("unauthorized", { status: 401 });
    const body = await req.json().catch(() => ({})) as { profile?: unknown };
    return await asrToken(resolveProfile(body.profile));
  }
  if (req.method !== "POST" || url.pathname !== "/speak") return new Response("not found", { status: 404 });
  if (!sameToken(req.headers.get("x-app-token") ?? "", APP_TOKEN)) return new Response("unauthorized", { status: 401 });
  let body: { text?: unknown; history?: unknown; verified?: unknown; profile?: unknown };
  try {
    body = await req.json();
  } catch {
    return new Response("bad json", { status: 400 });
  }
  const text = typeof body.text === "string" ? body.text.trim().slice(0, MAX_TEXT) : "";
  const history = Array.isArray(body.history)
    ? body.history.filter((h): h is string => typeof h === "string").slice(-MAX_HISTORY).map((h) => h.slice(0, MAX_TEXT))
    : [];
  lastSpeak = Date.now();
  const { readable, writable } = new TransformStream<Uint8Array, Uint8Array>();
  const out = writable.getWriter();
  (async () => {
    try {
      const profile = resolveProfile(body.profile);
      recentCombos.set(`${profile.user}/${profile.trade}/${profile.place}`, Date.now());
      if (text) await speak(text, history, body.verified === true, profile, out);
      else await out.write(frame(3, enc.encode("{}")));
    } catch (e) {
      console.error("speak failed", e instanceof Error ? e.message : e);
    } finally {
      await out.close().catch(() => {});
    }
  })();
  return new Response(readable, { headers: { "content-type": "application/octet-stream", "cache-control": "no-store" } });
});
