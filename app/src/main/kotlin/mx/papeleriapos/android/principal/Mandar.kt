package mx.papeleriapos.android.principal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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

    /** Todo lo que lleva este o [otro] (el mismo renglón, con la mayor cantidad): lo que pudo haber salido. */
    fun junto(otro: Contenido): Contenido = Contenido(
        (piezas + otro.piezas).groupBy { it.renglon to it.codigo }.map { (_, ps) -> ps.maxBy { it.cantidad } },
        (delModulo + otro.delModulo).distinctBy { it.lowercase() },
        (deControlPrint + otro.deControlPrint).distinct(),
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
    /**
     * Cuándo salió (milisegundos desde 1970). Pasado [IdsDeTicket.PLAZO_MS] ya no se pregunta ni se avisa por ella y se
     * suelta; antes de [IdsDeTicket.ESPERA_PARA_NEGAR_MS], un «no» del servicio todavía no cuenta. 0: sin hora (se suelta).
     */
    val hora: Long = 0,
)

/** Lo que se guarda en el disco: el Id del ticket de ahora y lo que salió sin respuesta. */
@Serializable
data class IdsGuardados(
    val ticket: String? = null,
    val sinRespuesta: List<Salida> = emptyList(),
    val siguiente: Long = 1,
    /** La caja de este celular en la sucursal donde [ticket] tomó su Id: en otra sucursal, el mismo Id sería otra venta. */
    val cajaDelTicket: String? = null,
)

/**
 * El Id del ticket (auditoría 2, A5-01): uno por ticket, guardado en el disco con él. No depende del orden ni de lo que
 * lleva: el mismo ticket mandado o cobrado otra vez lleva el mismo (si la respuesta se perdió, el servicio no lo cobra dos
 * veces; y uno que se mandó y luego se cobra en el celular es la misma venta). Cambia solo cuando el ticket se cobra (o se
 * lo queda una caja) o se vacía. Lo comparten [Mandador] y [Cobrador]. Es de una sucursal: en otra, el ticket toma otro.
 *
 * También guarda lo que salió con cada Id y no contestó ([Salida]): antes de usar otro Id, [Cobrador] pregunta al servicio
 * por esos; y cuando uno resulta cobrado, con esto se sabe qué quitar del ticket. Solo se pregunta (y se cierra o se
 * niega) lo que salió en la sucursal en uso, y nada pasado [PLAZO_MS] (salvo lo del ticket de ahora: ese sigue).
 *
 * Al abrir la app, el ticket recién leído del disco toma el Id de lo que salió en duda si lo trae tal cual
 * ([ligarAlAbrir]): así sigue siendo ese ticket aunque después se toque.
 *
 * @param leer y [guardar]: el texto en el disco (null: nada). [guardar] dice si quedó: si no (sin espacio, un error de
 * Android), lo de [salio] no sale.
 * @param caja la caja de este celular en la sucursal en uso.
 * @param alFallar lo que no se pudo leer del disco (se empieza de cero), para el registro.
 */
class IdsDeTicket(
    private val leer: () -> String? = { null },
    private val guardar: (String?) -> Boolean = { true },
    private val caja: () -> String? = { null },
    private val reloj: () -> Long = System::currentTimeMillis,
    private val alFallar: (String) -> Unit = {},
    private val nuevoId: () -> String = { UUID.randomUUID().toString() },
) {
    private var guardados: IdsGuardados? = null

    /**
     * Ids cobrados (o que se quedó una caja) en este proceso cuyo contenido ya salió del ticket, pero el ticket no quedó en el
     * disco ([sinTicketEnDisco]). En el disco siguen en duda: si la app se cierra, al abrir se liga el ticket de antes y se
     * pregunta. Mientras tanto, en este proceso ya se sabe: no se pregunta por ellos ni se vuelve a quitar nada.
     */
    private val quitados = HashSet<String>()

    private fun actuales(): IdsGuardados = guardados ?: try {
        leer()?.let { JsonDelPos.decodeFromString(IdsGuardados.serializer(), it) } ?: IdsGuardados()
    } catch (e: Exception) {
        alFallar("No se pudo leer el Id del ticket y lo que salió sin respuesta; se empieza de cero: ${e.message}")
        IdsGuardados()
    }.also { guardados = it }

    /** Cambia lo de memoria y lo guarda; false si no quedó en el disco (en memoria sí). Se guarda todo: lo de antes también. */
    private fun cambiar(cambio: (IdsGuardados) -> IdsGuardados): Boolean {
        val antes = actuales()
        val ahora = cambio(antes)
        if (ahora == antes) return true
        guardados = ahora
        return guardar(JsonDelPos.encodeToString(IdsGuardados.serializer(), ahora))
    }

    /**
     * Lo que salió hace más de [PLAZO_MS] (o sin hora) se suelta: ya no se pregunta ni se avisa por ello. Lo del Id del ticket
     * de ahora, no: ese ticket sigue en el celular y, si se cobró, hay que saberlo antes de cobrarlo otra vez.
     */
    private fun soltarViejas() {
        val ahora = reloj()
        cambiar { g ->
            val delTicket = g.ticketDeAqui()
            g.copy(sinRespuesta = g.sinRespuesta.filter { (it.hora > 0 && ahora - it.hora < PLAZO_MS) || it.id == delTicket || it.id in quitados })
        }
    }

    /** Si [s] salió en la sucursal en uso: solo ahí se puede preguntar por ella, cerrarla o negarla. */
    private fun deAqui(s: Salida): Boolean = deAqui(s.caja)

    private fun deAqui(cajaDeAlla: String?): Boolean = cajaDeAlla == null || caja()?.let { cajaDeAlla.equals(it, ignoreCase = true) } ?: true

    /** El Id del ticket, si lo tomó en esta sucursal; en otra, todavía no tiene. */
    private fun IdsGuardados.ticketDeAqui(): String? = ticket?.takeIf { deAqui(cajaDelTicket) }

    /**
     * El Id del ticket que lleva [contenido]. Si todavía no tiene en esta sucursal (es nuevo, se vació, o lo tomó en otra),
     * uno nuevo; pero si trae un renglón tal cual de algo que salió sin respuesta en esta sucursal (el ticket regresó con
     * «Deshacer», o se volvió a esta sucursal), es ese ticket: su Id. Un ticket escaneado otra vez, aunque lleve lo mismo,
     * es otro (puede ser otro cliente): antes de cobrarlo, [Cobrador] pregunta por el anterior y lo dice.
     */
    @Synchronized
    fun delTicket(contenido: Contenido): String {
        soltarViejas()
        actuales().ticketDeAqui()?.takeIf { it !in quitados }?.let { return it }
        val renglones = contenido.piezas.map(Pieza::comoRenglon)
        val id = actuales().sinRespuesta.lastOrNull { s -> deAqui(s) && s.id !in quitados && s.contenido.piezas.any { p -> renglones.any(p::esIgualA) } }?.id ?: nuevoId()
        cambiar { it.copy(ticket = id, cajaDelTicket = caja()) }
        return id
    }

    /** El Id del ticket de ahora en esta sucursal; null si todavía no tiene. */
    @Synchronized
    fun ticket(): String? = actuales().ticketDeAqui()

    /**
     * Al abrir la app, con el ticket recién leído del disco y antes de que se toque: si trae tal cual un renglón de algo que
     * salió sin respuesta (aunque tenga más de [PLAZO_MS]), es ese ticket y toma su Id, en la sucursal donde salió. Así, si
     * luego se toca (otra lectura, el +), sigue siendo ese ticket: la pregunta por su Id quita lo ya cobrado por su número y
     * se cobra solo lo nuevo. No da Ids nuevos, y un ticket que ya tiene Id no cambia.
     */
    @Synchronized
    fun ligarAlAbrir(contenido: Contenido) {
        val g = actuales()
        if (g.ticketDeAqui() != null || contenido.piezas.isEmpty()) return
        val renglones = contenido.piezas.map(Pieza::comoRenglon)
        val s = g.sinRespuesta.lastOrNull { s -> deAqui(s) && s.contenido.piezas.any { p -> renglones.any(p::esIgualA) } } ?: return
        cambiar { it.copy(ticket = s.id, cajaDelTicket = s.caja) }
    }

    /**
     * [contenido] sale con [id] (a cobrar o a mandar): se anota antes de mandarlo, porque puede no contestar. Si no quedó en
     * el disco, null: no debe salir, porque si la app se cerrara después ya no estaría en duda y se podría cobrar otra vez.
     */
    @Synchronized
    fun salio(id: String, cobro: Boolean, contenido: Contenido, totalCentavos: Long? = null): Salida? {
        soltarViejas()
        val antes = actuales()
        val n = antes.siguiente
        val s = Salida(id, n, cobro, contenido, totalCentavos, caja(), hora = reloj())
        val quedo = cambiar { g ->
            // De las negadas se guardan las últimas: las de antes ya no van a llegar.
            val negadas = g.sinRespuesta.filter { it.negada }.takeLast(NEGADAS_GUARDADAS).map { it.n }.toSet()
            g.copy(sinRespuesta = g.sinRespuesta.filter { !it.negada || it.n in negadas } + s, siguiente = n + 1)
        }
        if (!quedo) {
            // No sale: tampoco se queda en duda, ni en la memoria ni en lo que se lee y guarda en este proceso (commit()
            // cambia su copia en memoria aunque no escriba): se guarda otra vez lo de antes.
            guardados = antes
            guardar(JsonDelPos.encodeToString(IdsGuardados.serializer(), antes))
            return null
        }
        return s
    }

    /** [salida] contestó sin cobrar nada (el servicio la rechazó): ya no está en duda. Las otras con su Id siguen. */
    @Synchronized
    fun contesto(salida: Salida) {
        cambiar { g -> g.copy(sinRespuesta = g.sinRespuesta.filterNot { it.n == salida.n }) }
    }

    /**
     * Lo que salió con [id] en esta sucursal (también lo negado), sin cambiar nada: para saber qué se cobró antes de
     * [cerrar] (que va después de que el ticket sin lo cobrado ya esté en el disco).
     */
    @Synchronized
    fun salidasDe(id: String): List<Salida> = actuales().sinRespuesta.filter { it.id == id && deAqui(it) }

    /**
     * Ese Id ya no es del celular: es una venta, o lo guardó una caja en su espera. Lo que salió con él en esta sucursal deja
     * de estar en duda y, si era el del ticket, el siguiente es otro. Va después de que el ticket sin lo cobrado quedó en el
     * disco: si `commit()` falla al guardar esto, no se pierde la salida pendiente del disco ni de memoria y el Id queda en
     * [quitados] para no reutilizarse ni volver a quitar renglones en este proceso (revisión de #44, R1).
     */
    @Synchronized
    fun cerrar(id: String): Boolean {
        val antes = actuales()
        val quedo = cambiar { g ->
            g.copy(
                ticket = g.ticket.takeUnless { it == id }, cajaDelTicket = g.cajaDelTicket.takeUnless { g.ticket == id },
                sinRespuesta = g.sinRespuesta.filterNot { it.id == id && deAqui(it) },
            )
        }
        if (quedo) {
            quitados -= id
            return true
        }
        quitados += id
        guardados = if (antes.ticket == id) antes.copy(ticket = null, cajaDelTicket = null) else antes
        return false
    }

    /**
     * Si un «no» del servicio sobre [id] ya cuenta: lo que salió con él tiene por lo menos [ESPERA_PARA_NEGAR_MS]. Antes, ese
     * cobro todavía puede ir en camino: se sigue en duda y se pregunta otra vez al abrir «Cobrar».
     */
    @Synchronized
    fun puedeNegar(id: String): Boolean {
        val ahora = reloj()
        return actuales().sinRespuesta.filter { it.id == id && deAqui(it) && !it.negada }.all { ahora - it.hora >= ESPERA_PARA_NEGAR_MS }
    }

    /**
     * El servicio dijo que con ese Id no hay ninguna venta: lo que salió con él en esta sucursal ya no está en duda (se
     * devuelve lo que lo estaba). El ticket sigue con su Id, y lo que salió se guarda como [Salida.negada]: si esa llamada
     * seguía en camino y se cobra después, el siguiente cobro con el mismo Id contesta esa venta y no cobra otra.
     */
    @Synchronized
    fun noSeCobro(id: String): List<Salida> {
        val suyas = actuales().sinRespuesta.filter { it.id == id && deAqui(it) && !it.negada }
        cambiar { g -> g.copy(sinRespuesta = g.sinRespuesta.map { if (it.id == id && deAqui(it)) it.copy(negada = true) else it }) }
        return suyas
    }

    /**
     * Lo cobrado (o lo que se quedó una caja) con [id] ya salió del ticket, pero el ticket no quedó en el disco: [id] no se
     * cierra. En el disco sigue en duda; si la app se cierra, al abrir el ticket de antes se liga a él ([ligarAlAbrir]) y se
     * pregunta. En este proceso ya se sabe ([yaQuitado]): el ticket que sigue lleva otro Id, y no se pregunta por [id] ni se
     * vuelve a quitar nada; solo se intenta otra vez guardar el ticket para cerrarlo.
     */
    @Synchronized
    fun sinTicketEnDisco(id: String) {
        quitados += id
        val antes = actuales()
        val quedo = cambiar { g -> if (g.ticket == id) g.copy(ticket = null, cajaDelTicket = null) else g }
        if (!quedo) {
            guardados = if (antes.ticket == id) antes.copy(ticket = null, cajaDelTicket = null) else antes
        }
    }

    /** Ya salió del ticket en este proceso lo de [id], y solo falta guardarlo ([sinTicketEnDisco]). */
    @Synchronized
    fun yaQuitado(id: String): Boolean = id in quitados

    /** El ticket se vació: el siguiente es otro. Lo que salió sin respuesta se queda, para preguntar por ello. */
    @Synchronized
    fun vaciado() {
        cambiar { it.copy(ticket = null, cajaDelTicket = null) }
    }

    /** Lo que salió sin respuesta en esta sucursal, por Id (por cada uno hay que preguntar), el más viejo primero. */
    @Synchronized
    fun porPreguntar(): Map<String, List<Salida>> {
        soltarViejas()
        return actuales().sinRespuesta.filter { deAqui(it) && !it.negada }.groupBy { it.id }
    }

    /**
     * Un cobro de este ticket (un renglón tal cual de [contenido]) que salió en otra sucursal y no se sabe si se cobró: aquí
     * no se puede preguntar por él. Se dice antes de cobrarlo aquí.
     */
    @Synchronized
    fun enDudaEnOtraSucursal(contenido: Contenido): Boolean {
        soltarViejas()
        val renglones = contenido.piezas.map(Pieza::comoRenglon)
        return actuales().sinRespuesta.any { s -> s.cobro && !s.negada && !deAqui(s) && s.contenido.piezas.any { p -> renglones.any(p::esIgualA) } }
    }

    /**
     * El ticket de ahora salió en esta sucursal y no se sabe si llegó. Mientras, no se ofrece cambiar de sucursal: allá el
     * ticket tomaría otro Id y se podría cobrar dos veces.
     */
    @Synchronized
    fun enDuda(): Boolean {
        soltarViejas()
        val g = actuales()
        val ticket = g.ticketDeAqui() ?: return false
        return g.sinRespuesta.any { it.id == ticket && deAqui(it) && !it.negada }
    }

    companion object {
        /** Cuántas salidas negadas ([Salida.negada]) se guardan: las más nuevas. */
        const val NEGADAS_GUARDADAS = 20

        /** Pasado esto, lo que salió sin respuesta se suelta: ya no se pregunta ni se avisa (un día). */
        const val PLAZO_MS = 24 * 60 * 60 * 1000L

        /** Un «no» del servicio cuenta solo si lo que salió tiene por lo menos esto: antes puede seguir en camino. */
        const val ESPERA_PARA_NEGAR_MS = 2 * 60 * 1000L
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
    /**
     * Todo lo que pudo entrar en esa venta (lo de cada salida que pudo ser la cobrada). Si algo de esto ya no está tal cual
     * en el ticket (se quitó y se volvió a escanear), no se sabe qué de lo que queda ya entró: «Cobrado» pide revisarlo.
     */
    val pudoEntrar: Contenido = contenido,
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
                pudoEntrar = candidatas.map { it.contenido }.reduce { a, b -> a.junto(b) },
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
    /**
     * Espera a que el ticket, sin lo que ya tiene la caja, esté en el disco, y dice si quedó. Hasta entonces el Id no se
     * cierra (y si no quedó, tampoco): si la app se cierra en medio, el ticket sigue con su Id y lo mandado, en duda.
     */
    private val ticketEnDisco: suspend () -> Boolean = { true },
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
        val salida = ids.salio(id, cobro = false, contenido) ?: run {
            _estado.update { it.copy(error = SIN_DISCO) }
            return
        }
        _estado.update { it.copy(mandando = true, error = null) }
        trabajo = alcance.launch {
            try {
                var partes = 1
                val r = try {
                    canal.mandar(SolicitudMandarTicket(id, caja.id, renglones, impresiones.delModulo, impresiones.controlPrint))
                } catch (e: NoSeMando) {
                    if (e.codigo != "demasiados" || renglones.size <= MAX_RENGLONES_TICKET_LEGACY) throw e
                    // Un POS anterior a 3E todavía limita a 200 renglones por petición: lo mandamos en lotes sin perder ninguno.
                    partes = (renglones.size + MAX_RENGLONES_TICKET_LEGACY - 1) / MAX_RENGLONES_TICKET_LEGACY
                    mandarPorLotes(id, caja.id, renglones, impresiones)
                }
                guardarUltima(caja.id)
                if (r.recibido) {
                    // Ya lo tiene la caja: el siguiente ticket es otro. Si antes salió con otro contenido y no contestó, la caja
                    // puede tener esa versión (el servicio contesta la que guardó primero con ese Id): sale del ticket solo lo
                    // que está en las dos, y lo demás se queda para revisarlo.
                    val antes = ids.salidasDe(id).filter { !it.cobro && it.n != salida.n && !it.contenido.mismoQue(contenido) }
                    _estado.update { it.copy(mandando = false) }
                    val textoBase = if (partes > 1) "${textoEnviado(r)} (en $partes partes)" else textoEnviado(r)
                    if (antes.isEmpty()) {
                        alMandar(textoBase, contenido)
                    } else {
                        alMandar("$textoBase · revisa con la caja: puede tenerlo como estaba antes", antes.fold(contenido) { a, s -> a.comun(s.contenido) })
                    }
                    // Primero el ticket sin lo mandado en el disco, y después se cierra el Id (sin cortarse a la mitad). Si no
                    // quedó en el disco (o cerrar no pudo guardar), el Id sigue en duda ahí; en este proceso ya salió (el ticket que sigue lleva otro).
                    withContext(NonCancellable) {
                        if (!ticketEnDisco() || !ids.cerrar(id)) ids.sinTicketEnDisco(id)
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

    private suspend fun mandarPorLotes(
        baseId: String,
        cajaId: String,
        renglones: List<RenglonMandado>,
        impresiones: ImpresionesDelTicket,
    ): TicketMandadoDto {
        val lotes = renglones.chunked(MAX_RENGLONES_TICKET_LEGACY)
        val respuestas = ArrayList<TicketMandadoDto>(lotes.size)
        for ((indice, lote) in lotes.withIndex()) {
            val loteId = UUID.nameUUIDFromBytes("$baseId:lote:$indice".toByteArray(Charsets.UTF_8)).toString()
            val ultimo = indice == lotes.lastIndex
            val resp = canal.mandar(
                SolicitudMandarTicket(
                    id = loteId,
                    destino = cajaId,
                    renglones = lote,
                    impresiones = if (ultimo) impresiones.delModulo else null,
                    impresionesControlPrint = if (ultimo) impresiones.controlPrint else null,
                ),
            )
            respuestas.add(resp)
            if (!resp.recibido) return resp
        }
        return respuestas.last().copy(
            id = baseId,
            renglones = respuestas.sumOf { it.renglones },
            articulos = respuestas.sumOf { it.articulos },
            totalCentavos = respuestas.sumOf { it.totalCentavos },
            recibido = true,
        )
    }

    companion object {
        /** Tope de un POS anterior a 3E (`ApiTicketsDelCelular.MaximoRenglones` antes de subirlo a 2000). */
        const val MAX_RENGLONES_TICKET_LEGACY = 200

        /** El celular no pudo guardar que el ticket sale (sin espacio, un error de Android): no se manda, y se dice cómo seguir. */
        const val SIN_DISCO =
            "No se mandó: el celular no pudo guardar el envío antes de mandarlo (¿sin espacio?). Libera espacio y vuelve a mandarlo, o cóbralo en la caja."

        fun textoEnviado(r: TicketMandadoDto): String {
            val articulos = if (r.articulos % 1.0 == 0.0) r.articulos.toLong().toString() else r.articulos.toString()
            return "Enviado a ${r.caja} · $articulos art. · ${pesos(r.totalCentavos)}"
        }
    }
}
