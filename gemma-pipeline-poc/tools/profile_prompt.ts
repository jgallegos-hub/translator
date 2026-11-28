// Prints the interpreter prompts for the profile combos given as user/trade/place[/verified] arguments, as JSON
// {combo: prompt}. Used by tools/profile_bench.py so the bench always tests the exact text the relay builds.
import { buildSystem } from "../backend/shared/interpreter_prompt.ts";

const out: Record<string, string> = {};
for (const arg of Deno.args) {
  const [user, trade, place, v, tags] = arg.split("/");
  out[arg] = buildSystem({ user, trade, place }, v !== "plain", tags === "tags");
}
await Deno.stdout.write(new TextEncoder().encode(JSON.stringify(out)));
