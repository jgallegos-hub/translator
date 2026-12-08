"""Builds a local review page for the field set of the cloud ASR bench (2026-12-08).

For each field chunk: an audio player and what each system heard (Moonshine on the phone, Scribe, AssemblyAI,
Soniox). Blind: the system names are hidden. Abraham marks each transcript as right / minor error / wrong (meaning changed) and can type what he
actually said. Marks live in the page's localStorage (key `asr_review`); Claude reads them from the browser pane.

Usage: python asr_review_page.py   (writes logs/asr_cloud/review.html next to the CSVs)
Stdlib only. The page and the audio stay local (tools/logs is gitignored).
"""
import csv
import html
import json
from pathlib import Path

HERE = Path(__file__).parent
OUT = HERE / "logs" / "asr_cloud"
SYSTEMS = [("moonshine", "Moonshine (teléfono)"), ("scribe", "ElevenLabs Scribe"), ("aai", "AssemblyAI"),
           ("soniox", "Soniox")]


def load(name: str, col: str) -> dict:
    p = OUT / name
    if not p.exists():
        return {}
    return {r["file"]: r[col] for r in csv.DictReader(p.open(encoding="utf-8"))}


def main() -> None:
    rows = list(csv.DictReader((OUT / "field_set.tsv").open(encoding="utf-8"), delimiter="\t"))
    heard = {
        "scribe": load("field_cloud.csv", "scribe"),
        "aai": load("field_aai.csv", "aai"),
        "soniox": load("field_soniox.csv", "soniox"),
    }
    items = []
    for i, r in enumerate(rows):
        path = r["path"].replace("\\", "/")
        texts = {"moonshine": r["moonshine"]}
        for s in ("scribe", "aai", "soniox"):
            texts[s] = heard[s].get(path, "(sin resultado)")
        items.append({"id": i, "audio": "../" + path.split("logs/", 1)[1], "dur": int(r["durMs"]) / 1000,
                      "tts": r["ttsActive"] == "true", "texts": texts})
    # Blind review: system names are hidden and the order changes per fragment (seeded, so a reload keeps it).
    page = TEMPLATE.replace("__ITEMS__", json.dumps(items, ensure_ascii=False)).replace(
        "__SYSTEMS__", json.dumps(SYSTEMS, ensure_ascii=False))
    (OUT / "review.html").write_text(page, encoding="utf-8")
    print(f"{OUT / 'review.html'}  ({len(items)} fragmentos)")


TEMPLATE = r"""<!DOCTYPE html>
<html lang="es"><head><meta charset="utf-8"><title>Revisión de reconocimiento de voz</title>
<style>
 body{font-family:system-ui,sans-serif;max-width:900px;margin:24px auto;padding:0 16px;color:#222}
 .card{border:1px solid #ddd;border-radius:8px;padding:12px 14px;margin:12px 0}
 .hdr{display:flex;gap:12px;align-items:center;flex-wrap:wrap}
 .sys{display:grid;grid-template-columns:170px 1fr auto;gap:8px;align-items:center;padding:4px 0;border-top:1px solid #f0f0f0}
 .name{color:#555;font-size:13px}
 .t{font-size:15px}
 .marks button{border:1px solid #bbb;background:#fff;border-radius:4px;padding:2px 8px;cursor:pointer;margin-left:2px}
 .marks button.on.ok{background:#d9f2df;border-color:#3a9a55}
 .marks button.on.minor{background:#fff3cc;border-color:#c9a227}
 .marks button.on.bad{background:#f8d7d7;border-color:#c0392b}
 input.said{width:100%;margin-top:8px;padding:4px;box-sizing:border-box}
 .tag{font-size:12px;background:#eef;border-radius:4px;padding:1px 6px}
 #progress{position:sticky;top:0;background:#fff;padding:8px 0;border-bottom:1px solid #ddd}
</style></head><body>
<h2>¿Qué sistema oyó bien?</h2>
<p>Escucha cada fragmento y marca cada texto: <b>✓</b> correcto, <b>~</b> error menor (el sentido se entiende),
<b>✗</b> mal (cambia o pierde el sentido). Si ninguno acertó, escribe lo que dijiste. Todo se guarda solo.</p>
<div id="progress"></div>
<div id="list"></div>
<script>
const ITEMS = __ITEMS__;
const SYSTEMS = __SYSTEMS__;
const store = JSON.parse(localStorage.getItem('asr_review') || '{}');
const save = () => { localStorage.setItem('asr_review', JSON.stringify(store)); progress(); };
function progress() {
  const done = ITEMS.filter(it => SYSTEMS.every(([k]) => store[it.id]?.[k])).length;
  document.getElementById('progress').textContent = `Revisados: ${done} de ${ITEMS.length}`;
}
const list = document.getElementById('list');
for (const it of ITEMS) {
  const c = document.createElement('div'); c.className = 'card';
  c.innerHTML = `<div class="hdr"><b>#${it.id + 1}</b><audio controls preload="none" src="${it.audio}"></audio>
    <span class="tag">${it.dur.toFixed(1)} s</span>${it.tts ? '<span class="tag">sonaba la traducción</span>' : ''}</div>`;
  // Identical transcripts (ignoring case, accents and punctuation) are shown once and marked once.
  const norm = (x) => (x || '').toLowerCase().normalize('NFD').replace(/[̀-ͯ]/g, '').replace(/[^a-z0-9ñ ]+/g, ' ').trim().replace(/\s+/g, ' ');
  const order = SYSTEMS.map((s, i) => [s, (i * 7 + it.id * 13) % 11 + Math.sin(it.id * 31 + i)]).sort((a, b) => a[1] - b[1]).map(x => x[0][0]);
  const groups = [];
  for (const k of order) {
    const g = groups.find(g => norm(it.texts[g.keys[0]]) === norm(it.texts[k]));
    if (g) g.keys.push(k); else groups.push({ keys: [k] });
  }
  groups.forEach((g, idx) => {
    const row = document.createElement('div'); row.className = 'sys';
    const t = document.createElement('div'); t.className = 't'; t.textContent = it.texts[g.keys[0]] || '(vacío)';
    const n = document.createElement('div'); n.className = 'name';
    n.textContent = 'Texto ' + (idx + 1) + (g.keys.length > 1 ? ` (oído igual por ${g.keys.length})` : '');
    const m = document.createElement('div'); m.className = 'marks';
    for (const [v, sym] of [['ok', '✓'], ['minor', '~'], ['bad', '✗']]) {
      const b = document.createElement('button'); b.textContent = sym; b.className = v;
      if (store[it.id]?.[g.keys[0]] === v) b.classList.add('on');
      b.onclick = () => {
        store[it.id] = store[it.id] || {};
        for (const k of g.keys) store[it.id][k] = v;
        m.querySelectorAll('button').forEach(x => x.classList.toggle('on', x === b)); save();
      };
      m.appendChild(b);
    }
    row.append(n, t, m); c.appendChild(row);
  });
  const said = document.createElement('input'); said.className = 'said';
  said.placeholder = 'Lo que dije (opcional, si ninguno acertó)'; said.value = store[it.id]?.said || '';
  said.oninput = () => { store[it.id] = store[it.id] || {}; store[it.id].said = said.value; save(); };
  c.appendChild(said); list.appendChild(c);
}
progress();
</script></body></html>
"""

if __name__ == "__main__":
    main()
