# Reconocimiento de voz en la nube vs Moonshine (8-dic-2026)

## Por qué

Abraham replanteó la dirección del proyecto. Vio en redes servicios en la nube que transcriben con el idioma fijado, vocabulario y filtros.

Nuestra cascada tiene etapas independientes, y **un texto mal oído desencadena una mala traducción**. En el catálogo `tools/calibracion/errores.tsv`, 9 de 32 errores son de reconocimiento (`moonshine` o `moonshine+haiku`).

En octubre elegimos Moonshine Tiny-es en el teléfono por velocidad y costo (`docs/plan-cascada-2026-10.md`), y **nunca lo comparamos contra la nube**.

## Investigación (8-dic)

- **No hay comparaciones independientes en español en tiempo real.** Los rankings públicos (Artificial Analysis, Pipecat) son en inglés. Las cifras en español las publica AssemblyAI, sobre voz leída. Por eso medimos con audio propio.
- **Candidatos elegidos:**
  - **Soniox stt-rt-v6** ($0.12/h): español estricto, contexto y traducción integrada.
  - **ElevenLabs Scribe v3 Live** ($0.22/h): bien rankeado en inglés; ya usamos ElevenLabs.
  - **AssemblyAI STT-3.7-Realtime-Agent** ($0.45/h + $0.10/h de Voice Focus): **filtro de voz cercana** (`voice_focus=near-field`), el único que ataca las voces ajenas del lado del servidor.
- **Descartados por ahora:**
  - Deepgram: malo en español según una tabla de un competidor.
  - OpenAI / Gemini Transcribe: más lentos (0.4–0.8 s).
  - Traducción voz a voz directa (Gemini Live Translate, GPT-Realtime-Translate):
    - pierde la voz Eric y el perfil;
    - exige audio continuo, ~$2.2/h;
    - no publica latencia es→en.
- **Claude no acepta audio** (no verificado; hay una petición abierta en el SDK). Haiku no puede escuchar.

## Método

Herramientas nuevas en `tools/`. Las claves van en variables de usuario de Windows y nunca se imprimen: `SONIOX_API_KEY`, `ASSEMBLYAI_API_KEY`, `ELEVENLABS_STT_API_KEY`. Esta última es una clave **nueva** solo de STT; la de voz no se tocó.

- **`asr_cloud_bench.ts`** (Deno, sin instalar nada):
  - Manda cada fragmento WAV de 16 kHz **en tiempo real**, en tramos de 100 ms, y fuerza el texto final al terminar:
    - Soniox: `finalize`;
    - Scribe: `commit`;
    - AssemblyAI: `ForceEndpoint`.
  - Mide el tiempo desde el último audio hasta el texto final.
  - Solo pone permisos temporales en las URLs.
  - AssemblyAI usa **una sola sesión** para toda la corrida: la cuenta gratuita rechaza más de ~5 sesiones simultáneas y libera lento las cerradas. Además, no acepta envíos de menos de 20 ms.
- **`asr_cloud_run.ps1`**: carga las claves del usuario de Windows y corre el script.
- **`asr_review_page.py` + `review_server.ts`**: página local de revisión **a ciegas**, sin nombres de sistema, en orden distinto por fragmento, con los textos idénticos agrupados. Se sirve en `127.0.0.1:8765` porque el panel del navegador no ejecuta scripts en `file://`.
- **`cascade_bench.py wer`**: ahora corre sin el entorno de Moonshine.

**Audio de prueba**, todo con la voz de Abraham:
- **F0:** 76 fragmentos del corpus leído (`datasets/chunks_smart2/20261014_103127`, frases 0–75), con texto exacto.
- **Campo:** 40 fragmentos reales de noviembre, 5 por sesión, con voz de Abraham (sim ≥ 0.5) y de 2 a 10 s. Algunos se grabaron mientras sonaba la traducción.
- **Ruido 4-dic:** los 6 fragmentos guardados de las rondas con podcast al 100 % (A2, B2, M).

Costo total de las pruebas: centavos por servicio.

## Resultados

**F0, error de reconocimiento (WER):**

| Sistema | WER | Texto final después del audio (mediana / p90 / máx) |
|---|---|---|
| Moonshine Tiny-es (teléfono) | 14.6 % (41 inserciones por eco) | 83 ms en el teléfono (p90 275) |
| ElevenLabs Scribe v3 Live | 6.0 % | 102 / 114 / 151 ms |
| AssemblyAI + Voice Focus | **5.3 %** (0 inserciones) | 117 / 155 / 303 ms |
| Soniox stt-rt-v6 | **5.3 %** | 114 / 146 / 164 ms |

El WER de la nube está inflado porque escriben números con dígitos ("40", "6:45 a.m.") y el guion los tiene con letra.

**Campo, revisión a ciegas de Abraham** (✓ correcto / ~ menor / ✗ cambia el sentido):

| Sistema | ✓ | ~ | ✗ |
|---|---|---|---|
| Moonshine | 28 | 7 | 5 |
| Scribe | 33 | 5 | 2 |
| Soniox | 33 | 5 | 2 |
| **AssemblyAI** | **36** | 1 | 3 |

- **AssemblyAI** quita las voces ajenas y las muletillas ("eh"). Abraham lo valoró: el texto queda más limpio para traducir.
- **Scribe** a veces agrega una voz de fondo. Fue el único que oyó un "**No** importa…" que los demás perdieron, y eso invierte el sentido.
- **Soniox** fue el único que acertó en un "Okay, voy a…".
- Con n = 40, la diferencia entre 36 y 33 es pequeña. Lo que distingue a AssemblyAI es el filtro de voces.

**Ruido 4-dic (podcast al 100 %):**
- Los tres recuperaron "Ya voy, déjame terminar esto. **¿Dónde dejaste las cajas?**", una frase perdida en dos rondas y que Moonshine convirtió en contenido del podcast ("gran cantidad de agua…").
- En el fragmento del ModMic con una voz en inglés de fondo, Soniox y Scribe transcribieron también la otra voz. **AssemblyAI escribió solo la frase de Abraham.**
- **Conclusión: el eslabón débil del 4-dic era el reconocimiento, más que el micrófono.**

**Traducción integrada de Soniox contra Haiku** (slang, sección D del F0, 20 frases):
- Soniox oyó bien el español, pero **tradujo mal 7 de 20**. Ejemplos:
  - "Neta didn't know…"
  - "I'm really raw" (crudo)
  - "what a bear" (qué oso)
  - "Aguas with the step"
  - "No fighting" (no hay bronca)
  - "I'm going to get hurt" (estoy que me lleva)
  - "I already got the 20" (ya me cayó el veinte)
- Haiku acertó en las 20, aunque traducía el texto exacto del guion.
- Latencia de la traducción de Soniox: p50 146 ms.
- **Haiku se queda.**

## Decisión y plan (Abraham, 8-dic)

1. **Integrar AssemblyAI** (Voice Focus near-field) como reconocimiento principal:
   - La app manda el audio en vivo mientras hablas.
   - La clave se queda en el relay de Fly.io, que entrega al teléfono un permiso temporal.
   - Abrir la conexión al detectar voz y cerrarla al recibir el texto (~$0.5–1 por turno, contra ~$4.40 con la conexión abierta 8 h).
   - El perfil también entra como vocabulario (`keyterms_prompt`, `prompt`).
   - **Moonshine queda de respaldo** sin señal.
   - El filtro de voz CAM++ y Haiku con el perfil siguen igual.
   - Medir de punta a punta con los audífonos.
2. **Traducción conforme se habla:** con el texto en vivo, Haiku podría empezar antes, cortando en puntos seguros (fin de oración o de idea). Es un experimento aparte, después del paso 1.
3. **Después:** la voz en la JBL con los audífonos como micrófono (`docs/investigacion-audio-entrada-2026-11.md`).

Latencia esperada del paso 1: igual a hoy en frases típicas (±50–100 ms) y mejor en frases largas y más pareja, porque transcribe mientras hablas. La espera de 0.5 s de silencio no cambia. El riesgo es la señal móvil; para eso queda Moonshine de respaldo.

Los audios, las transcripciones y las marcas se quedan en `tools/logs/asr_cloud/` (ignorado por git).

## Integración en la app (8-dic)

Rama `experimento/asr-nube-2026-12-08` (sobre el modo 2 de LE Audio); respaldo `tools/logs/respaldos/app-le-audio-modo2-2026-12-04.apk`.

- **Relay v19:** `POST /asr-token` con el token de la app → token temporal de AssemblyAI (600 s, de un solo uso) + keyterms del perfil (`asrKeyterms` en `backend/shared/interpreter_prompt.ts`: nombre, personas, ciudad y términos del oficio; máx. 100). La clave queda como secreto de Fly.
- **App:** `asr/CloudStreamingAsr.kt` (WebSocket con OkHttp). El pipeline del VAD le pasa cada fragmento de 32 ms: al empezar la voz abre sesión (`assemblyai-stt-3-7-realtime-agent`, `mode=manual`, `voice_focus=near-field`, `language_codes=["es"]`) y manda el pre-roll; mientras conecta guarda el audio. Al emitir cada fragmento manda `ForceEndpoint`; el motor espera ese turno por una clave del PCM. Sin texto en 2.5 s, error o sin señal → Moonshine con el mismo audio. Sesión cerrada tras 15 s sin voz; el siguiente token se pide por adelantado.
- Sin cambios: filtro RMS del router, filtro de voz CAM++, Haiku con perfil, Eric.

| Ronda | Condición | Fragmentos con voz | Por la nube | Espera del texto final | Total hasta audio |
|---|---|---|---|---|---|
| asr1_casa | sin ruido | 12 | 12 | ~125 ms (103–260) | 0.56–1.35 s |
| asr2_ruido | podcast inglés y español, subiendo hasta muy alto | 42 | 42 | ~130 ms (56–356) | 0.67–1.35 s (2 lentos por Haiku) |
| asr3_ruido (10-dic) | música + voz en español, subiendo; 6 frases encimadas sobre Eric | 20 | 20 | ~145 ms (64–330) | 0.79–1.64 s |

- El ruido no cambió la espera ni metió texto inventado; slang, groserías, frases de 16–18 palabras y UPS/fan coil walls correctos. CRAC → "cracks", CRAH → "CRAS" (Eric los pronuncia igual).
- Sesiones abren en 135–250 ms sin perder audio.
- **Problema:** 2 frases dichas mientras Eric hablaba se descartaron por el filtro estricto de eco (umbral 3000, rms 2981 y 2658), aunque el filtro de voz confirmó que era Abraham. Ese umbral se ajustó con Moonshine + JBL. **Arreglo (sin probar):** con la nube, si el filtro de voz verifica, se usa el filtro normal (1800).
- La energía por palabra (tiempos de palabra de AssemblyAI) no se aplica: siempre cae a la del fragmento completo. Log agregado para revisarlo.

**Siguiente:** ronda 3 con frases encimadas sobre Eric y ruido alto; revisar tiempos de palabra; costo real por turno (tiempo de sesión abierta).

### Ronda 3 (10-dic): hablar encima de Eric

- **Arreglo validado:** 5 de 6 frases dichas mientras Eric hablaba se tradujeron (filtro de voz 0.54–0.69); ninguna la tiró el filtro de eco.
- La sexta (3 palabras, 1.9 s) la bloqueó el **filtro de voz** (sim 0.31 < 0.40): voz mezclada con Eric en una frase muy corta. Un solo caso; si se repite, bajar el umbral sólo durante la voz de Eric.
- 2 fragmentos de puro ruido: AssemblyAI devolvió 0 palabras y el router los descartó por energía.
- Costo: una sesión de ~3.6 min (~$0.03).
- **Energía por palabra:** los tiempos de palabra de AssemblyAI quedan ~800 ms antes del inicio calculado del fragmento (constante en todos los turnos menos el primero), por eso el cálculo siempre caía al fragmento completo. Impacto bajo (la voz verificada ya no pasa por el filtro estricto); por corregir.
- Una frase con pausa a la mitad se partió en dos ("el tiempo que dábamos" / "para que yo siguiera hablando"): corte por 500 ms de silencio. Lo atiende el paso 2.

**Paso 1 validado por Abraham (10-dic).** Siguiente: paso 2, traducción conforme se habla con cortes por fin de idea.

### Versión estable de respaldo (10-dic)

Si el paso 2 sale mal, regresar a esto:
- **Código:** etiqueta git `asr-nube-paso1-estable-2026-12-10` (commit `9dac9fc`; el código de la app es el de `a4304f6`).
- **APK instalado:** `tools/logs/respaldos/app-asr-nube-paso1-2026-12-10.apk`, sha256 `6ac2f0017c3cab4f…` (verificado idéntico al del teléfono). Reinstalar: `adb install -r <apk>`.
- **Relay:** Fly v19, imagen `registry.fly.io/traductor-t2c:deployment-01M9BPZ18HB5JKHG9Y2WJ2F598`. Regresar: `fly deploy -a traductor-t2c --image <imagen>`.
- Configuración en el teléfono: `le_mode.txt` = 2, sin `asr_mode.txt` (nube activa).

