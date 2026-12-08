# Investigación: audio de entrada (micrófono) — 29-nov-2026

Mejora de hardware. **Estado (1-dic): LE Audio descartado con este teléfono (ver al final); siguiente: opción A.**

## Problema

- ModMic USB 2 con cable al USB-C del teléfono. En la sesión de campo 20261128_163947 el mic se desconectó ~25 veces (16:50–17:52) por movimiento. A diario terminaría dañando el puerto.
- Los registros muestran eco (bocina JBL) y ruido ambiental. 57 bloqueos del filtro de voz quedaron cerca del umbral (sim ≥ 0.30) en las sesiones del 28-nov.
- Abraham compró una diadema **Shure SM31FH** y por ahora montó la cápsula ModMic en ella.

## Comparación técnica de los micrófonos

| | ModMic USB 2 (actual) | Shure SM31FH |
|---|---|---|
| Tipo | Condensador, USB integrado 48 kHz/16 bit | Condensador analógico, conector TA4F, pide +5 V (10 V máx.) |
| Patrón | Cardioide | Cardioide |
| Respuesta | No publicada | 45 Hz – 20 kHz |
| Señal/ruido | 67–70 dB | 66 dB |
| Volumen máx. | 110 dB | 145 dB |

Fuentes: https://antlionaudio.com/products/modmic-usb-2 y la hoja de especificaciones de la SM31FH (https://www.shure.com/en-US/docs/guide/SM31FH).

- En calidad de voz son de la misma categoría. El eco y el ruido vienen del ambiente y de la bocina, no de la cápsula. Lo que más pesa es la distancia a la boca (1–2 cm).
- Medido en las grabaciones de campo: el pico mediano llega a ~90% de la escala (29.4–29.6k de 32.7k) y sólo 1 fragmento saturó. Queda poco margen; la SM31FH tiene más.
- Un ecualizador no separa la voz del ruido. Sí sirven un filtro de graves (~100 Hz) y, para el eco, un cancelador con la referencia de lo que suena por la bocina.

## Opción A — inalámbrico con receptor USB-C, usando la diadema actual

Cadena: diadema → adaptador TA4F a 3.5 mm → transmisor → receptor USB-C rígido en el teléfono. El receptor aparece como un mic USB normal, igual que hoy el ModMic.

| Sistema | Entrada 3.5 mm | Latencia publicada | Batería | Precio |
|---|---|---|---|---|
| Hollyland Lark Max 2 | Con adaptador USB-C (no viene en el manual) | <15–25 ms | ~11 h (36 h con estuche) | $279 |
| Sennheiser Profile Wireless | Sí, con seguro | <8 ms | ~7 h | $199 en oferta |
| RODE Wireless GO 3 | Sí, con seguro, 3.3 V | "casi cero" | 7 h | $199 |
| DJI Mic 2 | Sí, sin seguro | no publicada | 6 h | — |

- **Riesgo principal:** la SM31FH pide 5 V. RODE da 3.3 V y los demás no publican su voltaje. Un adaptador TA4→3.5 mm de ~$45 advierte que la mayoría de los mics Shure piden 5 V y no incluye la SM31FH entre los compatibles (https://thepodcastingstore.com/product/shure-ta4-to-3-5mm-trs-adapter/).
- **Lark Max 2:** la cancelación de ruido con IA se puede apagar (5–25 dB) y trae filtro de graves "Low Cut". Su mic integrado es omnidireccional, pero con la diadema conectada no se usa. Su Bluetooth es para la app y los audífonos de monitoreo; no manda el mic al teléfono.
- **Shure GLX-D+:** la diadema le queda nativa, pero el receptor va conectado a la corriente de pared. No sirve para moverse.
- **Mientras tanto:** un adaptador USB-C corto en ángulo recto y un clip para el cable. Evitar los adaptadores magnéticos, que muchos no pasan datos.

## Opción B — LE Audio: mic de audífonos, sin nada conectado al teléfono

**El teléfono sí lo soporta** (revisado por adb el 29-nov, Android 17):
- `bluetooth.profile.bap.unicast.client.enabled=true`
- códec `lc3` procesado en el chip (`bluetooth.ums_offload.cap=lc3-lhdcv5`)
- Auracast activo (`bap.broadcast.source`)
- control de volumen y llamadas por LE Audio

LE Audio viene apagado por defecto y se activa por cada audífono. El teléfono trae una lista interna de audífonos compatibles; hay una opción de desarrollador para saltarla.

**Ventajas:**
- Nada conectado al teléfono.
- Es estándar.
- Mic y audio en el oído al mismo tiempo, sin caer a modo llamada. Eso hace posible un traductor de ida y vuelta: inglés→español en el oído.
- Para el producto: el usuario no necesita comprar hardware extra.

**Riesgos:**
- El mic queda a 10–15 cm de la boca y viene muy procesado; en ruido rendirá menos que la diadema.
- Nadie ha publicado que el mic por LE Audio funcione en un 15T Pro desde una app propia.
- Falta comprobar que la JBL siga sonando al mismo tiempo.

**Lo que no sirve:**
- Bluetooth clásico de llamadas: Android apaga la salida a la JBL mientras el mic está activo, y es mono a 8–16 kHz.
- Mics que se conectan directo al teléfono (DJI Mic Mini, Shure MoveMic, RODE Micro): sólo funcionan en la app del fabricante o en modo llamada.

**Para que la JBL siga sonando (dato de Abraham, 29-nov, por verificar):** lo que él leyó indica que sí se puede tener la JBL por Bluetooth normal y el mic de los audífonos por LE Audio al mismo tiempo. La recomendación era **desactivar la función de llamadas**, para que nada caiga al modo llamada que corta la bocina.

**Audífonos** (https://developer.android.com/develop/connectivity/bluetooth/ble-audio/audio-recording explica cómo grabar con `TYPE_BLE_HEADSET` a 32 kHz):

| Modelo | Notas | Precio |
|---|---|---|
| **Pixel Buds Pro 2** | LE Audio; Google menciona a Xiaomi entre sus socios de LE Audio. El mic en HyperOS falta comprobarlo. Hay tienda Google en Oakbrook (devolución en persona). | **$169 en oferta** (precio normal ~$229) |
| Redmi Buds 6 Pro | Misma marca; LC3 y llamadas HD 32K documentadas. En modo LE Audio necesita los dos audífonos y desactiva la conexión a dos dispositivos. Casi no hay en EE.UU. | $50–100 |
| Xiaomi Buds 5 Pro | La mejor documentación del mic por LE Audio; sólo importado | ~$180 |
| Sony LinkBuds Open | Oído abierto; LE Audio en beta | — |
| Nothing Ear (3) / Galaxy Buds3 | No tienen LE Audio / problemas fuera de Samsung | — |

**Decisión de Abraham (29-nov):** probar con los Pixel Buds Pro 2. La app todavía no se cambia.

**Prueba en casa, cuando los tenga (~20 min):**
1. Activar LE Audio y desactivar la función de llamadas.
2. Confirmar en el registro que la app graba de los audífonos (tipo de dispositivo y 16/32 kHz).
3. Comprobar que la JBL siga sonando al mismo tiempo.
4. Una ronda de frases contra la diadema: latencia, reconocimiento y similitud con su voz.
5. Escuchar audio en el oído mientras habla.

**Cambios que necesitará la app** (pendientes de su aprobación):
- selector de entrada (diadema USB / audífonos LE Audio);
- registrar el dispositivo y la calidad real de grabación;
- un evento si la salida a la JBL se interrumpe.

Al cambiar de mic hay que volver a grabar su voz (E009).

## Primera prueba con los Pixel Buds Pro 2 — 29-nov (noche)

**Cómo se activó LE Audio en HyperOS** (Xiaomi 15T Pro, Android 17):
1. Recién vinculados por la app de Pixel Buds quedan por Bluetooth normal (música + llamadas). El permiso de LE Audio del dispositivo queda en `FORBIDDEN`: la lista interna de HyperOS (`fp_leaudio_support*`) sólo trae modelos Xiaomi, y el código de los Pixel Buds (`02fc97`) no está.
2. Opciones de desarrollador:
   - *BT LE audio mode*: **Unicast and broadcast** (como venía);
   - **Bypass BT LE Audio Allowlist: activado**;
   - *Disable BT LE audio hardware*: apagado.
3. **Reiniciar el teléfono.** Sin reiniciar, el Bypass no se aplica.
4. Bluetooth → Pixel Buds → ⓘ: aparece el interruptor **LE Audio** ("Experimental. Improves audio quality"). Al activarlo, el teléfono suelta la conexión normal de los audífonos y los conecta por LE Audio.

**Lo que se confirmó por adb:**
- Los audífonos quedan como `ble_headset`, con salida y entrada (`AUDIO_DEVICE_IN_BLE_HEADSET`).
- Mic: LC3 **mono** a 8–48 kHz, en el audífono izquierdo. Acepta los usos "llamada" y **"Live"**, es decir, grabar sin modo llamada.
- Salida: LC3 estéreo a 48 kHz.
- **En reposo, la JBL (Bluetooth normal) y los audífonos (LE Audio) conviven**: los dos quedan conectados y activos a la vez, y la música sonó en la JBL.

**Prueba de grabación (Grabadora de Xiaomi, ~15 s):**
- ✅ La Grabadora sí grabó del mic de los audífonos.
- ❌ **LE Audio se cayó 3 veces en ~20 s**: se desconectaba y reconectaba cada ~8 s. Abraham oyó el aviso de reconexión dos veces en el audífono derecho.
- ❌ Cada vez que LE Audio reconectaba, Android dejaba la JBL **sin salida activa**. Al final quedó conectada pero sin audio.
- Durante la prueba no sonaba música: YouTube se pausó al cambiar de app. Las caídas no se debieron a transmitir a las dos bocinas a la vez.

**Sospechosos de las caídas, por aislar:**
1. Tener la JBL conectada al mismo tiempo, aunque esté en silencio.
2. La Grabadora pide **estéreo a 48 kHz** y el mic sólo da mono; la diferencia podría forzar a renegociar la conexión. Nuestra app pediría mono a 16 kHz, así que la Grabadora no es una prueba fiel.
3. El soporte "Experimental" de HyperOS con audífonos fuera de su lista.

**Siguientes pruebas:**
1. Grabadora **con la JBL desconectada**: si ya no se cae, el problema es la convivencia.
2. **Nuestra app en mono 16 kHz** (requiere el cambio en la app, pendiente de la aprobación de Abraham):
   - selector de entrada con `TYPE_BLE_HEADSET`;
   - registrar el dispositivo y la calidad real;
   - un evento cuando se cae LE Audio o la JBL deja de estar activa.
3. Si con la app aguanta: frases contra la diadema (latencia, reconocimiento, similitud de voz) y escuchar audio en el oído mientras habla.

**Para regresar como estaba:** apagar el interruptor LE Audio en los detalles de los audífonos. El Bypass puede quedarse activo.

## Pruebas de aislamiento y con la app — 1-dic-2026

| Prueba | Resultado |
|---|---|
| Grabadora **sin la JBL** | Igual: LE Audio se cae cada ~7.5 s. **La JBL no es la causa.** |
| Grabadora **con la app de Pixel Buds detenida** | No se pudo aislar: los servicios de Google la vuelven a abrir a los 3 s. Mismo patrón de caídas. |
| **Llamada al buzón** (modo conversación) | ✅ **Estable**, LC3 mono a 32 kHz, 42 s sin caídas. |
| Ajustes de la app de Pixel Buds | Nada explica la falla. Multipoint apagado; *Live translate* requiere la app Translate, que no está instalada; *Audio switch* encendido. |

**Diagnóstico del modo "Live" (log del Bluetooth):**
- El canal del mic se queda en `ENABLING` y nunca llega a `STREAMING`.
- El sistema de audio del teléfono (`AudioALSACaptureDataClientDsp`) registra `BLE device read fail, re-open!`, más de 1,000 veces en 20 s.
- Luego los audífonos dejan de responder (`reason 0x08`, tiempo agotado) y reconectan.
- En modo conversación sí transmiten.

Con este teléfono, los audífonos sólo entregan el mic en modo conversación.

**Prueba con la app en modo conversación** (rama `experimento/le-audio-2026-12-01`):

| | Resultado |
|---|---|
| Lo que hace el código | Si la entrada es `BLE_HEADSET`: `MODE_IN_COMMUNICATION` + `setCommunicationDevice` + preset `VoiceCommunication`, y la voz fijada a la JBL con `setPreferredDevice`. Requiere el permiso `MODIFY_AUDIO_SETTINGS`; sin él, Android ignora el `setMode` (primer intento: `NORMAL->NORMAL`). |
| Sesión 20261201_164329 | El modo sí se activó y no hubo caídas. |
| ❌ Mic | Entregó **silencio total** (pico 0) y a cuentagotas: ~4 s de audio en 31 s. |
| ❌ Voz | A los 2 s, **Android movió la voz a los audífonos**: en modo conversación fija los audífonos como salida preferida (`setPreferredDevicesForStrategyInt` estrategias 1 y 7), por encima del `setPreferredDevice` de la app. |

**Decisión (Abraham, 1-dic):**
- LE Audio **no sirve con este teléfono** para "mic en los audífonos + voz por la JBL".
- La app regresó al respaldo, la etiqueta `pre-le-audio-2026-12-01`. Se reinstaló la copia exacta de la app con el mismo SHA-256.
- El código queda sólo como referencia en la rama `experimento/le-audio-2026-12-01`.
- Siguiente: la **opción A** (mic inalámbrico con receptor USB-C), que el teléfono ve como mic USB normal.
- Pendiente de Abraham: devolver los Pixel Buds dentro del plazo.

**Para dejar el teléfono como estaba:** apagar el interruptor LE Audio en los detalles de los audífonos. El Bypass de Opciones de desarrollador puede quedarse activo o apagarse; no afecta otros dispositivos.

## Decisión de Abraham y nueva investigación — 1-dic-2026

- La versión actual (ModMic cardioide con cable USB) es estable y está probada en campo. Pero **el conector USB del mic ya se dañó** (sigue funcionando), así que el audio tiene que llegar **inalámbrico**.
- **No devuelve los Pixel Buds Pro 2**: buen audio y cancelación de ruido, y abren la puerta a interactuar con agentes por voz.
- Dos caminos a investigar a fondo.

### Camino A: mic inalámbrico con receptor USB-C

| Candidato | Patrón | Latencia | Notas | Precio |
|---|---|---|---|---|
| **Antlion ModMic Wireless** | **Omni o cardioide, conmutable** | ~34 ms | 12 h de batería, se usa mientras carga. Dongle **USB-A** (necesita OTG A→C). Sin soporte oficial en Android ni reportes en teléfonos | $149.95 |
| Sennheiser Profile Wireless | Omni; entrada 3.5 mm con bloqueo, **3.3 V** | <8 ms | USB Audio Class 2.0. Se conecta al teléfono con cable (sin palanca). 7 h + estuche | — |
| RODE Wireless GO (Gen 3) | Omni; entrada 3.5 mm con bloqueo (voltaje no publicado) | — | Cable USB-C a USB-C. 7 h | $199 |
| Hollyland Lark Max 2 | Omni; adaptador 3.5 mm a ~3 V | 20–25 ms | Receptor rígido de 5.9 g que también carga el teléfono (podría presentarse como salida). 11 h | $279 |
| Samson XPD2 Headset | Diadema omni pegada a la boca | — | 32 kHz, 20 h. Dongle USB-A. Quejas de cortes con mucho Wi-Fi | $69.99 |

Fuentes en el informe de la investigación (fichas de Antlion, Sennheiser, RODE, Hollyland, Samson y Shure).

- **SM31FH con transmisor:** pide 5 V (máximo 10 V) y funciona con menos voltaje, perdiendo algo de nivel. Pero los adaptadores comerciales TA4F→3.5 mm están cableados para Sennheiser EW: habría que hacer un cable a medida y medirlo.
- **Lavalier cardioide Sennheiser ME 4:** pide 10 V. Con los 3.3 V del Profile probablemente suene bajo.
- **Riesgo general:** algunos receptores USB se quedan con la salida de audio y apagan la bocina Bluetooth. Hay que comprobarlo con cada uno.
- **Contra el esfuerzo mecánico:** mejor un receptor con cable corto (RODE, Profile) que uno rígido. Para un dongle USB-A, usar un OTG flexible y sujetarlo.

### Camino B: audífonos LE Audio (Pixel Buds Pro 2)

- **La limitación es de Android en general, no sólo de HyperOS:**
  - El `ActiveDeviceManager` de AOSP hace **excluyentes** LE Audio y A2DP mientras el modo dual esté apagado, y el modo dual sólo contempla el mismo dispositivo.
  - En `MODE_IN_COMMUNICATION`, el motor de audio manda MEDIA a la estrategia de llamada, que sigue al dispositivo de comunicación y quita A2DP. Por eso la voz se fue a los audífonos.
  - Cambiar de teléfono probablemente no lo resuelve.
- **No hay reportes públicos** de apps que graben el mic LE Audio fuera de llamada, en ningún teléfono. Los Xiaomi Buds graban con su propia app, no a través de Android.
- **El mic en silencio** probablemente fue la ruta MMAP de AAudio. Hay casos documentados en Xiaomi; `AudioRecord` o Oboe sin MMAP podrían dar audio real.
- **Auracast a la JBL:** poco viable. La Go 4 lo usa como modo fiesta entre bocinas JBL, y Android no lo combina con el modo conversación.
- **Alternativas:**
  - Dongle **Creative BT-W6** (LE Audio, mic USB; sin confirmar en Android).
  - Un **segundo dispositivo** conectado a la JBL que reproduzca la voz recibida por red.

### Experimentos baratos pendientes (camino B, rama `experimento/le-audio-2026-12-01`)

1. Modo conversación grabando con `AudioRecord` (sin MMAP): ¿llega audio real?
2. `MODE_NORMAL` + `setCommunicationDevice(BLE)` + `AudioRecord` `VOICE_COMMUNICATION`: ¿llega audio **y** la voz se queda en la JBL?
3. `MODE_NORMAL` + `AudioRecord` `MIC` + `setPreferredDevice(BLE)` (lo que indica la guía oficial): confirmar que el modo "Live" está roto en este teléfono.

### Plan para el 2-dic (camino B, aprobado por Abraham)

**Por qué vale la pena (Abraham):**
- Resuelve de raíz el cable y el conector.
- Suma la cancelación de ruido de los audífonos.
- Los Pixel Buds detectan la voz también por la vibración al hablar y con varios mics. Eso podría filtrar mejor la voz del usuario y ayudar al filtro de voz.

**Experimentos**, en la rama `experimento/le-audio-2026-12-01`. Antes de empezar se revisa el respaldo; si algo falla, se reinstala la app respaldada.

| # | Cómo graba la app | Pregunta | Mide |
|---|---|---|---|
| 1 | Modo conversación + `AudioRecord` (sin MMAP) | ¿Llega audio real (pico > 0)? | Pico/RMS por fragmento, kHz real, caídas |
| 2 | `MODE_NORMAL` + `setCommunicationDevice(BLE)` + `AudioRecord` `VOICE_COMMUNICATION` | ¿Llega audio **y** la voz se queda en la JBL? | Lo mismo + `voice_route` + A2DP activo en `dumpsys` |
| 3 | `MODE_NORMAL` + `AudioRecord` `MIC` + `setPreferredDevice(BLE)` | ¿El modo "Live" está roto en este teléfono? | Estado del stream LE (`ENABLING`/`STREAMING`) |

**Cómo se prepara:**
- Un selector del modo (1/2/3) en la app experimental, para no recompilar entre pruebas.
- Cada sesión registra en `events.tsv` el modo, el dispositivo, los kHz y la ruta de la voz.

**Si 1 o 2 dan audio real:** ronda de frases contra la diadema (latencia, reconocimiento, similitud con su voz registrada) y una evaluación de cuánto ayuda la cancelación de ruido. Hay que volver a registrar su voz con el mic de los audífonos.
- **Si sólo funciona el 1** (voz en los audífonos): evaluar la opción del segundo dispositivo para la JBL.
- **Si ninguno funciona:** camino B descartado con datos; seguir con el ModMic Wireless (camino A).

### Resultados 3/4-dic (camino B funciona con la bocina del teléfono)

Rama `experimento/le-audio-2026-12-01` (commits f0a2437, 5b37af6, d5cf792). Sesiones `20261204_003704` y `20261204_011409`.

**Modo 2 funciona:** `MODE_NORMAL` + `setCommunicationDevice(BLE)` + `AudioRecord` Java `VOICE_COMMUNICATION` 16 kHz + `setPreferredDevice(BLE)`.
- Audio real a 16.0 kHz sin caídas (Oboe/AAudio daba ceros; con `AudioRecord` no).
- El filtro de voz lo reconoce sin volver a registrar su voz (sim 0.42–0.79).
- Hablar encima de la traducción funciona; sin eco.

**La JBL es imposible con el mic LE activo:**
- AOSP bloquea A2DP mientras LE Audio transmite (`btif_a2dp_source StartStream: unable to start stream: LEA is active`).
- Además, con la JBL conectada al teléfono el mic de los audífonos cae a 1.1 kHz con pico 0 (silencio). Hay que desconectar la JBL del Bluetooth del teléfono.

**Salida en la bocina del teléfono (5b37af6):**
- Con los audífonos como mic, la voz se fija a `TYPE_BUILTIN_SPEAKER` sin importar la salida elegida (antes caía a veces al auricular de llamadas).
- Android movía la voz a los audífonos ~1.6 s después de cada inicio; ahora la app la regresa (`voice_route re-pin`). Una vez al inicio de cada sesión.
- Volumen multimedia 30/30: "se escucha muy bien".
- Al bloquear y desbloquear la pantalla, por un instante la voz suena en los audífonos y el mic se atrasa ~0.5 s (13 kHz y luego 19 kHz; no se pierde audio). Pasa por debajo de la app (no hay `voice_route`); cosmético.
- **Zumbido con pantalla bloqueada:** el tono continuo de 20 Hz (E013) se oía en la bocina del teléfono. Con la bocina del teléfono ahora se escribe ruido suave del mismo pico. Abraham no oyó zumbido; MIUI no silenció la app en 3 min bloqueada (mic a 16 kHz, frases traducidas y escuchadas).

**Prueba de ruido simulado** (JBL conectada a la PC como fuente de ruido, 4 fases):
- **Ninguna voz ajena se coló:** podcast en español e inglés, hasta al 100 %, ~80 s de silencio en cada uno: 0 frases traducidas que no fueran de Abraham. En toda la sesión, 5 bloqueos + 3 debajo del umbral, todos fragmentos de 1.5–2.7 s. Los audífonos filtran casi todo antes del filtro de voz.
- **Sin eco** de la propia voz de la app.
- **Limitación:** con ruido alto la voz de Abraham también llega degradada ("yo dije faceum", "río ambiente", "subir instinto… lemas"); tuvo que casi gritar. Al bajar el ruido mejoró de inmediato. Con ruido moderado, bien.
- La traducción **sí se oye** en la bocina del teléfono con el ruido alto (Abraham, 4-dic).

**Plan gradual (Abraham, 4-dic):**
1. **Modo 4** (d5cf792): `VOICE_RECOGNITION` en lugar de `VOICE_COMMUNICATION`, para no sumar la supresión de ruido de Android a la de los audífonos. La sesión registra qué efectos aplica Android (`fx=[NS=… AEC=… AGC=…]`). Comparar con el modo 2 con el mismo ruido alto.
2. **Filtro por software** (filtro de voz CAM++ y demás procesamiento propio) en pruebas con los audífonos: si los audífonos ya hacen el trabajo, quitar procesamiento doble puede dar claridad y menos latencia.
3. Evaluar ajustes en el reconocedor (Moonshine) o darle más contexto a Haiku para inferir y componer frases dañadas.

Reserva: ModMic Wireless (camino A) si el ruido fuerte del trabajo es constante.

### Rondas comparativas 4-dic (modo 2 vs modo 4 vs ModMic)

Mismas 6 frases leídas a volumen normal ("Ahorita voy, déjame terminar esto", "¿Dónde dejaste las cajas del pedido de hoy?", "Sí, ya lo revisé y está bien", "Necesito que me ayudes a mover la mesa", "Ok, gracias", "Mañana llego como a las siete y media"). Ruido = podcast en español al 100 % en la JBL conectada a la PC, a 1–2 m.

| Ronda | Mic / modo | Ruido | Resultado |
|---|---|---|---|
| A | Audífonos, modo 2 (`NS=on AEC=on`) | No | 3 exactas, 1 a medias, 2 bloqueadas (sim 0.37–0.57) |
| B | Audífonos, modo 4 `VOICE_RECOGNITION` (`NS=off AEC=off`) | No | 3 exactas, 1 bien, 1 cambia el sentido, 1 perdida; sim más alta en frases largas (0.68/0.71); satura (0.1–0.24 % de muestras al tope, +4–5 dB); el eco de la bocina llega al mic y el filtro de voz lo bloquea |
| B2 | Audífonos, modo 4 | 100 % | 1 de 6; fragmentos de 12 s (el ruido no deja oír silencio) |
| A2 | Audífonos, modo 2 | 100 % | 1 exacta, 1 inventada, **1 con contenido del podcast colado**, 2 bloqueadas |
| M | ModMic con cable (referencia) | 100 % | 0 limpias, 2 mezcladas con el podcast, 9 bloqueadas; **el conector se desconectó solo** a mitad |

Conclusiones:
- **Modo 4 descartado:** la supresión de ruido de Android no sobra; sin ella el ruido llega y el eco también. Se queda el modo 2.
- **Con ruido al 100 % y voz normal falla cualquier micrófono** (el ModMic igual o peor): el detector de voz no oye silencio y junta la frase con la otra voz en bloques de 7–12 s; el filtro de voz los bloquea o pasan mezclados.
- **No fue regresión:** misma configuración (perfil de voz 5 muestras/27.7 s, AEC3 380 ms, modo 2) y misma calidad de audio (~55 dB voz/fondo en fragmentos que pasan, igual que la prueba buena). En la prueba buena el ruido al 100 % se cortaba **mientras Abraham estaba callado** (80–90 s sin fragmentos), pero al hablar encima "prácticamente gritó"; hoy leyó a volumen normal.
- **Nuevo riesgo:** al hablar, los audífonos abren el paso y entra la otra voz mezclada (podcast colado en A2).
- Fuera de la app, en el camino USB la voz salió por los audífonos: sólo el camino LE fija la salida a la bocina.

### Plan acordado (Abraham, 4-dic)

1. **Ajustar el sistema para el mic de los audífonos:** voz lo más clara y limpia posible aprovechando todas las capas (audífonos, Android NS/AEC, AEC3, detector de voz y cortador, umbral de volumen, filtro de voz CAM++, Haiku). Ganar latencia si se puede. Candidatos: volver a registrar la voz con los audífonos (E009); ajustar AEC3 al retraso de la bocina del teléfono; revisar cortes largos con voz encima; ronda a ruido realista (tienda/bodega, sin voces claras).
2. **Después:** resolver la voz en la JBL (segundo dispositivo u otra vía).
