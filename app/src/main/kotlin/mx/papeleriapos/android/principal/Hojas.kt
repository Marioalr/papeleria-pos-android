package mx.papeleriapos.android.principal

import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PointOfSale
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import mx.papeleriapos.android.botonrapido.SIN_CONEXION_IMPRESIONES
import mx.papeleriapos.android.impresiones.ImpresionesDelTicket
import mx.papeleriapos.android.botonrapido.SIN_CONEXION_MANDAR
import mx.papeleriapos.android.catalogo.ARTICULO_COMUN
import mx.papeleriapos.android.catalogo.cuantosProductos
import mx.papeleriapos.android.catalogo.pzs
import mx.papeleriapos.android.catalogo.CatalogoDeProductos
import mx.papeleriapos.android.catalogo.Producto
import mx.papeleriapos.android.catalogo.cantidadCorta
import mx.papeleriapos.android.catalogo.desdeMayoreo
import mx.papeleriapos.android.catalogo.pesos
import mx.papeleriapos.android.lista.ListaLecturas
import mx.papeleriapos.android.lista.Renglon
import mx.papeleriapos.android.tema.LocalColoresModo

/*
 * Lo que tapa el visor (docs/propuesta-interfaz.md, «Ticket: la preventa» y «Lo que no se escanea: buscar»). Mientras una
 * está abierta las lecturas no cuentan y el escáner no vibra. Van dentro de la ventana (no son diálogos aparte): así el
 * teclado mueve solo la hoja y el visor no cambia de tamaño.
 */

/**
 * Dónde quedó la × de la hoja de encima, respecto a la raíz: el rebote del botón rápido la deja pasar
 * (docs/propuesta-interfaz.md, «Cómo se usa»: «la × de arriba de la hoja sí responde»). La pantalla lo da por hoja.
 */
val LocalZonaCerrarHoja = staticCompositionLocalOf<(Rect) -> Unit> { {} }

/**
 * La barra de arriba de una hoja: la × (que siempre responde), el título y, si hay, una acción a la derecha. Va encima de
 * lo de abajo también para TalkBack: la lista de Buscar, que crece hacia arriba, no le tapa el subtítulo.
 */
@Composable
internal fun BarraHoja(
    titulo: String,
    subtitulo: String? = null,
    alCerrar: () -> Unit,
    /** El subtítulo se anuncia al cambiar (en Buscar, cuántos hay). */
    subtituloVivo: Boolean = false,
    accion: (@Composable () -> Unit)? = null,
) {
    val zona = LocalZonaCerrarHoja.current
    Row(
        Modifier.fillMaxWidth().zIndex(1f).heightIn(min = 56.dp).padding(end = if (accion == null) 16.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = alCerrar,
            modifier = Modifier.size(48.dp).onGloballyPositioned { zona(it.boundsInRoot()) }.testTag("cerrar-hoja"),
        ) {
            Icon(Icons.Filled.Close, contentDescription = "Cerrar")
        }
        Column(Modifier.weight(1f)) {
            Text(titulo, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitulo != null) {
                Text(
                    subtitulo,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (subtituloVivo) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
                )
            }
        }
        accion?.invoke()
    }
}

/** Una hoja a pantalla completa. */
@Composable
internal fun HojaCompleta(etiqueta: String, contenido: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxSize().testTag(etiqueta), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) { contenido() }
    }
}

// ---- Buscar ----

/**
 * El campo va abajo, pegado al teclado, y los resultados encima: el mejor queda junto al campo y junto al pulgar (con el
 * teclado abierto, la mitad de arriba de la pantalla no se alcanza con una mano). En la venta agrega al ticket y en
 * Conteo cuenta. TalkBack no va por la geometría (empezaría por el peor): lee la barra, el campo y luego los resultados
 * del mejor al peor.
 *
 * [huecoArriba]: lo que tapa el aviso que sigue a la vista bajo la barra (p. ej. «… al ticket» y luego ←), como en el
 * ticket completo: la lista empieza abajo de él mientras se ve, para que no tape los resultados de arriba.
 */
@Composable
fun HojaBuscar(
    modo: ModoApp,
    /** Para volver a buscar cuando llegan los productos. */
    catalogo: CatalogoDeProductos?,
    buscar: (String) -> List<Producto>,
    alElegir: (Producto, texto: String) -> Unit,
    huecoArriba: Dp = 0.dp,
    alCerrar: () -> Unit,
) {
    var texto by rememberSaveable { mutableStateOf("") }
    val resultados = remember(texto, catalogo) { buscar(texto) }
    val foco = remember { FocusRequester() }
    val titulo = when (modo) {
        ModoApp.VENTA -> "Agregar al ticket"
        ModoApp.CONTEO -> "Contar un producto"
    }
    HojaCompleta("hoja-buscar") {
        val cuantos = when {
            texto.isEmpty() -> "Los rápidos y lo más vendido"
            resultados.size == 1 -> "1 encontrado"
            else -> "${resultados.size} encontrados"
        }
        BarraHoja(titulo, cuantos, alCerrar, subtituloVivo = true)
        LazyColumn(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(top = huecoArriba)
                .testTag("resultados-buscar")
                // Después del campo, aunque se dibuje encima de él.
                .semantics {
                    isTraversalGroup = true
                    traversalIndex = 1f
                },
            reverseLayout = true,
        ) {
            itemsIndexed(resultados, key = { _, p -> p.clave }) { i, p -> Resultado(p, modo, lugar = i) { alElegir(p, texto) } }
        }
        if (catalogo != null && resultados.isEmpty()) {
            Text(
                "Nada con «$texto». Prueba con un pedazo de palabra.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp).semantics { traversalIndex = 1f },
            )
        }
        OutlinedTextField(
            value = texto,
            onValueChange = { texto = it },
            singleLine = true,
            placeholder = { Text("Nombre o código: «lus az»") },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            trailingIcon = {
                if (texto.isNotEmpty()) {
                    IconButton(onClick = { texto = "" }) { Icon(Icons.Filled.Close, contentDescription = "Borrar lo escrito") }
                }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { resultados.firstOrNull()?.let { alElegir(it, texto) } }),
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .imePadding()
                .padding(12.dp)
                .focusRequester(foco)
                // TalkBack lo dice al llegar al campo: cuántos encontró. Lo siguiente que lee es el mejor.
                .semantics { stateDescription = cuantos }
                .testTag("campo-buscar"),
        )
    }
    LaunchedEffect(Unit) { runCatching { foco.requestFocus() } }
}

/** [lugar]: 0 el mejor. La lista va de abajo hacia arriba; para TalkBack va del mejor al peor. */
@Composable
private fun Resultado(p: Producto, modo: ModoApp, lugar: Int, alTocar: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .semantics { traversalIndex = lugar.toFloat() }
            .clickable(role = Role.Button, onClick = alTocar)
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .testTag("resultado-${p.clave}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(p.nombre, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val existencia = if (modo == ModoApp.CONTEO || p.existencia == null) null else "existencia ${cantidadCorta(p.existencia)}"
            Text(
                listOfNotNull(detalleCorto(p).ifBlank { null }, existencia).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(pesos(p.precio), style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
            p.mayoreo?.let {
                Text("desde ${it.desde}: ${pesos(it.centavos)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

// ---- La cantidad ----

/** El teclado de números para un renglón: «20» copias. Teclas de 52 dp, a la altura del pulgar. */
@Composable
fun HojaCantidad(renglon: Renglon, producto: Producto?, alListo: (Int) -> Unit, alCerrar: () -> Unit) {
    var tecleado by rememberSaveable(renglon.id) { mutableStateOf("") }
    val numero = tecleado.toIntOrNull()
    Box(Modifier.fillMaxSize()) {
        // El velo y la hoja son hermanos: un toque en la hoja no le llega al velo (que cierra). Para TalkBack no es un botón
        // (sería uno sin nombre, de media pantalla, y el primero): la × de la hoja ya cierra.
        Box(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.4f))
                .pointerInput(Unit) { detectTapGestures { alCerrar() } }
                .testTag("velo-cantidad"),
        )
        Surface(
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().testTag("hoja-cantidad"),
        ) {
            Column(Modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(bottom = 8.dp)) {
                val van = if (renglon.cantidad == 1) "Va 1" else "Van ${renglon.cantidad}"
                BarraHoja(producto?.nombre ?: renglon.codigo, "$van: teclea cuántos lleva", alCerrar)
                Text(
                    tecleado.ifEmpty { renglon.cantidad.toString() },
                    fontSize = 48.sp,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.displayMedium.copy(fontFeatureSettings = "tnum"),
                    color = if (tecleado.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    // Lo tecleado se anuncia con cada tecla.
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).semantics {
                        contentDescription = "Cantidad: ${tecleado.ifEmpty { renglon.cantidad.toString() }}"
                        liveRegion = LiveRegionMode.Polite
                    },
                )
                val filas = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("⌫", "0", "Listo"))
                for (fila in filas) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (t in fila) {
                            val modifier = Modifier.weight(1f).height(52.dp)
                            when (t) {
                                "⌫" -> OutlinedButton(onClick = { tecleado = tecleado.dropLast(1) }, modifier = modifier) {
                                    Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = "Borrar")
                                }
                                "Listo" -> Button(
                                    onClick = { numero?.let(alListo) ?: alCerrar() },
                                    modifier = modifier.testTag("cantidad-listo"),
                                ) { Text(if (numero == 0) "Quitar" else "Listo") }
                                else -> OutlinedButton(
                                    onClick = { if (tecleado.length < MAXIMO_DIGITOS) tecleado = (tecleado + t).trimStart('0').ifEmpty { "0" } },
                                    modifier = modifier.testTag("tecla-$t"),
                                ) { Text(t, fontSize = 22.sp) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Más de 9999 en un renglón es un error de dedo. */
private const val MAXIMO_DIGITOS = 4

// ---- El ticket completo ----

class AccionesTicket(
    val masUno: (Long) -> Unit,
    val menosUno: (Long) -> Unit,
    val teclearCantidad: (Long) -> Unit,
    val buscar: () -> Unit,
    val empezarOtro: () -> Unit,
    val deshacer: () -> Unit,
    /** «Mandar a una caja»: abre «¿A qué caja?». */
    val mandar: () -> Unit = {},
    /** «Impresiones» (y tocar su renglón): la hoja de las impresiones por cobrar. */
    val impresiones: () -> Unit = {},
    val quitarImpresiones: () -> Unit = {},
)

/**
 * El ticket entero (jalar el asidero o tocar el encabezado), como el del prototipo: todos los renglones con − y + e
 * importe, «Buscar» e «Impresiones» abajo de ellos, deshacer arriba, el total, «Mandar a una caja» (el botón principal,
 * en el color del modo) y «Empezar otro ticket». Lo apagado se ve en su lugar, con su razón: «Mandar» sin alta o con
 * un código que la caja no conoce ([razonMandar]); «Impresiones», sin alta; arriba, el renglón de las impresiones del ticket. Lo que se abre desde aquí (la
 * cantidad, Buscar, «¿A qué caja?») regresa aquí al cerrarse.
 *
 * [huecoArriba]: lo que tapa el aviso que sale encima, bajo la barra («Quitado del ticket», «… al ticket»). La lista
 * empieza abajo de él mientras se ve (también desplazada: no es un relleno de su contenido), para que un toque al − o al
 * + del primer renglón no le caiga al «Deshacer» del aviso, que haría lo contrario.
 */
@Composable
fun HojaTicket(
    ticket: ListaLecturas,
    catalogo: CatalogoDeProductos?,
    acciones: AccionesTicket,
    huecoArriba: Dp = 0.dp,
    razonMandar: String? = SIN_CONEXION_MANDAR,
    impresiones: ImpresionesDelTicket = ImpresionesDelTicket.NINGUNA,
    /** Sin alta, «Impresiones» sale apagada con su razón. */
    conAlta: Boolean = false,
    alCerrar: () -> Unit,
) {
    val color = LocalColoresModo.current.ticket
    val cargando = catalogo == null
    val vacio = ticket.renglones.isEmpty() && impresiones.vacio
    // Las razones de lo apagado: las mismas de «Cobrar» en la pantalla principal.
    val razonDeMandar = if (vacio) TICKET_VACIO else razonMandar
    HojaCompleta("hoja-ticket") {
        BarraHoja("Ticket · ${ticket.total} art.", "Los precios los pone la caja al recibirlo", alCerrar) {
            IconButton(onClick = acciones.deshacer, enabled = ticket.puedeDeshacer, modifier = Modifier.size(48.dp).testTag("deshacer-ticket")) {
                Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Deshacer lo último")
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(top = huecoArriba).testTag("lista-ticket")) {
            if (!impresiones.vacio) {
                item(key = "impresiones") { RenglonDeImpresiones(impresiones, acciones.impresiones, acciones.quitarImpresiones) }
            }
            if (vacio) {
                item {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                        Text("El ticket está vacío", style = MaterialTheme.typography.titleMedium)
                        Text("Regresa al escáner y escanea lo que lleva el cliente.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            items(ticket.renglones, key = { it.id }) { r -> RenglonDelTicket(r, catalogo?.de(r), cargando, acciones) }
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = acciones.buscar, modifier = Modifier.heightIn(min = 48.dp).testTag("buscar-ticket")) {
                            Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Buscar", maxLines = 1)
                        }
                        FilledTonalButton(
                            onClick = acciones.impresiones,
                            enabled = conAlta,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .semantics { if (!conAlta) stateDescription = "apagada: $SIN_CONEXION_IMPRESIONES" }
                                .testTag("impresiones-ticket"),
                        ) {
                            Icon(Icons.Filled.Print, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Impresiones", maxLines = 1)
                        }
                    }
                    if (!conAlta) RazonApagada(SIN_CONEXION_IMPRESIONES)
                }
            }
        }
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Total", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Text(
                        if (cargando && ticket.renglones.isNotEmpty()) "…" else pesos(totalDe(ticket, catalogo) + impresiones.totalCentavos),
                        fontSize = 24.sp,
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                    )
                }
                Button(
                    onClick = acciones.mandar,
                    enabled = razonDeMandar == null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .semantics { razonDeMandar?.let { stateDescription = "apagada: $it" } }
                        .testTag("mandar-ticket"),
                    colors = ButtonDefaults.buttonColors(containerColor = color.color, contentColor = color.enColor),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Mandar a una caja", maxLines = 1)
                }
                razonDeMandar?.let { RazonApagada(it) }
                OutlinedButton(
                    onClick = acciones.empezarOtro,
                    enabled = !vacio,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("empezar-otro"),
                ) {
                    Icon(Icons.Filled.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Empezar otro ticket", maxLines = 1)
                }
            }
        }
    }
}

/** Un renglón del ticket completo, con − (en 1, el bote), la cantidad (se toca para teclearla) y +. */
@Composable
private fun RenglonDelTicket(r: Renglon, p: Producto?, cargando: Boolean, acciones: AccionesTicket) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                p?.nombre ?: if (cargando) r.codigo else "Código sin producto",
                style = MaterialTheme.typography.bodyLarge,
                color = if (p == null && !cargando) MaterialTheme.colorScheme.error else Color.Unspecified,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(detalleDe(r, p, cargando), style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(onClick = { acciones.menosUno(r.id) }, modifier = Modifier.size(48.dp)) {
            Icon(if (r.cantidad == 1) Icons.Filled.DeleteOutline else Icons.Filled.Remove, contentDescription = if (r.cantidad == 1) "Quitar" else "Uno menos")
        }
        Text(
            r.cantidad.toString(),
            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
            textAlign = TextAlign.Center,
            modifier = Modifier
                .widthIn(min = 44.dp)
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button, onClickLabel = "Teclear la cantidad") { acciones.teclearCantidad(r.id) }
                .padding(top = 12.dp),
        )
        IconButton(onClick = { acciones.masUno(r.id) }, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Filled.Add, contentDescription = "Uno más")
        }
    }
}

/** La razón de lo apagado, abajo de su botón (TalkBack la lee en el botón: «apagada: …»). */
@Composable
private fun RazonApagada(texto: String) {
    Text(texto, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.semantics { hideFromAccessibility() })
}

// ---- El artículo común ----

/** Lo más que se teclea de pesos en un artículo común: más de 99,999 es un error de dedo. */
private const val MAXIMO_PESOS = 5

/** Lo tecleado («15», «2.5», «.50») en centavos; 0 si todavía no es un precio. */
internal fun centavosDe(tecleado: String): Long {
    val (pesos, centavos) = tecleado.split('.', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
    return (pesos.toLongOrNull() ?: 0L) * 100 + (centavos.padEnd(2, '0').take(2).toLongOrNull() ?: 0L)
}

/** Lo tecleado más [tecla] (un dígito o el punto), o lo mismo si no cabe: un solo punto, dos decimales, cinco cifras de pesos. */
internal fun teclearPrecio(tecleado: String, tecla: String): String {
    val punto = tecleado.indexOf('.')
    return when {
        tecla == "." -> if (punto >= 0) tecleado else tecleado.ifEmpty { "0" } + "."
        punto >= 0 -> if (tecleado.length - punto > 2) tecleado else tecleado + tecla
        tecleado == "0" -> tecla
        tecleado.length >= MAXIMO_PESOS -> tecleado
        else -> tecleado + tecla
    }
}

/**
 * El precio a mano de un artículo común (0.5), como el Ctrl+P de la caja: lo que no está en el catálogo y se cobra de
 * todos modos, sin tocar el inventario. Entra al ticket como «Artículo común», con una pieza; la cantidad se cambia en su
 * tarjeta, como la de cualquier renglón.
 */
@Composable
fun HojaComun(alListo: (centavos: Long) -> Unit, alCerrar: () -> Unit) {
    var tecleado by rememberSaveable { mutableStateOf("") }
    val centavos = centavosDe(tecleado)
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.4f))
                .pointerInput(Unit) { detectTapGestures { alCerrar() } }
                .testTag("velo-comun"),
        )
        Surface(
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().testTag("hoja-comun"),
        ) {
            Column(Modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(bottom = 8.dp)) {
                BarraHoja(ARTICULO_COMUN, "Teclea el precio: entra al ticket sin tocar el inventario", alCerrar)
                Text(
                    "$" + tecleado.ifEmpty { "0" },
                    fontSize = 48.sp,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.displayMedium.copy(fontFeatureSettings = "tnum"),
                    color = if (centavos == 0L) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).semantics {
                        contentDescription = "Precio: ${pesos(centavos)}"
                        liveRegion = LiveRegionMode.Polite
                    }.testTag("precio-comun"),
                )
                TeclasDePrecio(tecleado) { tecleado = it }
                Button(
                    onClick = { alListo(centavos) },
                    enabled = centavos > 0,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).heightIn(min = 56.dp).testTag("comun-listo"),
                ) { Text(if (centavos > 0) "Agregar al ticket · ${pesos(centavos)}" else "Agregar al ticket", maxLines = 1) }
            }
        }
    }
}

/** Las teclas de un precio en pesos (con punto para los centavos), de 52 dp, a la altura del pulgar. */
@Composable
internal fun TeclasDePrecio(tecleado: String, alCambiar: (String) -> Unit) {
    val filas = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf(".", "0", "⌫"))
    for (fila in filas) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (t in fila) {
                val modifier = Modifier.weight(1f).height(52.dp)
                if (t == "⌫") {
                    OutlinedButton(onClick = { alCambiar(tecleado.dropLast(1)) }, modifier = modifier.testTag("tecla-borrar")) {
                        Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = "Borrar")
                    }
                } else {
                    OutlinedButton(
                        onClick = { alCambiar(teclearPrecio(tecleado, t)) },
                        modifier = modifier
                            .semantics { if (t == ".") contentDescription = "Punto" }
                            .testTag(if (t == ".") "tecla-punto" else "tecla-$t"),
                    ) { Text(t, fontSize = 22.sp) }
                }
            }
        }
    }
}

// ---- Este celular: el menú de arriba a la izquierda ----

/** Lo que abre cada renglón de «Este celular». */
class AccionesMenu(
    /** Entrar a contar (o seguir contando). */
    val contar: () -> Unit = {},
    /** Salir del conteo: lo contado se queda guardado. */
    val vender: () -> Unit = {},
    val otroConteo: () -> Unit = {},
    val actualizar: () -> Unit = {},
    /** «Fotos de productos»: tomar o elegir la foto de cada uno. */
    val fotos: () -> Unit = {},
    /** «Conteos mandados»: cómo va en la caja cada lista que se mandó. */
    val conteos: () -> Unit = {},
    /** «Lo que cobré»: el total del día de lo que cobró este celular. */
    val cobros: () -> Unit = {},
    val conexion: () -> Unit = {},
    val ajustes: () -> Unit = {},
)

/**
 * «Este celular» (0.5): lo que no es vender. Conteo salió de la barra de abajo: es una tarea aparte, que se empieza y se
 * deja aquí. Lo demás son las otras pantallas: actualizar la app, la conexión con la caja principal y Ajustes.
 *
 * @param contadas Las piezas del conteo guardado: con ellas, «Seguir contando» y «Empezar otro conteo».
 * @param productos Los productos distintos de ese conteo: «Seguir contando · 3 pzs · 2 productos».
 * @param version La instalada, como la dice Ajustes.
 * @param conexion Cómo está la conexión, en una línea.
 */
@Composable
fun HojaMenu(modo: ModoApp, contadas: Int, productos: Int = 0, version: String, conexion: String, acciones: AccionesMenu, alCerrar: () -> Unit) {
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.4f))
                .pointerInput(Unit) { detectTapGestures { alCerrar() } }
                .testTag("velo-menu"),
        )
        Surface(
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().testTag("hoja-menu"),
        ) {
            // Con la letra grande no caben todas: se desplaza.
            Column(Modifier.windowInsetsPadding(WindowInsets.navigationBars).verticalScroll(rememberScrollState()).padding(bottom = 8.dp)) {
                BarraHoja("Este celular", null, alCerrar)
                if (modo == ModoApp.CONTEO) {
                    OpcionDelMenu(Icons.Filled.PointOfSale, "Volver a vender", "Lo contado se queda guardado", "menu-vender", acciones.vender)
                } else {
                    OpcionDelMenu(
                        Icons.Filled.Inventory2, "Contar inventario",
                        if (contadas > 0) "Seguir contando · ${pzs(contadas)}" + if (productos > 0) " · ${cuantosProductos(productos)}" else "" else "El escáner cuenta piezas en lugar de vender",
                        "menu-contar", acciones.contar,
                    )
                }
                OpcionDelMenu(Icons.Filled.PointOfSale, "Lo que cobré hoy", "El total del día y cada venta que cobró este celular", "menu-cobros", acciones.cobros)
                OpcionDelMenu(Icons.AutoMirrored.Filled.ListAlt, "Conteos mandados", "Cómo va en la caja cada lista que mandaste", "menu-conteos", acciones.conteos)
                if (contadas > 0) {
                    OpcionDelMenu(Icons.Filled.RestartAlt, "Empezar otro conteo", "Vacía lo contado; se puede deshacer", "menu-otro-conteo", acciones.otroConteo)
                }
                OpcionDelMenu(Icons.Filled.PhotoCamera, "Fotos de productos", "Tomar o elegir la foto de cada producto", "menu-fotos", acciones.fotos)
                OpcionDelMenu(Icons.Filled.SystemUpdate, "Actualizar la app", "Instalada: $version", "menu-actualizar", acciones.actualizar)
                OpcionDelMenu(Icons.Filled.Wifi, "La conexión", conexion, "menu-conexion", acciones.conexion)
                OpcionDelMenu(Icons.Filled.Settings, "Ajustes", "Vibración, linterna, mano izquierda y herramientas de medición", "menu-ajustes", acciones.ajustes)
            }
        }
    }
}

@Composable
private fun OpcionDelMenu(icono: ImageVector, titulo: String, detalle: String, etiqueta: String, alTocar: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClick = alTocar)
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .testTag(etiqueta),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icono, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(titulo, style = MaterialTheme.typography.bodyLarge)
            Text(detalle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

// ---- Enseñar al cliente ----

/** El nombre y el precio a pantalla completa, para voltear el celular. Se toca para regresar. */
@Composable
fun PrecioGrande(p: Producto, alCerrar: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxSize().clickable(role = Role.Button, onClickLabel = "Regresar", onClick = alCerrar).testTag("precio-grande"),
    ) {
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(p.nombre, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
            Text(
                pesos(p.precio),
                fontSize = 72.sp,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.displayLarge.copy(fontFeatureSettings = "tnum"),
                modifier = Modifier.padding(vertical = 12.dp),
            )
            desdeMayoreo(p)?.let { Text(it, style = MaterialTheme.typography.headlineSmall) }
            p.promocion?.let { Text(it, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp)) }
            Spacer(Modifier.height(32.dp))
            TextButton(onClick = alCerrar) { Text("Toca para regresar") }
        }
    }
}

// ---- ¿A qué caja? ----

/** Por 300 ms desde que se abre, «Mandar» no acepta el toque: el que suelta el gesto ↑ cae justo donde queda. */
const val MS_REBOTE_MANDAR = 300L

/**
 * «¿A qué caja?» (docs/propuesta-interfaz.md, «Mandar a una caja»): cada caja con quién atiende y cuántos tickets esperan;
 * la que no tiene la venta abierta sale apagada, con su razón. La última usada ya viene elegida, así que casi siempre es
 * tocar «Mandar». Lo que sale mal se dice aquí, en español, y el ticket se queda en el celular.
 */
@Composable
fun HojaMandar(
    estado: EstadoMandar,
    ticket: ListaLecturas,
    catalogo: CatalogoDeProductos?,
    alCargar: () -> Unit,
    alElegir: (String) -> Unit,
    alMandar: () -> Unit,
    /** «¿Estás en Sucursal 2? Cambiar» ([BotonesOtraSucursal]), cuando no contestó la caja principal. */
    otraSucursal: @Composable () -> Unit = {},
    alCerrar: () -> Unit,
) {
    val color = LocalColoresModo.current.ticket
    var listo by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        alCargar()
        delay(MS_REBOTE_MANDAR)
        listo = true
    }
    HojaCompleta("hoja-mandar") {
        BarraHoja("¿A qué caja?", "Ticket · ${ticket.total} art. · ${pesos(totalDe(ticket, catalogo))}", alCerrar)
        val cajas = estado.cajas
        Column(Modifier.weight(1f).fillMaxWidth().selectableGroup().padding(horizontal = 4.dp)) {
            when {
                cajas == null -> Text(
                    "Buscando las cajas…",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(16.dp).testTag("mandar-buscando"),
                )
                cajas.isEmpty() && estado.error == null -> Text(
                    "No hay cajas con turno en esta sucursal: la caja tiene que haber vendido alguna vez.",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(16.dp),
                )
                else -> for (c in cajas) {
                    val detalle = when {
                        !c.recibe -> "Sin la venta abierta: que entren a vender ahí."
                        else -> listOfNotNull(
                            c.atiende?.let { "Atiende $it" },
                            c.esperan?.let { if (it == 1) "1 ticket en espera" else "$it tickets en espera" },
                        ).joinToString(" · ").ifEmpty { "Lista para recibir" }
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 64.dp)
                            .selectable(selected = c.id == estado.elegida, enabled = c.recibe && !estado.mandando, role = Role.RadioButton) { alElegir(c.id) }
                            .padding(horizontal = 12.dp)
                            .testTag("caja-${c.serie}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = c.id == estado.elegida, onClick = null, enabled = c.recibe)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(c.nombre, style = MaterialTheme.typography.bodyLarge, color = if (c.recibe) Color.Unspecified else MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(detalle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            if (cajas != null) {
                TextButton(onClick = alCargar, enabled = !estado.mandando, modifier = Modifier.padding(horizontal = 8.dp).heightIn(min = 48.dp).testTag("mandar-actualizar")) {
                    Text("Volver a buscar")
                }
            }
        }
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                estado.error?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("mandar-error"),
                    )
                }
                if (estado.otraSucursal && !estado.mandando) otraSucursal()
                val elegida = estado.cajaElegida
                Button(
                    onClick = alMandar,
                    enabled = listo && estado.puedeMandar && catalogo != null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("mandar-a-la-caja"),
                    colors = ButtonDefaults.buttonColors(containerColor = color.color, contentColor = color.enColor),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            estado.mandando -> "Mandando…"
                            elegida != null -> "Mandar a ${elegida.nombre}"
                            else -> "Mandar"
                        },
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
