package mx.papeleriapos.android.impresiones

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mx.papeleriapos.android.caja.CanalDeImpresiones
import mx.papeleriapos.android.caja.NoSeMando

/** Lo que enseña la hoja «Impresiones por cobrar». */
data class EstadoImpresiones(
    val cargando: Boolean = true,
    /** Por qué no llegó la lista, para enseñarlo tal cual; null si llegó. */
    val error: String? = null,
    val tarjetas: List<TarjetaImpresion> = emptyList(),
    /** Control Print está configurado y no contesta (o falta algo): sus tarjetas pueden no estar. */
    val avisoControlPrint: String? = null,
    /** Lo elegido, por [TarjetaImpresion.clave]. */
    val elegidas: Set<String> = emptySet(),
    /** Las que ya llevaba el ticket al abrir: con ellas, el botón dice «Listo» y no «Agregar». */
    val delTicket: Set<String> = emptySet(),
    /** La ficha de arriba: solo las de esa PC; null, todas. */
    val pc: String? = null,
) {
    val pcs: List<String> get() = Impresiones.pcs(tarjetas)
    val visibles: List<TarjetaImpresion> get() = if (pc == null) tarjetas else tarjetas.filter { it.pc == pc }
    val lotes: List<LoteImpresiones> get() = Impresiones.lotes(visibles)
    val elegidasEnOrden: List<TarjetaImpresion> get() = tarjetas.filter { it.clave in elegidas }
    val totalCentavos: Long get() = elegidasEnOrden.sumOf { it.precioCentavos }
}

/**
 * La hoja de ↖ «Impresiones»: al abrirse (y con «Volver a buscar») pide lo que falta cobrar, nunca sola. Con la firma de la
 * última lista, el servicio contesta que no cambió y no la vuelve a mandar. Se eligen tocándolas o por lote; las del ticket
 * salen ya elegidas.
 *
 * @param cajaId la caja de este celular en la sucursal en uso: lo elegido es de esa sucursal.
 */
class ElegirImpresiones(
    private val canal: CanalDeImpresiones,
    private val alcance: CoroutineScope,
    private val cajaId: () -> String?,
    private val cronometro: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    private val _estado = MutableStateFlow(EstadoImpresiones())
    val estado: StateFlow<EstadoImpresiones> = _estado.asStateFlow()

    private var trabajo: Job? = null

    /** Cuántas faltan cobrar en la sucursal en uso (el número de ↖); null si no se sabe. */
    private val _cuantas = MutableStateFlow<Int?>(null)
    val cuantas: StateFlow<Int?> = _cuantas.asStateFlow()

    /** De qué sucursal es [cuantas] y cuándo se preguntó (ms del cronómetro). */
    private var cuantasDe: String? = null
    private var preguntadas = Long.MIN_VALUE / 2
    private var contando: Job? = null

    /** La última lista que llegó, de qué sucursal, y su firma. */
    private var ultima: Triple<String?, Long, ImpresionesDelCelularDto>? = null

    /** Lo del ticket al abrir (lo que ya no está por cobrar se enseña igual, para poder quitarlo). */
    private var delTicket: ImpresionesDelTicket = ImpresionesDelTicket.NINGUNA

    private val miniaturas = object : LinkedHashMap<String, ImageBitmap?>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap?>?) = size > MAXIMO_MINIATURAS
    }

    /**
     * Al abrir el botón rápido (con un toque o al empezar el gesto): cuántas faltan cobrar, para «Impresiones · 4». Nunca
     * sola ni periódica; si se preguntó hace menos de [MS_ENTRE_CUENTAS], no se vuelve a preguntar. Sin red, sin número.
     */
    fun contar() {
        val caja = cajaId() ?: run { _cuantas.value = null; return }
        if (!caja.equals(cuantasDe, ignoreCase = true)) _cuantas.value = null
        val ahora = cronometro()
        if (contando?.isActive == true || (caja.equals(cuantasDe, ignoreCase = true) && ahora - preguntadas < MS_ENTRE_CUENTAS)) return
        preguntadas = ahora
        contando = alcance.launch {
            val n = try {
                canal.cuantasPorCobrar()?.total
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoSeMando) {
                null
            }
            cuantasDe = caja
            _cuantas.value = n
        }
    }

    /** Al abrir la hoja: lo del ticket ya elegido (si es de esta sucursal) y la lista de ahora. */
    fun abrir(ticket: ImpresionesDelTicket) {
        val caja = cajaId()
        delTicket = ticket.takeIf { it.cajaId.equals(caja, ignoreCase = true) } ?: ImpresionesDelTicket.NINGUNA
        val claves = delTicket.claves
        _estado.value = EstadoImpresiones(elegidas = claves, delTicket = claves)
        cargar()
    }

    /** «Volver a buscar». */
    fun cargar() {
        trabajo?.cancel()
        _estado.update { it.copy(cargando = true, error = null) }
        val caja = cajaId()
        val antes = ultima?.takeIf { it.first.equals(caja, ignoreCase = true) }
        trabajo = alcance.launch {
            try {
                val r = canal.impresionesPorCobrar(antes?.second) ?: antes?.third ?: throw NoSeMando("La caja principal no mandó la lista.")
                ultima = Triple(caja, r.firma, r)
                val deAhora = Impresiones.tarjetas(r)
                // La lista recién leída también dice cuántas faltan (el número del botón).
                cuantasDe = caja
                preguntadas = cronometro()
                _cuantas.value = deAhora.size
                val tarjetas = conLasDelTicket(deAhora)
                val cola = r.controlPrint
                _estado.update { e ->
                    e.copy(
                        cargando = false,
                        tarjetas = tarjetas,
                        avisoControlPrint = cola?.takeIf { it.configurado && it.contesta == false }?.let { it.aviso ?: "Control Print no contesta: sus impresiones no están en la lista." },
                        // Lo elegido que ya no está (y no venía del ticket) se suelta.
                        elegidas = e.elegidas.filterTo(LinkedHashSet()) { c -> tarjetas.any { it.clave == c && it.seElige } },
                        pc = e.pc?.takeIf { p -> tarjetas.any { it.pc == p } },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoSeMando) {
                _estado.update { it.copy(cargando = false, error = e.message ?: "La caja principal no contestó.") }
            }
        }
    }

    /**
     * Las del ticket que ya no vienen en la lista (se cobraron en otra caja, se marcaron no vendidas): se enseñan elegidas,
     * con su aviso, para quitarlas aquí; si se dejan, el cobro las quita con el mensaje del servicio.
     */
    private fun conLasDelTicket(tarjetas: List<TarjetaImpresion>): List<TarjetaImpresion> {
        val hay = tarjetas.mapTo(HashSet()) { it.clave }
        val faltan = delTicket.lista.filter { it.clave !in hay }.map { i ->
            TarjetaImpresion(
                clave = i.clave, titulo = i.titulo, detalle = i.detalle, pc = i.pc, hora = null, precioCentavos = i.precioCentavos,
                color = i.color, conMiniatura = false, aviso = YA_NO_ESTA, delModulo = i.delModulo, deControlPrint = i.deControlPrint,
            )
        }
        return faltan + tarjetas
    }

    /** Tocar una tarjeta la elige o la suelta; la que no se elige en el celular no cambia. */
    fun tocar(clave: String) = _estado.update { e ->
        val t = e.tarjetas.firstOrNull { it.clave == clave }
        when {
            t == null -> e
            clave in e.elegidas -> e.copy(elegidas = e.elegidas - clave)
            !t.seElige -> e
            else -> e.copy(elegidas = e.elegidas + clave)
        }
    }

    /** «Elegir los 2» de un lote; con todas ya elegidas, las suelta. */
    fun elegirLote(lote: LoteImpresiones) = _estado.update { e ->
        val claves = lote.elegibles.map { it.clave }
        if (claves.all { it in e.elegidas }) e.copy(elegidas = e.elegidas - claves.toSet()) else e.copy(elegidas = e.elegidas + claves)
    }

    fun filtrar(pc: String?) = _estado.update { it.copy(pc = pc) }

    /** Lo que se lleva el ticket, de esta sucursal. */
    fun elegidas(): ImpresionesDelTicket = ImpresionesDelTicket(cajaId(), _estado.value.elegidasEnOrden.map { it.enTicket() })

    /** La miniatura de [t] (se pide al verse y se guarda mientras la app esté abierta); null si no tiene o no llegó. */
    suspend fun miniatura(t: TarjetaImpresion): ImageBitmap? {
        if (!t.conMiniatura) return null
        synchronized(miniaturas) { if (miniaturas.containsKey(t.clave)) return miniaturas[t.clave] }
        val png = try {
            canal.miniatura(t)
        } catch (e: NoSeMando) {
            return null // Sin red: se vuelve a pedir la próxima vez que se vea.
        }
        val imagen = png?.let { withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
        synchronized(miniaturas) { miniaturas[t.clave] = imagen }
        return imagen
    }

    companion object {
        const val YA_NO_ESTA = "Ya no está por cobrar: quítala, o al cobrar la quita la caja principal."
        private const val MAXIMO_MINIATURAS = 80

        /** Abrir el botón dos veces seguidas no pregunta dos veces. */
        const val MS_ENTRE_CUENTAS = 5_000L
    }
}
