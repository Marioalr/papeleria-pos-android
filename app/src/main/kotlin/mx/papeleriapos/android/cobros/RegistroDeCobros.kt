package mx.papeleriapos.android.cobros

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import mx.papeleriapos.android.archivo.escribirAtomico
import mx.papeleriapos.android.caja.JsonDelPos
import mx.papeleriapos.android.caja.VentaCobradaDto
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/*
 * Lo que cobró este celular (encargo del POS del 2026-11-28, ~/Documents/TPV/encargo-app-ventas-del-dia-del-celular.md). El
 * celular no tiene turno: lo que cobra entra al turno de una caja de la sucursal, y el servicio no marca la venta con el
 * celular que la cobró. Por eso el registro lo lleva la app: cada cobro que el servicio contestó bien, sin duplicar el mismo Id.
 * No sabe de lo que después se canceló o se devolvió en una caja: es lo que cobró el celular, no el corte.
 */

/** Cuánto se cobró en una forma de pago (0 efectivo, 1 tarjeta, 2 transferencia). */
@Serializable
data class FormaCobrada(val forma: Int, val montoCentavos: Long)

/** Un cobro de este celular, con lo que contestó el servicio y la hora del celular (el servicio no la manda). */
@Serializable
data class CobroDelCelular(
    val id: String,
    val folio: String,
    /** Cuándo se cobró (ms del reloj de pared del celular). */
    val hora: Long,
    /** Lo que se cobró: el total más el redondeo, que es cero desde el 2026-12-05 (antes, en efectivo, al peso). */
    val cobradoCentavos: Long,
    val totalCentavos: Long,
    val formas: List<FormaCobrada>,
    /** En el turno de qué caja entró, y de quién es ese turno. */
    val caja: String,
    val cajero: String,
    val articulos: Double = 0.0,
)

/** Lo de un día: el total, cuántas ventas, por forma de pago y la lista (lo más nuevo arriba). */
data class ResumenDelDia(
    val dia: String,
    val cobros: List<CobroDelCelular>,
) {
    val totalCentavos: Long get() = cobros.sumOf { it.cobradoCentavos }
    val ventas: Int get() = cobros.size

    /** Cada forma de pago con lo cobrado en ella, de la que más a la que menos. */
    val porForma: List<FormaCobrada>
        get() = cobros.flatMap { it.formas }.groupBy { it.forma }
            .map { (forma, l) -> FormaCobrada(forma, l.sumOf { it.montoCentavos }) }
            .sortedByDescending { it.montoCentavos }
}

/**
 * El registro en la memoria privada de la app, uno por sucursal enlazada (`files/cobros/<id de la caja>.json`): sobrevive a
 * las actualizaciones y nunca sale del celular. Se guardan [DIAS] días; lo más viejo se borra al anotar.
 */
class RegistroDeCobros(private val carpeta: File, private val reloj: () -> Long = System::currentTimeMillis) {
    private fun archivo(cajaId: String) = File(carpeta, cajaId.lowercase().filter { it.isLetterOrDigit() || it == '-' }.take(64).ifEmpty { "caja" } + ".json")

    @Synchronized
    fun leer(cajaId: String): List<CobroDelCelular> {
        val f = archivo(cajaId)
        if (!f.isFile) return emptyList()
        return try {
            JsonDelPos.decodeFromString(LISTA, f.readText())
        } catch (e: Exception) {
            // Roto o de otra versión: se empieza de nuevo (no es el corte; el corte está en la caja).
            emptyList()
        }
    }

    /**
     * Anota [venta] en el registro de la sucursal de [cajaId] (el id de la caja de este celular en ella). El mismo Id otra vez
     * (el servicio dijo que ya estaba cobrada) no se anota dos veces. Devuelve si la anotó.
     */
    @Synchronized
    fun anotar(cajaId: String, venta: VentaCobradaDto): Boolean {
        if (venta.id.isBlank()) return false
        val antes = leer(cajaId)
        if (antes.any { it.id.equals(venta.id, ignoreCase = true) }) return false
        val ahora = reloj()
        val nuevo = CobroDelCelular(
            id = venta.id,
            folio = venta.folio,
            hora = ahora,
            cobradoCentavos = venta.cobradoCentavos.takeIf { it > 0 } ?: venta.totalCentavos,
            totalCentavos = venta.totalCentavos,
            formas = venta.cobros.map { FormaCobrada(it.forma, it.montoCentavos) },
            caja = venta.caja,
            cajero = venta.cajero,
            articulos = venta.articulos,
        )
        val desde = ahora - DIAS * 24L * 60 * 60 * 1000
        val quedan = (antes + nuevo).filter { it.hora >= desde }
        try {
            carpeta.mkdirs()
            archivo(cajaId).escribirAtomico(JsonDelPos.encodeToString(LISTA, quedan).toByteArray(Charsets.UTF_8))
        } catch (e: IOException) {
            return false
        }
        return true
    }

    /** Los días con cobros (el de hoy siempre), del más reciente: «2026-11-28». */
    fun dias(cajaId: String): List<String> = (listOf(dia(reloj())) + leer(cajaId).map { dia(it.hora) }).distinct().sortedDescending()

    /** Lo de [dia] (por omisión, hoy en la tienda), lo más nuevo arriba. */
    fun resumen(cajaId: String, dia: String = dia(reloj())): ResumenDelDia =
        ResumenDelDia(dia, leer(cajaId).filter { dia(it.hora) == dia }.sortedByDescending { it.hora })

    companion object {
        const val CARPETA = "cobros"

        /** Lo que se guarda para consultar: hoy y la semana de antes. */
        const val DIAS = 8

        private val LISTA = ListSerializer(CobroDelCelular.serializer())

        /** La hora de la tienda (México no cambia de horario desde 2022): el día no es el de UTC. */
        val ZONA: TimeZone = TimeZone.getTimeZone("America/Mexico_City")

        fun dia(ms: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { timeZone = ZONA }.format(Date(ms))
    }
}
