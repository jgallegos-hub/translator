# Investigación: audio de entrada (micrófono) — 29-nov-2026

Mejora de hardware. **Estado: investigación, sin compra ni cambios en la app.**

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
