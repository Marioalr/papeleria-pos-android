package mx.papeleriapos.android.principal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import mx.papeleriapos.android.botonrapido.SIN_CONEXION_MANDAR
import mx.papeleriapos.android.caja.CajaParaMandarDto
import mx.papeleriapos.android.caja.CanalDeMandar
import mx.papeleriapos.android.caja.JsonDelPos
import mx.papeleriapos.android.caja.NoSeMando
import mx.papeleriapos.android.caja.RenglonMandado
import mx.papeleriapos.android.caja.SolicitudMandarTicket
import mx.papeleriapos.android.caja.TicketMandadoDto
import mx.papeleriapos.android.caja.VentaCobradaDto
import mx.papeleriapos.android.catalogo.ARTICULO_COMUN
import mx.papeleriapos.android.catalogo.CatalogoDeProductos
import mx.papeleriapos.android.lista.ListaLecturas
import mx.papeleriapos.android.lista.Renglon
import mx.papeleriapos.android.catalogo.pesos
import mx.papeleriapos.android.impresiones.ImpresionesDelTicket
import mx.papeleriapos.escaner.nucleo.Simbologia
import java.util.UUID

/*
 * Mandar el ticket a una caja (docs/propuesta-interfaz.md, «Mandar a una caja»; docs/celular-como-caja.md del POS, paso 9):
 * ↑ abre «¿A qué caja?», donde se elige y se toca «Mandar». El celular manda qué y cuánto; los precios los pone la caja.
 */

/** Con los productos de prueba no se manda: la caja no los conoce. */
const val CON_PRODUCTOS_DE_PRUEBA = "Con los productos de prueba no se manda: apágalos en Ajustes › Herramientas de medición › El escáner."

/** Lo que dice «Cobrar» (y «Mandar a una caja») sin nada que mandar. */
const val TICKET_VACIO = "El ticket está vacío: escanea lo que lleva el cliente."

/**
 * Por qué todavía no se puede mandar el ticket (lo que dice «Mandar» apagado), o null si sí. El ticket vacío lo dice el botón
 * rápido aparte. Sin alta, [SIN_CONEXION_MANDAR].
 */
fun razonParaMandar(ticket: ListaLecturas, catalogo: CatalogoDeProductos?, conAlta: Boolean, dePrueba: Boolean): String? = when {
    !conAlta -> SIN_CONEXION_MANDAR
    dePrueba -> CON_PRODUCTOS_DE_PRUEBA
    ticket.renglones.isEmpty() -> null
    catalogo == null -> "Esperando la copia del catálogo para mandarlo."
    else -> {
        // El artículo común viaja con su descripción y su precio; lo demás tiene que ser de la copia.
        val sinProducto = ticket.renglones.filter { it.comunCentavos == null && catalogo.de(it)?.cobro == null }
        when (sinProducto.size) {
            0 -> null
            1 -> "El código ${sinProducto[0].codigo} no está en el catálogo: quítalo del ticket para mandarlo (en la caja se da de alta)."
            else -> "${sinProducto.size} códigos no están en el catálogo: quítalos del ticket para mandarlo (en la caja se dan de alta)."
        }
    }
}

/**
 * Los renglones como los recibe el servicio, los mismos al mandar, cotizar y cobrar: la variante y la presentación de la
 * copia, el código y la cantidad, sin precios. El artículo común va sin variante, con su descripción y su precio a mano.
 */
fun renglonesParaMandar(ticket: ListaLecturas, catalogo: CatalogoDeProductos): List<RenglonMandado> =
    ticket.renglones.reversed().map { r ->
        if (r.comunCentavos != null) {
            return@map RenglonMandado(descripcion = ARTICULO_COMUN, precioCentavos = r.comunCentavos, cantidadMilesimas = r.cantidad * 1000L)
        }
        val p = catalogo.de(r)
        RenglonMandado(
            varianteId = p?.cobro?.presentacion?.varianteId,
            presentacionId = p?.cobro?.presentacion?.id,
            codigo = p?.codigo ?: r.clave ?: r.codigo,
            cantidadMilesimas = r.cantidad * 1000L,
        )
    }

/**
 * Un renglón como salió del celular (cobrado, o mandado a una caja), para quitarlo del ticket cuando conteste: por su
 * [Renglon.id] se sabe si sigue en el ticket aunque se haya movido, y lo escaneado después (otro renglón) no se toca.
 */
@Serializable
data class Pieza(
    val renglon: Long,
    val codigo: String,
    val cantidad: Int,
    val clave: String? = null,
    val comunCentavos: Long? = null,
    /** La de su última suma ([Renglon.hora]): un renglón con la misma es ese mismo, que regresó con «Deshacer». */
    val hora: Long = 0,
) {
    fun comoRenglon(): Renglon = Renglon(renglon, codigo, Simbologia.OTRA, cantidad, hora, clave, comunCentavos = comunCentavos)

    /** El mismo renglón, tal cual (su número, su código y su hora). */
    fun esIgualA(r: Renglon): Boolean = r.id == renglon && r.codigo == codigo && r.hora == hora

    /** Lo que hace que dos tickets lleven lo mismo, sin importar el orden ni el número del renglón. */
    internal val que: String get() = comunCentavos?.let { "comun:$it" } ?: (clave ?: codigo)
}

/** Lo que llevaba el ticket al salir: sus renglones y sus impresiones. */
@Serializable
data class Contenido(val piezas: List<Pieza> = emptyList(), val delModulo: List<String> = emptyList(), val deControlPrint: List<Long> = emptyList()) {
    val vacio: Boolean get() = piezas.isEmpty() && delModulo.isEmpty() && deControlPrint.isEmpty()
    val articulos: Int get() = piezas.sumOf { it.cantidad }

    /** Lleva lo mismo que [otro], en cualquier orden: el mismo ticket escaneado otra vez o regresado con «Deshacer». */
    fun mismoQue(otro: Contenido): Boolean = firma() == otro.firma()

    private fun firma() = Triple(
        piezas.groupBy { it.que }.mapValues { (_, p) -> p.sumOf { it.cantidad } },
        delModulo.map { it.lowercase() }.toSet(),
        deControlPrint.toSet(),
    )

    /** Lo que está en los dos (el mismo renglón, con la menor cantidad): lo que de seguro salió, sea cual sea de los dos. */
    fun comun(otro: Contenido): Contenido {
        val suyas = otro.piezas.associateBy { it.renglon to it.codigo }
        return Contenido(
            piezas.mapNotNull { p -> suyas[p.renglon to p.codigo]?.let { o -> p.copy(cantidad = minOf(p.cantidad, o.cantidad)) } },
            delModulo.filter { d -> otro.delModulo.any { it.equals(d, ignoreCase = true) } },
            deControlPrint.filter { it in otro.deControlPrint },
        )
    }

    companion object {
        fun de(ticket: ListaLecturas, impresiones: ImpresionesDelTicket = ImpresionesDelTicket.NINGUNA): Contenido = Contenido(
            ticket.renglones.map { Pieza(it.id, it.codigo, it.cantidad, it.clave, it.comunCentavos, it.hora) },
            impresiones.delModulo.orEmpty(),
            impresiones.controlPrint.orEmpty().map { it.id },
        )
    }
}

/**
 * Un cobro o un envío a una caja que salió con ese [id] y no contestó: no se sabe si llegó. Se guarda antes de mandarlo (si
 * Android cierra la app a media llamada, también queda).
 */
@Serializable
data class Salida(
    val id: String,
    /** El número de esta salida, para quitar justo esa cuando contesta. */
    val n: Long,
    /** Un cobro; si no, se mandó a una caja. */
    val cobro: Boolean,
    val contenido: Contenido,
    /** Lo que el celular le enseñó al cliente al cobrar: el servicio solo cobra con ese total ([mx.papeleriapos.android.caja.SolicitudCobrar.totalVisto]). */
    val totalCentavos: Long? = null,
    /** La caja de este celular en la sucursal donde salió: solo esa sucursal sabe si se cobró. */
    val caja: String? = null,
    /**
     * El servicio dijo que con su Id no había venta. Ya no está en duda ni se pregunta otra vez, pero se guarda: esa llamada
     * pudo seguir en camino y cobrarse después. Entonces el siguiente cobro (con el mismo Id) contesta esa venta, y con esto
     * se sabe qué quitar del ticket; y un ticket que regresa con «Deshacer» sigue con su Id.
     */
    val negada: Boolean = false,
)

/** Lo que se guarda en el disco: el Id del ticket de ahora y lo que salió sin respuesta. */
@Serializable
data class IdsGuardados(val ticket: String? = null, val sinRespuesta: List<Salida> = emptyList(), val siguiente: Long = 1)

/**
 * El Id del ticket (auditoría 2, A5-01): uno por ticket, guardado en el disco con él. No depende del orden ni de lo que
 * lleva: el mismo ticket mandado o cobrado otra vez lleva el mismo (si la respuesta se perdió, el servicio no lo cobra dos
 * veces; y uno que se mandó y luego se cobra en el celular es la misma venta). Cambia solo cuando el ticket se cobra (o se
 * lo queda una caja) o se vacía. Lo comparten [Mandador] y [Cobrador].
 *
 * También guarda lo que salió con cada Id y no contestó ([Salida]): antes de usar otro Id, [Cobrador] pregunta al servicio
 * por esos; y cuando uno resulta cobrado, con esto se sabe qué quitar del ticket.
 *
 * @param leer y [guardar]: el texto en el disco (null: nada).
 * @param caja la caja de este celular en la sucursal en uso.
 */
class IdsDeTicket(
    private val leer: () -> String? = { null },
    private val guardar: (String?) -> Unit = {},
    private val caja: () -> String? = { null },
    private val nuevoId: () -> String = { UUID.randomUUID().toString() },
) {
    private var guardados: IdsGuardados? = null

    private fun actuales(): IdsGuardados = guardados ?: try {
        leer()?.let { JsonDelPos.decodeFromString(IdsGuardados.serializer(), it) } ?: IdsGuardados()
    } catch (e: Exception) {
        IdsGuardados()
    }.also { guardados = it }

    private fun cambiar(cambio: (IdsGuardados) -> IdsGuardados) {
        val antes = actuales()
        val ahora = cambio(antes)
        if (ahora == antes) return
        guardados = ahora
        guardar(JsonDelPos.encodeToString(IdsGuardados.serializer(), ahora))
    }

    /** La caja de ahora, si [s] salió en otra sucursal: ahí no se puede preguntar por ella. */
    private fun deAqui(s: Salida): Boolean = s.caja == null || caja()?.let { s.caja.equals(it, ignoreCase = true) } ?: true

    /**
     * El Id del ticket que lleva [contenido]. Si todavía no tiene (es nuevo, o se vació), uno nuevo; pero si trae un renglón
     * tal cual de algo que salió sin respuesta en esta sucursal (el ticket regresó con «Deshacer»), es ese ticket: su Id. Un
     * ticket escaneado otra vez, aunque lleve lo mismo, es otro (puede ser otro cliente): antes de cobrarlo, [Cobrador]
     * pregunta por el anterior y lo dice.
     */
    @Synchronized
    fun delTicket(contenido: Contenido): String {
        actuales().ticket?.let { return it }
        val renglones = contenido.piezas.map(Pieza::comoRenglon)
        val id = actuales().sinRespuesta.lastOrNull { s -> deAqui(s) && s.contenido.piezas.any { p -> renglones.any(p::esIgualA) } }?.id ?: nuevoId()
        cambiar { it.copy(ticket = id) }
        return id
    }

    /** El Id del ticket de ahora; null si todavía no tiene. */
    @Synchronized
    fun ticket(): String? = actuales().ticket

    /** [contenido] sale con [id] (a cobrar o a mandar): se anota antes de mandarlo, porque puede no contestar. */
    @Synchronized
    fun salio(id: String, cobro: Boolean, contenido: Contenido, totalCentavos: Long? = null): Salida {
        val n = actuales().siguiente
        val s = Salida(id, n, cobro, contenido, totalCentavos, caja())
        cambiar { g ->
            // De las negadas se guardan las últimas: las de antes ya no van a llegar.
            val negadas = g.sinRespuesta.filter { it.negada }.takeLast(NEGADAS_GUARDADAS).map { it.n }.toSet()
            g.copy(sinRespuesta = g.sinRespuesta.filter { !it.negada || it.n in negadas } + s, siguiente = n + 1)
        }
        return s
    }

    /** [salida] contestó sin cobrar nada (el servicio la rechazó): ya no está en duda. Las otras con su Id siguen. */
    @Synchronized
    fun contesto(salida: Salida) = cambiar { g -> g.copy(sinRespuesta = g.sinRespuesta.filterNot { it.n == salida.n }) }

    /**
     * Ese Id ya no es del celular: es una venta, o lo guardó una caja en su espera. Lo que salió con él deja de estar en duda
     * (se devuelve, para saber qué se cobró) y, si era el del ticket, el siguiente es otro.
     */
    @Synchronized
    fun cerrar(id: String): List<Salida> {
        val suyas = actuales().sinRespuesta.filter { it.id == id }
        cambiar { g -> g.copy(ticket = g.ticket.takeUnless { it == id }, sinRespuesta = g.sinRespuesta.filterNot { it.id == id }) }
        return suyas
    }

    /**
     * El servicio dijo que con ese Id no hay ninguna venta: lo que salió con él ya no está en duda (se devuelve lo que lo
     * estaba). El ticket sigue con su Id, y lo que salió se guarda como [Salida.negada]: si esa llamada seguía en camino y se
     * cobra después, el siguiente cobro con el mismo Id contesta esa venta y no cobra otra.
     */
    @Synchronized
    fun noSeCobro(id: String): List<Salida> {
        val suyas = actuales().sinRespuesta.filter { it.id == id && !it.negada }
        cambiar { g -> g.copy(sinRespuesta = g.sinRespuesta.map { if (it.id == id) it.copy(negada = true) else it }) }
        return suyas
    }

    /** El ticket se vació: el siguiente es otro. Lo que salió sin respuesta se queda, para preguntar por ello. */
    @Synchronized
    fun vaciado() = cambiar { it.copy(ticket = null) }

    /** Lo que salió sin respuesta en esta sucursal, por Id (por cada uno hay que preguntar), el más viejo primero. */
    @Synchronized
    fun porPreguntar(): Map<String, List<Salida>> = actuales().sinRespuesta.filter { deAqui(it) && !it.negada }.groupBy { it.id }

    /**
     * El ticket de ahora salió y no se sabe si llegó. Mientras, no se ofrece cambiar de sucursal: en la otra, el mismo Id
     * es otra venta y se cobraría dos veces.
     */
    @Synchronized
    fun enDuda(): Boolean {
        val g = actuales()
        return g.ticket != null && g.sinRespuesta.any { it.id == g.ticket && !it.negada }
    }

    companion object {
        /** Cuántas salidas negadas ([Salida.negada]) se guardan: las más nuevas. */
        const val NEGADAS_GUARDADAS = 20
    }
}

/**
 * Lo que se cobró de un ticket, para quitarlo de él: lo que salió con ese Id. Con varias salidas con el mismo Id y otro
 * contenido (se cambió el ticket después de un cobro sin respuesta), la que tiene el total que cobró el servicio; si no se
 * puede saber, lo que llevan todas ([exacto] false: la pantalla pide revisar el ticket).
 */
data class LoCobrado(
    val venta: VentaCobradaDto,
    val contenido: Contenido,
    val exacto: Boolean = true,
    /** Era el ticket que está en pantalla: la hoja pasa a «Cobrado». Si no (uno de antes), solo sale lo suyo. */
    val ensenar: Boolean = true,
    /**
     * Salió de un ticket que ya se vació (y la app pudo haberse cerrado desde entonces): solo sale un renglón que sigue tal
     * cual (regresó con «Deshacer»), no otro que tomó su número.
     */
    val soloIdenticos: Boolean = false,
) {
    companion object {
        fun de(venta: VentaCobradaDto, salidas: List<Salida>, ensenar: Boolean = true): LoCobrado {
            val porTotal = salidas.filter { it.totalCentavos == venta.totalCentavos }
            val candidatas = porTotal.ifEmpty { salidas.filter { it.totalCentavos == null } }
            if (candidatas.isEmpty()) return LoCobrado(venta, Contenido(), exacto = false, ensenar = ensenar, soloIdenticos = !ensenar)
            val primera = candidatas.first().contenido
            return LoCobrado(
                venta, candidatas.map { it.contenido }.reduce { a, b -> a.comun(b) },
                exacto = candidatas.all { it.contenido.mismoQue(primera) }, ensenar = ensenar, soloIdenticos = !ensenar,
            )
        }
    }
}

/** Lo que enseña «¿A qué caja?». [cajas] null mientras se piden. */
data class EstadoMandar(
    val cajas: List<CajaParaMandarDto>? = null,
    val elegida: String? = null,
    val mandando: Boolean = false,
    /** Lo que salió mal, en español para enseñarlo tal cual; null si nada. */
    val error: String? = null,
    /** No contestó la caja principal al pedir las cajas: si hay otra sucursal enlazada, se ofrece cambiar a ella. */
    val otraSucursal: Boolean = false,
) {
    val cajaElegida: CajaParaMandarDto? get() = cajas?.firstOrNull { it.id == elegida }
    val puedeMandar: Boolean get() = !mandando && cajaElegida?.recibe == true
}

/**
 * El servicio contestó que no: un rechazo con su código, o una ruta que no tiene (un POS de antes). Con eso no se cobró ni
 * se guardó nada. Lo demás (sin red, o un error suyo sin código) puede haber llegado: queda en duda.
 */
internal val NoSeMando.rechazado: Boolean
    get() = (codigo != null && http != null && http in 400..499) || (http == 404 && codigo == null)

/**
 * La hoja «¿A qué caja?»: pide las cajas, deja elegida la última usada (si tiene la venta abierta; si no, la única que la
 * tenga) y manda. El ticket va con su Id ([IdsDeTicket]): mandado otra vez (si la respuesta se perdió) la caja no lo recibe
 * dos veces, y cobrarlo después en el celular es la misma venta.
 *
 * @param ultima la caja que se usó la última vez (en el disco); [guardarUltima] la guarda.
 */
class Mandador(
    private val canal: CanalDeMandar,
    private val alcance: CoroutineScope,
    private val ultima: () -> String?,
    private val guardarUltima: (String) -> Unit,
    /** El Id de cada ticket, el mismo que usa el cobro: mandarlo y luego cobrarlo no lo duplica. */
    private val ids: IdsDeTicket = IdsDeTicket(),
) {
    private val _estado = MutableStateFlow(EstadoMandar())
    val estado: StateFlow<EstadoMandar> = _estado.asStateFlow()

    private var trabajo: Job? = null

    /**
     * Al abrir la hoja (y con «Volver a buscar»): pide las cajas. Mientras se manda, nada: la hoja enseña el envío, que
     * sigue aunque se haya cerrado y vuelto a abrir.
     */
    fun cargar() {
        if (_estado.value.mandando) return
        trabajo?.cancel()
        _estado.update { it.copy(cajas = null, error = null, mandando = false) }
        trabajo = alcance.launch {
            try {
                val cajas = canal.cajasParaMandar()
                val anterior = _estado.value.elegida ?: ultima()
                val elegida = cajas.firstOrNull { it.id.equals(anterior, ignoreCase = true) && it.recibe }?.id
                    ?: cajas.singleOrNull { it.recibe }?.id
                    ?: cajas.firstOrNull { it.id.equals(anterior, ignoreCase = true) }?.id
                _estado.value = EstadoMandar(cajas = cajas, elegida = elegida)
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoSeMando) {
                _estado.value = EstadoMandar(cajas = emptyList(), error = e.message, otraSucursal = e.sinRed && !ids.enDuda())
            }
        }
    }

    fun elegir(id: String) = _estado.update { it.copy(elegida = id, error = null) }

    /**
     * Manda [ticket] a la caja elegida. Si la caja lo guardó, [alMandar] con el texto del aviso («Enviado a Caja 2 · 4 art. ·
     * $129.50») y lo que se mandó: la pantalla quita eso del ticket (lo escaneado mientras se mandaba se queda). Si no, el
     * error se queda en la hoja y el ticket, en el celular.
     */
    fun mandar(
        ticket: ListaLecturas,
        catalogo: CatalogoDeProductos,
        impresiones: ImpresionesDelTicket = ImpresionesDelTicket.NINGUNA,
        alMandar: (texto: String, salio: Contenido) -> Unit,
    ) {
        val caja = _estado.value.cajaElegida ?: return
        if (_estado.value.mandando) return
        val renglones = renglonesParaMandar(ticket, catalogo)
        val contenido = Contenido.de(ticket, impresiones)
        val id = ids.delTicket(contenido)
        val salida = ids.salio(id, cobro = false, contenido)
        _estado.update { it.copy(mandando = true, error = null) }
        trabajo = alcance.launch {
            try {
                val r = canal.mandar(SolicitudMandarTicket(id, caja.id, renglones, impresiones.delModulo, impresiones.controlPrint))
                guardarUltima(caja.id)
                if (r.recibido) {
                    // Ya lo tiene la caja: el siguiente ticket es otro. Si antes salió con otro contenido y no contestó, la caja
                    // puede tener esa versión (el servicio contesta la que guardó primero con ese Id): sale del ticket solo lo
                    // que está en las dos, y lo demás se queda para revisarlo.
                    val antes = ids.cerrar(id).filter { !it.cobro && it.n != salida.n && !it.contenido.mismoQue(contenido) }
                    _estado.update { it.copy(mandando = false) }
                    if (antes.isEmpty()) {
                        alMandar(textoEnviado(r), contenido)
                    } else {
                        alMandar("${textoEnviado(r)} · revisa con la caja: puede tenerlo como estaba antes", antes.fold(contenido) { a, s -> a.comun(s.contenido) })
                    }
                } else {
                    _estado.update {
                        it.copy(
                            mandando = false,
                            error = "La ${r.caja} lo recogió pero no alcanzó a confirmar: revisa que esté en su espera. Si no está, vuelve a mandarlo (no se duplica).",
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoSeMando) {
                // Rechazado: este envío no dejó nada. «ya-cobrado»: con ese Id ya hay una venta (se mandó o se cobró antes y no
                // contestó); el ticket se queda con su Id y lo de antes en duda, para que «Cobrar» lo encuentre y lo quite.
                if (e.rechazado) ids.contesto(salida)
                val texto = if (e.codigo == "ya-cobrado") "${e.message} Ábrelo en «Cobrar» para ver qué se cobró." else e.message
                _estado.update { it.copy(mandando = false, error = texto) }
            }
        }
    }

    companion object {
        fun textoEnviado(r: TicketMandadoDto): String {
            val articulos = if (r.articulos % 1.0 == 0.0) r.articulos.toLong().toString() else r.articulos.toString()
            return "Enviado a ${r.caja} · $articulos art. · ${pesos(r.totalCentavos)}"
        }
    }
}
