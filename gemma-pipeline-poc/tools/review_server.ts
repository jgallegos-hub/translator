/**
 * Tiny local static server for the review pages under tools/logs (2026-12-08): the browser pane needs http://
 * for the page's script and the audio players. Serves only files inside tools/logs, on 127.0.0.1.
 * Usage: deno run --allow-net=127.0.0.1 --allow-read=. review_server.ts [port]
 */
const ROOT = new URL("./logs/", import.meta.url);
const TYPES: Record<string, string> = {
  html: "text/html; charset=utf-8", wav: "audio/wav", tsv: "text/plain; charset=utf-8",
  csv: "text/plain; charset=utf-8", js: "text/javascript", css: "text/css",
};
const port = Number(Deno.args[0] ?? 8765);

Deno.serve({ hostname: "127.0.0.1", port }, async (req) => {
  const path = decodeURIComponent(new URL(req.url).pathname).replace(/^\/+/, "") || "asr_cloud/review.html";
  if (path.split("/").includes("..")) return new Response("forbidden", { status: 403 });
  try {
    const body = await Deno.readFile(new URL(path, ROOT));
    const ext = path.split(".").pop() ?? "";
    return new Response(body, { headers: { "content-type": TYPES[ext] ?? "application/octet-stream" } });
  } catch {
    return new Response("not found", { status: 404 });
  }
});
