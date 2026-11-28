package mx.papeleriapos.android.cobros

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mx.papeleriapos.android.catalogo.pesos
import mx.papeleriapos.android.principal.FormaDePago
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * «Lo que cobré» (Este celular): el total del día de lo que cobró este celular en la sucursal en uso, cuántas ventas, por
 * forma de pago y cada venta. Con los días anteriores que guarda el registro. No es el corte: lo dice abajo.
 *
 * @param cajaId la caja de este celular en la sucursal en uso; null sin alta.
 */
@Composable
fun PantallaCobros(registro: RegistroDeCobros, cajaId: String?, sucursal: String?) {
    var dia by rememberSaveable { mutableStateOf<String?>(null) }
    val datos by produceState<Pair<List<String>, ResumenDelDia>?>(null, cajaId, dia) {
        value = if (cajaId == null) null else withContext(Dispatchers.IO) {
            val dias = registro.dias(cajaId)
            dias to registro.resumen(cajaId, dia ?: dias.first())
        }
    }
    when {
        cajaId == null -> Text(
            "Este celular no está dado de alta: lo que cobra se anota por sucursal, en cuanto se da de alta en La conexión.",
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(16.dp),
        )
        else -> datos?.let { (dias, resumen) -> ContenidoCobros(dias, resumen, sucursal, hoy = RegistroDeCobros.dia(System.currentTimeMillis())) { dia = it } }
    }
}

@Composable
fun ContenidoCobros(dias: List<String>, resumen: ResumenDelDia, sucursal: String?, hoy: String, alElegirDia: (String) -> Unit) {
    LazyColumn(Modifier.fillMaxSize().testTag("pantalla-cobros")) {
        item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                if (dias.size > 1) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (d in dias) FilterChip(selected = d == resumen.dia, onClick = { alElegirDia(d) }, label = { Text(nombreDelDia(d, hoy)) }, modifier = Modifier.testTag("dia-$d"))
                    }
                }
                Text(
                    listOfNotNull(nombreDelDia(resumen.dia, hoy), sucursal?.ifBlank { null }).joinToString(" · "),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Text(pesos(resumen.totalCentavos), fontSize = 40.sp, fontWeight = FontWeight.Bold, modifier = Modifier.testTag("cobros-total"))
                Text(
                    if (resumen.ventas == 1) "1 venta" else "${resumen.ventas} ventas",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.testTag("cobros-ventas"),
                )
                for (f in resumen.porForma) {
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(FormaDePago.deNumero(f.forma)?.nombre ?: "Otra", style = MaterialTheme.typography.bodyMedium)
                        Text(pesos(f.montoCentavos), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            HorizontalDivider()
        }
        if (resumen.cobros.isEmpty()) {
            item { Text("Este celular no ha cobrado nada este día.", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(16.dp)) }
        }
        items(resumen.cobros, key = { it.id }) { c ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).testTag("cobro-${c.folio}"), horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f)) {
                    Text("${c.folio.ifBlank { "Sin folio" }} · ${hora(c.hora)}", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        listOfNotNull(
                            c.caja.ifBlank { null },
                            c.formas.mapNotNull { FormaDePago.deNumero(it.forma)?.nombre?.lowercase() }.distinct().joinToString(" y ").ifBlank { null },
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(pesos(c.cobradoCentavos), style = MaterialTheme.typography.bodyLarge)
            }
            HorizontalDivider()
        }
        item {
            Text(
                "Es lo que cobró este celular, no el corte. Cada venta entró al turno de la caja que dice, con su folio, y su efectivo " +
                    "está en el cajón de esa caja. Si después se canceló o se devolvió en una caja, aquí no se ve: el corte de esa caja " +
                    "lo cuenta. Una venta cuya respuesta se perdió y no se volvió a cobrar tampoco se ve.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp).testTag("cobros-nota"),
            )
        }
    }
}

/** «Hoy», «Ayer» o «jue 26 nov». */
fun nombreDelDia(dia: String, hoy: String): String {
    if (dia == hoy) return "Hoy"
    val f = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { timeZone = RegistroDeCobros.ZONA }
    val ms = f.parse(dia)?.time ?: return dia
    val hoyMs = f.parse(hoy)?.time
    if (hoyMs != null && hoyMs - ms in 1..(36L * 60 * 60 * 1000)) return "Ayer"
    return SimpleDateFormat("EEE d MMM", Locale.forLanguageTag("es-MX")).apply { timeZone = RegistroDeCobros.ZONA }.format(Date(ms)).replace(".", "")
}

private fun hora(ms: Long): String = SimpleDateFormat("H:mm", Locale.ROOT).apply { timeZone = RegistroDeCobros.ZONA }.format(Date(ms))
