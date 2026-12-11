# gemma-pipeline-poc — Progress

Standalone Android POC that closes the speech-to-speech loop for the
Travel2Chicago real-time ES→EN translator: **Mic → Silero VAD → Chunker →
Gemma 4 E4B AST → Kokoro-82M TTS → Speaker**, all in one process on the
Xiaomi 15T Pro.

---

## Fase 4: Gemma AST en Pipeline ✅ COMPLETADA (junio 2026)

POC integrado validado en device. AST pipeline conectado: chunks 3–6 s del
chunker (Fase 3) → traducción ES→EN en pantalla en ~2 s. Commit que cerró
Fase 4: **`92e4a88`**, fixes post-validación en **`5253440`**.

### Resultados:
- **Primera traducción end-to-end** funcionando (<3 s desde end-of-speech)
- **Traducciones consecutivas** estables, avg latency ~2.7–3.3 s en GPU
- **Sin OOM** con Gemma cargado (~2.5 GB) sobre Silero (~2 MB) + Oboe
- **39 unit tests heredados** de Fase 3 + 10 nuevos (`WavBuilderTest`,
  `AstChunkRouterTest`) — todos passing
- **GPU → CPU fallback** funcional (no triggereado en device real, pero
  testeado con manifest stub)

### Fixes post-validación (commit `5253440`):
1. **Dispatch log noise** documentado como inevitable. LiteRT-LM 0.12.0
   emite cientos de `[litert_dispatch.cc:113] No dispatch library found`
   durante `engine.initialize()`. `EngineConfig` no expone
   `dispatchLibDir` y el log viene del lado nativo
   (`__android_log_print`), no filtrable desde Kotlin. Documentado en
   `GemmaAstEngine.kt` y README → Known noise.
2. **Prompt completeness**. Output observado se truncó en
   "start a new" cuando debía ser "start a new shift". Prompt actualizado
   a `"Translate the following Spanish audio to English completely.
   Output the full translated sentence without truncating. Respond with
   only the English translation, no other text or commentary."`
3. **Graceful router shutdown**. `stop()` (rename → `cancel()`) ahora
   tiene contraparte `suspend stopGracefully(drainTimeoutMs = 8_000L)`
   que cierra el channel y espera al consumer a drenar lo pendiente
   antes de retornar. `ViewModel.stopPipeline()` lo lanza en
   `viewModelScope` para no bloquear el stop principal; `onCleared`
   sigue con `cancel()` duro porque no es suspend.

### Lecciones técnicas:
- `Conversation.sendMessage(Contents.of(AudioBytes, Text))`: el orden
  audio-FIRST / texto-LAST es obligatorio (Fase 0 ya lo había documentado;
  ratificado aquí).
- `EngineConfig` 0.12.0 = `{modelPath, backend, audioBackend, maxNumTokens,
  cacheDir}`. Sin más settings.
- LiteRT-LM no expone `Conversation.reset()` ni `Conversation.clear()` →
  ver Fase 5 para la consecuencia.
- AndroidManifest `<application>` requiere `<uses-native-library>` para
  `libOpenCL.so` + `libvndksupport.so`, **dentro** de `<application>`,
  no como hermano. Fuera no rompe el build pero el GPU backend falla en
  runtime sin error útil.
- `largeHeap=true` + `MANAGE_EXTERNAL_STORAGE` requeridos. HyperOS
  acepta `requestLegacyExternalStorage=true` sin prompt extra.

### 12/12 criterios Go/No-Go: PASS

---

## Fase 5: Kokoro TTS ✅ COMPLETADA (junio 2026)

Pipeline end-to-end **completo**: Mic → Silero VAD → Chunker → Gemma AST
→ Kokoro TTS → JBL Go 4 (Bluetooth). Texto inglés sintetizado en voz
natural y reproducido fuera del aparato. Commits `f11f55e` → `e22c797`.

### Resultados device testing (Xiaomi 15T Pro):
- **Traducciones correctas y naturales**, ej.:
  - "Hello Luisa, how did you wake up today? How was your weekend?"
- **0 errores, 0 drops** en operación normal
- **Kokoro**: 54 voces cargadas del NPZ real, `af_heart` default,
  ~1.3 s de load, síntesis 1.5–5 s por oración
- **Gemma**: 2.7–3.3 s por traducción, GPU backend, conversation per chunk
- **78 unit tests** passing (49 heredados de Fase 4 + Phonemizer 9 +
  Tokenizer 6 + TtsRouter 6 + KokoroTtsEngineUtils 5 + TtsConfig 4 +
  VoicesNpz 9)

### Fixes aplicados durante la validación (en orden):

**Fix 1 — `TtsConfig.modelFilename`** (commit `ed3c8ea`):
Default cambiado de `kokoro-v1.0.onnx` (fp32 ~310 MB) a
`kokoro-v1.0.int8.onnx` (~88 MB). El fp32 no cabe en el RAM budget
junto con Gemma (~2.5 GB) + Silero + buffers.

**Fix 2 — Assets reales** (commit `ed3c8ea`):
- `kokoro_config.json`: vocab 178-token IPA copiado **verbatim** de
  `thewh1teagle/kokoro-onnx/src/kokoro_onnx/config.json`. Los IDs están
  baked en el modelo — usar otro mapping da audio basura.
- `cmudict_ipa.dict`: 125 074 entradas, ~3 MB, de
  `puff-dayo/Kokoro-82M-Android` (rama `latest`). Tab-separado
  `WORD\tIPA`, comentarios `;;;`, variantes `WORD(N)` dedupeadas al
  cargar.
- Stub `kokoro_dict_en_us.txt` eliminado.

**Fix 3 — ONNX I/O convention detection** (commit `ed3c8ea`):
Kokoro v1.0 tiene dos exports en circulación:
| Export | Tokens input | Speed input | Output |
|---|---|---|---|
| Newer | `input_ids` (int64) | `speed` (**int32**) | `audio` por nombre |
| Older | `tokens` (int64) | `speed` (float32) | igual |

`KokoroTtsEngine.load()` inspecciona `session.inputInfo` y selecciona la
convención correcta. Tokens se envuelven con PAD en ambos extremos
(`[0, ...tokens, 0]`, equivalente al `tokens = [[0, *tokens, 0]]` del
reference Python).

**Fix 4 — Tokenizer / Phonemizer per-character** (commit `ed3c8ea`):
El refactor durante research reveló que el diseño inicial estaba mal —
Kokoro tokeniza **char por char** del string IPA, no fonema por fonema:

| Antes | Ahora |
|---|---|
| `Phonemizer.phonemize(): List<String>` | `Phonemizer.phonemize(): String` |
| `Tokenizer.tokenize(List<String>)` con map `phoneme→ID` | `Tokenizer.tokenize(String)` con map `char→ID` |
| Tokenizer añadía BOS/EOS internamente | Tokenizer puro; engine wrappea con PAD |
| Lookup lowercase | Lookup **uppercase** (convención CMU) |

**Fix 5 — VoicesLoader NPZ format** (commit `3df8486`):
`voices-v1.0.bin` NO es un blob plano de float32 concatenados — es un
**NPZ** (ZIP de archivos `.npy`), uno por voz. Cada voz es
`[511, 1, 256]` float32. Python hace `voice = voice[len(tokens)]` antes
del PAD wrap → vector `[1, 256]` por sentencia.

Reescribí `VoicesLoader.kt` como `VoicesNpz` con un parser `.npy`
v1/v2 (magic, header len uint16/uint32, dict ASCII de Python) +
`VoiceStyles.styleFor(name, tokenCount)` que carva el slice 256-float
en offset `tokenCount * 256`. En device cargó las 54 voces reales.

**Fix 6 — Conversation per chunk** (commits `070a444` + `e22c797`):
Reusar una sola `Conversation` para todas las traducciones causaba dos
síntomas con la misma raíz:
- Traducción #4 echaba `concat(#1, #2, #3)` — el historial seguía vivo
  en el KV cache y el modelo lo re-emitía como contexto reciente.
- ~Traducción #6–#7 tiraba `LiteRtLmJniException: Failed to invoke the
  compiled model` — context window overflow con audio tokens dominando.

LiteRT-LM 0.12.0 no expone `Conversation.reset()`. Fix: crear una
`Conversation` fresca por `translate()` (~ms, despreciable vs ~2 s de
inferencia).

Pero LiteRT-LM **solo permite una `Conversation` activa por `Engine`**
(`FAILED_PRECONDITION: A session already exists` en la segunda
creación). Fix completo: trackear `currentConversation` y cerrarla
antes de crear la siguiente. `engine.close()` también la libera para no
filtrar la sesión JNI en `onCleared()`.

### Issues conocidos pendientes (no blocking):

1. **Feedback loop mic ↔ speaker** — si el speaker BT está cerca del
   USB mic, el TTS se realimenta y dispara el VAD. Workaround temporal:
   separar mic de speaker físicamente. Solución producción: mic
   unidireccional + speaker cableado USB DAC (sin BT) + mute durante
   playback.

2. **Gemma meta-texto en chunks con poco speech** — responde literales
   como `"audio not provided"` o `"I cannot translate"` cuando el chunk
   tiene mayormente silencio o ruido. Solución: post-filtro por
   keywords (`"audio not provided"`, `"I cannot"`, `"as an AI"`) o
   pre-filtro por RMS del chunk antes de mandar a Gemma.

3. **Latencia primera frase ~14 s** — acumulación 6 s (max chunk) +
   Gemma 2.8 s + Kokoro 5 s. Aceptable para validación; mejora real
   requiere streaming AST (`AudioStreamingEnabled` en LiteRT-LM) +
   streaming TTS por oración. Ambos son trabajo futuro.

4. **Mute durante playback** — sin gating, el VAD procesa la salida del
   speaker como si fuera nuevo speech, generando ciclos. Implementar:
   `TtsAudioPlayer` notifica `playing=true/false` al pipeline, y el
   pipeline ignora frames mientras `playing=true`. Cap simple en el
   ViewModel.

### Lecciones técnicas:
- `voices-v1.0.bin` y formatos parecidos en HuggingFace **siempre**
  pueden ser NPZ — verificar con `unzip -l` antes de asumir layout
  plano. El reference Python usaba `np.load()` que detecta ambos
  automáticamente; eso ocultó el formato real.
- LiteRT-LM 0.12.0: `Conversation` no es resettable y solo una activa
  por Engine. Patrón obligatorio para multi-turn audio = create+close
  per call.
- ONNX exports del mismo modelo cambian nombres de inputs entre
  versiones publicadas (`tokens` vs `input_ids`, `speed` float vs
  int32). Detect en runtime via `session.inputInfo` + ramificar el
  binding, no asumir.
- Outputs ONNX leídos por **nombre** (`results.get("audio")`), nunca
  por índice — misma lección que Silero v5 Fase 3.
- AudioTrack 24 kHz independiente del path Oboe 16 kHz convivieron sin
  glitches BT — la decisión D1 ("dos rutas separadas, no resamplear")
  fue la correcta.
- Per-char tokenization vs per-phoneme: cuando un reference repo
  define una API en su tokenizador, copiar la API exacta antes de
  inventar abstracción propia.

### 12/12 criterios Go/No-Go: PASS

---

## Estabilización post-Fase 5 ✅ COMPLETADA (julio 2026)

Los dos ciclos de contaminación observados durante el primer testing
end-to-end de Fase 5 (feedback loop mic↔speaker y meta-texto de Gemma
llegando a Kokoro) están cerrados. Commits: **`6fc65af`** + **`15f509d`**.

### Cambios:

**1 — Filtros de garbage en `AstChunkRouter`** (commit `6fc65af`):
- **Pre-filtro RMS** en `AstConfig.rmsThreshold` (default 500). Chunks
  con RMS por-sample debajo del umbral se descartan **antes** de la
  llamada a Gemma → ahorra ~2.8 s de GPU cada vez que el chunker emite
  algo con poco speech real. Contador `totalDiscardedLowEnergy`
  expuesto en UI.
- **Post-filtro meta-texto** en `AstConfig.metaTextPatterns`. Substring
  match sobre `text.trim().lowercase()` — si hay hit, la respuesta se
  dropea **antes** de emitir `TranslationReady` al bus, así Kokoro
  nunca sintetiza meta-texto por el speaker. Contador
  `totalDiscardedMeta` expuesto en UI.

**2 — Meta-text list ampliada** (commit `15f509d`): la lista original
de 6 patrones cubría respuestas de "no-input" ("not provided",
"no audio", "please provide", "no spanish", "cannot translate",
"no speech") pero dejaba pasar los **preámbulos de asistente**
observados en device — ejemplos reales:
- `"The translation of the Spanish audio is: 'I'm going to the store.'"`
- `"Here is the translation: hello"`
- `"The audio is: hello"`

6 patrones nuevos agregados al default: `"translation of"`,
`"the translation"`, `"spanish audio"`, `"translate the"`,
`"here is the"`, `"the audio"`. **Total: 12 patrones**. Nuevo test
`AstChunkRouterTest#default AstConfig patterns catch the assistant-
preamble leak observed on device` valida contra la frase exacta usando
el `AstConfig` real (sin override de patrones) — si alguien acorta la
lista sin querer, el test rompe.

**3 — Mute VAD durante TTS playback** (commit `6fc65af`): shared
`AtomicBoolean ttsPlaying`, ownado por el ViewModel:
- `TtsAudioPlayer.play()` lo levanta antes del primer
  `AudioTrack.write()` y lo baja en `finally` (garantiza cierre incluso
  si el coroutine se cancela mid-playback).
- `VadChunkingPipeline.setTtsPlayingRef(ref)` recibe la referencia
  antes de `start()`. En `handleAudioData`, si `ttsPlaying.get()` es
  `true`, hace `return` inmediato — no reassembler, no VAD, no
  chunker. Log edge-triggered: **una línea** al empezar mute, **una**
  al terminar con contador de frames droppeados. No spam.
- La UI muestra el estado live `🔇 VAD muted (TTS)` ↔ `🎙 VAD live` y
  el total de frames droppeados desde el último `start`.

**4 — Reset del chunker + VAD + reassembler en el edge de mute**
(commit `15f509d`): sin este reset, el frame post-mute concatenaba a
un buffer pre-mute con un gap de varios segundos de TTS. Gemma recibía
una utterance temporalmente rota y respondía con basura.

Nuevo helper `VadChunkingPipeline.handleMuteRisingEdge()`, invocado
una sola vez en el edge `false→true`:
- Chunker `collecting=true` **y** `currentSampleCount >= minChunkSamples`
  → `flush()` y emite el chunk (Gemma recibe algo coherente de lo que
  se dijo pre-mute).
- Chunker `collecting=true` **y** buffer `< minChunkSamples`
  → discard silencioso; muy corto para traducir.
- Incondicional: `chunker.resetAll()` (buffer + preRoll + silenceCount
  + collecting) + `processor.reset()` (state machine + LSTM state +
  context prefix Silero v5) + `reassembler.reset()` (descarta hasta
  511 samples residuales pre-mute que hubieran splicheado al primer
  frame post-mute).

`AudioChunker` extendido con `currentSampleCount: Int` (getter),
`minChunkSamples: Int` (ahora público — el pipeline usa el MISMO valor
que `feed()` internamente para no divergir), y `resetAll()` (que es
`reset()` **más** `preRoll.clear()`).

### Tests nuevos (total suite ahora ~86):
- `AstChunkRouterTest` (5 nuevos post-Fase 5): low-RMS discard, high-RMS
  pass-through, meta-text discard con `expectNoEvents()` sobre
  `TranslationReady`, case-insensitive match, clean replies pasan
  cuando la lista está configurada. + 1 nuevo del pattern-leak con
  `AstConfig` default.
- `AudioChunkerTest` (2 nuevos): `currentSampleCount` tracking,
  `resetAll` clears buffer + preRoll (verifica que un nuevo SPEECH
  frame post-reset no arrastra pre-roll viejo — el buffer nuevo tiene
  exactamente `BLOCK` samples).

### Issues conocidos pendientes (no blocking):

1. **Feedback loop mic ↔ speaker (físico)** — el mute software cortó
   el ciclo digital, pero cuando el JBL Go 4 está pegado al Saramonic
   USB, el propio Silero VAD puede confundirse con el eco durante los
   transients de fin de playback (el mute baja justo antes de que se
   apague el último buffer del `AudioTrack`). Solución producción:
   mic unidireccional apuntando lejos del speaker + speaker cableado
   USB DAC (sin BT, para latencia determinística).

2. **Gemma con slang mexicano produce traducciones garbled** —
   ejemplo real en device: "no mames" → "store no asa". El modelo
   Gemma 4 E4B está entrenado con español neutro; expresiones muy
   coloquiales (regionalismos, groserías, contracciones informales)
   caen en OOV semántico. Optimización futura: (a) tuning del prompt
   con hints de registro ("informal Latin American Spanish"), (b)
   evaluar un modelo fine-tuned para es-MX, (c) fallback a un
   translator de texto si Gemma falla en confianza.

3. **Latencia primera frase ~14 s** — sigue siendo el mismo cuello:
   acumulación 6 s (max chunk) + Gemma 2.8 s + Kokoro 5 s. Los filtros
   RMS + mute no cambian la latencia percibida en el happy path.
   Siguiente: **Fase 6 Streaming AST** (`AudioStreamingEnabled` en
   LiteRT-LM) reduce Gemma a "primera palabra en ~500 ms",
   posiblemente combinado con streaming TTS por oración → percepción
   ~2–3 s.

4. **JBL Go 4 BT se desconecta por inactividad** — en el testing
   sostenido de estabilización el speaker BT se pone a dormir después
   de ~30–60 s sin audio; al volver a hablar los primeros ~300 ms de
   TTS se pierden porque el codec A2DP tarda en re-negociar. Sin
   solución razonable en software; reemplazar con speaker cableado
   USB DAC en producción.

---

---

## Fase 6: Optimización de latencia ✅ VALIDADA EN DEVICE (julio 2026)

Commits: **`20bc326`** (Stage A) + **`937a5bf`** (Stage B) + **`54661d2`**
(Stage C) + **`c0601a9`** (UI toggles + latency counters).

### Investigación del SDK (base de todas las decisiones)

Tres agentes de research en paralelo (trace del código actual +
reverse-engineering del AAR local `com.google.ai.edge.litertlm:
litertlm-android:0.12.0` + docs upstream hasta 0.14) contestaron
definitivamente la pregunta clave: **¿puede Gemma empezar a procesar
audio mientras el usuario habla?**

**Respuesta: NO.** Ni 0.12.0 en disco ni las release notes públicas hasta
0.14 (julio 2026) exponen streaming de audio de entrada. El log nativo
`AudioStreamingEnabled: false` que veíamos en device es una salida del
backend LiteRT — no hay setter público en `EngineConfig` para volverlo
`true`. El chunker debe emitir el WAV completo antes de la primera
llamada a inferencia.

Lo que **SÍ** existe y no estábamos usando:
- `Conversation.sendMessageAsync(message, extraContext?): Flow<Message>`
  — variante Kotlin/coroutine-native que emite tokens de salida
  incrementalmente.
- `Session` con `runPrefill(List<InputData>)` + `runDecode()` — permite
  prefill incremental pero decode todavía debe esperar al final del
  audio, así que la ganancia real es ~200–400 ms. Se difiere.

Consecuencia: **el 6 s del chunker no se puede recortar por vía de API**.
Los 2.8 s de Gemma **sí** se pueden solapar con la síntesis de Kokoro
(Stage A). Los 5 s de Kokoro **sí** se pueden solapar oración-a-oración
(Stage B). Y los defaults del chunker se pueden retunear porque
`minChunkMs=3000` era conservador para Whisper — con Gemma 4 E4B se
puede probar 1500 sin perder calidad significativa (Stage C).

### Stage A — Token streaming Gemma → Kokoro (commit `20bc326`)

Feature flag: `AstConfig.streamingEnabled: Boolean = false` (OFF al merge).

- `GemmaAstEngine.translateStreaming(wav, prompt, onToken)` — nuevo
  método suspend paralelo al existente `translate`. `LiteRtGemmaAstEngine`
  lo implementa con
  `conv.sendMessageAsync(contents).onCompletion { closeCurrentConversation() }.collect { onToken(delta) }`.
  El cierre en `onCompletion` (no en `collect`) es crítico — cerrar
  mid-collect racea al finalizer JNI y dispara
  `FAILED_PRECONDITION: A session already exists` en el siguiente call.
- `AstChunkRouter.processChunkStreaming` — nuevo helper con scanner de
  terminadores in-line (`.`, `!`, `?`), buffer acumulador, y **pending
  buffer trick**: la última oración cerrada se **retiene** hasta que
  llega otra (y entonces la pending se emite con `isFinal=false`) o
  hasta que el Flow completa (y se emite con `isFinal=true`). El texto
  trailing sin terminador después del último `.` se convierte en la
  oración final.
- Meta-text filter opera sobre `sb.substring(0, lastCutOffset)` (buffer
  acumulado) — así `"The tra" + "nslation of: Hi."` (preambulo partido
  entre dos tokens) se atrapa. Confirmado en el AskUserQuestion como el
  approach elegido: drop-everything-from-that-chunk on hit; keep
  draining Flow para que el decoder JNI cierre limpio.
- `AudioEvent.TranslationReady` gana `sentenceIndex: Int? = null` +
  `isFinal: Boolean = true` (defaults preservan el shape pre-Fase-6).
- **8 tests nuevos** en `AstChunkRouterTest`: multi-sentence emission,
  trailing text becomes final, single-sentence isFinal, preamble split
  across tokens, preamble without terminator caught at flow-end,
  streaming exception → AstError, RMS pre-filter still applies,
  multiple terminators in one delta (regression guard).

### Stage B — Kokoro per-sentence streaming (commit `937a5bf`)

Feature flag: `TtsConfig.streamingEnabled: Boolean = false` (OFF al merge).

- `KokoroTtsEngine.synthesizeStreaming(text, voice, onSentence)` —
  reusa `splitIntoSentences` + `synthesizeOne` + `concatToInt16`; por
  cada oración llama `onSentence(pcm, sampleRate, sentenceIndex)`
  apenas termina el `session.run` ONNX. Aggregate `TtsResult.pcm` queda
  vacío (caller consumió por callback).
- **`TtsPlayerSink` interface** — 3 métodos (`beginUtterance`,
  `endUtterance`, `play`). `TtsAudioPlayer` lo implementa. Router
  depende de la interfaz, no de la clase concreta → tests con
  `RecordingSink` sin Android runtime.
- `TtsAudioPlayer.utteranceDepth: AtomicInteger` — `beginUtterance`
  incrementa; en el 0→1 setea `ttsPlaying=true`. `endUtterance`
  decrementa clampeado a 0; en el 1→0 lo baja. `play()` verifica
  `depth == 0` **dentro del mutex** al entrar: si sí, maneja el flag
  por-call (path legacy exacto); si no, deja el flag a los bookends
  para toda la utterance. Evita el flicker `true↔false` entre
  oraciones consecutivas — sin este truco el `handleMuteRisingEdge`
  del pipeline dispararía un reset del chunker mid-utterance.
- `TtsRouter` toma un `player: TtsPlayerSink? = null` opcional
  (default null preserva todos los tests bus-only existentes).
  `processTranslationStreaming` detecta boundary por
  `sourceChunkTimestampNs` cambiando; defensive `endUtterance` para
  la utterance anterior si nunca llegó su `isFinal` (DROP_OLDEST o
  Gemma error mid-stream); `beginUtterance` para la nueva.
- ViewModel gate: `TtsAudioReady` handler skipea `player.play()`
  cuando `ttsConfig.streamingEnabled = true` (el router ya reprodujo).
  Sigue ticando `totalSpoken` para métricas.
- **5 tests nuevos** en `TtsRouterTest`: multi-sentence
  (`begin/play×3/end`), Stage-A style dos eventos con misma
  `sourceChunkTs` (1 begin, 1 end, 2 plays), defensive endUtterance
  cuando llega una utterance nueva sin isFinal previo, engine
  exception cierra utterance por finally, non-streaming path con
  player wireado NO toca el sink.

### Stage C — Chunker retune (commit `54661d2`)

Sin flag — cambio de defaults siempre-activo.

- `ChunkerConfig` defaults: **`minChunkMs 3000 → 1500`**, **`silenceEndMs
  700 → 500`**. `maxChunkMs = 6000` y `preRollMs = 200` sin cambio.
- Justificación: con Gemma+Kokoro streaming (Stages A+B) la latencia
  audible ya no está dominada por el chunk boundary sino por el
  first-sentence emit. Halvear el min-chunk shave ~1.5 s off del
  end-of-speech → first-audio sin degradar calidad en las 10 frases
  canónicas del device test. Sliders en la UI siguen wireados por si
  el operador quiere volver a 3000 / 700 para un tipo de audio
  específico.
- Tests: `ChunkerConfigTest` con las 4 nuevas aserciones + la math
  derivada (`24_000` min-samples y `15` silence-end frames @ 16 kHz /
  512-block). Los demás `AudioChunkerTest` cases siguen verdes porque
  usan valores explícitos chicos (32–2000 ms) que no dependen del
  default.

### Follow-up — UI toggles + latency counters (commit `c0601a9`)

Antes de este commit los dos flags no tenían forma de flippearse en
runtime sin rebuild, y no había número visible para medir la ganancia.
Este commit los wirea.

- **Router-side landmarks** (last-value semantics, per-chunk):
  - `AstChunkRouter.firstTokenLatencyMs: AtomicLong` — set en la
    PRIMERA delta non-empty del path streaming (detectada con
    `sb.isEmpty()` at callback entry — el boundary más barato), o
    después de `translate()` en one-shot. Apples-to-apples.
  - `TtsRouter.firstAudioLatencyMs: AtomicLong` — set justo antes de
    `bus.emit(TtsAudioReady)` en one-shot, y en el primer
    `sink.play(pcm)` de cada utterance nueva en streaming (armado
    por `firstAudioPending = newUtterance`; el callback graba una
    vez y clarea el flag).
  Ambos medidos desde `ChunkReady.timestampNs` transportado por
  `TranslationReady.sourceChunkTimestampNs` — número end-to-end
  mic-to-first-output, no solo el engine call.
- **ViewModel**: `astConfig` / `ttsConfig` a `@Volatile var`;
  `setAstStreamingEnabled(enabled)` / `setTtsStreamingEnabled(enabled)`
  actualizan config + UI state, y si el router afectado corre lo
  cancelan + reconstruyen (pipeline + capture + player + el OTRO
  router intactos). Si el pipeline está stopped, solo config/state
  cambian y el próximo `startPipeline` usa el nuevo valor.
- **UI**: nueva sección **"3½. FASE 6 STREAMING"** entre CHUNK
  PLAYBACK y TRANSLATIONS. Dos `SwitchRow` (AST / TTS streaming) +
  panel de latencia (`First token: X ms | First audio: Y ms`,
  placeholder `—` cuando el valor es 0 para evitar el trap "0 ms =
  blazing fast" en fresh start).

### Device validation (protocolo de 3 rondas)

Corrido en Xiaomi 15T Pro con Saramonic USB + JBL Go 4, 10 frases
canónicas por ronda, sin cambios de código entre rondas — solo los
toggles de UI de streaming AST / streaming TTS.

**Resultados: 0 errores, 0 crashes en las 3 rondas.**

Métricas por stage (`firstTokenLatencyMs` y `firstAudioLatencyMs`
medidos desde `ChunkReady.timestampNs` — mic-to-first-output real):

| Configuración | First token | First audio | Notas |
|---|---|---|---|
| Baseline pre-Fase-6 (chunker 3000/700) | ~5800 ms | ~13500 ms | reference |
| Stage C only (chunker 1500/500) | ~2000 ms | ~3700 ms | flags OFF |
| + Stage A ON (AST streaming) | ~1200 ms | ~3800 ms | Gemma stream, Kokoro one-shot |
| + Stage A + B ON (todo streaming) | ~1170 ms | **~3400 ms** | Kokoro sentence-1 mientras 2 decodifica |

**Lectura de las mediciones**:
- **Stage C (chunker retune) fue la mayor ganancia** — bajó
  first-audio de ~13.5 s a ~3.7 s con solo el cambio de defaults
  (min-chunk 3000→1500, silence-end 700→500). Confirma la hipótesis
  del plan: el 6 s de acumulación del chunker era el bottleneck
  dominante pre-Fase-6, no la inferencia de Gemma.
- **Stage A (AST streaming) dio 42% adicional en first-token**
  (~2000 → ~1170 ms) — Gemma empieza a emitir tokens antes de
  terminar el decode completo. First-audio se movió poco porque
  Kokoro one-shot todavía espera la utterance entera antes de
  sintetizar.
- **Stage B (TTS streaming) tuvo impacto modesto** en las frases de
  prueba (~3800 → 3400 ms) porque casi todas eran una sola oración
  — no hay "sentence 2" mientras se sintetiza "sentence 1". El
  beneficio real de Stage B será significativo con frases largas
  multi-oración (traducciones de párrafos completos), donde
  first-audio depende solo de la primera oración y no de la suma.
- **Meta-text filter funcionó en el path streaming** — atrapó
  correctamente "not provided" cuando llegó partido entre tokens.
- **Bookends `beginUtterance` / `endUtterance` sin flicker** — el
  mute stayed `true` toda la utterance; no hubo falsos disparos del
  `handleMuteRisingEdge` del chunker entre oraciones.
- **Graceful shutdown** drenó pendientes correctamente; ningún
  chunk quedó a medio decodificar al parar el pipeline.

### Fixes post-validación

1. **Meta-text false positive**. El patrón `"the translation"` como
   substring suelto descartó una traducción legítima:
   `"This is the translation test number one."`. Los patrones
   `"the translation"` y `"the audio"` eran demasiado laxos —
   matchean texto normal que contiene esas palabras. Cambiados a
   variantes con verbo asistente:
   - `"the translation"` → `"the translation of"` + `"the translation is"`
   - `"the audio"` → `"the audio is"` + `"the audio was"`

   Esto conserva la captura de preambulos (`"The translation of the
   Spanish audio is: ..."`, `"The audio is: ..."`) sin bloquear
   traducciones que mencionan las palabras en contexto natural. El
   test `default AstConfig patterns catch the assistant-preamble leak
   observed on device` sigue verde — el preambulo original de device
   sigue cazado por `"translation of"` (que ya era pattern
   preexistente) y por el nuevo `"the translation of"`.

2. **Flip de defaults a ON**. Con las 3 rondas passing:
   - `AstConfig.streamingEnabled: Boolean = true` (era `false`)
   - `TtsConfig.streamingEnabled: Boolean = true` (era `false`)

   Los toggles en UI permanecen wireados para poder desactivar
   streaming en runtime si aparece regresión — la ruta legacy no
   se eliminó.

### Estado

- **Fases 4/5/6 core mergeadas y validadas en device**. First-boot APK
  tiene Stage A/B/C encendidos por default.
- **~15 tests nuevos** entre stages (8 AST + 5 TTS + 2 chunker),
  suite total ~102.
- **12/12 criterios Go/No-Go: PASS** para el core de Fase 6.

---

## Post-Fase-6: investigación y optimizaciones basadas en docs oficiales

Después del device validation de Fase 6 encontramos margen extra
investigando la documentación oficial de Google para Gemma multimodal
+ el AAR local `com.google.ai.edge.litertlm:0.12.0`. Cuatro cambios
implementados y mergeados; los tres últimos siguen pendientes de
device validation.

### 1. MTP / speculative decoding — investigado y descartado

Commit **`b99c771`** (feature) + **`6ed4e94`** (default OFF tras
device test).

`ExperimentalFlags.enableSpeculativeDecoding = true` está disponible
en LiteRT-LM 0.12.0 (verificado por reverse-engineering del AAR:
`ExperimentalFlags` es un `object` con la propiedad `Boolean?`, y
`ExperimentalApi` es la anotación de opt-in). Cuando true, el runtime
usa el drafter MTP embebido en el modelo para especular la siguiente
tanda de tokens y verificarlos en un decode step único — anunciado
como ~2.2× speedup en workloads decode-heavy.

**Descartado tras device test**:
- Nuestros outputs de traducción son cortos (~5–10 tokens). MTP
  acelera DECODE, no prefill. En outputs cortos la ganancia real es
  despreciable frente al overhead.
- Nuestro export `.litertlm` de Fase 0 no lleva embebido el drafter
  MTP (solo modelos post-2026-05-05 lo tienen), así que el flag sería
  un no-op silencioso incluso si la ganancia fuera real.

`AstConfig.mtpEnabled: Boolean = false` como default. El toggle de UI
queda como palanca para experimentos futuros (workloads de output
largo, model swaps).

### 2. Modelo oficial `gemma-4-E4B-it.litertlm` — probado y descartado

Commits **`ff745a7`** (bump) + **`6ed4e94`** (revert).

Probamos brevemente el export oficial `gemma-4-E4B-it.litertlm`
(post-2026-05-05, con drafter MTP embebido). Device testing:
- **Traducciones peores** — respuestas en español más frecuentes,
  inglés garbled, mayor latencia sostenida.
- **MTP no movió first-token latency** en ninguna dirección — por lo
  mismo del punto anterior.

Revertido a `gemma4_4b_v09_obfus_fix_all_modalities_thinking.litertlm`
(el de Fase 0). Documentado en KDoc + README para no re-probar por
inercia.

### 3. Orden multimodal audio-after-text — implementado, pending device

Commit **`aafcce7`**.

Google's multimodal Gemma docs (textual): "For optimal performance
with multimodal inputs, place audio content **after** the text in your
prompt." Un artículo de implementación añade: "Getting this order
wrong will reduce accuracy."

Nuestro código de Fase 0 → Fase 6 usaba `Contents.of(AudioBytes,
Text)` — audio primero. Cambiado a `Contents.of(Text, AudioBytes)`
por default. `GemmaAstEngine.translate` + `translateStreaming` ganan
un parámetro `audioAfterText: Boolean = true`; el router lo pasa
desde `AstConfig.audioAfterText` (nuevo default true).

Comportamiento en el orden legacy preservado byte-for-byte cuando el
flag está en false — UI toggle presente para revertir sin rebuild.

### 4. Prompt oficial de AST — implementado, pending device

Commit **`aafcce7`** (mismo commit que el orden multimodal).

Google recomienda un formato específico para AST: pedir a Gemma que
(a) transcriba el audio en el idioma origen y (b) traduzca, con un
separador explícito para que un parser downstream pueda extraer solo
la traducción. Nuestro nuevo default:

```
Transcribe the following speech segment in Spanish, then translate
it into English. When formatting the answer, first output the
transcription in Spanish, then one newline, then output the string
'English: ', then the translation in English.
```

El router extrae todo lo que viene después de `English:` antes de
emitir `TranslationReady`:
- **One-shot**: `extractEnglishTranslation(reply)` — case-insensitive
  scan, retorna substring después del marker, fallback al reply
  completo si el marker falta (bumpea contador de diagnóstico).
- **Streaming**: gate booleano `englishGateOpen`. Cada delta scanea
  el buffer con `findEnglishMarkerEnd` (char-scan allocation-free);
  hasta que el marker aparece, tokens acumulan pero no se emite
  ninguna `TranslationReady` — evita que Kokoro hable la
  transcripción en español. Una vez visto el marker, sentence scan
  + meta-text check operan solo sobre la porción inglesa. Si el
  marker nunca llega, un fallback en end-of-flow emite el buffer
  completo como último evento (con guarda de meta-text).

`AstConfig.useOfficialAstPrompt: Boolean = true` (nuevo default);
`AstConfig.legacyPrompt` preserva el prompt Fase 4 English-only.
Toggle en UI. Contador `englishMarkerMissing` surface para
diagnóstico si el modelo empieza a saltarse el formato.

### 5. Android system TTS como Fast mode — implementado, pending device

Commit **`6ed4e94`**.

Alternativa rápida a Kokoro: `AndroidTtsEngine` wrappea
`android.speech.tts.TextToSpeech` con `Locale.US` +
`UtteranceProgressListener`. `speak(text, onStart)` retorna al llegar
`onDone`; `onStart` es el anchor de `firstAudioLatencyMs`. Load
~100 ms (`~1500 ms` Kokoro). Init en paralelo con Kokoro al bootear
la ViewModel (sin permission gate).

- **Fast mode** (Android TTS): OS renderiza a la salida del sistema
  directamente → no pasa por nuestro `TtsAudioPlayer`. Bookends
  (`beginUtterance` / `endUtterance`) siguen activándose sobre el
  sink compartido para mantener el flag de mute VAD levantado
  durante la playback → el mic no re-captura la salida del speaker.
- **Quality mode** (Kokoro, default): pipeline actual sin cambios.

`TtsConfig.useFastMode: Boolean = false` (default OFF; usuario elige
Fast mode cuando velocidad > calidad de voz). `TtsRouter` recibe un
`androidEngine: AndroidTtsEngine? = null` opcional y branchea sobre
`config.useFastMode`. Toggle en UI, con status text que reporta el
estado de init del Android TTS.

**Latencias esperadas (a validar en device)**:
- Kokoro (Quality mode): ~1.5–2.5 s/oración
- Android TTS (Fast mode): ~100–300 ms/utterance

### Estado — pendiente device validation

- Commit `b99c771` (MTP feature) mergeado; MTP en `false` post-test.
- Commit `ff745a7` (modelo oficial) revertido en `6ed4e94`.
- Commit `6ed4e94` — MTP default OFF + Fast TTS toggle listo.
- Commit `aafcce7` — audio-after-text order + prompt AST oficial +
  English marker extraction listos.

**Siguiente**: device validation de los 3 cambios activos que
tocan calidad/latencia:
1. **Orden audio-after-text** — validar que la accuracy sube (o al
   menos no baja) en las 10 frases canónicas contra el orden legacy.
2. **Prompt AST oficial + extracción** — validar en device que Gemma
   respeta el formato `English: ...` mayoría del tiempo. Ver el
   contador `englishMarkerMissing` en UI para detectar si el
   fallback se activa seguido (implica que Gemma ignora el formato).
   Evaluar si first-audio sube por el gate (esperado: mismo o
   marginalmente mayor porque el marker llega en el mismo Flow).
3. **Fast TTS mode** — encender el toggle, medir
   `firstAudioLatencyMs` bajado a ~500 ms (target). Evaluar
   inteligibilidad de la voz sistema vs Kokoro para uso en viaje.

### Device validation resultados (agosto 2026)

Sesión de device testing con los 3 cambios encendidos. Resultado
general: **todo funciona, dos ajustes finos pendientes**. Commit del
cierre: **`fde28f5`** (docs) + próximos con los fixes.

**Lo que funciona bien**:
- **Orden audio-after-text**: sin regresiones observadas. `English:`
  marker detectado en el 100 % de los chunks — Gemma respeta el
  formato con el nuevo orden multimodal.
- **Prompt oficial + extracción**: la extracción en el router (one-shot
  + streaming gate) funciona en todos los chunks; el contador
  `englishMarkerMissing` se quedó en 0 durante la sesión completa.
- **Android TTS Fast mode**: `firstAudioLatencyMs` medido ~3.4 s vs
  Kokoro 3.2–6 s. La voz del sistema es más ágil (sin el "colchón"
  de warmup de Kokoro) — Fast mode va a ser el default de viaje;
  Kokoro queda como opción de calidad para uso estacionario.
- **Calidad de traducción**: buena con ambos cambios activos (orden
  + prompt). Sin regresión perceptible vs la baseline pre-cambio.

**Dos problemas encontrados**:

1. **Prompt oficial genera transcripción española desperdiciada**.
   Los logs muestran offsets de 22–72 caracteres de texto español
   antes del marcador `English:` en cada chunk. Esto son ~1–2 s de
   decode que no se traducen en audio — el gate del router los
   descarta pero Gemma ya los generó. Fix: prompt reescrito para
   pedir SOLO la traducción con el marcador `English:` al principio,
   sin la parte de transcripción. Mantiene el marcador (extracción
   downstream sigue funcionando) pero elimina el texto español
   desperdiciado. Commit: **próximo**.

2. **Meta-text filter — falso positivo con `"the translation is"`**.
   La traducción legítima "They tell me how the translation is going"
   fue descartada. La causa: los patrones matcheaban en cualquier
   parte del texto, no solo al inicio. Los preambulos de asistente
   siempre empiezan con "The translation of..." — nunca aparecen
   mid-sentence. Fix: restringir el match de meta-text a los primeros
   `metaTextPrefixChars = 60` caracteres del reply (después de
   extraer el marcador). Preserva la captura de preambulos, elimina
   los falsos positivos en oraciones normales. Commit: **próximo**.

Ambos fixes son one-liners a nivel arquitectónico y no requieren
otra ronda de validación completa — device smoke test post-fix
alcanza.

### Estado final Fase 6

- 5 investigaciones post-Fase-6 completas: 3 shipped + 2 dropped +
  2 refinamientos post-device.
- Todo mergeado con toggles en UI para reversal sin rebuild.
- **Siguiente**: **Fase 7 — Upgrade LiteRT-LM 0.12 → 0.14**
  (GPU audio acceleration). La 0.14 expone aceleración GPU para el
  audio encoder de Gemma; hoy corremos audio en CPU (~2.8 s por
  inferencia). GPU podría bajar eso significativamente. Requiere
  bump de dependencia + validación de que la API se mantiene
  compatible (nuestro código ya usa las APIs experimentales de
  streaming + Session que existen en 0.14).

### Lecciones técnicas:
- LiteRT-LM 0.12.0 `sendMessageAsync` retorna un cold Flow. `onCompletion`
  se dispara en éxito Y error, así que es el único lugar seguro para
  cerrar la `Conversation` sin racear el finalizer JNI.
- Cada `Message` en el Flow es una DELTA (asunción sin doc oficial —
  documentada en comentario + log de la primera delta en device para
  verificar). Si en un release futuro cambian a acumulado, hay que
  flipear a `msg.substring(fullText.length)`.
- Meta-text check debe correr sobre el buffer acumulado, NO por
  oración. Preambulos como "The translation of the Spanish audio is:"
  se parten entre múltiples emisiones de tokens; per-sentence check
  los deja pasar.
- Sinks abstraídos por interfaz (`TtsPlayerSink`) tienen dos beneficios:
  (a) el router es testeable sin AudioTrack, (b) el rewiring por
  toggle no requiere mover instancias — solo cambiar el config + la
  ref del router.
- Feature flags con default OFF al merge es la única forma segura de
  shippear cambios de path sin rebuild-para-revertir. El commit que
  flippea defaults es siempre separado del que introduce la
  funcionalidad.

---

## Fase 7 — Upgrade LiteRT-LM 0.12 → 0.15: intentado y REVERTIDO (agosto 2026)

Bumpeamos la dependencia `com.google.ai.edge.litertlm:litertlm-android`
de **`0.12.0` → `0.15.0`** (última versión estable en Google Maven
al momento; saltamos 0.13 y 0.14 en un solo bump). Motivación:
0.14 introdujo aceleración GPU/NPU para el audio encoder — hoy
`audioBackend = Backend.CPU()` es el bottleneck de prefill (~800 ms
por chunk). Con GPU audio podría bajar a ~200–400 ms.

**Revertido tras device testing** — el bump no pasó smoke test:

- **GPU audio no se activó con nuestro modelo**. Aún con el flag
  `audioBackendGpu = true`, el modelo `gemma4_4b_v09_...` (Fase 0)
  no expone un audio subgraph compatible con GPU. El fallback
  automático `(GPU main + GPU audio) → (GPU main + CPU audio)` cae
  al segundo attempt sin gain observable — igual que estábamos en
  0.12 solo que con más ciclos gastados en el intento fallido de
  init GPU-audio.
- **Regresión de first-token latency**: pasó de ~1170 ms (Fase 6
  medido) a ~2000 ms sostenido en 0.15. No investigado a fondo —
  puede ser cambios en el scheduler interno del runtime, la nueva
  ruta de `sendMessageAsync` con más params opcionales, o algún
  cambio en cómo el sampler config se aplica. Sin tiempo para
  bisectar dentro de una revisión que ya rompe otras cosas.
- **Dos crashes por presión de memoria** durante uso sostenido.
  0.15 pesa notablemente más en heap (más clases, más nativo — el
  AAR pasó de ~15 MB a ~19 MB). En un dispositivo con Gemma
  4E-B GPU + Silero + Kokoro ONNX + Oboe buffers todos vivos, el
  headroom era ya justo; los ~4 MB extra fueron suficientes para
  gatillar OOM en dos runs de ~5-10 minutos.

Neto: SDK más pesado, mismo pipeline de audio, con regresión y
crashes. **Revertido a `0.12.0`**.

**Preservado del intento**:
- Flag `AstConfig.audioBackendGpu` con default `false` y KDoc que
  explica el requerimiento SDK ≥ 0.14 + modelo compatible. El code
  path en `LiteRtGemmaAstEngine.load()` (la cadena de attempts
  `(main, audio)`) también se preservó — si algún día
  re-intentamos el upgrade, es solo flippear el default y bumpear
  la versión.
- Los `Engine.setNativeMinLogSeverity` y `Capabilities` (APIs
  0.14+) que habíamos wireado fueron REMOVIDOS del código —
  imports + calls — porque no compilan contra 0.12.

### GPU audio no existe para nadie todavía (hallazgo clave)

Después del revert investigamos por qué GPU audio no activaba. La
respuesta: **no es específico a nuestro modelo — no existe hoy para
NADIE**.

- **Issue [litert-torch #1039](https://github.com/google-ai-edge/litert-torch/issues/1039)**
  confirma que la herramienta `litert-torch export_hf` (el pipeline
  oficial de Google para exportar `.litertlm`) **no exporta las
  secciones de audio necesarias para GPU**:
  - `tf_lite_audio_encoder_hw`
  - `tf_lite_audio_adapter`
  - `tf_lite_end_of_audio`

  Sin estas secciones en el `.litertlm`, el runtime no tiene los
  subgraphs GPU del audio encoder y cae a CPU silenciosamente sin
  importar qué backend se declare.

- **Incluso el modelo oficial de Google** (`gemma-4-E4B-it.litertlm`
  post-2026-05-05, el que probamos y también descartamos por
  peor calidad AST) **tiene `backend_constraint: cpu`** en la
  sección de audio del `.litertlm`. Confirmado inspeccionando el
  archivo. Es decir: el propio equipo de Google no está shippeando
  un modelo con audio-GPU habilitado — no es cosa nuestra, no es un
  problema de Fase 0.

- **El audio encoder en CPU es el estado del arte actual** para
  Gemma 4 multimodal on-device. Nuestro ~800 ms de audio prefill no
  es un bug ni un mis-config — es el performance real de la
  plataforma en agosto 2026. Ningún flag, ningún bump de SDK, ningún
  swap de modelo entre los publicados hoy va a bajarlo.

**Path forward** (para revisitar cuando Google resuelva #1039):
1. Esperar que `litert-torch export_hf` habilite el export de las
   secciones `tf_lite_audio_encoder_hw` + `tf_lite_audio_adapter`
   + `tf_lite_end_of_audio` (o que salga un modelo oficial ya con
   esas secciones y `backend_constraint: gpu`).
2. Cuando pase: bumpear LiteRT-LM a la versión que soporte esas
   secciones (0.14+ ya tiene la runtime), swap del modelo, y
   flippear `AstConfig.audioBackendGpu` a `true`. El scaffolding
   ya está listo.
3. Mientras tanto: aceptar el ~800 ms de audio prefill como
   floor y buscar otras palancas (mejor chunker, streaming input
   si algún día aparece, mic direccional para menos ruido a
   procesar).

Esto nos deja tranquilos: no hay dinero que dejar sobre la mesa
en el lado del audio encoder — cerramos ese frente para el POC y
pasamos a otras cosas.

**Investigación del AAR 0.15.0 (referencia para el próximo intento)**:

Descargué + descomprimí `litertlm-android-0.15.0.aar` y comparé la
superficie de API contra 0.12.0. Sigue documentada aquí para el
próximo intento de upgrade — no es un requisito re-hacerla.

### Investigación del AAR 0.15.0

Descargué + descomprimí `litertlm-android-0.15.0.aar` y comparé la
superficie de API contra 0.12.0. Hallazgos:

**Sin breaking changes para el path que usamos**:
- `EngineConfig` — gana `visionBackend` + `maxNumImages` entre
  0.12 y 0.15. Named-arg construction sigue funcionando; los nuevos
  campos usan defaults (Gemma AST no procesa imágenes → visionBackend
  irrelevante).
- `Conversation.sendMessage` y `sendMessageAsync` — añaden params
  opcionales (`RepetitionPenaltyConfig`, `NoRepeatNgramConfig`,
  `SuppressTokensConfig`, `ThinkingConfig`, `ResponseFormat`), todos
  con defaults null. Nuestro `conv.sendMessageAsync(contents).collect
  { ... }` sigue compilando sin cambios.
- `ConversationConfig` — muchos campos nuevos (systemInstruction,
  tools, loraConfig, thinkingConfig, enableResponseFormat, etc.),
  todos con defaults. `ConversationConfig(samplerConfig = ...)`
  compila igual.
- `Backend.GPU()` / `Backend.CPU()` / `Backend.NPU()` /
  `Backend.GOOGLE_TENSOR()` — sin cambio; `Backend` sigue siendo la
  abstract factory.
- `ExperimentalFlags.enableSpeculativeDecoding` — sigue presente
  (nullable `Boolean`). Nuestro toggle MTP (default OFF) sigue OK.
- `Content.AudioBytes` / `Content.Text` / `Contents.of(...)` — sin
  cambio.
- `SamplerConfig(topK, topP, temperature, seed)` — sin cambio.

**APIs nuevas relevantes wireadas hoy**:
- **`Engine.setNativeMinLogSeverity(LogSeverity)`** — el setter
  público que faltaba en 0.12 para silenciar el
  `[litert_dispatch.cc:113] No dispatch library found` spam.
  Llamado con `LogSeverity.WARNING` una vez al cargar el engine →
  el ruido documentado como "Known noise" en README/PROGRESS a
  través de Fase 6 desaparece de logcat.
- **`Capabilities(modelPath).hasSpeculativeDecodingSupport()`** —
  API para preguntarle al modelo si trae embebido el drafter MTP.
  Lo logueamos al cargar para que futuros swaps de modelo dejen
  ver si MTP realmente aplica o es no-op silencioso.

**APIs nuevas que NO wireamos** (potencial para más adelante):
- `Session.runPrefill(List<InputData>)` + `runDecode()`: prefill
  incremental. Documentado desde 0.12 pero no ganamos mucho hasta
  que decode también sea streaming — sigue difiriendo.
- Tool calling (`Tool`, `ToolManager`, `ToolSet`, `ToolProvider`):
  no aplica a AST audio-only.
- `RepetitionPenaltyConfig`, `NoRepeatNgramConfig`,
  `SuppressTokensConfig`: útiles si vemos repeticiones en device;
  no lo hemos visto hasta ahora.
- `ThinkingConfig`: para modelos que emiten "thinking channel". El
  nuestro no.
- `LogSeverity.VERBOSE` / `DEBUG` — disponibles para revertir el
  silenciado durante debugging.
- `AudioStreamingEnabled` (streaming de audio DE ENTRADA): **sigue
  sin existir** públicamente en 0.15 (verifiqué que no hay setter
  en `EngineConfig` ni ninguna API que lo tome como parámetro).
  Confirmación definitiva de que Fase 6 tenía razón al descartarlo.

### Estado post-revert (versión estable)

- SDK vuelve a `0.12.0`. Imports + calls de `Engine.setNativeMinLogSeverity`
  y `Capabilities` (APIs 0.14+) REMOVIDOS del código para que compile
  contra 0.12.
- Flag `AstConfig.audioBackendGpu` preservado con default `false` +
  KDoc extendido documentando el requerimiento SDK ≥ 0.14 + modelo
  compatible. La cadena de attempts `(main, audio)` en
  `LiteRtGemmaAstEngine.load()` también se preservó — sirve tanto
  para 0.12 (skip la variante GPU-audio cuando el flag es false)
  como para futuros re-intentos.
- Ruido `[litert_dispatch.cc:113]` vuelve a estar presente en 0.12
  — sigue documentado como "Known noise" hasta que hagamos otro
  intento de upgrade.
- Toda la mejora funcional de Fase 6 permanece intacta: streaming
  AST/TTS default ON, chunker retune 1500/500, prompt sin
  transcripción con marcador `English:`, orden audio-after-text,
  meta-text filter con prefix window de 60 chars, Android TTS Fast
  mode toggle.

### Full-duplex mode (mismo commit del revert)

Se agrega un flag independiente del upgrade: `AstConfig.fullDuplexMode:
Boolean = false`. Cuando está `true`:

- `VadChunkingPipeline.handleAudioData` ignora el flag `ttsPlaying`
  compartido — el chunker sigue colectando audio y emitiendo chunks
  mientras Kokoro / Android TTS habla.
- No se llama `handleMuteRisingEdge()` al empezar el TTS → no hay
  flush del chunker + no hay reset del VAD/reassembler.
- Los bookends `beginUtterance` / `endUtterance` en `TtsAudioPlayer`
  siguen funcionando y siguen escribiendo el flag `ttsPlaying`
  compartido — la UI y las métricas ven el estado real de playback,
  solo dejamos de actuar sobre él en la ruta del mic.

Uso previsto: **modo conversacional estilo OpenAI** — el usuario
puede hablar continuo mientras las traducciones salen en serie.
**Requisito físico**: mic direccional / cardioide alejado del
speaker, O headphones. Con mic omnidireccional + speaker en la misma
sala, el mic captura el output del TTS y lo re-feedea a Gemma como
"speech".

Default `false` = comportamiento half-duplex de Fase 6 (baseline
seguro). Toggle en UI en la sección "3½. FASE 6 STREAMING" con
status text que explica el trade-off.

### Después del smoke test

Continúa el plan original: **consolidación de los 6 POCs en
`translator-android/`**. Los seis POCs se consolidan en una sola
app de producción:

- `audio-hw-check/` — validación de USB routing / A2DP pairing
- `audio-capture-poc/` — Oboe capture + JNI + ring buffer
- `vad-chunking-poc/` — Silero VAD + chunker
- `gemma-ast-poc/` — Gemma 4 E4B AST validation
- `gemma-pipeline-poc/` — el POC actual (Fases 4+5+6)

Estructura target: una app con las capas `audio/`, `vad/`, `chunker/`,
`pipeline/`, `ast/`, `tts/` copiadas verbatim del POC actual (que ya
las tiene todas cohabitando). Wiring del ViewModel a un flujo de
producción sin sliders/toggles de debug (o detrás de un `DEBUG` build
flavor). Store el modelo en `MANAGE_EXTERNAL_STORAGE` o considerar
Play Feature Delivery para el download post-install del Gemma
`.litertlm` de ~3.4 GB.

Fuera del scope de Fase 7 (para más adelante):
- Selector completo de las 54 voces Kokoro (hoy tenemos toggle
  Male/Female en UI post-cierre)
- Modelo Gemma fine-tuned para es-MX (para el issue de slang)
- Streaming input via `Session.runPrefill` si aparecen tiempos < 2 s
  en el device test
- Hardware unidireccional (mic + USB DAC speaker) para el issue de
  feedback físico

---

## Cierre de POC — validación final en device (agosto 2026)

Commit del cierre: **`c623e7a`** (full-duplex enforcement + male
voice + GPU-audio finding).

### Device test — pasado

Sesión de ~10 minutos de operación continua en Xiaomi 15T Pro con
Saramonic USB + JBL Go 4. **14/14 traducciones sin errores, sin
drops**. Todas las mejoras acumuladas funcionando en conjunto:

| Feature | Estado |
|---|---|
| Full-duplex mode | ✅ "VAD live (full-duplex, TTS)" confirmado en UI durante playback; sin mute |
| Voz masculina `am_michael` | ✅ activa por default |
| Android TTS fast mode | ✅ funcional como alternativa rápida |
| Streaming AST (Stage A) | ✅ token-by-token de Gemma |
| Streaming TTS (Stage B) | ✅ per-sentence de Kokoro |
| Chunker retuneado (1500/500) | ✅ shave de latencia intacto |
| Prompt sin transcripción + `English:` marker | ✅ extracción router funcionando |
| Meta-text filter (prefix 60 chars) | ✅ sin falsos positivos observados |

**Latencias medidas**:
- First token: ~1200 ms promedio
- First audio: ~3.4 s promedio
- **Mejora total end-to-end: 14 s → 3.4 s (4× improvement)**

### Issues conocidos pendientes (no blocking para uso de POC)

1. **Slang mexicano**: Gemma no entiende expresiones coloquiales.
   Ejemplo observado: "les dan las ganas" → "Les andalganas"
   (fonetizado en vez de traducido). Requiere fine-tune del modelo
   para es-MX; fuera de scope del POC.

2. **Meta-text narrativo**: Gemma a veces envuelve la traducción
   en estilo "It says, '...'" — el filtro de prefix 60 chars no lo
   atrapa porque "It says" no está en la lista de patterns y no
   parece preamble asistente estándar. Solución: agregar patterns
   nuevos ("it says", "the speaker says", "the person says") o
   pedirle explícitamente al prompt que no narre. Fix simple para
   la siguiente sesión.

3. **Kokoro lento en frases largas**: síntesis toma ~7–8 s en
   utterances multi-oración largas. Compensado parcialmente por
   Stage B streaming (usuario oye sentence 1 mientras 2..N
   sintetizan), pero el aggregate cost sigue alto.

4. **Voz masculina más rápida**: `am_michael` es agradable pero
   ~1.5–2 s/oración. Próxima sesión: probar `am_adam`, `am_liam`,
   `am_puck` para ver si alguno es notablemente más rápido sin
   pérdida de calidad.

### Hallazgo cerrado — GPU audio

Documentado a fondo en la sección de Fase 7. Resumen:

**No existe hoy para nadie**. Issue [litert-torch #1039](https://github.com/google-ai-edge/litert-torch/issues/1039)
confirma que `litert-torch export_hf` no exporta las secciones
`tf_lite_audio_encoder_hw` / `tf_lite_audio_adapter` /
`tf_lite_end_of_audio`. Incluso el modelo oficial de Google
(`gemma-4-E4B-it.litertlm`) tiene `backend_constraint: cpu` en la
sección de audio. **CPU audio a ~800 ms de prefill es el estado
del arte** en agosto 2026 para Gemma 4 on-device.

Scaffolding preservado (flag `audioBackendGpu` + attempt chain
`(main, audio)` en `load()`) para re-intentar cuando Google resuelva
el upstream: sería solo un bump de SDK + swap de modelo + flip del
flag.

### Estado del POC

**Versión funcional estable, lista para testing en campo con
hardware de producción.**

El POC en su estado actual cubre todo el pipeline speech-to-speech
ES→EN con:
- Latencia end-to-end mejorada 4× vs baseline pre-Fase-6
- Full-duplex para conversación estilo OpenAI (requiere hardware
  direccional o headphones)
- Fallback a Fast TTS cuando se prioriza velocidad sobre calidad
- Toggles en UI para revertir cualquier feature individualmente en
  runtime si aparece regresión

**Recomendación para uso en campo**: mic USB unidireccional
(cardioide, apuntando lejos del speaker) + speaker cableado USB
DAC. Esta combinación elimina tanto el issue de feedback físico
en full-duplex como los ~300 ms extra que introduce Bluetooth
A2DP en el playback.

### Siguientes pasos

1. **Sesión corta de fixes rápidos**: agregar patterns meta-text
   para el narrativo ("it says", etc.), probar voces masculinas
   más rápidas.
2. **Testing de campo**: usar el POC en escenarios reales de
   viaje (hotel check-in, restaurante, transporte) con hardware
   de producción. Documentar issues encontrados que el testing
   controlado no expone.
3. **Consolidación en `translator-android/`** cuando el testing
   de campo dé el go — copiar las capas `audio/`, `vad/`,
   `chunker/`, `pipeline/`, `ast/`, `tts/` verbatim + wiring de
   producción sin sliders de debug.

---

## Post-cierre — bug de repetición corregido + estado estable (agosto 2026)

Commit: **`1d4f2e5`** (fix streaming: cumulative-vs-delta bug + `am_adam`
voice default + narrative meta-text patterns).

### El bug

Durante el testing de campo post-cierre apareció un síntoma nuevo: la app
repetía la frase inicial y luego entraba en un ciclo intercalando
fragmentos viejos con nuevos, incluso con el speaker separado del mic
(descartando feedback físico).

### Root cause: cumulative-vs-delta en `translateStreaming`

Después de descartar las cuatro sospechas del pipeline de captura
(pre-roll del chunker, buffer de Oboe, reassembler residual,
acumulación del `AudioChunker` — todos correctos), descompilé el AAR de
LiteRT-LM 0.12.0 (`Conversation$JniMessageCallbackImpl` +
`Contents.toString`) y confirmé que **el SDK 0.12 emite mensajes
CUMULATIVOS por callback, no deltas**. Cada `Message.toString()` es el
texto completo decodificado hasta ese momento.

La implementación en `LiteRtGemmaAstEngine.translateStreaming` asumía
deltas y hacía `sb.append(msg.toString())` en cada callback — una
respuesta `"Hello world."` que llegaba como tres callbacks cumulativos
(`"Hello"`, `"Hello world"`, `"Hello world."`) se acumulaba como
`"HelloHello worldHello world."` en el buffer. El router luego
identificaba `.` como terminador de oración y emitía fragmentos
duplicados al bus. Chunk a chunk el patrón se veía exactamente como el
usuario reportó.

### Fix

Prefix-diff contra el buffer acumulado usando un helper allocation-free
`startsWithBuffer`. Si un mensaje futuro no empieza con lo ya
acumulado, fallback defensivo: se trata como delta y se loguea un WARN
una única vez para señalar el cambio de protocolo. Contrato de
`onToken(delta)` de la interfaz no cambia — todos los tests existentes
del router siguen válidos sin modificación.

Logs de diagnóstico añadidos:
- `translateStreaming: first piece '...' at Nms (protocol will be inferred on next callback)`
- `translateStreaming: drained N callback(s) → M chars`
- `translateStreaming: SDK message does not start with accumulated text — treating as delta protocol` (sólo si algún día el SDK cambia).

### Validación post-fix en device

Sesión de testing directo post-commit:
- **12+ traducciones exitosas** en una sola sesión, 0 repeticiones, 0
  errores del pipeline.
- Logs confirmando el protocolo cumulative:
  `drained 36 callback(s) → 28 chars` — 36 mensajes acumulativos
  colapsados a 28 caracteres únicos por diff. Sin el fix, esos 36
  callbacks habrían generado ~500+ caracteres duplicados en el bus.

### Estado estable actual del POC

| Métrica | Valor medido en device |
|---|---|
| First token | ~1100–1200 ms consistente |
| First audio | ~3.4 s end-to-end |
| Mejora total vs baseline | **4× (~14 s → ~3.4 s)** |
| Traducciones sin errores | 12+/12+ en sesión post-fix |
| Repeticiones de frase | **0** (bug cerrado) |
| Duración de operación continua | 10+ minutos sin crash |
| Full-duplex mode | Funcionando sin repeticiones |
| Voz default | `am_adam` (snappier que `am_michael` en JBL) |
| Calidad de traducción | Buena incluso con audio no perfecto |

### Fixes bundle en el mismo commit

Además del fix streaming:
- **Voz default `am_adam`** — reemplaza `am_michael`. En el JBL BT
  speaker suena más natural y con decays de fonema más cortos, lo que
  reduce latencia por oración de Kokoro. `am_michael` sigue
  seleccionable en el UI.
- **Patrones meta-text `"it says"`, `"he says"`, `"she says"`** —
  atrapan el caso de wrapping narrativo que Gemma a veces produce
  ("It says 'hello'.") y que los patrones anteriores no cubrían. El
  prefix window de 60 chars ya existente los filtra al inicio de la
  respuesta.

### Siguientes pasos (revisión post-fix)

Los siguientes pasos declarados en el cierre siguen válidos. La sesión
post-cierre agregó dos features de UX:

1. **Speed slider Kokoro** (rango 0.8x–1.5x, step 0.1, default 1.0x) —
   aplicado por oración sin restart del router; `speed > 1.0` reduce
   samples generados y por tanto latencia de Kokoro. UI slider live.
2. **Selector completo de voces masculinas americanas** — `am_adam`,
   `am_michael`, `am_echo`, `am_eric`, `am_fenrir`, `am_liam`,
   `am_onyx`, `am_puck`, `am_santa` + `af_heart` femenina. Filtrado
   contra `kokoroEngine.availableVoices` para mostrar sólo las que
   existan en el modelo cargado. Layout scrollable horizontal.

---

## Validación de voz + cierre de sesión (agosto 2026)

Commits: **`ae164d0`** (infra de speed slider + selector multi-voz) →
**`fe0a20f`** (defaults refinados post-A/B).

### Resultado del A/B en device

Después de probar las 9 voces masculinas americanas del catálogo en
device con el JBL BT speaker, el usuario eligió como default:

- **Voz**: `am_puck` — mejor cadencia natural + sin cola de reverb en
  el JBL + latencia por oración de Kokoro comparable a las más
  rápidas del set masculino.
- **Speed**: `1.2x` — ~20 % más rápido que baseline `1.0x` sin
  degradar audiblemente el timbre de `am_puck`. El slider queda
  expuesto (rango 0.8–1.5x) por si en algún cuarto específico la voz
  a 1.2x suena forzada.

### UI final

El selector de voz se simplificó a las **dos opciones principales**:
- **Male (Puck)** — `am_puck`, default
- **Female (Heart)** — `af_heart`, fallback

Layout `Row` con `weight(1f)` — igual al toggle de dos-botones
original antes de la expansión. Las otras 8 voces masculinas
(`am_adam`, `am_michael`, `am_echo`, `am_eric`, `am_fenrir`,
`am_liam`, `am_onyx`, `am_santa`) quedan removidas del selector. La
infraestructura de filtrado contra `kokoroEngine.availableVoices`
sigue en `GemmaPipelineScreen` — re-agregar cualquiera es cuestión
de una línea en el `allVoices: listOf(...)`.

El speed slider queda visible siempre en el mismo panel:
- Label live `"TTS Speed: 1.2x"`
- Rango `0.8x – 1.5x`, step `0.1` (6 posiciones intermedias)
- Aplicado por oración sin restart del router (via
  `TtsRouter.setSpeed`)
- Disabled cuando Kokoro no cargó o Fast mode ON

### Estado del POC — versión estable de campo

| Métrica | Valor final |
|---|---|
| Voz default | `am_puck` |
| Speed default | 1.2x |
| First token | ~1100–1200 ms |
| First audio | ~3.4 s end-to-end |
| Mejora vs baseline | 4× (~14 s → ~3.4 s) |
| Repeticiones de frase | 0 (bug cerrado en `1d4f2e5`) |
| Pipeline errors | 0 en sesiones sostenidas |
| Modos activos | Full-duplex + streaming AST + streaming Kokoro TTS + voz personalizada |

**El POC queda cerrado como versión estable de campo.** Todos los
features acumulados (audio-after-text, official AST prompt con
extracción `English:`, meta-text filter con prefix window de 60
chars + patrones narrativos, streaming AST via prefix-diff, streaming
Kokoro por oración, full-duplex, speed slider, selector Male/Female)
están validados en device y expuestos como toggles en la UI para
revertir cualquiera individualmente si aparece regresión durante
testing de campo.

---

## Full-duplex por default + AEC hardware (agosto 2026)

Con full-duplex validado en device (14+ traducciones exitosas, 0
errores, sesiones de 10+ min) y el timing de streaming ya
estabilizado, promovimos full-duplex a **default ON** y agregamos
**cancelación de eco hardware** para que el mic no re-capture el
audio que el propio speaker acaba de reproducir.

### Cambios

- `AstConfig.fullDuplexMode`: `false` → `true`. El toggle en UI
  permanece — half-duplex queda como fallback si el AEC no basta en
  algún cuarto muy reverberante.
- **Nuevo flag** `AstConfig.aecEnabled: Boolean = true`. Wired a dos
  capas de AEC que actúan al abrir el stream de captura:
  1. **HAL-level** (primaria): el `AudioEngine` C++ abre el stream
     Oboe con `InputPreset::VoiceCommunication` (equivalente AAudio
     de `MediaRecorder.AudioSource.VOICE_COMMUNICATION`) que engancha
     el procesador AEC/NS/AGC del HAL del dispositivo. En OFF, se
     usa el preset previo `Unprocessed` (Fase 2 baseline).
  2. **Java-side** (defensa en profundidad): al arrancar el
     capture, `AudioCaptureManager.attachAec()` crea un
     `android.media.audiofx.AcousticEchoCanceler` bindeado al
     `SessionId` que Oboe alocó (`SessionId::Allocate` en el
     `AudioStreamBuilder`). Si el framework reporta
     `AcousticEchoCanceler.isAvailable() == false`, o si el session
     id no es válido, se loguea WARN y se sigue solo con el AEC del
     HAL — la primera capa es suficiente en la mayoría de devices
     modernos.

### Por qué no usamos `AudioRecord` directamente

La petición inicial mencionaba `AudioRecord.audioSessionId` — pero
el pipeline usa **Oboe (NDK)**, no `AudioRecord` (Java). La
traducción correcta es:
- El equivalente de `MediaRecorder.AudioSource.VOICE_COMMUNICATION`
  en Oboe es `InputPreset::VoiceCommunication` — mismo path HAL,
  mismo AEC.
- El `SessionId` de la stream Oboe (obtenido con
  `stream->getSessionId()` tras abrir con `SessionId::Allocate`) es
  el mismo tipo de identificador que `AcousticEchoCanceler.create`
  acepta, así que la segunda capa Java funciona igual que si
  fuera un `AudioRecord`.

### Plumbing

- `audio_engine.h/.cpp`: `start_capture` gana dos parámetros
  (`input_preset`, `allocate_session_id`) + método
  `capture_session_id()`.
- `jni_bridge.cpp`: `nativeStartCapture` firma extendida,
  `nativeCaptureSessionId` nuevo.
- `NativeAudioEngine.kt`: `startCapture(inputDeviceId, inputPreset,
  allocateSessionId)`, `captureSessionId()`. Nuevo objeto
  `InputPreset` con constantes `UNPROCESSED = 9`,
  `VOICE_COMMUNICATION = 7`, `VOICE_RECOGNITION = 6` — mirror del
  enum Oboe.
- `AudioCaptureManager.kt`: recibe `aecEnabled` en `start`, elige
  preset, aloca session id sólo cuando AEC está ON, ata/libera el
  effect Java, log de `aecAttached=` para diagnóstico. `stop()`
  llama `releaseAec()` antes de cerrar el stream — no releasear
  el effect fuga un handle nativo de audiofx.
- `GemmaPipelineViewModel`: nuevo `setAecEnabled(Boolean)` que
  reinicia el capture si está corriendo (el InputPreset se bindea
  al `openStream`, no se puede cambiar en caliente). `startPipeline`
  pasa `astConfig.aecEnabled` a `captureManager.start`.
- `GemmaPipelineScreen`: nuevo `SwitchRow` para AEC, con texto
  contextual sobre latencia añadida (~10-20 ms) y qué preset queda
  activo. Texto del switch de full-duplex actualizado para
  reflejar que el AEC ahora mitiga el feedback.

### Interacción con otros filtros

- **RMS pre-filter** (`AstConfig.rmsThreshold`): el AEC puede
  reducir sutilmente la amplitud del signal del mic. Si empieza a
  descartarse audio válido por RMS bajo después de prender AEC,
  bajar el threshold ANTES que apagar AEC — el trade-off
  típicamente favorece mantener AEC ON.
- **VAD (Silero)**: el modelo es robusto a cambios sutiles de
  ganancia. No debería requerir re-tuning.

### Estado actual del POC

| Feature | Default | Toggle UI |
|---|---|---|
| Full-duplex | **ON** ✅ | Sí |
| AEC hardware | **ON** ✅ | Sí |
| Streaming AST | ON | Sí |
| Streaming Kokoro | ON | Sí |
| Voz | `am_puck` | Sí |
| Speed | 1.2x | Slider |
| RMS filter | 500.0 | Slider (existente) |
| Meta-text filter | activo | (no toggle) |

Todos los toggles quedan en pie para revertir cualquiera
individualmente durante field testing. La combinación default
(full-duplex + AEC) es la que ahora recomendamos para uso en campo
con hardware estándar (mic omnidireccional + speaker en la misma
habitación); si el AEC del device específico no rinde bien, cambiar
mic a unidireccional + speaker cableado sigue siendo la ruta más
robusta (documentada en el cierre previo).

---

## WebRTC AECM software — POC para hardware externo (agosto 2026)

El AEC del HAL sólo procesa el path mic-interno ↔ speaker-interno.
Cuando el usuario conecta hardware externo (Saramonic USB al mic,
JBL Go 4 por BT al speaker), el HAL AEC no tiene referencia del
audio que sale por el path externo y el echo llega al mic sin
cancelación. Este POC agrega un **AEC por software** (WebRTC AECM)
que sí puede procesar cualquier combinación de hardware — toma el
PCM que enviamos al speaker como far-end reference y lo resta del
capture del mic.

### Investigación previa

Antes de codear, evalué las opciones disponibles:

| Librería | Cobertura | Distribución | Notas |
|---|---|---|---|
| [`theeasiestway/android-webrtc-aecm`](https://github.com/theeasiestway/android-webrtc-aecm) | Sólo AECM (mobile) | `.aar` prebuilt en el repo, 4 ABIs | ~128 KB. Wrapper Kotlin: `ru.theeasiestway.libaecm.AEC` |
| [`juha-h/libwebrtc`](https://github.com/juha-h/libwebrtc) | Sólo AECM | Fuente + `.so` | Sin releases, sin Maven |
| [`Yishiba/chromium_libwebrtc_audio_preprocessing_for_android`](https://github.com/Yishiba/chromium_libwebrtc_audio_preprocessing_for_android) | **AEC3** + AECM + AGC + NS + VAD | Snapshot WebRTC 2017, sólo armeabi-v7a prebuilt | Requiere recompilar de Chromium |

**No existe Maven Central artifact** para WebRTC AEC en Android —
todas las opciones requieren vendorear binarios en `app/libs/`.

### Decisión: POC mínimo con AECM (path 4 elegido por el usuario)

Vendoreamos el `.aar` de `theeasiestway/android-webrtc-aecm`
directamente (`app/libs/libaecm-release.aar`, ~128 KB, 4 ABIs
incluyendo `arm64-v8a` para el Xiaomi). API concreta:

```java
public class ru.theeasiestway.libaecm.AEC {
    public AEC(SamplingFrequency, AggressiveMode)  // 16kHz + HIGH
    public AEC farendBuffer(short[] farend, int nSamples)         // 160 samples/call
    public short[] echoCancellation(short[] nearend, int nSamples, int msInSndCardBuf)
    public AEC prepare()
    public void close()
}
```

### Arquitectura

Nuevo `audio/AecProcessor.kt` que wrappea la librería y maneja
tres complicaciones que la API cruda no cubre:

1. **Alineación de frames a 10 ms**. AECM requiere exactamente 160
   samples por llamada a 16 kHz. Ni el output de Kokoro (oraciones
   completas) ni el drain de Oboe (chunks variables) llegan
   alineados. Se usan dos `ArrayDeque<Short>` (uno far-end, uno
   near-end) y se drenan frames de 160 samples en cada llamada.
2. **Resample 24 → 16 kHz**. Kokoro emite a 24 kHz; AECM corre a 16
   kHz. Se hace linear interpolation al ratio 3:2. Cruda por
   estándares DSP pero adecuada para AEC — la referencia no necesita
   ser perceptualmente limpia, solo estar phase-aligned con lo que
   el speaker va a emitir.
3. **Thread-safety**. `TtsAudioPlayer.play()` corre en `Dispatchers.IO`
   y `VadChunkingPipeline.handleAudioData()` corre en
   `Dispatchers.Default`. WebRTC AECM no es thread-safe, así que
   ambos entry points sincronizan sobre un `aecLock` interno.

### Puntos de integración

- **`TtsAudioPlayer.play()`** — antes de `AudioTrack.write()`, llama
  `aec.bufferFarend(pcm, sampleRate=24000)`. El resampling ocurre
  dentro del processor.
- **`VadChunkingPipeline.handleAudioData()`** — después de la
  decimación 48→16 kHz y ANTES del reassembler, llama
  `aec.process(pcm)`. Silero + chunker ven el signal limpio.

Ambos son opt-in: la referencia al `AecProcessor` es `@Volatile` y
nula cuando el flag está OFF. Zero costo con el flag apagado.

### Config + UI

- `AstConfig.webrtcAecEnabled: Boolean = false` — off por default
  (POC).
- `GemmaPipelineViewModel.setWebrtcAecEnabled(Boolean)` — hot-swap
  sin restart del capture (a diferencia del HAL AEC que sí requiere
  reabrir el stream Oboe). Lazily construye el `AecProcessor` en el
  primer flip a ON.
- UI: nuevo `SwitchRow` bajo el HAL AEC, con contador live de
  `farend` / `nearend` frames procesados para diagnóstico.

### Caveats explícitos del POC

- **Delay hardcoded a 200 ms** (`AecProcessor.DEFAULT_DELAY_MS`) —
  medio del rango típico BT A2DP (150–300 ms). Auto-estimación
  desde timestamps pareados es out of scope.
- **Sólo path Kokoro instrumentado** — el path de Android system
  TTS (Fast mode) habla directo al audio stack del OS y no tenemos
  handle al PCM para usarlo como reference. Fast mode + WebRTC AEC
  es efectivamente no-op.
- **AECM ≠ AEC3**. AECM tolera ~10 ms de jitter de delay; BT A2DP
  jittera ±50 ms. **Cancelación esperada sobre BT: 30–50 %**;
  sobre USB DAC cableado: 80–95 %.
- **Overhead**: ~10 ms de procesamiento por frame de 10 ms, negligible.

### Cómo medir en device

1. Prender pipeline con hardware externo (Saramonic + JBL).
2. Toggle full-duplex ON, HAL AEC ON (típico), WebRTC AEC OFF.
3. Hablar una frase, dejar que Kokoro/Android TTS traduzca, observar
   si el mic re-captura el output como "nueva speech" (aparece
   chunk fantasma → traducción de traducción).
4. Toggle WebRTC AEC ON, repetir. Observar si el ciclo de feedback
   se corta o se atenúa.
5. Contadores UI: `farend` frames deben crecer cada vez que Kokoro
   habla; `nearend` frames deben crecer continuamente mientras el
   pipeline corre.

### Siguiente paso (si el POC muestra cancelación útil)

- Tunear delay per-device desde el sample-rate real de Oboe + un
  estimado de A2DP.
- Considerar upgrade a AEC3 (mejor tolerancia a jitter de delay)
  — requiere ~1 semana de trabajo (recompilar Chromium para
  arm64, escribir wrapper JNI desde cero).
- Si NO muestra cancelación útil sobre BT: revertir el flag a OFF
  por default (el `.aar` queda vendoreado pero inactivo) y volver a
  la recomendación de hardware cableado del cierre previo.

---

## AEC investigación — resultados y estado actual (20 agosto 2026)

Consolidación de los tres experimentos de AEC que corrieron en
paralelo esta semana (HAL, SW WebRTC, hardware mic).

### 1. HAL-level AEC (commit `d9a6f18`)

`InputPreset::VoiceCommunication` + `AcousticEchoCanceler` bindeado
al `SessionId` de Oboe. Validado en device:

- **Con hardware interno del Xiaomi 15T Pro (mic + speaker
  built-in): funciona.** Sin feedback loop en full-duplex — el HAL
  aplica AEC calibrado al par mic/speaker interno del device.
- **Con hardware externo (Saramonic USB + JBL Go 4 BT): NO
  funciona.** El HAL no tiene calibración para los paths
  acústicos externos. Además el intento de attach del efecto
  Java falla: `AcousticEchoCanceler.create()` sobre el `SessionId`
  que Oboe alocó **retornó `null`** — la ruta Java tampoco se
  activa cuando el capture no es del mic interno.

Conclusión: el HAL AEC queda como default (útil para el caso mic
interno), pero **no cubre el escenario de producción con
Saramonic + JBL**. Toggle en UI permanece para revertir si algún
device específico lo necesita.

### 2. WebRTC AECM software (commit `254ebd4`)

POC implementado, no probado en device todavía. Recap:

- `.aar` de `theeasiestway/android-webrtc-aecm` vendoreado en
  `app/libs/`.
- `AecProcessor` con resample 24 → 16 kHz + frame alignment 10 ms
  + delay hardcoded a 200 ms (típico BT A2DP).
- Hooks: far-end en `TtsAudioPlayer.play()`, near-end en
  `VadChunkingPipeline.handleAudioData()` post-decimación.
- Flag `AstConfig.webrtcAecEnabled` con hot-swap sin restart.

Pendiente: **device test sobre BT** — expectativa 30–50 %
cancelación (WebRTC AECM no tolera bien el jitter de A2DP). Si el
número real es útil, tunear delay per-device; si no, considerar
upgrade a AEC3 o quedarse con hardware wired.

### 3. Hardware mic — Cubilux MLC-10 pasivo cardioide

Probado el Cubilux MLC-10 (cardioide pasivo). **Rechazo lateral
insuficiente (~6–10 dB)** para eliminar feedback cuando el speaker
está cerca del mic — el patrón pasivo cardioide sólo atenúa off-
axis, no cancela.

Evaluando **Cubilux ENC (~$48)** con cancelación activa (DSP
integrado en el mic USB). Ventaja teórica: la cancelación ocurre
antes de que el audio salga del mic, así que no depende de que el
SW AEC (WebRTC o HAL) estime bien el delay de A2DP. Ideal para el
escenario Saramonic-clase-omni + JBL BT que ya sabemos que rompe
el HAL AEC.

### Pendientes concretos

1. **Device test WebRTC AECM sobre BT** — medir % de cancelación
   real, revisar contadores UI `farend` / `nearend`, ver si se
   corta el ciclo de "traducción de traducción".
2. **Resolver conflicto mic + USB hub** — reportado en paralelo,
   no bloquea el AEC test pero sí el testing sostenido con mic
   externo.
3. **Evaluar hardware ENC** (Cubilux ~$48). Si funciona limpio,
   simplifica el pipeline: sin necesidad de SW AEC + tolerante a
   speaker close-in.

### Decisión provisional

- HAL AEC: **default ON** (útil con mic interno, inocuo con
  externo).
- Full-duplex: **default ON** (commit `d9a6f18` — validado en
  device con hardware interno; con externo depende de resolver
  echo por HW o SW AEC).
- WebRTC AECM: **default OFF** (POC, awaiting device test).
- Recomendación de producción: sigue siendo hardware direccional
  (Cubilux ENC o similar) + speaker cableado USB DAC. Si el ENC
  rinde, el SW AEC pasa a ser opcional.

## Anti-eco en software — 3 capas (1 octubre 2026)

### Resultado de prueba previa: ModMic USB 2 + WebRTC AECM

Probado **ModMic USB 2** (cardioide + noise canceling) + **JBL Go 4
BT** + full-duplex ON. **El loop de feedback persiste con WebRTC AECM
ON y OFF** — el AECM no rinde con el jitter de A2DP (como se
anticipaba) y el patrón cardioide del ModMic no rechaza lo suficiente
con el speaker cerca. HAL AEC sigue funcionando sólo con mic + speaker
internos. Medición útil del logcat: **picos de voz del usuario
~28 000 vs chunks de eco ~13 000–18 000** (int16) — hay margen de
energía para separar, pero no basta por sí solo.

Conclusión: atacar el eco **después del ASR**, en texto, donde sí
tenemos información que el audio no da (el eco es inglés y es una
copia de lo que acabamos de decir). Tres capas independientes, cada
una con su flag. LiteRT-LM sigue en 0.12.0.

### Capa 1 — SKIP para audio no-español (`AstConfig.skipNonSpanish = true`)

- Con el flag ON, `activePrompt` agrega `skipNonSpanishInstruction`:
  si el audio no es español, Gemma responde exactamente
  `English: SKIP`. Con el flag OFF el prompt es byte-a-byte el de
  antes.
- `AstChunkRouter` normaliza (trim, sin puntuación/espacios,
  mayúsculas) y descarta si queda `SKIP` (o `ENGLISHSKIP`, para el
  legacy prompt / respuesta cruda sin extracción). Contador
  `totalSkippedNonSpanish`, log `Chunk discarded: non-Spanish audio`.
- **Streaming:** después de abrirse el gate `English:`, el router
  **retiene el escaneo de oraciones** mientras el contenido
  normalizado sea prefijo de `SKIP`. Si diverge ("Skip the line." →
  `SKIPTHELINE`) se libera y el loop alcanza las oraciones pendientes;
  si al cerrar el Flow el contenido es `SKIP`, se descarta el chunk
  entero. Resultado: `SKIP` **nunca** llega a `TranslationReady` ni a
  TTS (cubierto con test de tokens partidos `"SK" + "IP" + "."`).
- One-shot: el check corre sobre la respuesta cruda **antes** de la
  extracción del marcador, así un `SKIP` sin marcador no suma al
  contador `englishMarkerMissing`.

### Capa 2 — Filtro de eco por similitud de texto (`echoTextFilterEnabled = true`)

- Nuevo `EchoTextHistory` (paquete `ast`), propiedad del ViewModel
  para que sobreviva a los restarts del router. Se alimenta en
  `handleEvent(TtsAudioReady)` con `sourceText` — cubre Kokoro
  one-shot, Kokoro streaming y Android Fast TTS. Re-grabar el mismo
  texto refresca su timestamp (Kokoro streaming emite varios
  `TtsAudioReady` por oración). Cap 32 entradas.
- Antes de emitir cada `TranslationReady` (cada oración en streaming,
  el reply en one-shot y en el fallback sin marcador) se compara
  contra las oraciones habladas en los últimos `echoWindowMs =
  15_000`. Similitud por tokens normalizados = `max(Jaccard,
  contención)`, contención = |A∩B| / |A| sólo si el candidato tiene
  ≥ 4 tokens (atrapa ecos cortados por el borde del chunk sin tragarse
  un "Yes." legítimo). Umbral `echoSimilarityThreshold = 0.6`.
- Hit → descarte, contador `totalEchoDropped`, log `Translation
  discarded: echo of TTS output (sim=…) text='…' matched='…'`.
- En streaming, una oración-eco se salta sin tocar `pending`, así la
  última oración real sigue cerrando la utterance con `isFinal=true`.
- Limitación conocida: si el usuario repite literalmente en español
  algo cuya traducción coincide con lo que el TTS dijo hace < 15 s,
  se descarta. Aceptable para el caso de uso.

### Capa 3 — Slider de umbral RMS

- `rmsThreshold` expuesto en UI como slider 200–4000 (default 500,
  cuantizado a 50). Hot-swap vía `AstChunkRouter.setRmsThreshold` —
  sin restart del router (no cancela el chunk en vuelo).
- El router ahora loggea el RMS de **cada** chunk: `Chunk accepted:
  RMS … >= …` y `Chunk discarded: low RMS (… < …)`.
- Nota de calibración: voz ~28 000 pico, eco ~13 000–18 000 (picos;
  el RMS por chunk es bastante menor — calibrar con los logs).

### UI

- Toggles: **Skip non-Spanish audio**, **Echo text filter**, slider
  **RMS threshold**.
- Contadores en la tarjeta TRANSLATIONS: **Skipped non-Spanish**,
  **Echo dropped**, **Low RMS**. Se refrescan también en
  `EngineStatus` (los filtros descartan sin emitir `TranslationReady`).

### Tests

- `AstChunkRouterTest` +13: SKIP one-shot (con marcador, sin marcador
  con puntuación/minúsculas, flag OFF pasa intacto), SKIP streaming
  (tokens partidos con prompt oficial, legacy prompt), "Skip the
  line." no se descarta, traducción legítima pasa con todas las capas
  ON, eco match / no-match / expiración de ventana / flag OFF, eco en
  streaming deja la última oración real como final, slider RMS
  hot-swap.
- Nuevo `EchoTextHistoryTest` (9): similitud, contención, reply corto,
  expiración + poda, dedupe, cap, helpers de normalización SKIP,
  `activePrompt` intacto con flag OFF.
- Infra: el producer del router ahora usa un `producerDispatcher`
  inyectable (default `Dispatchers.Default`). Los tests del router
  corrían con la suscripción al bus en un hilo real → carrera con
  `advanceUntilIdle()` y fallos intermitentes ya presentes en HEAD.
  Con el dispatcher inyectado: 35/35 en 16 corridas seguidas (1 flake
  aislado en tests de hilo real con `Thread.sleep`, preexistentes).
- Además: el source set de tests **no compilaba en HEAD** (faltaba
  `import kotlinx.coroutines.cancel` en dos tests, `-peak` Int vs
  Short en `WavBuilderTest`) — corregido. Quedan 8 fallas
  preexistentes fuera del paquete `ast` (`TtsConfigTest` con defaults
  viejos, carrera en `TtsRouterTest`, `FrameReassemblerTest`,
  `SileroVadProcessorTest`) — sin relación con este cambio.

### Prueba en dispositivo (pendiente — Abraham)

ModMic, full-duplex ON, JBL cerca. Revisar contadores y:
`adb logcat -s AstChunkRouter TtsRouter VadChunkingPipeline`

## Estado actual / Próximos pasos (cierre de sesión, 1 octubre 2026)

**Estado:** capas anti-eco implementadas en `2db432c` (SKIP non-Spanish,
filtro de eco por texto, slider RMS), **sin prueba en dispositivo
todavía**. Sesión en pausa.

### Siguiente: prueba en dispositivo (ModMic + full-duplex ON + JBL cerca)

1. **Ronda 1** — capas 1 y 2 ON, RMS 500 → ¿se corta el loop? Anotar
   los 3 contadores (Skipped non-Spanish / Echo dropped / Low RMS).
2. **Ronda 2** — solo capa 1 (Skip non-Spanish ON, Echo text filter OFF).
3. **Ronda 3** — solo capa 2 (Skip non-Spanish OFF, Echo text filter ON).
4. **Calibrar el slider RMS** con el RMS por chunk del log
   (`Chunk accepted/discarded: RMS …`), **no** con los picos
   (~28 000 voz / ~13 000–18 000 eco son picos, el RMS por chunk es
   bastante menor).
5. **Falsos positivos** — frases normales y con slang: verificar que no
   se descarten traducciones legítimas y medir si cambia la latencia
   del primer audio (el SKIP gate en streaming retiene oraciones
   mientras el buffer es prefijo de `SKIP`).

Logcat: `adb logcat -s AstChunkRouter TtsRouter VadChunkingPipeline`

### Después de la prueba

- Arreglar las **8 fallas de tests preexistentes** (no relacionadas con
  anti-eco): `TtsConfigTest` (defaults viejos: `af_heart`, `.onnx` vs
  `.int8.onnx`), `TtsRouterTest` (carrera del producer en
  `Dispatchers.Default` — aplicar el mismo `producerDispatcher`
  inyectable que ya tiene `AstChunkRouter`), `FrameReassemblerTest`
  (Integer vs Short en assert), `SileroVadProcessorTest` (0.78 vs 0.77).

### Pendientes que siguen abiertos

- Conflicto host/device entre el mic y el hub USB.
- Slang mexicano (traducciones incorrectas / literales).
- Lentitud de Kokoro en oraciones largas.

### LiteRT-LM

Seguimos en **0.12.0**. **No actualizar a 0.17.x.** Esperar a **0.18
estable** (PR #3749: audio encoder en GPU durante streaming, hoy solo en
nightly). Recordatorio: el intento de Fase 7 con 0.15 se revirtió
(GPU audio nunca se activó, regresión de latencia, OOM).

## Prueba en dispositivo anti-eco + dataset de eco (8 octubre 2026)

Setup: Xiaomi 15T Pro, ModMic USB 2 por hub, JBL Go 4 BT cerca, full-duplex ON,
RMS 500. Logs capturados por **adb sobre Wi-Fi** (el teléfono tiene un solo
USB-C: o PC o hub+mic) con `tools/device_test.py`; buffer de logcat a 16 MB.

### Resultados por capa

| Ronda | Config | Resultado |
|---|---|---|
| r0 | todo OFF | **Loop confirmado**: una frase ("Buenas tardes, iniciando prueba") se re-tradujo 3+ veces degradándose ("Starting test" → "Thoren test" → "Born test"). |
| r1 | SKIP ON + eco texto ON | **Loop cortado.** Echo dropped 8/8 ecos completos (sim 0.71–1.00). Chunks mixtos (eco + frase nueva) bien manejados. SKIP: 0. |
| r2 | solo SKIP | **Loop de vuelta** en segundos ("…test number three…" ×3). SKIP: 0. |
| r3 | solo eco texto | Omitida: equivalente a r1 porque SKIP nunca se activó. |

- **Capa 1 (SKIP): no funciona.** Gemma no clasifica su propio eco como
  no-español: lo "traduce" de inglés a inglés. Se puede dejar OFF.
- **Capa 2 (eco por texto): funciona y es la que corta el loop.** Limitaciones:
  (a) se cuelan fragmentos cortos (<4 tokens) de eco ("It seems like it" ×3),
  porque la contención sólo aplica desde 4 tokens; (b) **cada eco igual consume
  ~2–3.5 s de Gemma antes de descartarse** → retrasa las frases reales.
- **Capa 3 (RMS): inútil con este setup.** RMS por chunk de eco 3 981–4 641 vs
  voz 3 468–4 610; picos ~27 500–29 000 en ambos. El eco llega con la misma
  energía que la voz.
- **Latencia:** primer token estable ~1.1–1.2 s. Primer audio p50 3.1 s en r0
  (frases cortas) vs **p50 5.2 s / p90 11.7 s en r1**: frases largas (Kokoro
  hasta 4.6 s de audio por oración) + cola ocupada por chunks de eco en Gemma.

### Dataset de eco (E0/E1) — `EchoDatasetRecorder`

Nuevo modo en la app: **⏺ Grabar dataset eco** escribe `mic.wav` (16 kHz,
post-decimación, pre-AEC), `ref.wav` (PCM exacto entregado al AudioTrack,
remuestreado a 16 kHz y alineado al timeline del mic) y `events.csv`. Botón
**Chirps ×10** para calibración. Análisis offline: `tools/analyze_dataset.py`
(GCC-PHAT; validado con dataset sintético: recupera delays exactos).

Primer dataset (106 s, 10 chirps, 9 bloques de TTS):
- **Chirps: sólo 2 de 10 sonaron** en el JBL (confirmado de oído). El A2DP se
  "duerme" en silencio y recorta el inicio del audio al despertar — un chirp de
  300 ms se pierde entero. **Implicación: probablemente también se recorta el
  inicio de frases del TTS tras un silencio.** Pendiente: keep-alive del stream
  BT (silencio continuo / tono inaudible) y re-verificar.
- **Delay altavoz→mic medido con la propia voz del TTS** (3 segmentos con
  confianza alta): **543 / 494 / 575 ms** → ~0.5–0.58 s, spread ~80 ms. Mucho
  más que los 200 ms hardcodeados del AECM (explica su fallo). Razonablemente
  predecible → AEC3 con pre-alineación ~540 ms parece viable. Muestra pequeña.
- El eco llega fuerte (~-15 a -30 dBFS) y **correlaciona claramente** con la
  referencia → favorece el **gate por correlación pre-Gemma**.
- No hacen falta chirps: el TTS mismo sirve para estimar el delay en vivo.

Research de alternativas (eco + latencia) en `docs/research-eco-latencia-2026-10.md`.

### Siguiente
1. **E2 — AEC3 offline** (`webrtc-aec3-kmp`, JVM) sobre el dataset con
   pre-alineación ~540 ms: medir supresión.
2. **E3 — gate por correlación offline**: tasa de detección de eco y falsos
   rechazos con doble habla.
3. Si funcionan: dataset más largo para confirmar, luego integrar en la app.
4. Keep-alive del A2DP (recorte de inicio de audio).

### BT keep-alive + AEC3 offline (8 octubre 2026, continuación)

**BT keep-alive** (`TtsAudioPlayer`, switch en UI, default ON): un hilo escribe
silencio a ritmo real mientras no hay TTS, con ocupación del buffer ≤ 40 ms
(medida con `playbackHeadPosition`) para no añadir latencia. Dataset 2 (114 s,
con keep-alive) vs dataset 1:

| | Dataset 1 (sin keep-alive) | Dataset 2 (con keep-alive) |
|---|---|---|
| Correlación bloque TTS ↔ mic | p50 0.68, dos bloques ≈ 0 | **p50 0.93, mín 0.76** |
| Delay altavoz→mic | caótico 300–1 600 ms | **estable 520–580 ms** |

Chirps siguen sin captarse (mic en piso de ruido aunque se oyen): el
noise-canceling del ModMic suprime tonos puros. Se descartan; el propio TTS
mide el delay.

**E3 — gate por correlación (offline): no concluyente / insuficiente.**
GCC-PHAT por ventanas no separa eco de voz (null honesto con TTS ajeno
igual de alto). Envolvente espectral por bandas: 35 % eco detectado con 6 %
falsos positivos. Además, un gate sólo detecta: en doble habla descartaría la
voz del usuario. Se prioriza restar (AEC3) sobre detectar.

**E2 — AEC3 offline** (`tools/aec3-offline/`, runner Java sobre
`cn.enaium.webrtc.aec3:webrtc-aec3-kmp-jvm:1.0.3`):

| Pre-alineación | Delay estimado por AEC3 | Total | Reducción en ventanas de eco |
|---|---|---|---|
| 0 ms (estilo AECM) | 84 ms | — | 0.6 dB (no converge) |
| 300–500 ms | 204…4 ms | **504 ms siempre** | **~11–12 dB** (media) |

- AEC3 encuentra el eco sin ambigüedad en cuanto la pre-alineación deja el
  residual dentro de su ventana: el total siempre da **504 ms**.
- **RMS mediano del eco: 5 466 → 101 (~-35 dB)**; voz sin eco intacta
  (4 025 → 3 946). El "11 dB" medio lo arrastran los tramos de doble habla.
- Con AEC3, el **gate RMS vuelve a ser útil**: umbral 800 bloquea 76 % de las
  ventanas de eco perdiendo 6.7 % de ventanas de voz (colas bajas).
- **Escucha (Abraham):** el eco queda como murmullo no entendible y la voz se
  oye clara — **pero en doble habla AEC3 también atenúa la voz** (supresor no
  lineal). Riesgo real: lo que el usuario dice encima del TTS se pierde.
- Nota: en la sesión en vivo del dataset 2 AEC3 no estaba activo; la frase no
  traducida en doble habla vino de otra causa (probable: filtro de texto
  descartó el chunk mixto, o Gemma tradujo sólo el eco). Sin logcat de esa
  sesión.

Restricción técnica: el AAR Android de `webrtc-aec3-kmp` está compilado con
Kotlin 2.4; el proyecto usa 2.3.0. Plan: `-Xskip-metadata-version-check`;
plan B subir Kotlin; plan C JNI propio sobre el `.so`.

### Siguiente
1. **Métrica de doble habla offline**: insertar voz conocida sobre tramos de
   eco y medir cuánto la atenúa AEC3; afinar el supresor vía
   `createAec3ConfigFromJson` (detección de near-end dominante) para preservar
   la voz.
2. **Integrar AEC3 en la app** (reemplaza AECM POC): pre-alineación ~380 ms,
   keep-alive ON, RMS ~800, filtro de texto como red final.
3. Prueba en dispositivo: ¿loop sin filtro de texto?, ¿Gemma deja de gastar
   ~3 s por eco?, ¿se preserva la voz en doble habla?

### AEC3 en vivo + keep-alive con dither (8 octubre 2026, cierre)

**Integración** (`Aec3Processor`, interfaz `SoftwareEchoCanceller` común con el
AECM): `webrtc-aec3-kmp:1.0.3` en el app. El AAR declara Kotlin 2.4 y
`minCompileSdk=37`; se resolvió con `-Xskip-metadata-version-check` y
desactivando sólo el chequeo `check*AarMetadata` (la librería es un wrapper JNI
sin superficie API 36/37). La referencia se coloca en el timeline de captura
con `RenderTimeline` (misma regla que el grabador del dataset, con tests) y se
pre-retrasa 380 ms. Costo medido en el Xiaomi: **~0.5 ms por frame de 10 ms**
→ no explica latencia.

**Ronda 4 (AEC3 ON, keep-alive con ceros):** AEC3 nunca convergió
(ERL -30 / ERLE 0.2 constantes); regresó parte del loop. **Ronda 5
(diagnóstico + `aec_out.wav`):** la referencia sí llegaba y alineada; replay
offline del mismo dataset dio *las mismas métricas* → la librería Android se
comporta igual que la JVM; el problema eran los datos: con keep-alive de
**ceros digitales**, el 1.er TTS tras Start nunca llegó al mic y el 2.º llegó
con ~1.2 s de delay (el stack BT trata el stream en cero como idle).

**Fix: keep-alive con dither inaudible (±2 LSB ≈ -84 dBFS).** **Ronda 6**
(arranque en frío, AEC3 ON, filtro de texto OFF, SKIP OFF, RMS 800):
- Delay altavoz→mic estable desde el inicio: 740 ms el 1.º bloque, luego
  500–560 ms; correlación 0.79–0.96 en los 6 bloques.
- **La primera frase se escuchó a tiempo** (antes se perdía o llegaba tarde);
  latencia percibida menor.
- AEC3 en vivo: **3–19 dB** de reducción del eco por bloque de TTS
  (ERLE interno aún subiendo: converge en ~1 min).
- **6 chunks = 6 frases del usuario; ningún eco llegó a Gemma; sin loop**,
  traducciones correctas.
- Latencia: primer token ~1.16 s; primer audio p50 4.6 s (n=6) — el cuello
  sigue siendo Kokoro en frases largas, no el AEC.

**Defaults nuevos:** AEC3 **ON**, RMS **800**, SKIP **OFF**, keep-alive ON
(dither), filtro de texto ON como red de seguridad.

### Siguiente
1. Sesión larga de validación (~5 min) con los defaults nuevos **incluyendo
   doble habla** (sesión de ronda 6 fue corta y sin doble habla).
2. Latencia: Kokoro en frases largas (trocear 1.ª cláusula, Supertonic/Piper),
   experimento Moonshine es streaming en PC.
3. Limpieza: quitar el AECM POC (`AecProcessor` + `libaecm-release.aar`).
4. Pendientes previos: 8 tests preexistentes, conflicto hub/mic (mitigado con
   adb Wi-Fi), slang mexicano.

### Sesión larga de validación con defaults nuevos (8 octubre 2026)

~4.5 min, arranque en frío, ModMic + JBL + full-duplex, defaults (keep-alive
dither ON, AEC3 ON, RMS 800, filtro de texto ON, SKIP OFF), con doble habla.

- **Eco resuelto:** sin feedback loop en toda la sesión. AEC3 convergió en
  vivo en ~1.5 min (ERLE 0.2 → 6–7 dB, ERL -30 → +10.8, delay estable
  ~500–530 ms total). **4 ecos llegaron a Gemma** (casi todos mientras AEC3
  convergía) y el **filtro de texto atrapó los 4** — las capas se complementan.
- **Doble habla preservada:** frases dichas encima del TTS se tradujeron
  ("Now I am speaking, while he is speaking", "I see that I interrupted…").
- 40 chunks, 31 oraciones traducidas, 0 errores, 0 drops en colas AST/TTS,
  0 crashes. Primer audio llegó a tiempo desde el arranque.
- **Nuevo problema principal: latencia por cola de TTS.** Primer audio p50
  **7.1 s**, p90 **12.9 s** (frase aislada: ~2.3–3.5 s). Hablando seguido se
  generan traducciones más rápido de lo que Kokoro las dice; cada una espera
  a las anteriores. El "corte" percibido por el usuario no fue cancelación
  (sin cancels/drops en logs): son huecos entre oraciones cuando Kokoro
  sintetiza la siguiente más lento de lo que dura la anterior.
- **Alucinación:** "The sun is shining today" (no dicho) — probable murmullo de
  eco residual que superó RMS 800 y Gemma completó con una frase inventada.
- Frase larga partida en el límite de 6 s del chunker ("…estimated" + "time")
  — no se perdió, salió como chunk aparte.

**Decisión de producto (Abraham):** no descartar contenido — el TTS dice todo
en orden (sin barge-in que tire traducciones). La latencia se ataca acelerando
la síntesis/reproducción, no saltándose frases.

### Siguiente
1. Latencia de cola: TTS más rápido (Kokoro: trocear 1.ª cláusula, velocidad;
   bake-off Supertonic/Piper/Inflect-Nano en el teléfono), solapar síntesis de
   la oración N+1 con la reproducción de la N.
2. Robustez de Gemma ante eco residual / ruido (alucinaciones): ver
   experimento de prompt con etiqueta de idioma y config de muestreo.
3. Limpieza AECM POC; 8 tests preexistentes; slang mexicano.

## Latencia de la cola de TTS (13 octubre 2026)

**Instrumentación** (`TTSDIAG` en `TtsRouter`/`TtsAudioPlayer`, análisis con
`tools/tts_latency.py`): espera en cola, síntesis por pieza, duración del
audio, tiempo bloqueado en `play()` y audio en cola al llegar cada pieza.

**Ronda 8 (baseline int8, 2 hilos, ~3 min hablando seguido):** la cola casi
nunca se llena (espera p50 0 ms); **el cuello era Kokoro sintetizando la
oración completa antes del primer sonido** (p50 1.9 s, máx 5.3 s; RTF 0.93) —
21/24 piezas llegaron con el altavoz ya en silencio.

**Ronda 9 (4 hilos + troceo por cláusulas):** RTF 0.86; primer audio p50 sin
cambio (4.7 → 4.6 s) porque la mayoría de frases no tienen comas y caben en
12 palabras. El usuario percibió arranque más lento y **pérdida de
naturalidad** (entonación de cierre en cada pedazo) → troceo revertido
(`clauseSplitting=false`, queda como switch).

**Benchmark en el teléfono** (`KokoroBench`, lanzado por adb, sin hablar):

| Variante | RTF |
|---|---|
| int8 CPU 2 / 4 / 6 hilos | 0.93 / **0.84** / 0.92 |
| int8 XNNPACK 4 / 6 | 0.96 / 0.96 |
| **fp16 CPU 4 hilos** | **0.44** |
| fp16 XNNPACK 4 | 0.77 |
| fp32 CPU 4 / XNNPACK 4 / 6 | 1.96 / 1.73 / 1.73 |

El int8 usa cuantización dinámica (re-cuantiza activaciones en cada op); los
núcleos ARMv9 ejecutan fp16 nativo. XNNPACK empeora todas las variantes.

**Ronda 10 (fp16 por defecto, 4 hilos):** RTF en vivo **0.57** (vs 0.93);
para una frase de ~2 s el silencio previo baja ~1.9 s → ~1.2 s. Voz igual
(confirmado de oído). Primer audio p50 subió a 5.6 s porque la ronda tuvo +35 %
de audio traducido y ahora **la cola espera al altavoz, no a Kokoro**
(`play()` bloqueado 36 s vs 16 s): hablando sin parar, el límite es el tiempo
que tarda en decirse el inglés. Frases cortas se sienten más ágiles.

**Nuevo hallazgo — exactitud en frases largas:** el chunker corta en
`maxChunkMs = 6000`; **22–29 % de los chunks llegan al tope** en todas las
rondas. Gemma traduce cada mitad sin el contexto de la otra → traducciones
inexactas y fragmentos cortos que **alucinan frases genéricas** ("I'm going to
the store.", antes "The sun is shining today") — probable causa principal de
las alucinaciones, más que el eco residual.

### Siguiente
1. **Corte inteligente del chunker:** pasado ~6 s, cortar en la siguiente pausa
   breve (no a mitad de palabra) con tope duro más alto (~10 s), y nunca dejar
   colas cortas sueltas (fusionarlas con el siguiente chunk).
2. Opcional: dar a Gemma el texto del fragmento anterior como contexto.
3. Velocidad de voz 1.3–1.4× (slider existente) para habla continua.
4. Experimento ASR streaming (Moonshine) para empezar a traducir antes.

## Corte inteligente del chunker (13 octubre 2026)

**Problema:** con `maxChunkMs = 6000` el chunker cortaba a los 6 s exactos;
22–29 % de los chunks se partían a mitad de frase en todas las rondas y Gemma
traducía cada mitad sin contexto (inexactitud, alucinaciones en colas cortas).

**Simulador offline** (`tools/chunker_sim.py`): replica Silero VAD (onnx de
assets, contexto 64) + histéresis + chunker sobre las grabaciones reales y
escribe los chunks de cada variante en WAV para escucharlos. Grabación nueva
de frases largas (64 s) + sesión larga del 8-oct (251 s):

| Variante | Cortes a mitad de habla | Chunks < 2 s | Duración máx |
|---|---|---|---|
| Actual (corte duro 6 s) | 6 + 3 | 12 + 2 | 6.0 s |
| v1: cortar en la 1.ª pausa pasados 6 s | 0 | 13 + 5 ❌ (colas sueltas) | 9.6 s |
| **v2: preferir fin de frase; a los 12 s cortar en la ÚLTIMA pausa** | **0** | **12 + 2** | 10.2 s |

**Implementado v2** (`ChunkerConfig.smartCut = true`, `maxChunkMs = 12_000`,
`pauseCutMs = 100`): el chunker guarda la probabilidad de voz de cada frame
(Silero) y la última pausa (≥ 100 ms con p < umbral); si el chunk llega al
tope se emite hasta esa pausa (o el frame más silencioso de los últimos 2 s)
y el resto pasa al siguiente chunk. `smartCut=false` conserva el corte duro.

**Ronda 11 en dispositivo (frases de 8–15 s):** traducciones completas y
coherentes de punta a punta (una historia narrada se tradujo frase por frase
con sentido); 1 solo corte forzado (frase de 12 s sin pausas, el peor caso);
sin ecos ni loops. Costo esperado: una frase larga empieza a traducirse al
terminar de decirla (primer audio p50 6.4 s en esta ronda de frases largas).

**Fix menor:** una comilla de cierre tras el terminador (`…said, "How can you
be hungry?"`) salía como "oración" suelta `"` hacia el TTS → ahora se pega a la
última oración (test nuevo).

**Pendiente (banco de prompts):** chunks cortos de ~1.5 s todavía producen
frases que parecen inventadas ("I'll get a call later.", "And of course.").

## Cascada ASR → MT: de Gemma audio a Moonshine + ML Kit / Gemma texto (14 octubre 2026)

Detalle completo, tablas y logs en `docs/plan-cascada-2026-10.md`. Resumen:

- **F0 corpus:** guion de 74 frases (`tools/corpus/guion_f0.md`) leído con la
  app en vivo (dataset `20261014_103127`). Línea base de Gemma audio en la misma
  sesión (1.er token ~1.13 s).
- **ASR:** Moonshine Tiny-es (MIT) WER 14.6 % en el teléfono, 83 ms/chunk
  (RTF 0.03); el error son inserciones por residuo de eco → compuerta de RMS
  por línea (1800; 2400 mientras suena el TTS). Keyterms probados y descartados.
  Convivencia de runtimes: onnxruntime-android 1.23.2 + AAR de Moonshine sin su
  ORT (`tools/vendor_moonshine.py`).
- **MT:** ML Kit 16 ms/frase pero literal y malo con slang; Gemma E4B en modo
  texto: la mejor calidad (slang ~20/20), 1.er token ~0.85 s.
- **Integración:** `CascadeAstEngine` implementa `GemmaAstEngine`, así que el
  router, filtros y TTS no cambiaron. Modos: Gemma audio / Rápido / Natural /
  **Auto (default)**. Traducciones siempre con puntuación final (quitó el "ahhh").
- **Rondas en vivo:** r12 A/B (Rápido 1.28 s, Natural 2.19 s, Gemma audio 3.17 s
  al 1.er audio); r13 Rápido (literal en conversación real); r14 Auto ("mucho
  mejor"). Kokoro es ahora el cuello de botella: 6 hilos (RTF 0.42), velocidad
  1.2 → 1.0 (más natural), corte en comas sólo para oraciones ≥ 20 palabras.
- **Research** (`docs/research-tts-ruido-2026-10.md`,
  `docs/research-s2s-llm-offline-2026-10.md`): Pocket TTS como candidato de voz
  con streaming; filtros de muletillas / palabras fuera de vocabulario /
  YAMNet para risas; Gemma 4 E2B + MTP como traductor más rápido; S2S
  end-to-end aún no viable. La API de Claude no acepta audio → un modo en línea
  sería Moonshine → Claude Haiku (texto) → voz.

Pendiente para la próxima sesión: ver "Plan para la próxima sesión" en
`docs/plan-cascada-2026-10.md`.

## Banco Haiku, voz más ágil y modo en línea con Supabase (16 octubre 2026)

**Banco Claude Haiku 5.5 (PC, `tools/haiku_bench.py`)**: modo "sesión" (instrucciones +
glosario + contexto) ~0.65–0.7 s por frase, mejor calidad que Gemma texto y ML Kit, corrige
errores del ASR ("neybe peer" → Navy Pier). Modo suelto inservible para voz (comillas,
explicaciones). Costo ≈ US$0.00004/frase. Research del traductor de ChatGPT en
`docs/research-chatgpt-realtime-2026-10.md` (traduce simultáneo, ~1.5–2.7 s detrás; no
publica latencias).

**Voz (r15–r16)**:
- `TtsRouter` desacopla síntesis y reproducción (cola propia): antes `play` bloqueaba hasta
  7.3 s y la siguiente frase esperaba 12 s.
- Emisión inmediata de oraciones en la cascada (`eagerSentenceEmit`, cierre con evento vacío).
- Kokoro: corte en comas desde 12 palabras; primera pieza cortada tras coma o antes de
  conjunción (3–7 palabras): "What do you think / if we get hands?" 1.9 → 0.95 s.
- Fonemizador: "it"/"us" se leían como siglas I.T./U.S.; siglas en mayúsculas (UPS, CRAC)
  ahora se deletrean.
- Abraham: "más rápido y natural". Kokoro queda como cuello de botella (~1 s mínimo).

**Modo en línea (r17–r18)**: Edge Function `translate` en el proyecto Supabase
`illinois-libraries` (clave de Anthropic sólo en secretos; token propio de la app).
Teléfono: Haiku 0.5–0.7 s vía relay local, ~0.95 s p50 vía Supabase (arranque en frío 1.9 s
→ ahora se calienta al dar Start). Abraham: "por temas de calidad este stack va ganando";
resolvió "chingada madre", "no mamen", "ira condicionado" → air conditioning, "ups y cras" →
UPS and CRAC units.

### Siguiente
- Validar deletreo de siglas y calentamiento en el teléfono.
- Bake-off Pocket TTS vs Kokoro (pedir permiso de descarga).
- Filtro de risas/muletillas (YAMNet + OOV) para el modo local.
- Opcional: servidor siempre encendido en vez de Edge Function (−0.35 s).

**Kokoro bajo carga (16-oct, tarde)**: banco con la app en Start (`--ez kokoro_bench_live true`,
enviado con `am start -f 0x20000000`): 6 hilos RTF 0.62, 5 → 0.59, **4 → 0.47**; Silero VAD a
1 hilo. En la ronda hablada r19 la mediana de Kokoro bajó de 0.67× a **0.45×** la duración del
audio (frase corta ~0.8 s). Además: palabras con guion ("fifteen-minute") se buscan por partes
y la primera pieza admite hasta 8 palabras.

**GPU/NPU, Supertonic y nueva dirección (16-oct, cierre)**: NNAPI (GPU/NPU vía ORT) duplica el tiempo
de Kokoro → descartado; no hay ruta GPU/NPU madura para Kokoro en 2026
(`docs/research-tts-gpu-npu-2026-10.md`). Supertonic 3 probado en PC (2–2.5× más rápido en frases
largas) pero Abraham prefiere la voz de Kokoro → **Kokoro se queda**. Reflexión de Abraham: con Haiku
la calidad ya no depende del teléfono → siguiente fase: **servidor propio** (relay en Chicago +
voz en el servidor, streaming de audio, varios clientes) con el modo local como respaldo
(`docs/research-server-tts-2026-10.md`: recomendado Fly.io `ord` + Kokoro vía DeepInfra).

### Siguiente
- Diseñar y prototipar el relay (WebSocket, Haiku directo, chunker por cláusula, TTS en streaming).
- Medir Kokoro en DeepInfra (voz am_puck, primer audio) y, como A/B, Inworld/ElevenLabs Flash.
- Pendientes menores: validar deletreo de siglas en vivo; filtro de risas para el modo local.

## Servidor propio con voz en Fly.io (20 octubre 2026)

- Bench en PC (`tools/relay_bench.py`): ElevenLabs Flash v2.5 primer audio ~0.23 s sin importar el largo
  (Kokoro en el teléfono 0.7–2.5 s). Abraham eligió la voz **Eric** ("muy parecida a mi voz y natural").
- `backend/relay` (Deno): Haiku en streaming → cortes por cláusula (sólo en puntuación) → ElevenLabs por
  cláusula con `previous_text` → audio PCM en streaming al teléfono. Glosario de su trabajo (UPS, CRAC,
  CRAH, PDU, PPE…) y cómo los oye Moonshine; pronunciación para voz (CRAC→"crack", CRAH→"crah");
  limpieza de comillas; calentamiento real (cache del prompt + conexiones); corte de comentarios de Haiku.
- App: modo **"Servidor: Haiku + voz Eric (respaldo local)"** (`ServerVoiceTranslator`); el audio usa el
  mismo sink (silencia VAD, referencia AEC); el micrófono se reactiva sólo cuando la cola se vació +
  800 ms (antes el eco de Eric se traducía); 300 ms de arranque tras bocina inactiva.
- Desplegado en Fly.io como **`traductor-t2c`** (Chicago, siempre encendido). Ronda r23 sin PC:
  primer audio p50 **1.01 s con Wi-Fi, 1.08 s con datos móviles**, sin fallos. Abraham: "muy rápido,
  la experiencia general fue muy buena".

### Siguiente
- Retención por pausas / muletillas (el VAD corta al pensar; "este" → palabras inventadas).
- Filtro de risas en el teléfono (Moonshine convierte risas en frases).
- Calibración de retrasos por teléfono/bocina antes de producción (ver plan).
- Plan de pago de ElevenLabs antes del viaje (el gratuito no alcanza para uso diario).

**r24 (20-oct, cierre):** turnos normales correctos; al hablar encima de Eric, mezclas de voz + eco se
tradujeron mal. Fix parcial del filtro de eco (71e512f). Nuevos frentes documentados en el plan:
interpretación simultánea y el inglés del interlocutor.

## Etiqueta `<say>`, voz por oraciones y fallback sin cambio de voz (5 noviembre 2026)

Decisiones de Abraham: seguir con Bluetooth (calibración automática más adelante) y mantener Moonshine en
el teléfono; no pasar a transcripción en la nube. Haiku se queda.

- **Modelo (`tools/model_bench.py`, frases confusas reales):** Sonnet 5.5 con `<say>` 1.10 s p50 vs Haiku
  0.52 s (máx. 2.32 vs 0.72 s), 20× más caro y más respuestas vacías (15 vs 7 de 45).
- **Comentarios de Haiku:** sin razonamiento 9/45, con razonamiento adaptativo 7/45 (hasta 6 s y se negaba a
  traducir groserías). Solución: sólo se habla lo que va entre `<say>…</say>` (0/45). `relay/say.ts` + tests.
- **Fluidez:** cortes por oración, no por coma (salvo ≥ 18 palabras); Eric a 0.90 + 200 ms entre oraciones,
  elegido a oído (`tools/speed_ab.py`; a 1.0 iba ~4.2 palabras/s; 0.85 estiró el sonido).
- **Prompt para voz:** números en palabras, sin rayas ni comillas, groserías con su fuerza real; lo sin
  sentido queda en silencio (riesgo: una frase real mal transcrita también callaría).
- **Eco inicial:** filtro 4500 hasta que AEC3 oye ~6 s de voz (r25: "Let's see" 4020, "maxi" 3195; después
  ≤ 2453). Frase duplicada por Moonshine se colapsa.
- **Cambio de voz (r26):** 2 de 31 frases superaron 2 s por picos de Haiku; la app cayó a Kokoro y dejó el
  servidor 30 s. Ahora: segunda petición a Haiku a 1.2 s, espera de 3 s y pausa sólo tras 2 fallas seguidas.
  Abraham valoró que el respaldo funcionó sin notar espera. **Sin validar en vivo.**
- **Hablar encima (r26):** 3 de 3 frases transcritas bien; muestra pequeña. Cada traducción espera a que
  Eric termine, así que el retraso se acumula si se habla de corrido.

### Siguiente sesión
Ronda r27: (1) ~10 frases seguidas sin cambio de voz; (2) 3 frases en inglés avisando el momento (aún sin
datos del filtro); (3) ~30 s de habla continua para medir el retraso acumulado. Foco: dúplex, filtro de
inglés y eco. Después: pausas/muletillas, risas, calibración por dispositivo, plan de pago de ElevenLabs.
Capturar también la etiqueta de logcat `OnlineTranslator` (registra las caídas al respaldo).

## Versión estable y filtro de inglés (10 noviembre 2026)

- r27: 18 frases sin un solo cambio de voz; habla continua ~35 s sin acumular retraso (Eric arranca
  1.2–1.6 s tras cada pedazo); eco limpio; nombres correctos (Jason, Cameron, Austin→"Oskin").
- r28/r29 (`tools/english_probe.ps1`, inglés sintético por las bocinas de la PC): a volumen normal el
  micrófono de corto alcance + filtro de volumen descartan todo; fuerte, pasaban 6/12. Prompt con reglas
  para inglés: réplica offline 18/30 → 9/30 sin callar frases reales (0/42). Lo que queda es inglés que
  Moonshine convierte en español válido: no se resuelve por texto.
- Decisión de Abraham: no gastar Haiku en restricciones; atacar la raíz antes del reconocimiento.
  Research: `docs/research-audio-gate-2026-11.md` (CAM++ para "¿es Abraham?", YAMNet para risa/tos).
- Herramienta de diagnóstico: volcado de pedazos con `--ez dump_chunks true` (queda en el teléfono).
- **Etiqueta `stable-2026-11-10`** + `docs/ESTADO-ESTABLE-2026-11-10.md`.

## Filtro de voz antes del traductor (10 noviembre 2026, tarde)

- CAM++ en la app (fbank Kaldi propio + ORT de la app, idéntico a sherpa/PC), en paralelo con Moonshine.
  Rondas r28/r29 en sombra, r30 bloqueando a 0.40: 24/24 frases de Abraham traducidas, 17 fragmentos ajenos
  (música, video en inglés, eco, risas) frenados antes de Haiku, primer audio mediana 0.98 s.
- Relay v7: si el filtro confirmó su voz (`verified`), Haiku usa `SYSTEM_VERIFIED` sin las reglas de
  "cállate si suena raro" (réplica r29: 14–17/75 frases suyas calladas → 0/75) y sin reenviar frases previas.
- Falla encontrada: colas cortas tras una pausa al final de la oración se bloquean (0.14–0.19); Abraham
  confirmó que eran suyas (r30 y las tres de r29).
- **Etiqueta `stable-2026-11-10-gate`** + `docs/ESTADO-ESTABLE-2026-11-10-filtro-voz.md`.

### Siguiente sesión

Plan detallado en `docs/ESTADO-ESTABLE-2026-11-10-filtro-voz.md` §7: set etiquetado de colas cortas →
comparar offline continuación / zona dudosa decidida por Haiku con contexto / cortar menos en el VAD, con
criterio de no sumar latencia ni invención; luego frases coladas sin sentido, contexto de sesión para Haiku,
re-enrolar con frases cortas.

## Base para pruebas en campo (11 noviembre 2026)

- Rondas r31–r33 con guion de pausas (`tools/rounds/r31_guion_colas.md`): ninguna frase suya bloqueada por el
  filtro de voz en r31; Haiku repetía palabras ya dichas y cambiaba nombres (Giordano's por Lou Malnati's) y
  equipos (switchgear por UPS) → corregido en el prompt, medido con `tools/r31_bench.py`.
- Volcado de fragmentos persistente (MIUI cierra la app al deslizarla y se perdía la ronda).
- Regla A descartada (+6 ajenas); escaneo por ventanas guardado en `exp/speaker-scan` (+65 ms percibidos).
- r34, plática de trabajo de 7 min: 33/33 traducidas, 0 calladas. **Etiqueta `campo-base-2026-11-11`.**
- Visión de Abraham: herramienta de traducción personalizable por persona y oficio, ajustada en sesiones de
  calibración que midan qué errores se repiten y en qué capa nacen (`tools/calibracion/errores.tsv`).

## Listo para campo (11 noviembre 2026, tarde) — etiqueta `campo-v1-2026-11-11`

- Servicio en primer plano (micrófono): traduce con la pantalla apagada y con otra app al frente (r35).
- Una sola copia de la pantalla (`singleTask`); antes la notificación podía abrir un segundo traductor.
- Botón "✗ Esa no", registro con latencias y motor usado, `events.tsv`, privacidad de lo bloqueado.
- Bocina despierta: tono de 20 Hz a −40 dBFS cada 3 min de silencio (25 Hz a −30 dBFS se percibía).
- Siguiente: primera salida real (Walmart) y el viernes en el trabajo; página de revisión; sesión de
  calibración con las marcas de Abraham (`docs/propuesta-registro-calibracion-2026-11.md`).

## Primeras salidas a campo: Walmart (11-nov) e IKEA (12-nov) — `campo-v1.1-2026-11-12`

- Abraham habló sus impresiones como notas: el ruido, voces en inglés, exhalar, carraspear, muletillas y risas no
  se tradujeron; la bocina no se apagó en 1.5 h; primer audio mediana ~1 s; primera interacción real (cajera).
- Falla principal (E013): con la pantalla bloqueada un rato, MIUI PowerKeeper silenciaba la app (audio casi en
  cero 60 s). Corregido con un tono continuo de 20 Hz a −52 dBFS con la pantalla apagada; prueba de 9.5 min OK.
- Pendientes de calibración: "sí"/"ok" cortos con ruido bloqueados (E009), persona muy cerca del micrófono
  (E014, mezclados), eco por la bocina junto al micrófono (E015: hombro + micrófono de collar), groserías por
  perfil y lugar, conexión fría tras mucho silencio (E017).
- Conexión fría corregida (E017): al empezar a hablar tras >45 s, la app calienta el camino al servidor (r38:
  0.99 s en vez de 1.38 s).
- Idea de Abraham para producción: correr en el teléfono del usuario (retos por fabricante, iPhone, potencia,
  batería, datos, costo, privacidad) y un **diario del día** (eventos, compromisos, recordatorios, ánimo, frases en
  inglés) que además sirva de revisión de calibración: `docs/analisis-telefono-usuario-y-diario-2026-11.md`.

## Primer turno de trabajo real (13-nov) y cierre de semana (14-nov)

- Turno de ~8 h (18:15 -> 02:03): 202 frases traducidas, pantalla bloqueada hasta 6 h seguidas, ruido de
  generadores y chillers; los compañeros quedaron impresionados. Errores nuevos E019-E025 (chiller -> "chile",
  bocina -> "handset", Claude -> "Cloud", totopos -> "UPS" por la regla de UPS, groserías inconsistentes,
  percepción de lentitud) e ideas F001 (pausar con un toque) y F002 (collar: bocina atrás, micrófono al frente).
- Estructura acordada del perfil: tres capas (usuario / oficio / lugar), cada renglón con formas mal oídas,
  salida esperada, cuándo aplica, hallazgo de origen y su prueba. Se mide la latencia antes de adoptarlo.
- E026: esa noche la app se quedó "hablando" (micrófono silenciado, sin tono, bocina apagada). Se descartó el
  mute del micrófono (r39). Vigilantes de reproducción + eventos + `app.log` por sesión (`be3bbec`); por verificar.
- ElevenLabs: el plan Starter de la cuenta (30K créditos/mes, con acumulados) cubre la API del traductor; Flash
  cobra 0.5 créditos por carácter; un turno ~4K créditos; uso diario (~20 turnos) pediría Creator. Voz clonada del
  usuario: posible y gran diferenciador, se pospone (riesgo: el eco con su propia voz pasaría el filtro de voz).

### Siguiente sesión
- Prueba A/B de **ElevenLabs v4 Turbo** contra Flash (naturalidad y latencia), en casa.
- Verificar los vigilantes en uso real (`events.tsv`: speaker_wake, playback_stall, tts_reset; `app.log`).
- Perfil de oficio y usuario (primero: totopos/UPS por contexto, chiller, bocina, nombres) con su bench.

## Perfil v1: usuario / oficio / lugar (28-nov)

- Instrucciones de Haiku armadas desde `backend/profiles/` (base + usuario + oficio + lugar); cada capa con sus
  pruebas. `tools/profile_bench.py`: 114/114; r31, r29 y filtro de inglés sin regresión. Corrige E019 (chiller),
  E020 (bocina), E021 (Claude), E022 (totopos no son UPS), E023 (groserías por lugar), E004 (asada en tienda), E005.
- Perfil de usuario privado (`profiles/user/*` fuera de git salvo `example.json`); se despliega desde la carpeta local.
- La app manda el lugar (selector Trabajo / Tienda / Casa); el relay arma y cachea cada combinación.
- Costo: +621 tokens en caché, +42 ms mediana al primer texto (449 -> 491 ms, n=40). Decisión de Abraham: adoptar
  así y recortar por lugar sólo si se nota en campo.
- **Cómo regresar:** `git checkout pre-perfil-2026-11-28` (app) y
  `flyctl deploy --app traductor-t2c --image registry.fly.io/traductor-t2c:deployment-01M75XDEQCZJ0VWFEX6RAF5RDX`
  (relay v10). El relay nuevo acepta apps sin perfil (usa trabajo por defecto).

- Desplegado 28-nov: relay **v11** (`registry.fly.io/traductor-t2c:deployment-01M8GKBSH0PWW2AJG4BCPCTY3N`). Prueba en vivo: carne asada en tienda, chiller en trabajo, grosería suavizada en trabajo y literal en casa; app con selector instalada.
- Prueba 28-nov (5 min, Trabajo): 28 frases, mediana 1.0 s; Abraham: "no noté tanta latencia" -> se queda la opción A. Perfil OK en vivo (groserías suavizadas, chiller, CRAC/CRAH, Claude). Nuevos: E027 refranes, E028.
- A/B TTS 28-nov (`tools/tts_model_ab.py`, n=24): Flash v2.5 primer audio 223 ms (p90 239) vs v4 Turbo 238 ms (p90 297); v4 Turbo NO compensa latencia; sí trae etiquetas de audio ([angry], [laughs]...) a ~220-270 ms. Pendiente: Abraham compara de oído (WAVs en tools/logs/tts_ab_v4).
- Recorte por lugar 28-nov (relay **v12**, `registry.fly.io/traductor-t2c:deployment-01M8GQCMSMXFPX62CG5T7PTR7J`): Trabajo sin lista de Chicago (2,872 tokens, +172 vs antes del perfil), Tienda/Casa sin términos de trabajo (2,614 / 2,466, menos que antes). Latencia en Trabajo dentro del ruido (n=40). Costo: en Trabajo no se corrigen lugares de Chicago (r31: 7/96). Siguiente: probar v4 Turbo + etiquetas en ambiente real.
- Etiquetas de voz 28-nov (relay v13 registry.fly.io/traductor-t2c:deployment-01M8GRVCYF45TWB41V0E3Q59D2): con `TTS_MODEL=eleven_v4_turbo` Haiku agrega una etiqueta ([angry], [frustrated], [laughs], [excited], [sad], [surprised]) sólo con emoción clara; el texto mostrado y el historial no las llevan. Bench: 0/48 neutras con etiqueta; emocionales 5/8 trabajo, 7/8 casa. Con Flash (por defecto) no cambia nada. Activar: `flyctl secrets set TTS_MODEL=eleven_v4_turbo --app traductor-t2c`; regresar: `flyctl secrets unset TTS_MODEL --app traductor-t2c`.
- Prueba real v4 Turbo 28-nov (sesión 20261128_040636, 31 chunks: 22 suyos traducidos, 9 bloqueados): Abraham: "suena muy extremadamente natural, como un personaje de película", latencia "similar a la prueba anterior, no tan rápida como la estable, pero aceptable", "estoy sorprendido y estoy conforme". Primer audio mediana 1,003 ms (vs 920 con Flash esa mañana; frases 50% más largas). Se queda v4 Turbo activo. E029 RTU agregado (relay **v14** registry.fly.io/traductor-t2c:deployment-01M8GTH1GQDV00S09KJPG9VNJW); E030 'no se crean' abierto.
- Columna `emotion` en index.tsv 28-nov (relay **v15** registry.fly.io/traductor-t2c:deployment-01M8GV0815NMGFTEVMCMXTESVZ + app): el relay reporta en las estadísticas finales qué etiqueta actuó la voz (sólo el nombre, p. ej. `frustrated`); vacío = voz neutral. Verificado: "chingada madre, otra vez se botó el breaker" -> frustrated; frase neutra -> vacío. Abraham prueba v4 Turbo varios días y luego decidimos.
- Review de Abraham tras días con v4 Turbo (28-nov, sesiones 20261128_044653 y _163947): latencia variable y en general se percibe más; traducciones menos exactas, más omisiones y falta de contexto; la voz es expresiva pero suena antinatural; peor con ruido y eco. Datos: primer audio mediana 883/878 ms pero p90 1,604/1,373 ms (vs 1,461 el 13-nov): más variación. Emociones en 24 de 223 frases (casi todas `frustrated`). Bloqueados 187/367 y 114/161, con 29/28 cerca del umbral (sim >= 0.30): posibles frases suyas perdidas con ruido. Sesión _163947: el mic Antlion USB se desconectó ~25 veces (16:50-17:52). **Decisión: regresar a Eric/Flash** (`TTS_MODEL` quitado 28-nov) y **seguir probando la separación por lugares**; si tampoco convence, explorar otra forma de personalizar sin costo de latencia ni de traducción.
- Incidente 28-nov: al reiniciar (unset TTS_MODEL) el relay no arrancaba: deno re-resolvía @babel/runtime (nueva versión transitiva de npm) y no podía escribir el caché de root. Arreglo en Dockerfile: `chown -R deno:deno /deno-dir` + `run --cached-only`. Relay **v16** registry.fly.io/traductor-t2c:deployment-01M8JRNP66K5N92CFDMHX2TVGH; verificado que sobrevive un reinicio.
- Investigación audio de entrada 29-nov (`docs/investigacion-audio-entrada-2026-11.md`): la diadema Shure SM31FH contra el ModMic USB 2; inalámbrico con receptor USB-C (Lark Max 2 / Sennheiser Profile; riesgo: la SM31FH pide 5 V); **LE Audio** como mejora de hardware (el teléfono lo soporta: BAP unicast + LC3 + Auracast). Abraham decide probar Pixel Buds Pro 2 ($169, tienda Google Oakbrook). Por verificar: desactivar la función de llamadas para que la JBL siga sonando. Todavía sin cambios en la app.
- Observación de Abraham 29-nov: con la diadema nueva el mic quedó más cerca de la boca (se lo acercó a propósito) y pudo afectar la prueba con v4 Turbo. Medido en los WAV: sin saturación dura (0-2% de fragmentos con pico >= 95%), pero **más graves por cercanía**: la relación graves/voz subió de -11.8 dB (13-nov) a -8.5/-9.5 dB (28-nov). Hipótesis: el tono cambiado se aleja de la voz registrada y aumenta los bloqueos cerca del umbral (frases ignoradas). Por eso el review de v4 Turbo queda mezclado con el cambio de distancia. Abraham vuelve a la distancia anterior; si se adopta la diadema, volver a registrar la voz a esa distancia (E009) y considerar filtro de graves ~100 Hz.
- Prueba Pixel Buds Pro 2 29-nov (detalle en `docs/investigacion-audio-entrada-2026-11.md`):
  - **LE Audio activado** en HyperOS: Bypass allowlist en opciones de desarrollador + reiniciar + interruptor "LE Audio" del dispositivo.
  - Mic LC3 mono hasta 48 kHz, acepta uso "Live" (sin modo llamada).
  - En reposo conviven la JBL (A2DP) y los audífonos (LE).
  - Al grabar con la Grabadora: usa el mic de los audífonos, pero **LE Audio se cae cada ~8 s**, y al reconectar Android deja la JBL sin salida activa.
  - Siguiente: aislar (JBL desconectada; nuestra app en mono 16 kHz). El cambio de la app sigue pendiente de aprobación.
- LE Audio descartado 1-dic (detalle en `docs/investigacion-audio-entrada-2026-11.md`):
  - Grabadora sin la JBL: mismas caídas cada ~7.5 s. En llamada, estable a 32 kHz. El modo "Live" nunca llega a transmitir (`BLE device read fail`).
  - App en modo conversación (rama `experimento/le-audio-2026-12-01`, necesitó `MODIFY_AUDIO_SETTINGS`): sin caídas, pero el mic entregó silencio y Android movió la voz de la JBL a los audífonos.
  - **Decisión:** app regresada al respaldo (etiqueta `pre-le-audio-2026-12-01`, APK idéntico). Siguiente: mic inalámbrico con receptor USB-C. Abraham devuelve los Pixel Buds.
- LE Audio **retomado y funcionando** 3/4-dic (detalle en `docs/investigacion-audio-entrada-2026-11.md`; Abraham se queda con los Pixel Buds Pro 2):
  - Rama `experimento/le-audio-2026-12-01`: modo 2 (`MODE_NORMAL` + dispositivo de comunicación + `AudioRecord` Java) da audio real a 16 kHz; filtro de voz lo reconoce sin re-registro; sin eco.
  - La JBL no puede sonar con el mic LE activo (AOSP "LEA is active"); la voz se fija a la bocina del teléfono (re-pin si Android la mueve). Zumbido de pantalla bloqueada corregido con ruido suave en la bocina del teléfono.
  - Ruido simulado: 0 voces ajenas coladas (podcast español/inglés al 100 %), pero con ruido alto la voz propia se degrada.
  - Siguiente (gradual): modo 4 `VOICE_RECOGNITION`; luego quitar procesamiento por software doble; luego ajustes en reconocedor/Haiku. Respaldo: etiqueta `pre-le-audio-2026-12-01` + APK.
- Rondas comparativas 4-dic (detalle en `docs/investigacion-audio-entrada-2026-11.md`): **modo 4 (`VOICE_RECOGNITION`) descartado** (la supresión de ruido de Android sí ayuda); con podcast al 100 % y voz normal fallan los audífonos y también el ModMic (cortes de 7–12 s mezclados; en A2 se coló contenido del podcast). No es regresión: misma configuración y calidad de audio que la prueba buena. El ModMic se desconectó solo otra vez. **Plan:** 1) ajustar todas las capas para el mic de los audífonos (claridad, limpieza, latencia); 2) después, la voz en la JBL.
- Reconocimiento en la nube 8-dic (detalle en `docs/research-asr-nube-2026-12.md`): Abraham replanteó la dirección (texto mal oído → mala traducción). Comparamos con su propio audio (F0 76 frases, 40 de campo a ciegas, 6 del ruido 4-dic) Moonshine Tiny vs Soniox v6, ElevenLabs Scribe v3 Live y AssemblyAI con Voice Focus (herramientas `tools/asr_cloud_bench.ts`, `asr_cloud_run.ps1`, `asr_review_page.py`, `review_server.ts`). WER F0: 14.6 % → 5.3–6.0 %; campo ✓: 28 → 33/33/**36** (AssemblyAI); con el podcast al 100 % los tres recuperaron la frase perdida y sólo AssemblyAI dejó fuera la voz ajena. Texto final ~100–190 ms tras el audio. La traducción integrada de Soniox falla 7/20 en slang: **Haiku se queda**. **Plan:** 1) integrar AssemblyAI (Moonshine de respaldo, clave en el relay, perfil como vocabulario); 2) traducción conforme se habla; 3) voz en la JBL.
- AssemblyAI integrado en la app 8-dic (rama `experimento/asr-nube-2026-12-08`, detalle en `docs/research-asr-nube-2026-12.md`):
  - Relay **v19**: `POST /asr-token` (token de app) da un token temporal de AssemblyAI (600 s) + 20 keyterms del perfil; secreto `ASSEMBLYAI_API_KEY` en Fly.
  - App: `asr/CloudStreamingAsr.kt` (OkHttp 4.12). Sesión al detectar voz (pre-roll incluido, audio en búfer mientras conecta), `ForceEndpoint` al cerrar cada fragmento, Moonshine de respaldo si no hay texto en 2.5 s; pausa 60 s tras 2 fallos; cierre tras 15 s sin voz. Interruptor `asr_mode.txt` = `moonshine`.
  - Ronda 1 (casa, sin ruido): 12/12 por la nube, espera ~125 ms (103–260), total 0.56–1.35 s; slang, UPS/chillers y frase de 31 palabras correctos.
  - Ronda 2 (podcast inglés/español hasta muy alto): 42/42 por la nube, espera ~130 ms (56–356), igual que sin ruido; 0 texto inventado por el ruido. 2 frases suyas perdidas: dichas mientras Eric hablaba, el filtro estricto de eco (3000) las tiró con rms 2981/2658 aunque el filtro de voz las verificó. Arreglo instalado (sin probar): con la nube, voz verificada usa el filtro normal (1800). La energía por palabra no se aplica (siempre usa la del fragmento): log de tiempos de palabra agregado.
  - Pendiente: ronda 3 (frases encimadas sobre Eric con ruido alto), revisar tiempos de palabra, costo real por turno.
- Ronda 3 AssemblyAI 10-dic (`tools/logs/asr3_ruido.log`, detalle en `docs/research-asr-nube-2026-12.md`): 20/20 fragmentos con voz por la nube, espera ~145 ms (64–330), total 0.79–1.64 s. **Arreglo del filtro de eco validado:** 5/6 frases encimadas sobre Eric traducidas; la sexta (3 palabras) la bloqueó el filtro de voz (sim 0.31). Tiempos de palabra desfasados ~800 ms (energía por palabra no aplica; impacto bajo, por corregir). **Paso 1 validado.** Siguiente: paso 2, traducción conforme se habla.
- **Paso 2, traducción conforme se habla, 11-dic** (rondas en vivo 1–8, `tools/logs/live1..8.log`, detalle en `docs/research-asr-nube-2026-12.md`): con los parciales de AssemblyAI se mandan pedazos a Haiku+Eric mientras Abraham habla (en `. ? !`, en coma con ≥4 palabras, o tras 8 palabras sin signo sin terminar en palabra funcional ni antes de "de/del"); al cerrar el turno se traduce sólo lo que falta, por alineación de palabras. Cortes de turno: se queda la pausa de 500 ms (los automáticos de AssemblyAI fueron impredecibles, 6/28 de 1.1–2.5 s). Se mantienen los signos de la nube (sin costo de latencia; sin ellos los cortes caen en pausa natural 2/14 vs 12/20). Relay v20–v22: pedazo sin cerrar → inglés termina en coma (tono abierto), forzado en el servidor desde v22. Resultados: Eric arranca ~3.5–4.5 s en frases largas (antes 3.6–7.6 s, 10.7 s sin comas); cortas igual que antes; R8 con ruido de fondo sin traducciones falsas. **Versión estable:** etiqueta `asr-nube-paso2-estable-2026-12-11` (después: commit `0b303d5`, relay v22). Pendiente: **calibrar hablar encima de Eric** (R8 perdió 2 frases dichas sobre Eric: una sin palabras de la nube, otra bloqueada por el filtro de voz a 0.37; idea: umbral ~0.33 sólo con Eric sonando y ≥2 palabras); re-enrolar voz con los buds (E009); desfase de ~800 ms de tiempos de palabra; luego paso 3 (JBL).
