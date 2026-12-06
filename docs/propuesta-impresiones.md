# Propuesta: las impresiones por cobrar en el celular

Escrita el 2026-11-28 para la 0.5. **Aprobada por el dueño el 2026-11-28; hecha en la 0.5.8.** Retoma «Las impresiones» de
[propuesta-interfaz.md](propuesta-interfaz.md#las-impresiones) (escrita antes de la 0.5) y la acomoda a la venta en una sola
pantalla. Necesita al POS: el encargo está en `~/Documents/TPV/encargo-pos-impresiones-celular.md` (fuera del repo).

## Para qué

El cliente llega con las hojas que imprimió (en la caja 2 o en Control Print). Hoy el celular no las puede cobrar: la caja
las agrega con F2. Con esto, se eligen en el celular como en F2 y viajan en su ticket al cobrar o al mandarlo a una caja.

## Dónde se abre

- **↖ «Impresiones»** del botón rápido en la venta (hoy apagado con «llegan en una entrega posterior»). Encendido dice
  cuántas hay por cobrar: «Impresiones · 5».
- **Apagado, con su razón:** sin alta; sin red («Sin conexión: se agregan en la caja con F2»); con un POS que todavía no
  las da al celular; sin ninguna por cobrar («No hay impresiones por cobrar»).

## La hoja «Impresiones por cobrar»

```
┌──────────────────────────────────────────┐
│ ×  Impresiones por cobrar                │
│    De todas las PC · lo nuevo arriba     │
│ (Todas) (CAJA2) (PRINCIPAL)              │  fichas por PC (solo con más de una)
│                                          │
│ Hoy 14:50 · lote de 2 · $14  [Elegir 2]  │
│ ┌────────────┐ ┌────────────┐            │
│ │ ▬▬▬▬▬   ✓  │ │ ▒▒▒ ●      │            │  la miniatura de la primera hoja
│ │ ▬▬▬▬▬▬▬    │ │ ▬▬▬▬▬      │            │  (en gris si es blanco y negro)
│ └────────────┘ └────────────┘            │
│ tarea.pdf      #2481 portada             │  los de Control Print, con su número
│ 3 págs · B/N   1 pág · Color             │
│ CAJA2 · $6     PRINCIPAL · $8            │
│                                          │
│ Hoy 14:31                                │
│ ┌────────────┐                           │
│ │ ░░ Revisar │  La impresora contó menos │  apagada, con su razón:
│ │ hojas      │  hojas: se resuelve en la │  no se elige en el celular
│ └────────────┘  PRINCIPAL                │
├──────────────────────────────────────────┤
│ [ Agregar 2 al ticket · $14.00        ]  │
└──────────────────────────────────────────┘
```

- **Las mismas que F2:** las del módulo de la sucursal y la cola de Control Print, mezcladas, lo nuevo arriba, en **lotes**
  (2 minutos o menos entre una y otra), con «Elegir los 2» en cada lote. Dos tarjetas por renglón: la miniatura se ve en la
  pantalla del Pixel sin tener que abrirla.
- **Se toca la que coincide** con las hojas que trae el cliente; se marca con ✓. Abajo, «Agregar 2 al ticket · $14.00».
- **No se elige** lo que F2 tampoco deja (Revisar hojas, atasco o cancelación): sale apagado con la razón del POS.
- **Nada de costos**, ni «No vendida», ni «Cobrar lo que salió»: eso se hace en la caja.
- **Las miniaturas se piden al verse** y se guardan mientras la app esté abierta (son PNG chicos).
- **Se pregunta al abrir y con «Volver a buscar»**, nunca sola.

## En el ticket

- Un renglón **«Impresiones · 2 trabajos · $14.00»**, con las miniaturas chicas, arriba de los productos.
- **Tocarlo** abre la hoja con esas ya elegidas: se quita una tocándola otra vez.
- **Deslizarlo a la izquierda** las quita todas, con «Deshacer», como un producto.
- El total del ticket las suma. En efectivo se cobra exacto, con ellas (desde el 2026-12-05 el POS ya no redondea al peso).
- **Cobrar y «Mandar a una caja»** las llevan. Si al cobrar alguna ya se cobró en otra caja (o cambió su precio en Control
  Print), el cobro lo dice con el mensaje del POS, la quita del ticket (o pone el precio de ahora) y se vuelve a cobrar.
- **Sin red, el QR no las lleva:** «Las impresiones no van en el QR: agrégalas en la caja con F2».
- **«Empezar otro ticket»** también las quita.

## Lo que decidió el dueño (2026-11-28)

1. **Apartar la impresión que está en un ticket del celular: «sí, pero solo simbólicamente».** F2 la enseña en gris con
   «📱 En el ticket de Celular de …» y se elige igual. Si dos tickets llevan la misma, el segundo cobro no pasa (409) y la app
   la quita del ticket y lo dice. Lo hizo el POS (paso 13); la marca se pone al cotizar con el Id del ticket.
2. **Dos tarjetas por renglón.**
3. **Fichas por PC arriba solo con impresiones de más de una.**

Además, del encargo: el cobro doble se cerró en el POS, y «No vendida» y «Cobrar lo que salió» se quedan en la caja.

## Lo que salió distinto al hacerlo

- **El 409 llega también al cotizar** (no solo al cobrar): la hoja de cobro quita la impresión, vuelve a cotizar y lo dice.
- **La que detuvo la impresora sí se cobra en el celular**, completa (el POS lo decidió así en el paso 13): sale con su aviso.
- **El servicio manda `tipo` y `estado` como número** (0, 1…): la app lee las dos formas (el POS ya corrigió su documento).
- **El número del botón** («Impresiones · 4», con `…/cuantas`) se pide al abrir el botón rápido, no cada tanto; abrirlo otra
  vez en menos de 5 s no vuelve a preguntar, y la lista recién leída también lo pone al día.
- **Sin el aviso de después con `…/estado`:** con el cobro doble cerrado en el POS, una impresión ya no se cobra dos veces;
  si otro ticket se la llevó antes, el 409 al cotizar o al cobrar la quita del ticket y lo dice. La prueba contra el servicio
  lee `…/estado` para comprobar el folio.
