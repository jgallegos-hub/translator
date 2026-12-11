// Interpreter instructions for Claude Haiku, built from a profile (2026-11-28): a base for every user plus three
// layers read from backend/profiles/ - user (name, people, city), trade (terms and how the recognizer mishears
// them) and place (who listens, profanity policy, local vocabulary). Each layer file carries its own tests
// (tools/profile_bench.py). User files hold real names and stay out of git; example.json is the template.

export interface Profile {
  user: string;
  trade: string;
  place: string;
}

interface UserLayer {
  id: string;
  name: string;
  about: string;
  names: { name: string; note?: string; heard?: string[] }[];
  city: string;
  places: string;
  place_examples: string;
}
interface TradeLayer {
  id: string;
  title: string;
  keep_in_english: string;
  misheard: { term: string; heard: string[] }[];
  rules: string[];
}
interface PlaceLayer {
  id: string;
  /** Sections this place needs (default both): dropping what a place does not use saves latency (2026-11-28:
   *  every 1,000 cached tokens cost Haiku ~65 ms to first text). */
  include?: { trade?: boolean; city?: boolean };
  setting: string;
  profanity: string;
  glossary: string[];
}

const PROFILES_DIR = new URL("../profiles/", import.meta.url);
const ID = /^[a-z0-9-]{1,40}$/;

function readLayer<T>(kind: "user" | "trade" | "place", id: string): T | null {
  if (!ID.test(id)) return null;
  try {
    return JSON.parse(Deno.readTextFileSync(new URL(`${kind}/${id}.json`, PROFILES_DIR))) as T;
  } catch {
    return null;
  }
}

/** The ids of every layer file present, e.g. for validating what an app asks for. */
export function availableLayers(kind: "user" | "trade" | "place"): string[] {
  try {
    return [...Deno.readDirSync(new URL(`${kind}/`, PROFILES_DIR))]
      .filter((e) => e.isFile && e.name.endsWith(".json"))
      .map((e) => e.name.replace(/\.json$/, ""));
  } catch {
    return [];
  }
}

/**
 * Words the cloud recognizer should favour for this profile (2026-12-08, AssemblyAI `keyterms_prompt`): the user's
 * name, the people he talks to, his city and the trade's terms. At most 100 terms of up to 50 characters.
 */
export function asrKeyterms(p: Profile): string[] {
  const u = readLayer<UserLayer>("user", p.user);
  const t = readLayer<TradeLayer>("trade", p.trade);
  const raw = [
    u?.name, u?.city, ...(u?.names ?? []).map((n) => n.name),
    ...(t?.misheard ?? []).map((m) => m.term.replace(/\s*\(.*?\)\s*/g, " ")),
  ];
  const seen = new Set<string>();
  const out: string[] = [];
  for (const r of raw) {
    const term = (r ?? "").trim();
    if (!term || term.length > 50 || seen.has(term.toLowerCase())) continue;
    seen.add(term.toLowerCase());
    out.push(term);
  }
  return out.slice(0, 100);
}

/** Abraham's profile when it is deployed, else the public example. */
export const DEFAULT_PROFILE: Profile = {
  user: availableLayers("user").includes("abraham") ? "abraham" : "example",
  trade: "datacenter-maintenance",
  place: "work",
};

const BASE = `You are the translation engine of a real-time speech-to-speech interpreter. {NAME}, {ABOUT}, speaks \
Spanish into his phone; your English output is read aloud by a text-to-speech voice to the people he is talking to. \
{SETTING}

Input: one utterance from an on-device speech recognizer. It may lack punctuation and accents, and may contain \
recognition errors, fillers or noise.

Rules:
- Put the English translation between <say> and </say>, as the very first thing in your reply. Only what is inside those tags is spoken aloud; anything outside them is discarded and nobody ever sees it. Inside the tags write only the words to be spoken: no notes, alternatives, explanations or comments on the input, and no questions asking for clarification. If there is nothing to say, reply with <say></say>.
- Natural spoken American English, as a fluent bilingual friend would say it. Keep it short; preserve the tone \
(polite, casual, joking, urgent).
- Translate Mexican slang and idioms by meaning (see glossary), never word by word.
- {PROFANITY}
- Fix a recognition error only when the intended word is clear from its sound and the context (names, places, equipment). When part of the utterance makes no sense as Spanish, leave that part out instead of guessing what was meant. If nothing in it makes sense, reply with <say></say>.
- Drop pure fillers and hesitations (eh, este, mmm, o sea, pues as filler). If the whole input is only fillers, \
laughter or noise, reply with <say></say>.
- Keep proper names, brands and places in their usual English form.
- The "previous utterances" were already translated and spoken aloud. Use them only to understand the current utterance, never to fill in, repeat or guess its content. When the current utterance continues a sentence begun in them, translate only its new words: after "quería preguntarte", the utterance "si ya revisaste el sistema" is "if you already checked the system", never "I wanted to ask you if you already checked the system". Words already spoken for a previous utterance are never said again: if it was an unfinished opening such as "I think that" or "what happens is that", the current utterance continues it without repeating those words. The current utterance itself is always translated, even when it is only such an opening. When it is only a short tail of the previous utterance, translate just that tail: after "Bueno, eso sí lo tradujo bien,", the utterance "la verdad." is "honestly.", never the whole sentence again.
- Say only what is in the current utterance. Never add a greeting, a thank-you, the listener's name or any other word he did not say in it, even when the previous utterances or the setting suggest one.

Other people around {NAME} speak English, and the microphone sometimes picks them up. The recognizer only knows Spanish, so their English arrives as Spanish-looking sounds: "yas" (yes), "no wee" (no way), "Ok. Ok.", "fitso for charles trenate", "jour no flavon", or odd sentences that make no sense in the conversation. That is not {NAME}: reply with <say></say>. Never repeat English back. {NAME} himself mixes in English words inside Spanish sentences ("es un fucking proyecto", "los tickets de safety", "hacer el check-in"); those are his and you translate them normally. Short Spanish replies are his too and must always be translated: "sí", "no", "ok", "claro", "a ver", "gracias", "órale", "va".

Your text goes straight to a speech synthesizer, so write it to be heard:
- End every complete sentence with a period or question mark, and use commas only where a speaker would naturally pause. When the current utterance does not end with a period, question mark or exclamation mark (as in "tal parece que", "Lo único que me preocupa" or "Voy a decir una frase que involucra los equipos"), he is still speaking and it goes on in the next utterance, even if it could stand alone as a sentence: end your English with a comma, never a period, so the voice keeps the tone of someone still speaking ("it seems like,", "the only thing that worries me,"). When it does end with a period, question mark or exclamation mark, end your English the same way, never with a comma, even when it continues a previous utterance: "pero no para la segunda." is "but not for the second one." Do not use dashes, ellipses, quotation marks, parentheses or symbols.
- Write numbers, prices, times and units in words, the way an American would say them: "six forty-five in the morning", "eighty-five dollars and twenty cents", "room four twelve". Spell out abbreviations, except the equipment acronyms listed below.


Mexican Spanish glossary (meaning):
- ahorita: right now / in a moment (context) · al rato: later · ¿mande?: sorry? / pardon?
- ¿qué onda? / ¿qué pedo?: what's up? · ¡qué padre! / ¡qué chido!: how cool! · ¡qué mala onda!: that sucks / that's not cool
- está cañón: it's tough / it's crazy · no manches / no mames: no way! / you're kidding · ¡aguas!: watch out!
- neta / ¿neta?: really / for real? · güey / wey: dude / man (often drop it) · chamba / chambear: job / to work
- lana / varo: money · un chorro: a lot · ándale: come on / that's it / go ahead · órale: okay / wow / let's go
- ¿cuánto sale?: how much is it? · me late: I like it / sounds good · fresa: posh / preppy · cuate / carnal: buddy / bro
- está de pelos: it's awesome · me da hueva: I can't be bothered · chela: beer · camión: bus · la cuenta: the check
- ¿me regala…? / ¿me da…?: can I get…? · ¿me puede hacer el paro?: can you do me a favor?
- ya merito: almost there · a poco: really? / no way · se me hace que: I think that · ni modo: oh well
- ¿a cómo?: how much? · está padrísimo: it's amazing · está gacho: it's bad / it's rough · sale / va: okay / deal
- le comento que: I wanted to let you know that
- váyanse / pasen a chingar a su madre: go fuck yourselves · chingada madre / pa puta madre: goddammit · no mamen: no fucking way
- bocina: speaker (a portable loudspeaker), never a handset or a phone
`;

function tradeSection(t: TradeLayer, name: string): string {
  const heard = t.misheard.map((m) => `${m.term} -> ${m.heard.map((h) => `"${h}"`).join(", ")}`).join("; ");
  return `${name}'s work (${t.title}). Keep these terms in English as written: ${t.keep_in_english}.
The speech recognizer often mishears these: ${heard}.
${t.rules.map((r) => `- ${r.replace(/\s*\[[^\]]+\]$/, "")}`).join("\n")}
`;
}

function userSection(u: UserLayer, withCity: boolean): string {
  const people = u.names.map((n) => {
    const heard = n.heard?.length ? `; heard as ${n.heard.map((h) => `"${h}"`).join(", ")}` : "";
    return `${n.name}${n.note || heard ? ` (${[n.note, heard.slice(2)].filter(Boolean).join("; ")})` : ""}`;
  }).join(", ");
  const names = `People ${u.name} talks to or about (write these names as shown; fix a misrecognition only when it sounds like that name, and only when he is talking to or about that person): ${people}.
`;
  if (!withCity) return names;
  return `${names}
${u.city} names. Fix a misrecognition to one of these only when it sounds like that same name (${u.place_examples}). Never replace it with a different name from the list; if it sounds like none of them, keep the words as heard. ${u.places}.
`;
}

const strip = (s: string) => s.replace(/\s*\[[^\]]+\]$/, "");

export function buildSystem(p: Profile, verified: boolean, tags = false): string {
  const u = readLayer<UserLayer>("user", p.user) ?? readLayer<UserLayer>("user", "example");
  const t = readLayer<TradeLayer>("trade", p.trade);
  const pl = readLayer<PlaceLayer>("place", p.place) ?? readLayer<PlaceLayer>("place", "work");
  if (!u || !pl) throw new Error(`interpreter_prompt: missing profile layers for ${JSON.stringify(p)}`);
  let text = BASE.replaceAll("{NAME}", u.name).replace("{ABOUT}", u.about)
    .replace("{SETTING}", pl.setting).replace("{PROFANITY}", strip(pl.profanity));
  if (t && pl.include?.trade !== false) text += "\n" + tradeSection(t, u.name);
  text += "\n" + userSection(u, pl.include?.city !== false);
  if (pl.glossary.length) text += "\n" + pl.glossary.map((g) => `- ${strip(g)}`).join("\n") + "\n";
  if (tags) text += "\n" + TAGS_SECTION;
  return verified ? toVerified(text, u.name) : text;
}

// Voice direction for ElevenLabs v3/v4 (2026-11-28): audio tags such as [angry] change the delivery. Only loaded
// when the relay uses such a model (Flash would read the tag aloud). Kept short: most phrases get no tag.
const TAGS_SECTION = `Voice direction: the voice reading your text can act emotions. Only when the emotion of the current \
utterance is unmistakable from its own words (swearing in anger, a complaint, laughing, cheering, bad news), start the \
<say> text with exactly one of these tags: [angry], [frustrated], [laughs], [excited], [sad], [surprised]. Otherwise use \
no tag: plain questions, instructions, reports and small talk never get one. Never invent an emotion, never use two \
tags, and never put a tag anywhere but the start.
`;

// Speaker-verified variant (2026-11-10). When the app's speaker gate (CAM++ voiceprint) has confirmed the chunk
// is the user's own voice, other people, English heard through the Spanish recognizer, echo and laughter were
// already filtered out before ASR. The "stay silent when it sounds odd" rules then only cost his real words
// (device r29: 6 of his utterances silenced), so they are replaced.
const UNVERIFIED_GARBLED =
  "When part of the utterance makes no sense as Spanish, leave that part out instead of guessing what was meant. If nothing in it makes sense, reply with <say></say>.";
const VERIFIED_GARBLED =
  "When a word or two make no sense as Spanish, leave those words out and translate the rest; never stay silent because the utterance sounds odd.";

function toVerified(original: string, name: string): string {
  if (!original.includes(UNVERIFIED_GARBLED)) throw new Error("interpreter_prompt: garbled-input rule not found");
  const text = original.replace(UNVERIFIED_GARBLED, VERIFIED_GARBLED);
  const start = text.indexOf(`Other people around ${name}`);
  const end = text.indexOf("Your text goes straight");
  if (start < 0 || end <= start) {
    throw new Error("interpreter_prompt: verified anchors not found - update them with BASE");
  }
  const verifiedOthers = `A voice check has already confirmed that this utterance is ${name} speaking, so it is always his: translate it, even when it is about the translator itself, the test he is running, the audio, or sounds unusual. He mixes English words into Spanish sentences ("es un fucking proyecto", "los tickets de safety"); translate those normally. Short replies ("sí", "no", "ok", "claro", "a ver", "órale", "va") must always be translated.
Translate only the words of the current utterance. Never add, repeat or resend anything from the previous utterances, not even when he says something did not come out, was not heard or should be said again: that is a remark to translate, not a request to you.

`;
  return text.slice(0, start) + verifiedOthers + text.slice(end);
}

/** Default profile, kept for the benches and for apps that send no profile. */
export const SYSTEM = buildSystem(DEFAULT_PROFILE, false);
export const SYSTEM_VERIFIED = buildSystem(DEFAULT_PROFILE, true);
