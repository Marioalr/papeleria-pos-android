package mx.papeleriapos.android.principal

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Print
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import mx.papeleriapos.android.catalogo.pesos
import mx.papeleriapos.android.impresiones.EstadoImpresiones
import mx.papeleriapos.android.impresiones.Impresiones
import mx.papeleriapos.android.impresiones.ImpresionesDelTicket
import mx.papeleriapos.android.impresiones.LoteImpresiones
import mx.papeleriapos.android.impresiones.TarjetaImpresion
import mx.papeleriapos.android.tema.LocalColoresModo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Lo que la hoja de las impresiones le pide a la pantalla. */
class AccionesImpresiones(
    val cargar: () -> Unit = {},
    val tocar: (String) -> Unit = {},
    val elegirLote: (LoteImpresiones) -> Unit = {},
    val filtrar: (String?) -> Unit = {},
    /** «Agregar al ticket» / «Listo»: lo elegido reemplaza a las del ticket. */
    val listo: () -> Unit = {},
    val miniatura: suspend (TarjetaImpresion) -> ImageBitmap? = { null },
)

/**
 * ↖ «Impresiones por cobrar» (docs/propuesta-impresiones.md): las del módulo de la sucursal y la cola de Control Print, como
 * en F2, lo nuevo arriba, en lotes de 2 minutos, dos tarjetas por renglón con la miniatura de la primera hoja. Las fichas
 * por PC salen solo con impresiones de más de una. Lo que F2 no deja cobrar sale apagado con su razón. Nada de costos, ni
 * «No vendida», ni «Cobrar lo que salió»: eso es de la caja.
 */
@Composable
fun HojaImpresiones(estado: EstadoImpresiones, acciones: AccionesImpresiones, ahora: Long = System.currentTimeMillis(), alCerrar: () -> Unit) {
    val color = LocalColoresModo.current.ticket
    var listo by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        // Como «Mandar»: el toque que abrió la hoja no cae en el botón de abajo.
        delay(MS_REBOTE_MANDAR)
        listo = true
    }
    HojaCompleta("hoja-impresiones") {
        BarraHoja("Impresiones por cobrar", if (estado.pc == null) "De todas las PC · lo nuevo arriba" else "De ${estado.pc} · lo nuevo arriba", alCerrar)
        val pcs = estado.pcs
        if (pcs.size > 1) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(selected = estado.pc == null, onClick = { acciones.filtrar(null) }, label = { Text("Todas") }, modifier = Modifier.testTag("pc-todas"))
                for (pc in pcs) FilterChip(selected = estado.pc == pc, onClick = { acciones.filtrar(pc) }, label = { Text(pc) }, modifier = Modifier.testTag("pc-$pc"))
            }
        }
        LazyVerticalGrid(
            GridCells.Fixed(2),
            Modifier.weight(1f).fillMaxWidth().testTag("lista-impresiones"),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            estado.avisoControlPrint?.let { aviso ->
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(aviso, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("aviso-control-print"))
                }
            }
            when {
                estado.error != null -> item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        estado.error,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(vertical = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }.testTag("impresiones-error"),
                    )
                }
                estado.cargando && estado.tarjetas.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                    Text("Buscando las impresiones…", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(vertical = 12.dp).testTag("impresiones-buscando"))
                }
                estado.tarjetas.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                    Text("No hay impresiones por cobrar.", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(vertical = 12.dp).testTag("impresiones-ninguna"))
                }
            }
            for ((i, lote) in estado.lotes.withIndex()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "lote-$i-${lote.tarjetas.first().clave}") {
                    EncabezadoDeLote(lote, estado.elegidas, ahora) { acciones.elegirLote(lote) }
                }
                items(lote.tarjetas, key = { it.clave }) { t ->
                    TarjetaDeImpresion(t, t.clave in estado.elegidas, acciones)
                }
            }
            if (!estado.cargando || estado.error != null) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    TextButton(onClick = acciones.cargar, modifier = Modifier.heightIn(min = 48.dp).testTag("impresiones-actualizar")) { Text("Volver a buscar") }
                }
            }
        }
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).padding(12.dp)) {
                val n = estado.elegidas.size
                val habia = estado.delTicket.isNotEmpty()
                val cambio = estado.elegidas != estado.delTicket
                Button(
                    onClick = acciones.listo,
                    enabled = listo && (cambio || n > 0),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("impresiones-listo"),
                    colors = ButtonDefaults.buttonColors(containerColor = color.color, contentColor = color.enColor),
                ) {
                    Text(
                        when {
                            n == 0 && habia -> "Quitarlas del ticket"
                            n == 0 -> "Elige las que lleva el cliente"
                            habia && !cambio -> "Listo · ${pesos(estado.totalCentavos)}"
                            habia -> "Listo · ${ImpresionesDelTicket.trabajos(n)} · ${pesos(estado.totalCentavos)}"
                            else -> "Agregar ${if (n == 1) "1" else "$n"} al ticket · ${pesos(estado.totalCentavos)}"
                        },
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** «Hoy 14:50 · lote de 2 · $14» con «Elegir los 2» (o «Soltar los 2» con todas elegidas). */
@Composable
private fun EncabezadoDeLote(lote: LoteImpresiones, elegidas: Set<String>, ahora: Long, alElegir: () -> Unit) {
    val elegibles = lote.elegibles
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            listOfNotNull(
                lote.hora?.let { cuando(it, ahora) } ?: "En el ticket",
                if (lote.tarjetas.size > 1) "lote de ${lote.tarjetas.size}" else null,
                if (elegibles.isNotEmpty()) pesos(lote.totalCentavos) else null,
            ).joinToString(" · "),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f),
        )
        if (elegibles.size > 1) {
            val todas = elegibles.all { it.clave in elegidas }
            TextButton(onClick = alElegir, modifier = Modifier.heightIn(min = 48.dp).testTag("lote-${lote.tarjetas.first().clave}")) {
                Text(if (todas) "Soltar los ${elegibles.size}" else "Elegir los ${elegibles.size}")
            }
        }
    }
}

/** Una tarjeta: la miniatura (en gris si es blanco y negro), el título, el detalle y «PC · $precio». */
@Composable
private fun TarjetaDeImpresion(t: TarjetaImpresion, elegida: Boolean, acciones: AccionesImpresiones) {
    val apagada = !t.seElige && !elegida
    val borde = if (elegida) BorderStroke(3.dp, MaterialTheme.colorScheme.primary) else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = !apagada, role = Role.Checkbox, onClickLabel = if (elegida) "Soltar" else "Elegir") { acciones.tocar(t.clave) }
            .semantics {
                selected = elegida
                t.porQueNo?.let { if (!elegida) stateDescription = "apagada: $it" }
            }
            .testTag("impresion-${t.clave}")
            .padding(bottom = 6.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(0.77f) // Carta, de pie.
                .clip(RoundedCornerShape(12.dp))
                .border(borde, RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .alpha(if (apagada) 0.45f else 1f),
            contentAlignment = Alignment.Center,
        ) {
            val imagen by produceState<ImageBitmap?>(null, t.clave) { value = acciones.miniatura(t) }
            val img = imagen
            if (img != null) {
                Image(
                    img,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    colorFilter = if (t.color) null else ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }),
                    modifier = Modifier.fillMaxSize().padding(4.dp),
                )
            } else {
                Icon(Icons.Filled.Print, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(32.dp))
            }
            if (elegida) {
                Box(
                    Modifier.align(Alignment.TopEnd).padding(6.dp).size(28.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(20.dp))
                }
            }
        }
        Spacer(Modifier.width(4.dp))
        Text(t.titulo, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
        if (t.detalle.isNotBlank()) Text(t.detalle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(
            listOfNotNull(t.pc.ifBlank { null }, pesos(t.precioCentavos)).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.SemiBold,
        )
        val nota = t.porQueNo ?: t.aviso ?: t.enTicketDe?.let { "📱 En el ticket de $it" }
        if (nota != null) {
            Text(
                nota,
                style = MaterialTheme.typography.bodySmall,
                color = if (t.porQueNo != null || t.aviso != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("nota-${t.clave}"),
            )
        }
    }
}

/** «Hoy 14:50», «Ayer 18:02» o «jue 26 nov 14:50», en la hora de la tienda. */
internal fun cuando(ms: Long, ahora: Long): String {
    val dia = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { timeZone = Impresiones.ZONA_TIENDA }
    val hora = SimpleDateFormat("H:mm", Locale.ROOT).apply { timeZone = Impresiones.ZONA_TIENDA }.format(Date(ms))
    val d = dia.format(Date(ms))
    return when (d) {
        dia.format(Date(ahora)) -> "Hoy $hora"
        dia.format(Date(ahora - 24L * 60 * 60 * 1000)) -> "Ayer $hora"
        else -> SimpleDateFormat("EEE d MMM", Locale.forLanguageTag("es-MX")).apply { timeZone = Impresiones.ZONA_TIENDA }.format(Date(ms)).replace(".", "") + " $hora"
    }
}

/**
 * El renglón de las impresiones en el ticket: «Impresiones · 2 trabajos» y lo que suman, arriba de los productos. Tocarlo
 * abre la hoja con esas ya elegidas; deslizarlo a la izquierda (o su bote) las quita todas, con «Deshacer».
 */
@Composable
fun RenglonDeImpresiones(impresiones: ImpresionesDelTicket, alTocar: () -> Unit, alQuitar: () -> Unit, modifier: Modifier = Modifier) {
    var arrastre by remember { mutableStateOf(0f) }
    val umbral = with(androidx.compose.ui.platform.LocalDensity.current) { 96.dp.toPx() }
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .graphicsLayerX(arrastre.coerceAtMost(0f))
            .pointerInput(alQuitar) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        if (arrastre < -umbral) alQuitar()
                        arrastre = 0f
                    },
                    onDragCancel = { arrastre = 0f },
                ) { _, dx: Float -> arrastre += dx }
            }
            .clickable(role = Role.Button, onClickLabel = "Elegir las impresiones", onClick = alTocar)
            .padding(start = 16.dp, end = 4.dp)
            .testTag("renglon-impresiones"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Print, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Impresiones · ${ImpresionesDelTicket.trabajos(impresiones.lista.size)}", style = MaterialTheme.typography.bodyLarge, maxLines = 1)
            Text(
                impresiones.lista.joinToString(" · ") { it.titulo },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            pesos(impresiones.totalCentavos),
            style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
            modifier = Modifier.padding(horizontal = 8.dp).testTag("importe-impresiones"),
        )
        androidx.compose.material3.IconButton(onClick = alQuitar, modifier = Modifier.size(48.dp).testTag("quitar-impresiones")) {
            Icon(androidx.compose.material.icons.Icons.Filled.DeleteOutline, contentDescription = "Quitar las impresiones")
        }
    }
}

private fun Modifier.graphicsLayerX(x: Float): Modifier = this.then(Modifier.graphicsLayer { translationX = x })
