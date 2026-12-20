# Cambios

Qué trae cada versión de la app ([versiones](docs/plan.md#versiones)). La más nueva va arriba.

## Siguiente (sin número todavía)

- **La conexión con la caja principal va cifrada** (auditoría 2, A6-12; necesita el POS con la red cifrada).
  - El celular habla con la caja principal por la red cifrada (en su misma IP, puerto 5082) y solo acepta la llave de la
    caja principal que guardó al darse de alta. Otro equipo de la red no puede hacerse pasar por ella, aunque traiga un
    certificado con nombre y fechas buenos. Buscar versión nueva (GitHub) sigue igual.
  - **Dar de alta un celular ya solo va cifrado.** Antes del usuario y el PIN, la app enseña la huella de la caja
    principal (cinco grupos de cuatro letras y números). Se compara con la de Configuración › Cajas en la caja principal y
    se toca «Sí coincide»; hasta entonces el PIN no se puede escribir. Si no coincide, se vuelve a buscar. Si la caja
    principal todavía no habla cifrado, la app pide actualizarla primero.
  - **Un celular dado de alta antes cambia su llave solo,** la primera vez que encuentra la caja principal ya
    actualizada: en dos pasos, por la red cifrada. Si se corta en medio, en el siguiente latido ve cuál quedó y sigue. No
    hay que darlo de alta otra vez, salvo uno dado de alta antes de que la caja principal tuviera llave: Ajustes › La
    conexión lo dice.
  - Con una caja principal de antes, que no habla cifrado, sigue por HTTP solo si prueba quién es con la firma de la llave
    que se guardó. Una vez que habló cifrado con ella, ya no vuelve a HTTP.
  - Si la caja principal cambia su llave y la nueva viene firmada con la de antes, el celular la aprende solo. Sin esa
    firma no la acepta y no le manda nada.
  - Ajustes › La conexión dice si va cifrado y enseña la huella de la caja principal, para compararla en la visita.
  - Lo que manda el celular (cobrar, imprimir, poner una foto, mandar un conteo) ya no lleva el id de una persona: el
    celular no habla por nadie.
  - La primera conexión cifrada espera hasta 15 segundos el saludo, porque la caja principal tarda más en la primera. El
    registro anota cuánto tardaron la primera y la segunda.
- **Acuerdo de versiones con la caja principal** (ola 3, 3E «antes», #49; A5-05).
  - Cada petición manda `X-App-Protocolo` y `X-App-Version`. Ajustes › La conexión enseña la versión del POS.
  - Si la caja principal es anterior y no trae un protocolo compatible, la app muestra un aviso no bloqueante para
    actualizarla. Si el servicio contesta `426` (`actualiza-app`), pide actualizar la app.
- **Tickets y conteos grandes en lotes** (ola 3, 3E «antes», #49; A5-04).
  - Si un POS anterior rechaza un ticket de más de 200 renglones (`demasiados`), la app lo manda en partes de hasta 200 con
    Id determinista por lote.
  - Un conteo de más de 500 renglones se parte en lotes dejando juntas las presentaciones de un mismo producto y usando Ids
    deterministas, para que un reintento no duplique listas.
- **Pausa sin repetir el código a la vista** (ola 3, 3E «antes», #49; A5-O02).
  - Al pausar el escáner, el analizador conserva lo que ya leyó (`confirmador.pausar()`) para no volver a contar un código
    que sigue frente a la cámara al reanudar.
- **Solo efectivo en la tienda piloto** (ola 3, 3E «después», #50; A5-06).
  - Con `pilotoEleventa` desde `/api/estado`, «Cobrar» deja fijo efectivo y oculta tarjeta y transferencia («Solo efectivo
    en esta tienda.»).
- **Reintentos ante fallas pasajeras del Android Keystore** (ola 3, 3E «después», #50; A5-07).
  - Si el Keystore falla de forma temporal (`FallaPasajeraKeystore`), la app reintenta antes de rendirse y nunca regenera la
    llave ni borra el alta o los datos cifrados válidos del disco.
- **Hora y refresco de la copia de precios** (ola 3, 3E «después», #50; A5-09).
  - La pantalla principal y el verificador rápido muestran de cuándo es la copia y la refrescan al abrir o volver al frente.
- **Vigilancia de cambios de red** (ola 3, 3E «después», #50; A5-10).
  - La app observa cambios de red (`ConnectivityManager.NetworkCallback`), limpia conexiones obsoletas y despierta el latido
    enseguida. Para esto vuelve a pedir el permiso `ACCESS_NETWORK_STATE`, aceptado por `VerificarPermisos`.
- **Deltas parciales de existencias** (ola 3, 3E «después», #50; A5-11).
  - Cuando solo cambian existencias, se guardan aparte en `existencias.json` (se compacta con la copia base al pasar de 500
    entradas) sin reconstruir los índices del catálogo en memoria.
- **Pruebas de contrato y ajustes de conexión** (ola 3, 3E «después», #50; A5-12, A5-O05).
  - Se suman pruebas de contrato deterministas sin POS (`ContratoSinPosTest`) y más casos en `ContraElPosTest`.
  - La espera de saludo se ajusta a 5 s; el diagnóstico de red distingue si el celular cambió de Wi-Fi durante el latido o si
    Papelería POS no contestó en esa IP; y se mejoran las etiquetas por caja/dirección y los nombres sugeridos sin colisiones.
- **Cierre de ticket y enlace al abrir lista** (ola 3, 3E «después», #50; R1/R2).
  - Al cerrar un ticket en disco no se restan renglones antes de confirmar, y al abrir una lista guardada el ticket se enlaza
    de forma síncrona.

## 0.5.12 (sin publicar)

- **Se escanea dentro de «Fotos de productos»** ([docs/propuesta-fotos-escanear.md](docs/propuesta-fotos-escanear.md);
  la pidió el dueño y la aprobó la revisión).
  - Arriba va el visor del escáner y abajo la lista de siempre. El código leído abre la ficha de su producto (el de un
    paquete, la de su producto), aunque ya tenga foto. Ya no hace falta escanearlo en la venta y quitarlo del ticket.
  - Un código de varios productos enseña solo esos para elegir uno; el que no está en la copia lo dice y no abre nada.
  - Lo leído en Fotos nunca entra al ticket ni al conteo: Fotos tiene su propio escáner.
  - Al regresar de la ficha, el visor vuelve a escanear; el producto que se acaba de fotografiar no se vuelve a abrir
    solo mientras siga a la vista.
  - Con el buscador enfocado (el teclado arriba) el visor se esconde; con la letra grande se achica para dejar lugar a la
    lista.
  - La cámara se enciende al abrir Fotos y al volver de cada ficha.

## 0.5.11 (sin publicar)

- **El efectivo se cobra exacto, como en la caja** (dueño, 2026-12-05: lo único que se redondea son las impresiones).
  - «Cobrar» ya no redondea al peso: $159.50 se cobran $159.50 y el cambio lleva centavos. Mientras contesta la caja
    principal enseña el total exacto de la copia; lo que se cobra lo dice su cotización.
  - Con un POS anterior, que todavía cobra al peso, se cobra lo que diga y la hoja lo explica: «La caja principal todavía
    lo cobra al peso (hay que actualizarla): el exacto es …». La app ya no tiene su espejo del redondeo.

- **Sin espacio en el celular, tampoco se cobra dos veces** (auditoría 2, A5-01).
  - Si el celular no puede guardar que un cobro o un envío a una caja va a salir (almacenamiento lleno, un error de
    Android), no lo manda. Antes se mandaba igual y, si la app se cerraba, ya no quedaba en duda. La hoja dice «No se
    cobró» (o «No se mandó») y cómo seguir: liberar espacio y volver a intentar, o cobrarlo en la caja. El ticket se
    queda como estaba: con espacio otra vez, el siguiente intento cobra o manda normal, una sola vez.
  - Si después de cobrar el ticket, ya sin lo cobrado, no se pudo guardar en el celular, «Cobrado» lo dice: «El celular
    no pudo guardar el ticket después del cobro (¿sin espacio?): libera espacio.» Mientras la app siga abierta, lo cobrado
    ya salió del ticket: no se vuelve a quitar ni se pregunta por ello, y «Cobrar» repite el aviso hasta que se guarde.
  - Si la app se cerró antes de guardarlo, al abrirla ese ticket se reconoce en cuanto se lee, aunque luego se toque: al
    abrir «Cobrar» sale lo ya cobrado y se cobra solo lo nuevo. Vale también pasado un día. Un ticket mandado a una caja
    también sigue con su Id: cobrarlo aquí es la misma venta que la de la caja.
  - El ticket o el conteo que no se pudo guardar se vuelve a intentar solo cada 5 segundos, hasta que quede; antes
    esperaba al siguiente cambio.

## 0.5.10

- **Un cobro que se quedó sin respuesta no se cobra dos veces** (auditoría 2, A5-01).
  - El Id del ticket se guarda en el celular con el ticket. No cambia al agregar, quitar o mover renglones, ni si Android
    cierra la app; cambia solo cuando el ticket se cobra o se vacía. Es de una sucursal: en otra, el ticket toma otro Id.
  - El Id se da por cobrado solo después de que el ticket, sin lo cobrado, ya quedó en el celular. Si la app se cierra en
    medio, al abrir «Cobrar» se pregunta por ese cobro y no se cobra otra vez.
  - Después de un cobro sin respuesta, «Cobrar» primero le pregunta al POS por ese Id (necesita el POS con
    `GET /api/cajas/{caja}/cobrar/{id}`). Si ya se cobró, lo enseña cobrado y no lo vuelve a cobrar.
  - Si no se sabe (sin red, o un POS que todavía no contesta esa pregunta), el ticket se queda «en duda» con el mismo Id:
    cobrarlo otra vez no lo cobra dos veces. Nunca detiene la venta. Si el POS contestó un error, también se enseña.
  - Si el POS dice que no se cobró, el ticket sigue con el mismo Id: si aquel cobro seguía en camino y entra después, el
    siguiente contesta esa venta y sale del ticket solo lo que entró. Ese «no» cuenta cuando el cobro ya tiene dos minutos;
    antes todavía puede ir en camino y se vuelve a preguntar.
  - Lo que se quedó en duda se pregunta y se avisa hasta por un día; después se suelta.
  - Un ticket que salió a cobrar en otra sucursal sin respuesta: en esta, «Cobrar» lo dice antes de cobrarlo aquí.
  - Una venta que se cobró y después cancelaron en la caja no se vuelve a cobrar: la hoja dice «Se canceló en la caja»,
    con su folio, y no la anota en «Lo que cobré» (necesita un POS que mande `cancelada`; con uno anterior, sale como
    cobrada). Esto pasa cuando el celular se entera al preguntar o al cobrarla otra vez: una venta que ya estaba anotada y
    la cancelan después se queda en «Lo que cobré».
  - A «Lo que cobré» solo va lo que cobró el celular: un ticket mandado a una caja y cobrado allá, no.
  - Si algo de lo cobrado ya no está tal cual en el ticket (se quitó y se volvió a escanear), «Cobrado» pide revisar el
    ticket con el cliente en lugar de decir cuántos artículos no entraron.
- **El cobro se entiende en el piloto con eleventa.** El POS manda el folio de eleventa como número, y la app lo esperaba
  como texto: cuando eleventa ya había dado su folio, la app no entendía la respuesta del cobro (ni la de la pregunta) y
  decía que no contestó la caja principal.
- **Lo que se escanea mientras se cobra, se manda o se manda el conteo, se queda** (A5-02, A5-03). Al contestar, sale del
  ticket o del conteo solo lo que se fue. «Cobrado» dice cuántos artículos quedaron sin cobrar, y el conteo sigue en
  «Contar» si quedó algo. Volver a abrir la hoja mientras sale ya no lo cancela ni manda otro.

## 0.5.9

- **El conteo dice cuántos productos distintos lleva**, además de las piezas: «Terminar conteo · 3 pzs» con «2 productos ·
  se queda guardado en este celular» abajo, y en el menú «Seguir contando · 3 pzs · 2 productos».

## 0.5.8

**Las impresiones por cobrar, en el ticket del celular** ([docs/propuesta-impresiones.md](docs/propuesta-impresiones.md);
paso 13 del documento del POS). Necesita un POS con el paso 13; con uno anterior, la hoja lo dice y la caja las agrega con F2.

- **↖ «Impresiones · 4»**: al abrir el botón rápido se pregunta cuántas faltan cobrar (nunca sola ni cada tanto; abrirlo
  otra vez enseguida no vuelve a preguntar).
- **↖ «Impresiones»** del botón rápido (y «Impresiones» en el ticket completo) se enciende con el alta: las del módulo de la
  sucursal y la cola de Control Print, como en F2, sin costos, lo nuevo arriba, en lotes de 2 minutos, **dos tarjetas por
  renglón** con la miniatura de la primera hoja. Las **fichas por PC** salen solo con impresiones de más de una.
- Se pregunta al abrir y con «Volver a buscar», nunca sola; con la misma firma, el servicio contesta que no cambió.
- **Se toca la que coincide** (o «Elegir los 2» del lote) y «Agregar al ticket». Lo que F2 no deja cobrar (Revisar hojas)
  sale apagado con su razón; la que detuvo la impresora se cobra completa («lo que salió» es de F2). La que lleva otro
  celular dice «📱 En el ticket de…» y se elige igual (decisión del dueño: la marca solo avisa).
- **En el ticket**, un renglón «Impresiones · 2 trabajos» arriba de los productos: tocarlo abre la hoja con esas elegidas;
  deslizarlo o su bote las quita, con «Deshacer». El total y «Cobrar» las suman; se guardan con el ticket.
- **Cobrar y «Mandar a una caja» las llevan.** Si una ya se cobró en otro ticket o cambió su precio en Control Print (409,
  al cotizar o al cobrar), sale del ticket o toma el precio de ahora, se dice, y se cobra con el mismo Id de la venta.
- **En otra sucursal** salen del ticket: allá no se cobran.

## 0.5.7 (sin publicar)

**Lo que cobró este celular hoy** (encargo del POS del 2026-11-28, por el dueño: «que la app de celular lleve su propio
registro […] al menos las del día, para saber cuánto vendió»). El celular sigue sin turno: lo que cobra entra al turno de
una caja, y el servicio no marca la venta con el celular. Por eso el registro lo lleva la app.

- **Cada cobro que el servicio contestó bien se anota** en el celular, por sucursal: folio, hora, lo cobrado, la forma de
  pago, en qué caja entró y de quién es ese turno. El mismo Id otra vez (se repitió el envío y el servicio dijo que ya
  estaba cobrada) no se cuenta dos veces. Lo que no se cobró (un rechazo, o un ticket mandado a una caja) no cuenta.
- **Este celular › «Lo que cobré hoy»:** el total del día, cuántas ventas, por forma de pago y cada venta. Con el día de la
  tienda (hora de México), y los días anteriores de la última semana para consultar.
- **Dice lo que no sabe:** no es el corte; lo cancelado o devuelto después en una caja no se ve aquí, y el efectivo está en
  el cajón de la caja donde entró cada venta.
- Se guarda en la memoria de la app (`files/cobros/`): sobrevive a las actualizaciones y nunca sale del celular.
- El menú «Este celular» se desplaza si con la letra grande no caben todas sus opciones.
- Pruebas: `RegistroDeCobrosTest` y `CobroTest`.

## 0.5.6 (sin publicar)

**El conteo se manda a una caja** (dueño, 2026-11-27), con «Mandar un conteo a una caja» del documento del POS (PR 200 de
ese repo, ya en su main). El celular nunca cambia existencias: la lista llega a una caja de la sucursal y ahí quien tiene
«Conteo completo de un departamento» la aplica (tal cual o con cambios) o la rechaza.

- **«Terminar conteo»** (con algo contado) abre **«¿A qué caja va el conteo?»**: cada caja con quién atiende y cuántos
  conteos esperan ahí; la que no recibe (sin turno, o quien atiende no puede aceptar conteos) sale apagada con la razón del
  POS. «Mandar a Caja 2», o «Volver a vender sin mandar», que deja lo contado guardado. La última caja se recuerda por
  sucursal.
- **Lo que viaja:** cada producto por su variante y presentación de la copia (2 cajas de 12 van como 2 cajas), la cantidad
  es lo que hay en total, la hora del último escaneo de cada producto y la hora del envío (el POS las usa desde su entrega 1
  del conteo a eleventa; antes las ignora). Lo que no se contó no se manda.
- **El id de la lista se guarda en el disco con ella:** si la respuesta se pierde, mandarla otra vez no la duplica, aunque
  Android haya cerrado la app. Sin red, la lista se queda en el celular.
- **Al llegar,** el conteo se vacía (ya está en la caja) y se regresa a vender: «Conteo mandado a Caja 2 · 14 productos».
- **Este celular › «Conteos mandados»:** las últimas listas y cómo van (por revisar, aplicado, aplicado con cambios,
  rechazado con su motivo); tocando una, cada producto con lo contado, lo que quedó y la nota de la caja. Se pregunta al
  abrirla, nunca sola.
- Con otra sucursal enlazada, «¿Estás en Sucursal 2? Cambiar» también sale aquí.
- Pruebas: `MandarConteoTest`, `ContarClienteTest` (los ejemplos del documento del POS), `HojaMandarConteoTest` y
  `TarjetaTest`.

**En la tienda todavía no:** mientras dure el piloto con eleventa, el POS no recibe conteos (`piloto-eleventa`, y la hoja lo
dice tal cual). Se abre con la entrega 1 del plan del POS (`docs/propuestas/conteo-del-celular-a-eleventa.md`, PR 218 de ese
repo).

## 0.5.5 (sin publicar)

**El celular enlazado a dos sucursales** (dueño, 2026-11-26; fase 1 de la propuesta, solo la app). Cada sucursal tiene su
caja principal, su base y su llave, y hoy el mismo producto tiene otro id en cada base: por eso cada una guarda su alta y
su copia del catálogo. Cambiar de sucursal lo hace siempre el dueño; la app nunca busca sola en cuál está.

- **Ajustes › La conexión › «Sucursales enlazadas»:** en cuál se está («En uso») y «Usar esta» en las otras. Cambia al
  instante con la copia que ya está en el celular (Precio y Buscar siguen sin red); la llave sale hasta que la caja
  principal de esa sucursal pruebe quién es, como siempre.
- **«Enlazar otra sucursal»:** el alta de siempre, sin quitar la que ya está; al terminar, la nueva queda en uso.
- **«¿Estás en Sucursal 2? Cambiar»** en Cobrar y en «¿A qué caja?» cuando no contesta la caja principal. Solo al tocarlo
  se busca una vez la caja principal de esa sucursal (en su dirección guardada y, si no, por UDP); si prueba quién es, se
  cambia y se vuelve a cotizar con sus precios. **No sale después de un cobro o un envío sin respuesta** de ese mismo
  ticket: en la otra sucursal sería otra venta y se cobraría dos veces.
- **El ticket que se lleva se queda:** al llegar los productos de la otra sucursal, cada renglón se vuelve a encontrar por
  su código de barras; lo que no esté allá sale como «no está en el catálogo».
- **Si una caja le quita el acceso,** solo se olvida esa sucursal; las otras se quedan y se eligen en La conexión.
- La última caja de Cobrar y de Mandar se recuerda por sucursal. Las fotos ya iban por producto (su id es de su base).
- **El alta de antes se vuelve la primera** sin darse de alta otra vez (`conexion.xml` y la copia de `files/copia/` se pasan
  solos al formato nuevo: una carpeta de copia por caja).
- Pruebas: `DosSucursalesTest` (dos servicios de mentira), `PisoTest`, `CobroTest`, `CambioDeSucursalTest`,
  `PantallaConexionTest`, y `DosPosDeVerdadTest` contra dos servicios del POS de verdad con bases ficticias
  (`POS_URL` y `POS_URL_2`). En el emulador: enlazar las dos, «Usar esta» y, con la matriz apagada, «Cambiar» desde Cobrar
  hasta que cotiza la sucursal 2.

**Sin probar:** en el Pixel y en la tienda; la búsqueda por UDP de la otra sucursal (en el emulador no llega la difusión).
**Pendiente en el POS:** la sucursal 2 tiene una sola PC; si se instala como «La única caja», no da de alta celulares.

## 0.5.4 (sin publicar)

**El ticket de lo que cobra el celular ya se imprime,** con el paso 11 del documento del POS (rama
`celular/imprimir-ticket` de ese repo). El celular nunca le habla a la impresora: se lo pide al servicio, y sale en la
impresora de la caja en cuyo turno entró la venta (de red, directo; de Windows, por la ventana de esa caja).

- **La casilla «Imprimir ticket» dice dónde va a salir** («Sale en la impresora de la Caja 1.»). Si esa caja no puede
  (el interruptor «Imprimir lo que cobra el celular» apagado, sin impresora, su ventana cerrada), sale apagada con la
  razón que da la caja principal, y el cobro no pide el ticket.
- **«Cobrado» dice qué pasó con el ticket,** con el mensaje del servicio: salió, va en camino, se acabó el papel, la
  impresora no contesta… El cobro nunca falla por la impresora.
- **«Imprimir el ticket» / «Imprimir otra vez»** en «Cobrado», mientras no haya salido (también si no se pidió y ahora sí
  lo quieren). Cada toque es una petición con su Id: si la respuesta se pierde, no saca otro papel. Ya salido, otro es una
  reimpresión (pide motivo y permiso): esa se hace en la caja.
- El cobro espera hasta 30 s (con el ticket, el servicio puede tardar hasta 25).
- Con un POS anterior todo queda como en la 0.5.2: la casilla manda la petición y «Cobrado» dice qué hacer si no sale.
- Pruebas: `CobroTest`, `CobrarClienteTest` (los ejemplos del documento del POS) y `HojaCobrarTest`.

**Sin probar:** con una impresora de verdad, ni con la ventana de la caja de Windows.

## 0.5.3 (sin publicar)

**La foto de cada producto desde el celular** (dueño, 2026-11-26), con el paso 12 del documento del POS (rama
`celular/foto-del-producto`). Necesita ese POS en la caja principal.

- **Este celular › «Fotos de productos»:** la lista de los productos de la copia, de fábrica los que no tienen foto, con
  cuántos la tienen. Se busca por pedazos del nombre o por su código. Lo último que se escaneó en la venta sale arriba: se
  escanea el producto, se abre esta pantalla y ahí está.
- **En cada producto:** «Tomar foto» (con la cámara del celular), «Elegir del celular» (el selector de fotos de Android, sin
  permisos nuevos) y «Quitar la foto». La foto guardada se ve en grande.
- **Lo que viaja:** la app endereza la imagen y la deja en JPEG de 960 px por su lado más largo (el servicio no lee HEIC
  ni AVIF) y la manda solo a la caja principal, con la llave del celular. La original que deja la cámara se borra enseguida.
  El servicio guarda una de 240 px, que es la que ven todas las cajas y la que este celular guarda en su memoria propia.
- **La copia ya sabe qué productos tienen foto** (`fotos` del paquete y de los cambios, con su huella), también sin red.
  Cada foto se baja una vez y después sale del celular.
- Si no se pudo mandar (sin red, la caja ocupada), lo dice con el mensaje del servicio y «Volver a intentar» manda la misma
  sin tomarla otra vez. Al salir de la pantalla, lo que no se mandó se pierde: no hay cola.
- Pruebas: `FotosTest` (la copia y sus cambios, las rutas tal cual, lo guardado, el tamaño, la lista) y `PantallaFotosTest`.

**Sin probar:** la cámara y el selector en un celular de verdad, y la tarjeta de la venta todavía no enseña la foto.

## 0.5.2 (sin publicar)

- **«Imprimir ticket» en el cobro** (dueño, 2026-11-26): una casilla, marcada de fábrica, arriba de «Cobrar». Se cambia
  solo para esa venta; la siguiente vuelve a lo de Ajustes.
- **Ajustes › Al cobrar › «Imprimir ticket»:** si la casilla sale marcada o no.
- Con el cobro viaja `imprimir` (cierto o falso). **El POS todavía no imprime lo que cobra el celular:** se le pidió ese
  día (que lo imprima la caja principal, con impresora de red o conectada a la PC). Mientras, un POS que no lo recibe
  ignora el campo y la venta queda «sin imprimir», como en la 0.5.1. «Cobrado» dice lo que se pidió y qué hacer si no sale.
- Falta, cuando el POS lo documente: saber antes de cobrar dónde sale, lo que contestó la impresión e «Imprimir otra vez».

## 0.5.1 (sin publicar)

**El celular cobra** (dueño, 2026-11-22), con lo que el POS dejó escrito en el paso 10 de su
[documento](https://github.com/Marioalr/papeleria-pos/blob/celular/cobrar/docs/celular-como-caja.md), rama `celular/cobrar`.
Necesita ese POS en la caja principal; con uno anterior, «Cobrar» lo dice («hay que actualizar Papelería POS en esa PC») y
se puede seguir mandando el ticket a una caja.

- **«Cobrar» abre el cobro,** a pantalla completa: el total, cómo paga y «Cobrar $160.00». Efectivo y exacto ya vienen
  elegidos, así que casi siempre es un toque más.
  - **Efectivo:** el total va redondeado al peso, como en la caja (los 50 centavos hacia arriba y nunca menos de $1; la
    regla del POS, portada). «¿Cuánto te dio?»: exacto, los tres billetes que siguen ($200, $500, $1,000) u otro monto con
    el teclado; el cambio sale en grande, o cuánto falta.
  - **Tarjeta:** el exacto, con la referencia de la terminal si se quiere. **Transferencia:** el exacto; queda «por
    verificar», como en la caja. En esta versión, una sola forma de pago por ticket (lo mixto, en una caja).
  - **Los precios los pone el servicio:** al abrirse, el cobro le pide a la caja principal lo que costaría (`cotizar`) y
    hasta que contesta no deja cobrar. Mientras, enseña el total de la copia. Al cobrar manda el total que enseñó
    (`totalVisto`): si el del servicio ya es otro, no cobra, lo dice y enseña el nuevo.
  - **En el turno de qué caja entra:** el celular no abre turno. Con una sola caja con turno abierto, lo dice («Entra al
    turno de la Caja 1: el efectivo va a su cajón»); con varias, se elige, y la del último cobro ya viene elegida. Sin
    ninguna: «Ninguna caja tiene un turno abierto…».
  - **No cobra dos veces:** cada ticket lleva un Id; si la respuesta se pierde, «Cobrar» otra vez lleva el mismo y el
    servicio contesta la misma venta. Es el mismo Id con que se manda a una caja: uno que se mandó y luego se cobra aquí
    es una sola venta.
  - **Los toques de rebote:** «Cobrar» no acepta el toque en sus primeros 300 ms (sale donde estaba el botón que abre la
    hoja) y «Siguiente cliente», en sus primeros 700 ms.
- **«Cobrado»:** el cambio en grande, cuánto se cobró y cómo, el folio (el de la serie de la caja en cuyo turno entró) y
  dónde dejar el efectivo. El celular no imprime: el ticket se saca en esa caja, desde sus ventas del día. El ticket del
  celular se vacía.
- **«Mejor que lo cobre una caja»** sigue ahí, abajo del botón: abre «¿A qué caja?» como antes.
- **El artículo común ya viaja,** al cobrar y al mandar: sin variante, con su descripción («Artículo común») y su precio.
  «Cobrar» ya no se apaga por él.
- Sin red no cobra: lo dice, con la causa, y el ticket se queda en el celular. Quién cobra: el cajero del turno donde
  entra (la app todavía no pide la sesión del POS).
- Pruebas: `CobroTest` (el redondeo, lo que viaja, el mismo Id, el total distinto, sin turno, sin red, el POS anterior),
  `CobrarClienteTest` (la ruta, la llave y el JSON tal cual, con los ejemplos del documento del POS), `HojaCobrarTest` (la
  hoja y «Cobrado» dibujadas, los rebotes) y `ContraElPosTest` contra el servicio de verdad de la rama `celular/cobrar` con
  la base ficticia: el total de la copia es el del servicio, cobra en efectivo y con tarjeta, el mismo Id no cobra dos
  veces y un ticket con artículo común ya se manda.

**Lo que falta:** probarlo en el Pixel y en la tienda con el POS de esa rama; imprimir el ticket desde el celular (pendiente
en el POS); pagos mixtos; la descripción del artículo común; y mandar lo contado a una caja (lo trabaja el POS aparte).

## 0.5.0 (sin publicar)

La interfaz que pidió y aprobó el dueño el 2026-11-22, después de probarla en el
[prototipo](docs/propuesta-interfaz/prototipo-0.5.html): el objetivo es el flujo, agregar productos y cobrar rápido, sin
perder la fluidez del escáner. La app es de uso personal (el dueño o alguien de igual confianza). El escáner, la franja y
el tamaño del visor no cambian.

- **Precio y Ticket son una sola pantalla, la venta.** Cada lectura enseña el precio en grande (ya con el mayoreo o la
  promoción de lo que va), el mayoreo, la existencia y lo que sale la pieza de una presentación, y entra al ticket. Si el
  cliente solo preguntaba, la tarjeta se desliza y sale. Quien traía el modo Precio o Ticket guardado abre en la venta, y
  los accesos del ícono que ya estaban anclados siguen abriendo.
- **La cantidad, con el pulgar, en la tarjeta de lo último** (sumar piezas escaneando el mismo producto fue problemático
  en las pruebas):
  - Un toque en cualquier parte de la tarjeta: uno más.
  - Deslizarla a la izquierda un tramo corto (48 dp): uno menos; con una sola pieza, sale del ticket.
  - Deslizarla hasta el fondo (más de la mitad de la tarjeta): sale el renglón entero, con todas sus piezas.
  - Dejar el dedo: el teclado de la cantidad («20» copias).
  - Antes de soltar, la tarjeta dice qué va a pasar: atrás asoma «−1» o «Quitar los 3» (en rojo fuerte al llegar al fondo)
    y el renglón de abajo lo explica. Lo quitado se puede deshacer y regresa con sus piezas. Vibra distinto en cada grado.
  - Tocar un renglón de la lista lo sube a la tarjeta sin sumarle. El ticket completo (el asidero) conserva su − y su +.
  - Para TalkBack, lo mismo como acciones de la tarjeta: «Uno más», «Quitar uno», «Quitar los 3 del ticket», «Teclear la
    cantidad».
- **El mismo código solo vuelve a contar si se retiró de la mira.** Antes volvía a contar cada 1.5 s aunque siguiera a la
  vista: sostener el producto mientras el cliente veía el precio sumaba de más. También en el escaneo rápido. Es un valor
  de las reglas del núcleo (`msParaRepetirAVista = 0`); el núcleo no cambia.
- **Lo que no está en el catálogo se queda fuera del ticket** (y del conteo). Sale en rojo con su código y dos salidas:
  «Buscar por nombre» o, en la venta, **«Artículo común»**: el precio a mano (con centavos), sin tocar el inventario, como
  el Ctrl+P de la caja. Entra como un renglón más, con sus gestos. Los renglones de códigos sin producto que guardó una
  versión anterior se siguen viendo, en rojo, para quitarlos.
- **«Cobrar» es el botón grande de abajo,** donde estaban los modos, con el total y cuántos artículos. Mientras el
  celular no cobre por sí mismo (falta el POS, abajo), cobrar abre «¿A qué caja?» y manda el ticket, como la 0.4.4.
  Apagado se ve apagado y, al tocarlo, dice por qué (sin alta, ticket vacío, un artículo común).
- **El botón rápido se queda en su esquina,** con su gesto y en su lugar exacto: ↑ «Enseñar al cliente» (el producto de la
  tarjeta, en grande), ↖ «Impresiones» (apagada) y ← «Buscar». Al contar, solo ← «Buscar». En oscuro su velo va más
  cargado y sus opciones llevan un borde claro, para separarse de la tarjeta que ahora queda debajo.
- **Conteo sale de la barra** y va al menú «Este celular», arriba a la izquierda (donde estaba Ajustes): «Contar
  inventario» o «Seguir contando · 37 pzs», y «Empezar otro conteo» (se puede deshacer). Mientras se cuenta, la pantalla
  lo dice arriba en violeta («Contando · Volver a vender») y el botón de abajo termina el conteo; lo contado se queda
  guardado en el celular. Los mismos gestos de la tarjeta. Mandar lo contado a una caja llega cuando el POS lo reciba.
- **El menú «Este celular»** lleva además «Actualizar la app», «La conexión» (con cómo está) y «Ajustes». Lo que se abre
  desde ahí regresa a la pantalla principal.
- **Actualizar desde la propia app** (menú y Ajustes › Esta app). **La app nunca busca sola:** solo al tocar «Buscar
  versión nueva» lee la última versión publicada en GitHub, dice qué trae, y con «Descargar e instalar» baja el APK y se
  lo entrega a Android, que pide confirmar. Antes de entregarlo comprueba el tamaño y el sha256 que publica GitHub, que
  sea este paquete, una versión más nueva y **la misma firma que la instalada**. El alta, la copia y el ticket se
  conservan. Al terminar hay que volver a abrir la app (Android la cierra para cambiarla).
  - Es la única salida de la app fuera de la red de la tienda: solo por HTTPS y solo a github.com y a los servidores
    desde donde GitHub entrega la descarga; cualquier otro host o redirección se rechaza. No viaja nada del celular ni de
    la tienda.
  - **Permiso nuevo:** instalar paquetes (`REQUEST_INSTALL_PACKAGES`); Android pide además permitirle a esta app
    «Instalar apps desconocidas» la primera vez. La revisión `verificarPermisos` lo acepta, y nada más.
  - **La firma:** las actualizaciones solo entran sobre una app con la firma del proyecto (la de los APK de GitHub). Un
    celular con la app de depuración o de otra firma tiene que desinstalarla una vez e instalar la de GitHub; eso borra el
    alta, que se vuelve a dar en la caja principal.
- **«Abrir la app» desde el mosaico «Precio»** ahora mete ese producto al ticket (ya no hay un modo que solo consulte);
  si solo preguntaba, se desliza y sale. El mosaico sobre el bloqueo sigue sin tocar el ticket.
- Pruebas: `TarjetaTest` (los gestos con el dedo sobre la tarjeta, el artículo común, «Cobrar», el menú y Conteo),
  `PisoTest` y `ListaLecturasTest` (quitar entero y deshacer, subir, el artículo común y lo guardado por la 0.4),
  `HojaComunTest`, `OpcionesTest`, `MandarTest` y las del paquete `actualizar` (el JSON de GitHub, la elección del APK, los
  hosts y las redirecciones, el sha256, la firma, cada paso del estado y la pantalla).

**Lo que falta y de quién depende:**

- **Cobrar en el celular** (efectivo con el cambio, tarjeta, transferencia) y **mandar un artículo común**: se le pidió
  al POS (encargo del 2026-11-22). Hasta que documente sus rutas, «Cobrar» manda el ticket a una caja y un ticket con
  artículo común no se puede mandar.
- **Mandar lo contado a una caja** con turno y permiso, para aceptarlo o modificarlo ahí: también se le pidió al POS.
- **Falta el Pixel:** todo se probó en el emulador (Pixel 8 Pro, Android 17), no en el celular. Ahí se vio y se corrigió
  que el deslizamiento se medía en la tarjeta mientras se movía con el dedo (el recorrido contaba la mitad), que las
  pruebas de escritorio no veían.
- La apertura se mide contra la 0.4.2 antes de publicar.

**La actualización, probada de punta a punta en el emulador (2026-11-22):** un APK 0.4.3 firmado con la llave del proyecto
buscó la versión, encontró la 0.4.4 publicada con sus notas, abrió el permiso «Instalar apps desconocidas», bajó los
15.4 MB de GitHub, comprobó tamaño, sha256, paquete, versión y firma, y Android la instaló: quedó en 0.4.4, con la app
como su instaladora. Además del cuadro «¿Actualizar esta app?», **Google Play Protect pidió revisar la app** («App scan
recommended», porque no viene de su tienda) y, tras revisarla, «Instalar»: la pantalla lo avisa. `NavegacionTest` (la
instrumentada) pasa en el emulador; se puso al día (ya no encontraba los renglones de Ajustes que quedan abajo ni el
botón del banco, que cambió en la entrega 8).

## 0.4.4 (sin publicar)

Dos pedidos del dueño (2026-11-21): que la app no pida la huella al abrir, y mandar el ticket a la caja. Va después de la
0.4.3 (PR #26).

- **Abre directo, sin la huella.** «Pedir huella al abrir» pasa a ser una opción de Ajustes › Al abrir, **apagada de
  fábrica**: pedirla en cada apertura estorbaba en el piso. Encendida, hace lo de antes (al abrir y al volver después de
  10 minutos; sale bloqueada desde el primer cuadro). Encenderla no bloquea en ese momento; apagarla con la app bloqueada
  deja entrar. Sin bloqueo de pantalla, el interruptor sale apagado y lo dice.
  - **Sin migración:** la llave de la caja nunca dependió de la huella (`CifradorKeystore` no usa
    `setUserAuthenticationRequired`); al actualizar, el alta se queda como estaba y la app abre directo.
  - **Por revisar:** el alta sigue pidiendo que el celular tenga bloqueo de pantalla (cuida la llave si se pierde el
    celular). Ninguna acción de la app pedía la huella aparte; los permisos de quien atiende son cosa del POS.
- **↑ «Mandar a una caja».** Con el alta y un ticket de productos de la copia, ↑ (o «Mandar a una caja» en el ticket
  completo) abre «¿A qué caja?»: cada caja con turno de la sucursal, con quién atiende y cuántos tickets esperan; la que no
  tiene la venta abierta sale en gris («Sin la venta abierta: que entren a vender ahí.»). La última usada ya viene
  elegida (si tiene la venta abierta; si no, la única que la tenga), y «Mandar a Caja 2» no acepta el toque en sus
  primeros 300 ms (el que suelta el gesto). Si la caja lo guardó, el ticket se vacía y el aviso dice «Enviado a Caja 2 ·
  4 art. · $129.50». Necesita el POS con «Mandar a la caja» (PR del POS, rama `celular/mandar-a-la-caja`).
  - **Lo que viaja:** la variante y la presentación de cada renglón (de la copia), su código y la cantidad; **ningún
    precio**: los pone el servicio con su catálogo y la caja al armarlo.
  - **Sin duplicados:** el mismo ticket mandado otra vez lleva el mismo Id (si se perdió la respuesta, la caja no lo
    recibe dos veces); si el ticket cambia, otro.
  - **Los errores, en español, en la hoja,** y el ticket se queda en el celular: la caja sin la venta abierta, la que no lo
    recogió, un producto que ya no está en el catálogo, sin red (con la causa: sin Wi-Fi, una VPN…), la caja principal que
    ya no reconoce al celular.
  - **Apagado, con su razón:** sin alta («Mandarlo a una caja pide el alta del celular (Ajustes › La conexión).»), con los productos de prueba
    o con un código que no está en el catálogo («quítalo del ticket para mandarlo»).
  - Como el latido, la llave solo sale hacia la caja principal que probó quién es.
  - Falta: el QR del ticket sin red y las impresiones en el ticket (entregas 4 y 5).
- Pruebas: `EntradaTest` y `AbrirBloqueadaTest` (el ajuste y la apertura), `MandarTest` (cuándo se puede, qué viaja, la
  caja elegida, el mismo Id, los errores), `HojaMandarTest` (la hoja dibujada, el rebote) y `ConexionTest` (con la llave
  después de la identidad, el cuerpo tal cual lo lee el POS, el error y la causa sin red).

## 0.4.3 (sin publicar)

Decir por qué no se conecta (2026-11-21): el Pixel 8 Pro no se pudo dar de alta con la caja principal porque estaba con
datos móviles, el Wi-Fi desconectado y Proton VPN encendida (todo por `tun0`); la app solo decía «Ninguna caja principal
contestó en esta red» o, con la IP escrita, que no contestaba, y no dejaba nada en el registro.

- **Ajustes › La conexión dice la causa probable,** leída de las interfaces de red del celular (`NetworkInterface`, sin
  permisos nuevos: ACCESS_NETWORK_STATE sigue quitado por ML Kit):
  - Sin Wi-Fi (ninguna interfaz que no sea de datos móviles ni túnel tiene una IP privada): «El celular no está conectado
    al Wi-Fi de la tienda: conéctalo y vuelve a buscar.»
  - Con una VPN arriba (`tun`, `ppp`, `ipsec`, `wg`…): «Hay una VPN encendida en el celular (por ejemplo Proton VPN):
    apágala o permite las conexiones de la red local, y vuelve a buscar.»
  - Una IP escrita de otra red que la del Wi-Fi: «La IP … no es de la red del Wi-Fi del celular (el celular está en …):
    revisa la IP de la caja principal o que los dos estén en el mismo Wi-Fi.»
  - En el Wi-Fi y sin VPN, abajo de «Ninguna caja principal contestó en esta red.»: «Revisa que el celular esté en el
    mismo Wi-Fi que la caja principal, y que esa PC esté encendida y con Papelería POS abierto.»
  Al escribir la IP dice «vuelve a intentar»; con alta, si el latido no contesta, la causa sale abajo de «La red: Sin
  conexión» («…; la app vuelve a intentar sola.») y se borra en cuanto contesta.
- **Al registro (`adb logcat -s Conexion`), con `Log.w`:** cada falla del alta y cada caída del latido, con la clase y
  el mensaje de la falla, la causa y las interfaces arriba («sin-wifi,vpn; rmnet_data1 10.150.20.7/30, tun0
  10.2.0.2/32»). Una caída que sigue igual se escribe una sola vez, no cada 30 s; al volver, «La caja principal volvió a
  contestar». Nunca la llave, el PIN ni lo que viaja.
- La causa es una función pura (`Diagnostico`, en `caja/CausaDeRed.kt`) con su prueba en la JVM (`DiagnosticoTest`).

## 0.4.2 (sin publicar)

Los 9 hallazgos de la [revisión de la entrega 2](docs/revision-entrega-2.md), arreglados; cada uno con su prueba.

- **La llave solo sale hacia la caja principal que probó quién es:** al abrir la app y después de cada caída, antes de
  mandar la llave, la dirección guardada tiene que probar quién es (`/api/identidad`), como en la caja de Windows. Si
  no lo prueba, se busca la caja principal por UDP.
- **Un 401 de otro equipo ya no borra el alta:** solo se olvida la llave si quien dice «caja-sin-alta» prueba ser la
  caja principal o si no se encuentra a nadie que lo pruebe. Si la caja principal está en otra IP, el celular se cambia ahí.
- **Al abrir en frío con alta, la app sale bloqueada desde el primer cuadro,** sin esperar a que se lea la copia.
- **Una sola copia completa a la vez,** y una que termina de bajar después de olvidar el alta ya no se guarda.
  Irse al fondo mientras baja ya no la tira.
- **Las promociones, con el día de hoy:** si la app sigue abierta de un día para otro, los productos se vuelven a armar
  al pasar al frente.
- **El latido nota que se le quitó la llave** aunque no cambie el catálogo: con las mismas versiones, pide los cambios
  (casi vacíos) solo para comprobar la llave.
- **100.64/10 ya no cuenta como red de la tienda** (es la de los operadores, CGNAT).
- `ConexionTest` contesta como el servicio de verdad y sí comprueba que la impostora nunca recibe la llave.

## 0.4.1 (sin publicar)

Tres detalles de Ajustes › La conexión que salieron al probar la 0.4.0 en el Pixel 8 Pro contra el POS de la rama
`celular/como-caja` (2026-11-09).

- **Las fechas, siempre en español de México:** «Dado de alta», «De cuándo» y «Contestó» seguían el idioma del celular
  («Nov 9, 2026 8:47 AM»). Ahora salen como el resto de la app: «9 nov 2026, 8:47», con reloj de 24 horas. Se arman a
  mano (`ui/Fechas.kt`), sin `DateFormat`, para que salgan igual en cualquier versión de Android. Las demás fechas de la
  app ya eran numéricas y sin idioma (la sesión de prueba, los CSV y los nombres de archivo).
- **La red, buena desde el alta:** justo después del alta decía «La red: Sin probar todavía» hasta el primer latido
  (30 s), aunque el alta y la copia ya habían hablado con el servicio. Ahora el alta deja la red como buena (o lenta, si
  tardó más de 1.5 s) con su hora, y la copia al bajar también cuenta como respuesta.
- **El aviso de sin acceso ya no se pierde:** si la caja le quitaba el acceso (401 `caja-sin-alta`) con la entrada con
  la huella tapando todo, o si la app se reiniciaba, La conexión solo decía «Conectar con la caja principal». Ahora el
  aviso se guarda (solo el aviso: la llave y los datos de la caja se borran igual) hasta que el dueño lo ve en La
  conexión o vuelve a dar de alta. Mientras, el renglón de Ajustes lo dice y Precio, al no encontrar un código, lo
  dice abajo y discreto.

## 0.4.0 (sin publicar)

La entrega 2 de la [propuesta de interfaz](docs/propuesta-interfaz.md#entregas), «El celular de Luis», con lo que decidió
el dueño el 2026-11-08: **el celular se da de alta en el POS como una caja más y lleva la copia del catálogo de esa
caja** ([el documento del POS](https://github.com/Marioalr/papeleria-pos/blob/celular/como-caja/docs/celular-como-caja.md),
que manda sobre la propuesta). Ya no hay «celulares» aparte en el POS, ni llaves con solo los modos, ni Configuración ›
Celulares, ni la sesión del celular de la tienda. Necesita el POS de la rama `celular/como-caja`.

- **Ajustes › La conexión: el alta como caja,** igual que la caja de Windows. Busca la caja principal en el Wi-Fi de la
  tienda (UDP a 5081) o se escribe su IP (solo direcciones privadas); el usuario y el PIN de quien tiene «Dar de alta y
  quitar cajas» (el PIN no se guarda); el nombre («Celular de Luis») y la serie (CEL o, si ya existe, CEA, CEB…; el
  servicio solo acepta de 1 a 3 letras), que se proponen y se editan como en la PC. Siempre crea una caja nueva: nunca le quita la llave a una que existe. La llave
  queda cifrada con el Android Keystore. Quitarle el acceso se hace desde la caja: Configuración › Cajas › «Quitar PC»;
  entonces la app borra la llave y la copia y lo dice.
- **La copia del catálogo** (`GET /api/cajas/{id}/paquete`, varios MB) baja al dar de alta y se guarda como JSON propio
  en la memoria de la app. Solo los productos con sus presentaciones, precios y existencia, todos los códigos, las
  marcas, los sinónimos, lo más vendido, lo elegido en la búsqueda, las promociones y el nombre de la tienda. **Los
  usuarios con el hash de su PIN, sus permisos y reglas, y los clientes con su crédito ni siquiera se leen del JSON**:
  nunca tocan la memoria ni el disco (`CopiaTest` lo revisa). Mientras la app está al frente le avisa a la caja principal
  cada 30 segundos (`GET /api/estado?caja=`); si cambió algo, pide solo lo que cambió (`/cambios`) y lo aplica como la
  caja de Windows; si el servicio dice que se baje entera, la baja. Nunca en segundo plano. Sin red, Precio y Buscar
  siguen con la copia.
- **Precio, Buscar y el ticket con la copia:** cada variante es un producto y cada otra presentación (la caja de 12) es
  otro, con su código y su precio. El precio se calcula con el mismo `CalculoPrecio` sobre los precios tal cual: el de la
  sucursal manda sobre el general, las escalas de mayoreo, el precio propio de la presentación nunca más caro que sus
  piezas, y la promoción que corre hoy (la tarjeta la dice: «Regreso a clases: lleva 3 y paga 2»). Un código que es de
  dos productos no se adivina, como en el POS: la tarjeta dice «Ese código es de más de un producto: búscalo por nombre».
  La tarjeta ya no trae el departamento (la copia no lo tiene), solo el código. Buscar es la búsqueda de la caja con las
  marcas y los sinónimos de la tienda, lo que esa caja eligió antes primero y lo más vendido; sin escribir, lo más
  vendido (los rápidos llegan después, con red). El mosaico «Precio» sobre el bloqueo también lee la copia.
- **Entrar con la huella:** con el celular dado de alta, la app se bloquea al abrirse y al volver después de 10 minutos
  en el fondo, y se entra con lo que el celular acepte (la huella o la cara; si no, el PIN, el patrón o la contraseña del
  celular). Mientras, la pantalla queda tapada y las lecturas no cuentan ni vibran; la cámara sí se enlaza, así que al
  entrar ya escanea. Sin bloqueo de pantalla no se da de alta: la app lo dice y abre la seguridad del celular. El mosaico
  sobre el bloqueo no pide nada, como antes. Es local, del celular: la app no pide la sesión del POS (`POST /api/sesion`)
  porque el precio y la búsqueda no la necesitan; llegará con lo que dependa de quién.
- **Si la caja principal cambia de IP:** tras dos latidos sin respuesta la app pregunta por UDP y, antes de mandarle la
  llave a la dirección nueva, le pide que pruebe quién es (`GET /api/identidad`: el HMAC con la huella de la llave y la
  firma ECDSA del servicio), como la caja de Windows.
- **Los productos de prueba** (los ficticios del prototipo) salen de Precio, Buscar y el ticket y quedan como herramienta:
  Ajustes › Herramientas de medición › El escáner › «Productos de prueba», para medir y probar sin la caja principal
  (también en el escaneo rápido). Ajustes dice si está encendida.
- **Permisos:** vuelve Internet (la app solo acepta direcciones privadas de la red local; HTTP sin TLS como la caja de
  Windows, en `res/xml/red_segura.xml`) y entra el de la huella (`USE_BIOMETRIC`, normal, sin diálogo); el estado de la
  red sigue fuera. La revisión al armar cada APK (`verificarPermisos`) acepta cámara, vibración, Internet y la huella, y
  nada más. Con targetSdk 36, Android 17 deja pasar a la red local con Internet;
  al pasar a targetSdk 37 habrá que pedir `ACCESS_LOCAL_NETWORK` en tiempo de ejecución.
- **Bibliotecas nuevas:** OkHttp 4.12 y kotlinx-serialization 1.9 (y MockWebServer en las pruebas). Ninguna manda nada
  fuera de la red de la tienda.

**Lo que no trae y por qué:** «Buscar cambios ahora» en Ajustes (el latido de 30 s basta; si en las pruebas de la tienda
hace falta, se agrega), los rápidos (Copia B/N, CURP) en Buscar sin escribir (van por `GET /api/sucursales/{id}/rapidos`,
con red; después), las fotos (la interfaz no las enseña), la red «lenta» con espera para mandar (no hay nada que mandar
todavía) y `POST /api/sesion`.

**Pendiente antes de publicar la 0.4.0:** probar en la PC contra el servicio del POS de la rama `celular/como-caja` con la
base ficticia, y en la tienda un fin de semana con el dueño: el Pixel en el Wi-Fi, el alta en la caja principal, y el
precio y la búsqueda con los productos reales ([pruebas](docs/pruebas.md#la-conexión-con-el-pos)). Medir en el Pixel
cuánto tarda en armarse la copia de la tienda (el índice de la búsqueda) y que la apertura no empeore.

## 0.3.0 (sin publicar)

La tercera entrega de la [propuesta de interfaz](docs/propuesta-interfaz.md#del-bolsillo-al-precio), «Del bolsillo al
precio»: el verificador sobre el bloqueo y los accesos del ícono. No necesita nada del POS.

- **El mosaico de Ajustes rápidos ahora es «Precio»,** con la etiqueta de precio del modo Precio por ícono (antes, un
  código de barras). Quien ya lo tenía lo conserva: también en Android 7 a 9, donde la etiqueta nueva no llegaba sola.
- **El escaneo rápido queda fijo en Precio:** aunque la app esté en Ticket o en Conteo, lo que se lee ahí no entra a
  ninguna lista. Sobre el bloqueo solo se ve lo que el cliente ve en la tienda: el nombre, el precio, el mayoreo
  («Desde 12: $41.00 c/u»), la promoción y, de una presentación, cuánto sale cada pieza («$4.50 c/u (12)»). Nunca la
  existencia, el ticket ni el conteo. Lo que no está dice «No está en el catálogo» con su código (mientras cargan los
  productos, solo el código). TalkBack dice cada lectura, también el mismo producto otra vez. Ya no lleva título, para
  que todo quepa en su 31 % del alto; con la letra grande, lo leído se desplaza y los botones no se encogen.
- **«Abrir la app» abre Precio con ese producto,** también si la app ya estaba abierta (antes solo la traía, como
  estaba), y desde Ajustes o las herramientas regresa a la principal: cierra el menú y las hojas y enseña el producto
  como si se hubiera leído, sin vibrar, sin anotarlo en la sesión de prueba y sin tocar el ticket; TalkBack lo dice,
  también al volver de Ajustes. Pide el PIN una sola vez aunque se toque dos veces; mientras se teclea, el escaneo
  rápido no se cierra solo, y si se cancela sigue ahí. Recientes no guarda su imagen (Android 13+).
- **Un toque al mosaico siempre abre:** si el escaneo rápido se había quedado abierto y ya había caducado, el toque se
  perdía (se cerraba al volver). Y traerlo con el mosaico cuenta como abrirlo otra vez: su plazo empieza de nuevo y ya
  no se cierra a los pocos segundos. Al encender la pantalla con el plazo vencido se sigue cerrando sin abrir la cámara.
- **Los accesos del ícono:** «Revisar precio» sigue fijo; «Armar ticket» y «Contar» son dinámicos, con id nuevos, y la
  app los publica después de abrir la cámara, solo si el menú cambió. Hoy salen los dos (este celular arma tickets y
  cuenta el conteo de prueba); con los perfiles, «Armar ticket» no saldrá en el celular de la tienda ni «Contar» en el
  piloto. **Lo que se ancló de «Ticket» y «Conteo» con la 0.1 o la 0.2 queda apagado:** hay que anclar otra vez
  «Armar ticket» o «Contar». Su mensaje («Este acceso cambió…») quizá no se vea en el lanzador.
- **Buscar le deja su lugar al aviso:** un aviso que seguía a la vista al abrir Buscar (p. ej. «… al ticket» y luego ←)
  tapaba los resultados de arriba; ahora la lista empieza abajo de él, como en el ticket completo.

**Los perfiles de arranque, generados en el Pixel** (2026-11-07): ya traen la pantalla principal, el botón rápido y
Ajustes. En frío, la 0.3.0 llega a escanear en 453 ms (mediana), contra 523 ms de la 0.1.0 en la misma sesión
([medición](mediciones/2026-11-07-0.3.0/LEEME.md)). Todavía sin la lectura de un código: nadie apuntó la cámara.

**Pendiente antes de publicar la 0.3.0:** lo que solo se prueba en el celular con el PIN, el mosaico o el emulador
([pruebas](docs/pruebas.md#en-el-pixel-8-pro-o-el-emulador)). En el Pixel ya se revisó que los accesos y el ícono dejan
una sola MainActivity.

## 0.2.0 (sin publicar)

La primera entrega de la [propuesta de interfaz](docs/propuesta-interfaz.md#entregas), «La base»: la pantalla de la
fase 2 sobre el escáner de hoy, todavía sin conexión al POS.

- Tres modos abajo, sobre el escáner del mismo tamaño: **Precio** (el verificador F9: escanear solo enseña el precio,
  el mayoreo, la existencia y la promoción, con «Al ticket» junto al precio), **Ticket** (cada lectura suma; el último
  renglón va resaltado con − y +, y tocar la cantidad abre el teclado) y **Conteo** (el de prueba de hoy, en el
  celular). Cada modo tiene su color: ámbar, azul petróleo y violeta. La app abre en el último modo usado.
- **El botón rápido**, abajo a la derecha, para una mano: un toque abre tres opciones; pulsar y deslizar hacia una la
  elige al soltar. ← busca, ↑ entrega (en Precio, «Enseñar al cliente»: el precio en grande) y ↖ es lo del modo. Gana
  la opción que queda bajo el dedo; un toque de rebote no confirma nada; vibra distinto al armarse, al cambiar y al
  elegir; en zurdo va en espejo; TalkBack lo ofrece como acciones. «Mandar» e «Impresiones» se ven apagadas en su
  lugar, con su razón: llegan con la conexión al POS.
- **Buscar** con el campo abajo, junto al pulgar, y los resultados encima: pedazos de palabra en cualquier orden y sin
  acentos («lus az»); sin escribir, los rápidos y lo más vendido.
- **El ticket completo** (se jala o se toca el asidero o el encabezado): todos los renglones con − y +, deshacer,
  «Buscar», el total, «Mandar a una caja» e «Impresiones» (apagadas, con su razón) y «Empezar otro ticket». La cantidad y
  Buscar que se abren desde ahí regresan ahí. Se guarda en el celular.
- **Cada «Deshacer» deshace lo que dice su aviso**, aunque mientras tanto se haya escaneado otra cosa: lo quitado regresa a
  su lugar, entre los mismos renglones, «… al ticket» quita esa pieza y «Ticket vacío» regresa lo de antes; lo escaneado
  después queda arriba. Si el deshacer del ticket completo ya lo deshizo, el aviso se va (no lo hace dos veces). Teclear 0
  también avisa «Quitado del ticket». Con el precio en grande, que es para el cliente, los avisos esperan a que se regrese.
- **TalkBack y el teclado:** cada lectura se anuncia (en Precio, el producto y su precio; en Ticket, lo que se sumó y el
  total; en Conteo, el producto y cuántos van); Buscar dice cuántos encontró y lee los resultados del mejor al peor; los
  avisos duran lo que pida «Tiempo para actuar»; con el menú abierto el foco no sale de él, Esc lo cierra y regresa al
  botón, y el botón enfocado se ve. Con la letra al 200 % la tarjeta de Precio se acomoda y, si no cabe, se desplaza:
  nada desaparece.
- Productos de prueba con nombre y precio (los del prototipo, ficticios), con el mayoreo como lo cobra la caja.
- **Ajustes**, desde el botón de arriba a la izquierda: vibración, bip, linterna automática, «Botón rápido a la
  izquierda», «Volver a ver las pistas» y el mosaico. Las herramientas de medición (el escáner, la sesión de prueba,
  el banco y las pruebas de estrés), que eran cuatro de las cinco pestañas de abajo, bajan a Ajustes ›
  «Herramientas de medición», junto con los contadores del botón rápido.
- Los accesos directos son «Precio», «Ticket» y «Conteo», y abren como el ícono: después de usar uno, el ícono regresa a
  la app abierta en lugar de abrir otra encima. El de «Venta» que ya estaba anclado abre el ticket.
- **El escaneo rápido** (el mosaico) sigue el modo de la app, también si se quedó abierto: cada vez que vuelve (el
  mosaico otra vez, o al encender la pantalla) toma el modo de ese momento y lo de esa apertura empieza de cero. En
  Precio solo enseña lo leído con su nombre y su precio, y nada entra al ticket; TalkBack lo dice cada vez, también si
  es el mismo producto. Con la letra grande sus botones no se encogen.
- **Los contadores del botón rápido** salen con la medición de la sesión de prueba (contadores-rapido.csv).

**Los perfiles de arranque** se volvieron a generar con la 0.3.0 (ver arriba).

## 0.1.0 (sin publicar)

Primera versión de prueba: el escáner solo, sin conexión al POS.

- Lee EAN-13 (también los internos que empiezan con 2), UPC-A, UPC-E, EAN-8, ITF-14, Code 128 y QR con la cámara
  trasera. El motor automático lee primero con zxing-cpp (~0.4 ms por cuadro), luego con el umbral que midió el
  localizador (etiquetas blancas sobre fondo gris) y deja ML Kit de respaldo para lo borroso; también se puede fijar un
  solo motor.
- Guía al personal con una sola indicación a la vez: muévete a un lado, acércate, aléjate, mantén firme, enfocando,
  poca luz o reflejo. Si el código ya se leyó y sigue enfrente, lo dice («Ya leído: retíralo para leerlo otra vez»).
- Confirma cada lectura con vibración, retícula verde y el código en grande; el bip viene apagado y se enciende en
  Ajustes. Valida el dígito verificador y, en los códigos de barras, pide dos lecturas iguales en cuadros seguidos
  (nunca de un solo cuadro; el QR entra de una). El mismo código vuelve a contar cuando sale de la mira medio segundo o
  a los 1.5 s aunque siga enfrente (sostenerlo más lo cuenta otra vez).
- Modo venta (lista con +1, −1 y deshacer) y modo conteo (contador grande).
- Abre rápido: la cámara se enlaza antes de que haya interfaz, sin destello blanco y con un perfil de arranque. El
  mosaico «Escanear» de Ajustes rápidos abre el escaneo rápido sobre la pantalla de bloqueo, sin pedir el PIN; también
  hay accesos directos «Escanear venta» y «Escanear conteo». Al volver a la pestaña del escáner la cámara abre una sola
  vez.
- Sesión de prueba con CSV (lecturas, aperturas y consumo de recursos cada segundo) para la prueba en la tienda, banco
  de pruebas que compara los motores en cada celular y pestaña de estrés (abrir y cerrar 200 veces, ráfagas de zoom y
  linterna, cambio de motor y escaneo continuo con el estado térmico).
- El APK de release sale firmado con la llave del proyecto: se instala encima de la versión anterior.
- No usa la red: sin permisos de Internet ni de estado de red y sin las estadísticas de uso que ML Kit manda a Google.
  Cada APK revisa al armarse que solo pide la cámara y la vibración.
- El banco de pruebas, los carteles del emulador y las pruebas usan solo códigos ficticios (EAN-13 750999…, internos
  299999…, UPC-A 099999…, Code 128 ZZ…), ninguno de un producto real.
- Busca cada lectura en un catálogo de prueba con la regla que usará el servicio del POS: el código tal cual, el UPC-A
  sin el 0 inicial, el EAN-13 que empieza con 0 como UPC-A de 12 y de 11, y el UPC-E expandido; nada más. Da lo mismo
  con ML Kit que con zxing-cpp. Trae un catálogo de ejemplo ficticio; en Ajustes se carga el archivo que exporte el
  dueño, que se copia al celular y no sale de él. La sesión de prueba anota si cada lectura está en el catálogo, por qué
  variante y con qué clave, y el panel de lecturas marca lo que no está.
- Hoja de etiquetas de prueba para imprimir a tamaño real (`./gradlew :nucleo:hojaEtiquetas`): EAN-13, Code 128 y
  EAN-8 ficticios con módulos de 0.25 a 0.5 mm y varias alturas, con su regla de 100 mm y su CSV de catálogo.
- Ficha de la cámara: al primer arranque lee de Camera2 cada lente trasera (la lógica y sus físicas): focal, sensor,
  desde dónde enfoca y si viene calibrado, modos de enfoque, rango de zoom, resoluciones y cuadros por segundo. Dice
  cuánto abarca cada lente donde ya enfoca, cuántos píxeles le tocan a un módulo de 0.33 mm ahí y con qué zoom abre la
  app. Se ve en Ajustes (junto al lente) y sale con la medición de la sesión (ficha-camara.csv).
- Registro por intento: cada intento de la sesión de prueba guarda además el lente, la cámara física, la resolución
  de análisis, los ms por cuadro y a qué distancia enfocaba al leer (solo si la cámara da el enfoque calibrado). Y un
  resumen corto por tanda (cada bloque de condición), en la pestaña Sesión y en resumen.csv al exportar los intentos:
  cuántos leyó bien y a qué distancia, la lectura típica y la p90, lecturas por minuto, falsas (deben ser 0), con y
  sin linterna, y por lente.
- Más resolución: en Ajustes, el análisis a 1080p, 1440p o 4K (el visor se queda en 720p); se analiza solo el plano Y,
  recortado a la franja, y siempre el último cuadro, así que lo que cuesta de más es la franja más grande. Y «Leer
  también girados 90°», para que zxing-cpp pruebe las dos orientaciones de la franja. Las dos vienen apagadas hasta
  medirlas en la tienda; la sesión guarda la resolución de cada intento.
- Lado a lado: un motor más en Ajustes que corre zxing-cpp y ML Kit en cada cuadro sobre la misma franja y lee lo que
  lea cualquiera. Cada intento de la sesión dice, para los cuadros de esa lectura, en cuántos leyó cada motor el código,
  en cuántos leyó otra cosa, a los cuántos ms lo leyó por primera vez y lo que costó por cuadro; el resumen de la tanda
  lo junta por motor y el diagnóstico lo muestra en vivo. Es para comparar los motores con productos reales, no para
  la tienda.
- Luz en la mira: la cámara mide la exposición en el centro de la franja (no con todo el cuadro), siempre, y la vuelve
  a poner después de cada disparo de enfoque; así un código oscuro con el fondo claro no sale quemado ni negro. Se
  apaga en Ajustes para comparar; el diagnóstico dice cuál rige. El enfoque sigue continuo con su disparo al abrir, al
  tocar y cuando un código no se lee, y la linterna a mano (o automática en Ajustes), como antes.
