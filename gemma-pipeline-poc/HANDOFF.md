# HANDOFF — Tarea actual para Claude Code

> Este archivo es **solo el canal de instrucciones chat → Code**. No reemplaza `PROGRESS.md` ni `README.md` (esos siguen siendo la documentación del proyecto).
> Cada tarea nueva **reemplaza** el contenido de este archivo. Al terminar, Code documenta el resultado en `PROGRESS.md`/`README.md`, no aquí.

---

## Tarea: Calibración de hablar encima de Eric (siguiente sesión, después del 11-dic-2026)

Estado: paso 2 (traducción conforme se habla) estable — etiqueta `asr-nube-paso2-estable-2026-12-11`, último commit `0b303d5`, relay Fly v22, APK instalado sha256 `81629e35…`. `chunk_dump` activo en el teléfono (wav por fragmento).

Ronda en vivo 9 (Abraham maneja la app, Claude captura logcat a `tools/logs/live9.log` y analiza):
- ~15 frases dichas **mientras Eric habla**: largas (5–6), cortas tipo "sí / ok / espérame / no, eso no" (4–5), en voz baja (2–3); más 3 sin Eric para comparar.
- Si una no sale, Abraham dice "esa no salió" en la siguiente frase.
- Analizar: similitud de voz con y sin Eric, umbral que deja pasar su voz y tira el eco, por qué la nube a veces devuelve 0 palabras, si el eco de Eric llega como palabras. Propuesta pendiente: umbral ~0.33 sólo con Eric sonando y ≥2 palabras de la nube.

## Pendiente para enero 2027: mover el relay de Chicago (ord) a Ashburn (iad)

Fly.io cierra la región Chicago (ORD) en 2027 (aviso por correo del 10-dic-2026). La única app afectada es `traductor-t2c`; si no hacemos nada, Fly la mueve sola a IAD entre el 1-feb y fines de marzo de 2027. No usamos Managed Postgres, así que podemos moverla nosotros antes del **1-feb-2027**. Guía: fly.io/region-consolidation.

Plan (en enero, fuera de una ronda en vivo):
1. Medir latencia actual en `ord`: la prueba rápida de `/speak` (curl) unas 10 veces y anotar tiempos.
2. Agregar una máquina en `iad` (`fly scale count 1 --region iad -a traductor-t2c` o `fly machine clone … --region iad`), comprobar el health check y repetir la misma medición.
3. Si va bien: apagar/destruir la máquina de `ord` y cambiar `primary_region = "iad"` en `backend/fly.toml`; hacer un deploy para confirmar que sale en `iad`.
4. Ronda corta en vivo para confirmar que Eric sigue sonando igual. Documentar en `PROGRESS.md` la latencia antes/después.

Esperado: +20–30 ms por ida y vuelta (estimado, sin medir), poco frente a Haiku + voz. Los secretos de Fly son de la app, no de la región, así que se mudan solos. Mientras ORD siga abierto se puede regresar.

Parte 2 (misma sesión de enero): **plan B de proveedor, probado de verdad**. Preocupación de Abraham: que un proveedor cierre o cambie las reglas de un momento a otro.
- Escribir en `backend/README.md` una guía corta "Levantar el relay en otro proveedor": el contenedor (`backend/Dockerfile`) es estándar y no usa nada propio de Fly; lo propio de Fly son los secretos (lista de nombres de variables, nunca los valores) y `fly.toml`. Incluir cómo apuntar la app al nuevo servidor: cambiar la URL en `server.json` del teléfono (`/sdcard/Download/translator/server.json`, vía adb), sin recompilar el APK.
- Probarla una vez en un segundo proveedor (p. ej. Google Cloud Run o Render, con plan gratis): levantar el contenedor, pasar el `/speak` de prueba y una ronda corta en vivo apuntando la app ahí; después apagarlo. Pedir confirmación a Abraham antes de crear la cuenta/proyecto; él carga los secretos.
- Anotar en la guía también los planes B ya existentes para los servicios de los que dependemos más (AssemblyAI → Moonshine/Soniox, ElevenLabs → Kokoro local, Haiku → otro modelo de Claude) y qué tan probado está cada uno.

## Tarea anterior: Cierre de sesión (Oct 1, 2026) — solo documentación

No tocar código. Solo actualizar documentación y hacer commit + push.

### PROGRESS.md
Agregar o actualizar una sección **"Estado actual / Próximos pasos"** con:

- **Estado:** capas anti-eco implementadas en `2db432c`, **sin prueba en dispositivo todavía**. Sesión en pausa.
- **Siguiente (prueba en dispositivo, ModMic + full-duplex ON + JBL cerca):**
  1. Ronda 1: capas 1 y 2 ON, RMS 500 → ¿se corta el loop? anotar los 3 contadores.
  2. Ronda 2: solo capa 1.
  3. Ronda 3: solo capa 2.
  4. Calibrar el slider RMS con el RMS por chunk del log (no con picos).
  5. Falsos positivos: frases normales y con slang; revisar que no se descarten traducciones legítimas y medir si cambia la latencia del primer audio.
- **Después de la prueba:** arreglar las 8 fallas de tests que ya existían (`TtsConfigTest`, `TtsRouterTest`, `FrameReassemblerTest`, `SileroVadProcessorTest`).
- **Pendientes que siguen abiertos:** conflicto host/device entre el mic y el hub USB; slang mexicano; lentitud de Kokoro en oraciones largas.
- **LiteRT-LM:** seguimos en 0.12.0. No actualizar a 0.17.x. Esperar a 0.18 estable (PR #3749: audio encoder en GPU durante streaming, hoy solo en nightly).

### README.md
Solo si algo de lo anterior falta en la sección de estado; no duplicar.

### Commit
Mensaje: `docs: session close Oct 1 — anti-echo pending device test`. Incluir este HANDOFF.md. Reportar el hash.
