package mx.papeleriapos.android.principal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mx.papeleriapos.android.caja.CajaParaContarDto
import mx.papeleriapos.android.caja.CanalDeContar
import mx.papeleriapos.android.caja.ConteoMandadoDto
import mx.papeleriapos.android.caja.NoSeMando
import mx.papeleriapos.android.caja.RenglonContado
import mx.papeleriapos.android.caja.SolicitudMandarConteo
import mx.papeleriapos.android.catalogo.CatalogoDeProductos
import mx.papeleriapos.android.lista.ListaLecturas
import mx.papeleriapos.android.lista.Renglon
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/*
 * Mandar el conteo a una caja (docs/celular-como-caja.md del POS, «Mandar un conteo a una caja»). El celular nunca cambia
 * existencias: la lista llega a una caja de la sucursal y ahí quien tiene «Conteo completo de un departamento» la acepta
 * (tal cual o con cambios) o la rechaza. La cantidad de cada renglón es lo que hay en total; lo que no se contó no se manda.
 */

/**
 * Los renglones del conteo como los recibe el POS: cada producto por su variante y presentación de la copia (o, si no la
 * encuentra, por su código), en la presentación con que se escaneó (2 cajas de 12 van como 2000) y con la hora de su último
 * escaneo. Los artículos comunes no son del inventario: no van.
 */
fun renglonesDelConteo(conteo: ListaLecturas, catalogo: CatalogoDeProductos): List<RenglonContado> =
    conteo.renglones.reversed().filter { it.comunCentavos == null }.map { r ->
        val p = catalogo.de(r)
        RenglonContado(
            varianteId = p?.cobro?.presentacion?.varianteId,
            presentacionId = p?.cobro?.presentacion?.id,
            codigo = p?.codigo ?: r.clave ?: r.codigo,
            cantidadMilesimas = r.cantidad * 1000L,
            contadoUtc = utc(r.hora),
        )
    }

/** La hora (ms del reloj de pared) en ISO 8601 y UTC, como la espera el POS. */
fun utc(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

/** Lo más que acepta el POS en una sola lista de conteo (`ApiConteosDelCelular.MaximoRenglones`). */
const val MAX_RENGLONES_CONTEO = 500

/**
 * Parte [renglones] en lotes de hasta [maximo] cuidando que las presentaciones de un mismo producto queden en el mismo lote
 * (dos listas separadas con el mismo producto se reemplazarían en el POS en lugar de sumarse).
 */
internal fun partirConteoEnLotes(renglones: List<RenglonContado>, maximo: Int = MAX_RENGLONES_CONTEO): List<List<RenglonContado>> {
    require(maximo > 0)
    if (renglones.size <= maximo) return listOf(renglones)
    val grupos = LinkedHashMap<String, MutableList<RenglonContado>>()
    renglones.forEachIndexed { indice, r ->
        val clave = r.varianteId ?: r.codigo ?: "#$indice"
        grupos.getOrPut(clave) { ArrayList(1) }.add(r)
    }
    val lotes = ArrayList<List<RenglonContado>>()
    var actual = ArrayList<RenglonContado>(minOf(renglones.size, maximo))
    for (grupo in grupos.values) {
        if (grupo.size > maximo) {
            if (actual.isNotEmpty()) {
                lotes.add(actual)
                actual = ArrayList(minOf(renglones.size, maximo))
            }
            for (parte in grupo.chunked(maximo)) lotes.add(parte)
            continue
        }
        if (actual.size + grupo.size > maximo) {
            lotes.add(actual)
            actual = ArrayList(minOf(renglones.size, maximo))
        }
        actual.addAll(grupo)
    }
    if (actual.isNotEmpty()) lotes.add(actual)
    return lotes
}

/** UUID determinista por lote cuando un conteo de > 500 renglones se parte: reintentar manda los mismos id al POS. */
internal fun idDeLoteDeConteo(baseId: String, indice: Int): String =
    UUID.nameUUIDFromBytes("$baseId:conteo:$indice".toByteArray(Charsets.UTF_8)).toString()

/**
 * El id de la lista que se está mandando, guardado con ella (en el disco: sobrevive a que Android cierre la app). La misma
 * lista mandada otra vez lleva el mismo id (si la respuesta se perdió, el POS no la duplica), en el orden que sea (tocar un
 * renglón lo sube; auditoría 2, A5-03); si la lista cambió, otro: el POS guarda cada lista como llegó.
 * [leer], [guardar] y [borrar]: el id y la firma de la lista con que se dio.
 */
class IdDeConteo(
    private val leer: () -> Pair<String, String>?,
    private val guardar: (id: String, firma: String) -> Unit,
    private val borrar: () -> Unit,
    private val nuevoId: () -> String = { UUID.randomUUID().toString() },
) {
    @Synchronized
    fun de(renglones: List<RenglonContado>): String {
        val firma = renglones.map { "${it.varianteId}|${it.presentacionId}|${it.codigo}|${it.cantidadMilesimas}" }.sorted().joinToString(";")
        leer()?.takeIf { it.second == firma }?.let { return it.first }
        return nuevoId().also { guardar(it, firma) }
    }

    /** La lista ya llegó: la siguiente es otra. */
    @Synchronized
    fun olvidar() = borrar()

    companion object {
        /** En memoria (las pruebas). */
        fun enMemoria(nuevoId: () -> String = { UUID.randomUUID().toString() }): IdDeConteo {
            var guardado: Pair<String, String>? = null
            return IdDeConteo({ guardado }, { id, firma -> guardado = id to firma }, { guardado = null }, nuevoId)
        }
    }
}

/** Lo que enseña «¿A qué caja va el conteo?». [cajas] null mientras se piden. */
data class EstadoMandarConteo(
    val cajas: List<CajaParaContarDto>? = null,
    val elegida: String? = null,
    val mandando: Boolean = false,
    /** Lo que salió mal, en español para enseñarlo tal cual; null si nada. */
    val error: String? = null,
    /** No contestó la caja principal al pedir las cajas: si hay otra sucursal enlazada, se ofrece cambiar a ella. */
    val otraSucursal: Boolean = false,
) {
    val cajaElegida: CajaParaContarDto? get() = cajas?.firstOrNull { it.id == elegida }
    val puedeMandar: Boolean get() = !mandando && cajaElegida?.recibe == true
}

/**
 * La hoja «¿A qué caja va el conteo?»: pide las cajas (con quién atiende o por qué no recibe), deja elegida la última usada
 * si recibe (si no, la única que reciba) y manda. La lista se queda en el celular hasta que el POS la recibe.
 *
 * @param ultima la caja a la que se mandó el último conteo (en el disco); [guardarUltima] la guarda.
 */
class Contador(
    private val canal: CanalDeContar,
    private val alcance: CoroutineScope,
    private val ultima: () -> String?,
    private val guardarUltima: (String) -> Unit,
    private val ids: IdDeConteo,
    private val reloj: () -> Long = System::currentTimeMillis,
) {
    private val _estado = MutableStateFlow(EstadoMandarConteo())
    val estado: StateFlow<EstadoMandarConteo> = _estado.asStateFlow()

    private var trabajo: Job? = null

    /**
     * Al abrir la hoja (y con «Volver a buscar»): pide las cajas. Mientras se manda, nada: la hoja enseña el envío, que sigue
     * aunque se haya cerrado y vuelto a abrir.
     */
    fun cargar() {
        if (_estado.value.mandando) return
        trabajo?.cancel()
        _estado.update { it.copy(cajas = null, error = null, mandando = false, otraSucursal = false) }
        trabajo = alcance.launch {
            try {
                val cajas = canal.cajasParaContar()
                val anterior = _estado.value.elegida ?: ultima()
                val elegida = cajas.firstOrNull { it.id.equals(anterior, ignoreCase = true) && it.recibe }?.id
                    ?: cajas.singleOrNull { it.recibe }?.id
                _estado.value = EstadoMandarConteo(
                    cajas = cajas,
                    elegida = elegida,
                    // Cada caja dice por qué no recibe; sin ninguna, la hoja lo dice abajo.
                    error = if (cajas.isEmpty()) SIN_CAJAS else null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoSeMando) {
                _estado.value = EstadoMandarConteo(cajas = emptyList(), error = e.message, otraSucursal = e.sinRed)
            }
        }
    }

    fun elegir(id: String) = _estado.update { if (it.mandando) it else it.copy(elegida = id, error = null) }

    /**
     * Manda [conteo] a la caja elegida. Si el POS la recibió, [alMandar] con lo que contestó y los renglones que se mandaron
     * (la pantalla quita esos del conteo, salvo los que se volvieron a contar mientras tanto, y lo dice); si no, el error se
     * queda en la hoja y el conteo, en el celular.
     */
    fun mandar(conteo: ListaLecturas, catalogo: CatalogoDeProductos, alMandar: (ConteoMandadoDto, List<Renglon>) -> Unit) {
        val e = _estado.value
        val caja = e.cajaElegida ?: return
        if (!e.puedeMandar) return
        val renglones = renglonesDelConteo(conteo, catalogo)
        if (renglones.isEmpty()) {
            _estado.update { it.copy(error = "El conteo está vacío: escanea lo que vas a contar.") }
            return
        }
        val ahora = reloj()
        // Lo que va, como está ahora en el conteo (los artículos comunes no van).
        val mandados = conteo.renglones.filter { it.comunCentavos == null }
        val baseId = ids.de(renglones)
        val lotes = partirConteoEnLotes(renglones)
        val listaContadoUtc = conteo.renglones.maxOfOrNull { it.hora }?.let(::utc)
        val enviadoUtc = utc(ahora)
        val solicitudes = lotes.mapIndexed { indice, lote ->
            SolicitudMandarConteo(
                id = if (lotes.size == 1) baseId else idDeLoteDeConteo(baseId, indice),
                destino = caja.id,
                // La de la lista (o la más reciente del lote si se partió en varios): cuando se escaneó lo último.
                contadoUtc = if (lotes.size == 1) listaContadoUtc else (lote.mapNotNull { it.contadoUtc }.maxOrNull() ?: listaContadoUtc),
                enviadoUtc = enviadoUtc,
                renglones = lote,
            )
        }
        _estado.update { it.copy(mandando = true, error = null) }
        trabajo = alcance.launch {
            try {
                val respuestas = ArrayList<ConteoMandadoDto>(solicitudes.size)
                for (solicitud in solicitudes) {
                    respuestas.add(canal.mandarConteo(solicitud))
                }
                val r = if (respuestas.size == 1) {
                    respuestas.single()
                } else {
                    respuestas.last().copy(
                        id = baseId,
                        productos = respuestas.sumOf { it.productos },
                        aplicados = respuestas.sumOf { it.aplicados },
                        renglones = respuestas.flatMap { it.renglones },
                    )
                }
                guardarUltima(caja.id)
                ids.olvidar()
                _estado.update { it.copy(mandando = false) }
                alMandar(r, mandados)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: NoSeMando) {
                _estado.update { it.copy(mandando = false, error = ex.message) }
            }
        }
    }

    companion object {
        /** «Conteo mandado a la Caja 2 · 14 productos». */
        fun textoMandado(r: ConteoMandadoDto, renglones: Int): String {
            val n = if (r.productos > 0) r.productos else renglones
            return "Conteo mandado a ${r.caja.ifBlank { "la caja" }} · ${if (n == 1) "1 producto" else "$n productos"}"
        }

        const val SIN_CAJAS = "No hay cajas en esta sucursal que reciban conteos: la caja tiene que haber abierto turno alguna vez."
    }
}
