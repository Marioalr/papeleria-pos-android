package mx.papeleriapos.android.impresiones

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import mx.papeleriapos.android.caja.JsonDelPos
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/*
 * Las impresiones por cobrar en el celular (docs/propuesta-impresiones.md; docs/celular-como-caja.md del POS, paso 13). Lo
 * que llega del POS: las del módulo de la sucursal y la cola de Control Print, como las ve F2, sin costos. Aquí se juntan en
 * tarjetas y en lotes, se decide cuáles se pueden elegir y se guarda lo que lleva el ticket.
 */

/**
 * Una impresión del módulo de la sucursal (`ImpresionPorCobrarDto` del POS; su costo siempre llega vacío al celular).
 * [tipo]: 0 «Impresion» (desde una PC), 1 «Copia» (del panel) o 2 «Contador» (copias o celular, las contó la impresora).
 * [estado]: 0 «Impreso» o 1 «TerminoConError» (la impresora lo detuvo; se cobra completa: «cobrar solo lo que salió» es de
 * F2). El servicio los manda como número (visto el 2026-11-28; el paso 13 los escribe con su nombre): se leen las dos formas.
 */
@Serializable
data class ImpresionPorCobrarDto(
    val id: String,
    val documento: String = "",
    val pc: String = "",
    /** En hora de la tienda, sin zona («2026-11-28T14:50:12»). */
    val fechaLocal: String = "",
    val paginas: Int = 0,
    val caras: Int = 0,
    val color: Boolean = false,
    val tamano: String = "",
    val precioCentavos: Long = 0,
    val atendio: String? = null,
    val nota: String? = null,
    val tipo: JsonPrimitive? = null,
    val carasContadas: Int? = null,
    val estado: JsonPrimitive? = null,
    val copias: Int = 1,
    val impresora: String? = null,
    val conMiniatura: Boolean = false,
    /** El celular en cuyo ticket va («Celular de Luis»); solo avisa: se elige igual. */
    val enTicketDe: String? = null,
) {
    /** «Impresion», «Copia» o «Contador». */
    val nombreDelTipo: String get() = enumDe(tipo, listOf(TIPO_IMPRESION, "Copia", "Contador"))
    val detenida: Boolean get() = enumDe(estado, listOf("Impreso", "TerminoConError")) == "TerminoConError"
}

/** Un enum del POS como nombre o como número (su posición en [nombres]); sin él, el primero. */
private fun enumDe(valor: JsonPrimitive?, nombres: List<String>): String {
    if (valor == null) return nombres[0]
    valor.intOrNull?.let { return nombres.getOrElse(it) { nombres[0] } }
    return nombres.firstOrNull { it.equals(valor.content, ignoreCase = true) } ?: nombres[0]
}

/** Un trabajo de la cola de Control Print (`TrabajoControlPrintDto`, sin costo): solo se lee. */
@Serializable
data class TrabajoControlPrintDto(
    val id: Long,
    val titulo: String = "",
    val resumen: String = "",
    val horaLocal: String = "",
    val pc: String = "",
    val atendio: String? = null,
    val precioCentavos: Long = 0,
    val especial: String? = null,
    /** La impresora contó menos hojas y nadie lo ha resuelto: no se cobra hasta resolverlo en Control Print. */
    val revisarHojas: String? = null,
    val impresora: String? = null,
    val enTicketDe: String? = null,
)

@Serializable
data class ColaControlPrintDto(
    val configurado: Boolean = false,
    val contesta: Boolean? = null,
    val aviso: String? = null,
    val servidor: String? = null,
    val version: Long = 0,
    val trabajos: List<TrabajoControlPrintDto> = emptyList(),
)

/** `GET /api/cajas/{id}/impresiones`: las dos listas y su [firma] (con la misma, el servicio contesta 204). */
@Serializable
data class ImpresionesDelCelularDto(
    val firma: Long = 0,
    val deLaSucursal: List<ImpresionPorCobrarDto> = emptyList(),
    val controlPrint: ColaControlPrintDto? = null,
)

/** `GET /api/cajas/{id}/impresiones/cuantas`: cuántas faltan cobrar, para el número del botón (sin bajar la lista). */
@Serializable
data class CuantasImpresionesDto(
    val deLaSucursal: Int = 0,
    val deControlPrint: Int = 0,
    val firma: Long = 0,
    val controlPrintConfigurado: Boolean = false,
    val controlPrintContesta: Boolean? = null,
    val controlPrintAviso: String? = null,
) {
    val total: Int get() = deLaSucursal + deControlPrint
}

/** Una de Control Print en el ticket, con el precio que se leyó de su cola (`ImpresionDeControlPrintSolicitada`). */
@Serializable
data class ImpresionDeControlPrintElegida(val id: Long, val precioCentavos: Long)

/** 409 `impresiones` al cobrar: [quitar], las del módulo que ya no están por cobrar. */
@Serializable
data class ImpresionesAlCobrarDto(val mensaje: String = "", val quitar: List<String> = emptyList(), val codigo: String = "")

/** 409 `control-print` al cobrar: [quitar], las que ya no se cobran; [precios], los de ahora. */
@Serializable
data class ControlPrintAlCobrarDto(
    val mensaje: String = "",
    val quitar: List<Long> = emptyList(),
    val precios: List<ImpresionDeControlPrintElegida> = emptyList(),
    val codigo: String = "",
)

const val TIPO_IMPRESION = "Impresion"

/**
 * Una tarjeta de la hoja, de cualquiera de las dos listas. [clave]: única entre las dos («m:<guid>» o «cp:<número>»).
 * [porQueNo]: por qué no se elige en el celular (null: se elige). [aviso]: lo que se dice sin impedir elegirla.
 */
data class TarjetaImpresion(
    val clave: String,
    val titulo: String,
    val detalle: String,
    val pc: String,
    /** Cuándo salió, en ms; null si el POS no lo dijo bien. */
    val hora: Long?,
    val precioCentavos: Long,
    val color: Boolean,
    val conMiniatura: Boolean,
    val porQueNo: String? = null,
    val aviso: String? = null,
    /** El celular en cuyo ticket va, como lo dice el servicio (puede ser este mismo). */
    val enTicketDe: String? = null,
    val delModulo: String? = null,
    val deControlPrint: Long? = null,
) {
    val seElige: Boolean get() = porQueNo == null

    fun enTicket(): ImpresionEnTicket = ImpresionEnTicket(clave, titulo, detalle, pc, precioCentavos, color, conMiniatura, delModulo, deControlPrint)
}

/** Las que salieron a [Impresiones.MS_LOTE] o menos una de la otra, lo nuevo arriba (como F2 y Control Print). */
data class LoteImpresiones(val tarjetas: List<TarjetaImpresion>) {
    val hora: Long? get() = tarjetas.firstOrNull()?.hora
    val totalCentavos: Long get() = tarjetas.filter { it.seElige }.sumOf { it.precioCentavos }
    val elegibles: List<TarjetaImpresion> get() = tarjetas.filter { it.seElige }
}

/** Una impresión que lleva el ticket: lo que se enseña en él y lo que viaja al servicio (el precio lo pone él). */
@Serializable
data class ImpresionEnTicket(
    val clave: String,
    val titulo: String,
    val detalle: String = "",
    val pc: String = "",
    val precioCentavos: Long = 0,
    val color: Boolean = false,
    val conMiniatura: Boolean = false,
    val delModulo: String? = null,
    val deControlPrint: Long? = null,
)

/**
 * Las impresiones del ticket, de la sucursal [cajaId] (la caja de este celular en ella): las de otra no se cobran aquí.
 * Se guardan en el disco con el ticket.
 */
@Serializable
data class ImpresionesDelTicket(val cajaId: String? = null, val lista: List<ImpresionEnTicket> = emptyList()) {
    val vacio: Boolean get() = lista.isEmpty()
    val totalCentavos: Long get() = lista.sumOf { it.precioCentavos }
    val claves: Set<String> get() = lista.mapTo(LinkedHashSet()) { it.clave }

    /** Lo que viaja en `impresiones` (null sin ninguna: un POS anterior no ve el campo). */
    val delModulo: List<String>? get() = lista.mapNotNull { it.delModulo }.ifEmpty { null }

    /** Lo que viaja en `impresionesControlPrint`. */
    val controlPrint: List<ImpresionDeControlPrintElegida>? get() = lista.mapNotNull { i -> i.deControlPrint?.let { ImpresionDeControlPrintElegida(it, i.precioCentavos) } }.ifEmpty { null }

    /** Sin las que el cobro dijo que quitar, y con los precios de ahora de Control Print. */
    fun ajustar(quitarDelModulo: Collection<String> = emptyList(), quitarDeControlPrint: Collection<Long> = emptyList(), precios: List<ImpresionDeControlPrintElegida> = emptyList()): ImpresionesDelTicket {
        val fuera = quitarDelModulo.mapTo(HashSet()) { it.lowercase() }
        val nuevos = precios.associate { it.id to it.precioCentavos }
        return copy(
            lista = lista
                .filterNot { i -> i.delModulo?.lowercase() in fuera || i.deControlPrint in quitarDeControlPrint }
                .map { i -> i.deControlPrint?.let(nuevos::get)?.let { p -> i.copy(precioCentavos = p) } ?: i },
        )
    }

    fun texto(): String = JsonDelPos.encodeToString(serializer(), this)

    companion object {
        val NINGUNA = ImpresionesDelTicket()

        fun deTexto(texto: String?): ImpresionesDelTicket = try {
            texto?.let { JsonDelPos.decodeFromString(serializer(), it) } ?: NINGUNA
        } catch (e: Exception) {
            NINGUNA
        }

        /** «1 trabajo» o «3 trabajos». */
        fun trabajos(n: Int): String = if (n == 1) "1 trabajo" else "$n trabajos"
    }
}

object Impresiones {
    /** Dos minutos, como F2 y Control Print. */
    const val MS_LOTE = 2 * 60_000L

    /** Lo que dice la tarjeta del módulo que la impresora detuvo: se cobra completa en el celular. */
    const val DETENIDA = "La impresora lo detuvo: aquí se cobra completa (lo que salió, en la caja con F2)."

    /** Las dos listas en tarjetas, lo nuevo arriba. Lo que no se cobra en el celular sale con su razón. */
    fun tarjetas(r: ImpresionesDelCelularDto): List<TarjetaImpresion> {
        val delModulo = r.deLaSucursal.map { i ->
            TarjetaImpresion(
                clave = "m:${i.id.lowercase()}",
                titulo = i.documento.ifBlank {
                    when (i.nombreDelTipo) {
                        "Copia" -> "Copias del panel"
                        "Contador" -> "Copias o celular"
                        else -> "Impresión"
                    }
                },
                detalle = listOfNotNull(
                    if (i.paginas == 1) "1 pág" else "${i.paginas} págs",
                    if (i.copias > 1) "× ${i.copias}" else null,
                    if (i.color) "Color" else "B/N",
                    i.tamano.ifBlank { null },
                ).joinToString(" · "),
                pc = i.pc,
                hora = horaLocal(i.fechaLocal),
                precioCentavos = i.precioCentavos,
                color = i.color,
                conMiniatura = i.conMiniatura,
                aviso = if (i.detenida) DETENIDA else null,
                enTicketDe = i.enTicketDe?.ifBlank { null },
                delModulo = i.id,
            )
        }
        val deControlPrint = r.controlPrint?.trabajos.orEmpty().map { t ->
            TarjetaImpresion(
                clave = "cp:${t.id}",
                titulo = "#${t.id} · ${t.titulo}".trimEnd(' ', '·'),
                detalle = t.resumen,
                pc = t.pc,
                hora = horaLocal(t.horaLocal),
                precioCentavos = t.precioCentavos,
                color = t.resumen.contains("Color", ignoreCase = true),
                conMiniatura = true,
                porQueNo = t.revisarHojas?.let { "Revisar hojas: $it. Se resuelve en Control Print." },
                enTicketDe = t.enTicketDe?.ifBlank { null },
                deControlPrint = t.id,
            )
        }
        return (delModulo + deControlPrint).sortedByDescending { it.hora ?: Long.MIN_VALUE }
    }

    /** En lotes: una sigue en el lote si salió a [MS_LOTE] o menos de la anterior (ya vienen de la más nueva). */
    fun lotes(tarjetas: List<TarjetaImpresion>): List<LoteImpresiones> {
        val lotes = ArrayList<MutableList<TarjetaImpresion>>()
        for (t in tarjetas) {
            val actual = lotes.lastOrNull()
            val anterior = actual?.lastOrNull()?.hora
            if (actual != null && anterior != null && t.hora != null && anterior - t.hora <= MS_LOTE) actual.add(t) else lotes.add(mutableListOf(t))
        }
        return lotes.map { LoteImpresiones(it) }
    }

    /** Las PC que imprimieron, para las fichas de arriba (solo con más de una). */
    fun pcs(tarjetas: List<TarjetaImpresion>): List<String> = tarjetas.map { it.pc }.filter { it.isNotBlank() }.distinct().sorted()

    /** «2026-11-28T14:50:12» (a veces con fracción) en hora de la tienda, a ms. */
    fun horaLocal(texto: String, zona: TimeZone = ZONA_TIENDA): Long? {
        if (texto.length < 19) return null
        return try {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply { timeZone = zona }.parse(texto.substring(0, 19))?.time
        } catch (e: ParseException) {
            null
        }
    }

    /** La hora de la tienda: México no cambia de horario desde 2022. */
    val ZONA_TIENDA: TimeZone = TimeZone.getTimeZone("America/Mexico_City")
}
