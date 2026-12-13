package mx.papeleriapos.android.principal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mx.papeleriapos.android.caja.CajaParaMandarDto
import mx.papeleriapos.android.caja.CanalDeCobrar
import mx.papeleriapos.android.caja.CobroPedido
import mx.papeleriapos.android.caja.CotizacionDto
import mx.papeleriapos.android.caja.ImpresionDto
import mx.papeleriapos.android.caja.ImpresionPosibleDto
import mx.papeleriapos.android.caja.SolicitudImprimir
import mx.papeleriapos.android.caja.NoSeMando
import mx.papeleriapos.android.caja.RenglonMandado
import mx.papeleriapos.android.caja.SolicitudCobrar
import mx.papeleriapos.android.caja.SolicitudCotizar
import mx.papeleriapos.android.caja.VentaCobradaDto
import mx.papeleriapos.android.catalogo.CatalogoDeProductos
import mx.papeleriapos.android.catalogo.pesos
import mx.papeleriapos.android.lista.ListaLecturas
import mx.papeleriapos.android.caja.JsonDelPos
import mx.papeleriapos.android.impresiones.ControlPrintAlCobrarDto
import mx.papeleriapos.android.impresiones.ImpresionesAlCobrarDto
import mx.papeleriapos.android.impresiones.ImpresionesDelTicket

/*
 * Cobrar en el celular (0.5.1; docs/celular-como-caja.md del POS, paso 10). El dueño lo decidió el 2026-11-22: la app es de
 * uso personal y el celular cobra. El celular dice qué y cuánto; los precios y las promociones los pone el servicio. Lo
 * cobrado entra al turno abierto de una caja de la sucursal (el efectivo se deja en el cajón de esa caja) y solo se cobra
 * con la caja principal contestando: sin red, el ticket se queda en el celular.
 */

/** Cómo paga el cliente, con el número que espera el servicio. Lo fiado (3) no se cobra desde el celular. */
enum class FormaDePago(val numero: Int, val nombre: String) {
    EFECTIVO(0, "Efectivo"),
    TARJETA(1, "Tarjeta"),
    TRANSFERENCIA(2, "Transferencia"),
    ;

    companion object {
        fun deNumero(n: Int): FormaDePago? = entries.firstOrNull { it.numero == n }
    }
}

/**
 * El efectivo se cobra exacto, como en el POS desde el 2026-12-05 (`Venta.Efectivo`; el dueño: lo único que se redondea son las
 * impresiones, y eso ya viene en su precio). La app ya no tiene su espejo del redondeo al peso: mientras no contesta la
 * cotización enseña el total de la copia, y lo que se cobra lo dice la cotización del servicio ([EstadoCobro.efectivo]).
 */
object Efectivo {
    private val BILLETES = listOf(2_000L, 5_000L, 10_000L, 20_000L, 50_000L, 100_000L)

    /** Con qué billete pagaría: los tres que siguen a lo que se cobra ($159 → $200, $500 y $1,000). */
    fun sugeridos(efectivoCentavos: Long): List<Long> = BILLETES.filter { it > efectivoCentavos }.take(3)
}

/** La referencia de la tarjeta va hasta 60 letras, como en la caja. */
const val LARGO_REFERENCIA = 60

/** Ese servicio todavía no tiene las rutas del cobro (un POS anterior al paso 10). */
const val POS_SIN_COBRO = "La caja principal todavía no cobra desde el celular: hay que actualizar Papelería POS en esa PC. Mientras, mándalo a una caja."

/** Ese servicio todavía no imprime lo que cobra el celular (un POS anterior al paso 11). */
const val POS_SIN_TICKET = "La caja principal todavía no imprime lo que cobra el celular: imprímelo en esa caja, desde sus ventas del día."

const val SIN_TURNO_PARA_COBRAR = "Ninguna caja tiene un turno abierto: abre el turno en la caja principal y vuelve a cobrar."

/** Lo que enseña la hoja de cobro. */
data class EstadoCobro(
    /** El total con la copia del celular, mientras contesta la cotización. */
    val totalLocal: Long = 0,
    val articulos: Int = 0,
    /** Los trabajos de impresión del ticket. */
    val trabajos: Int = 0,
    /** Lo que costaría según el servicio; null mientras no contesta (y entonces no se cobra). */
    val cotizacion: CotizacionDto? = null,
    /** Las cajas de la sucursal; null mientras se piden. */
    val cajas: List<CajaParaMandarDto>? = null,
    /** En el turno de qué caja entra, si hay más de una con turno. */
    val elegida: String? = null,
    val forma: FormaDePago = FormaDePago.EFECTIVO,
    /** Lo que entregó el cliente; null: exacto. */
    val recibidoCentavos: Long? = null,
    val referencia: String = "",
    /** La casilla «Imprimir ticket» de esta venta; al abrir sale como diga Ajustes. */
    val imprimir: Boolean = true,
    val cobrando: Boolean = false,
    /** Lo que salió mal, en español para enseñarlo tal cual; null si nada. */
    val error: String? = null,
    /**
     * No contestó la caja principal al abrir (cotizar o pedir las cajas) y el ticket no está en duda: si hay otra sucursal
     * enlazada, se ofrece cambiar a ella. Nunca después de un cobro sin respuesta ([IdsDeTicket.enDuda]).
     */
    val otraSucursal: Boolean = false,
    /**
     * Lo que se sabe de un cobro de antes que no contestó (auditoría 2, A5-01): si ya se había cobrado, si no, o que no se
     * sabe. No es un error: se puede cobrar igual. Nunca dice «no se cobró» sin que el servicio lo haya dicho.
     */
    val nota: String? = null,
    /** La venta ya cobrada: lo que enseña «Cobrado». */
    val cobrada: VentaCobradaDto? = null,
    /** false: no se supo qué parte del ticket entró en esa venta (se cambió después de un cobro sin respuesta); hay que revisarlo. */
    val cobradoExacto: Boolean = true,
    /** Se cobró, pero el ticket sin lo cobrado no quedó en el disco (¿sin espacio?): «Cobrado» lo dice ([Cobrador.TICKET_SIN_GUARDAR]). */
    val ticketSinGuardar: Boolean = false,
    /** Qué pasó con el ticket: lo que contestó el cobro o, después, «Imprimir el ticket». null: el POS no lo dijo. */
    val impresion: ImpresionDto? = null,
    val imprimiendo: Boolean = false,
    /** Por qué no se pudo pedir el ticket después (sin red, la venta ya no está…). */
    val errorDeImpresion: String? = null,
    /** En el piloto con eleventa, la tienda solo cobra en efectivo (auditoría 2, A5-06): oculta tarjeta y transferencia. */
    val soloEfectivo: Boolean = false,
) {
    /** Si el ticket puede salir en la caja del cobro y por dónde; null si el POS no lo dice (uno anterior al paso 11). */
    val impresionPosible: ImpresionPosibleDto? get() = cajaDelCobro?.impresion

    /** Lo que viaja en `imprimir`: la casilla, salvo que esa caja diga que no puede. */
    val pideTicket: Boolean get() = imprimir && impresionPosible?.puede != false

    /** El total exacto. */
    val total: Long get() = cotizacion?.totalCentavos ?: totalLocal

    /**
     * Lo que se cobra si todo es en efectivo: lo que diga la cotización (la del servicio manda) y, mientras no contesta, el total.
     * Un POS de hoy contesta el mismo total; uno anterior al 2026-12-05, todavía al peso ([redondeo]).
     */
    val efectivo: Long get() = cotizacion?.efectivoCentavos ?: total
    val aCobrar: Long get() = if (forma == FormaDePago.EFECTIVO) efectivo else total

    /** Lo que el POS le suma (+) o quita (−) al efectivo: cero, salvo con un POS anterior al 2026-12-05, que lo redondea al peso. */
    val redondeo: Long get() = if (forma == FormaDePago.EFECTIVO) efectivo - total else 0
    val recibido: Long get() = recibidoCentavos ?: efectivo
    val cambio: Long get() = if (forma == FormaDePago.EFECTIVO) (recibido - efectivo).coerceAtLeast(0) else 0
    val falta: Long get() = if (forma == FormaDePago.EFECTIVO) (efectivo - recibido).coerceAtLeast(0) else 0

    val conTurno: List<CajaParaMandarDto> get() = cajas.orEmpty().filter { it.turnoAbierto }

    /** La caja en cuyo turno entra el cobro: la elegida o, si solo una tiene turno, esa. */
    val cajaDelCobro: CajaParaMandarDto? get() = conTurno.firstOrNull { it.id == elegida } ?: conTurno.singleOrNull()
    val cargando: Boolean get() = error == null && (cotizacion == null || cajas == null)
    val puedeCobrar: Boolean get() = !cobrando && cotizacion != null && cajaDelCobro != null && falta == 0L && aCobrar > 0
}

/**
 * La hoja «Cobrar»: al abrirse pide lo que costaría (con los precios del servicio) y las cajas con turno; se elige cómo
 * paga y se cobra. El ticket lleva su Id ([IdsDeTicket]), guardado con él: cobrado otra vez (si la respuesta se perdió,
 * aunque se haya reordenado o la app se haya cerrado) no se cobra dos veces.
 *
 * Lo que salió y no contestó se anota antes de mandarlo. Al abrir, primero se pregunta al servicio por eso: si ya es una
 * venta, se enseña «Ya estaba cobrado» y se quita del ticket; si el servicio no sabe contestar (uno de antes, o sin red),
 * se sigue en duda y se puede cobrar igual (con el mismo Id). Lo que está en duda nunca bloquea la venta; solo no sale un
 * cobro que el celular no pudo guardar antes de mandarlo ([SIN_DISCO]), y se dice cómo seguir.
 *
 * @param ultima la caja en que entró el último cobro (en el disco); [guardarUltima] la guarda.
 */
class Cobrador(
    private val canal: CanalDeCobrar,
    private val alcance: CoroutineScope,
    private val ultima: () -> String?,
    private val guardarUltima: (String) -> Unit,
    private val ids: IdsDeTicket = IdsDeTicket(),
    /** Ajustes › Al cobrar › «Imprimir ticket»: cómo sale la casilla en cada cobro. */
    private val imprimirDeFabrica: () -> Boolean = { true },
    /** «Lo que cobré»: cada venta que el servicio contestó bien (también la que ya estaba cobrada: el registro no la repite). */
    private val anotar: (VentaCobradaDto) -> Unit = {},
    /**
     * El cobro no pasó por una impresión (409: ya se cobró en otro ticket, o cambió su precio en Control Print): el ticket
     * se queda con estas. La pantalla las pone en su ticket.
     */
    private val ajustarImpresiones: (ImpresionesDelTicket) -> Unit = {},
    /**
     * Un cobro quedó (este, o uno de antes que no había contestado): la pantalla quita del ticket lo que se cobró (lo
     * escaneado después se queda) y, con [LoCobrado.ensenar], enseña «Cobrado». Devuelve si todo lo cobrado seguía en el
     * ticket; si no (se quitó algo y se volvió a escanear), «Cobrado» pide revisar el ticket con el cliente.
     */
    private val alCobrarse: (LoCobrado) -> Boolean = { true },
    /**
     * Espera a que el ticket, sin lo cobrado, esté en el disco, y dice si quedó. Hasta entonces el Id no se cierra (y si no
     * quedó, tampoco): si la app se cierra en medio, el ticket sigue con su Id en duda y al abrir «Cobrar» se pregunta por
     * él (no se cobra otra vez).
     */
    private val ticketEnDisco: suspend () -> Boolean = { true },
    /** En el piloto con eleventa, solo se cobra en efectivo (auditoría 2, A5-06). */
    private val soloEfectivoDeLaTienda: () -> Boolean = { false },
) {
    private val _estado = MutableStateFlow(EstadoCobro(imprimir = imprimirDeFabrica()))
    val estado: StateFlow<EstadoCobro> = _estado.asStateFlow()

    private var trabajo: Job? = null
    private var renglones: List<RenglonMandado> = emptyList()
    private var impresiones: ImpresionesDelTicket = ImpresionesDelTicket.NINGUNA
    private var ticket: ListaLecturas = ListaLecturas()
    private val contenido: Contenido get() = Contenido.de(ticket, impresiones)

    /**
     * El Id que tenía el ticket al abrir la hoja. Volver a cotizar (después de un cobro que no pasó, quizá con la hoja ya
     * cerrada) usa este: con la copia de [ticket] no se le da Id a un ticket que ya no está en pantalla.
     */
    private var idDeLaHoja: String? = null

    /** Lo que se cotiza: con el Id del ticket, F2 enseña sus impresiones «en el ticket de» este celular. */
    private fun cotizacion(): SolicitudCotizar = SolicitudCotizar(
        renglones, id = idDeLaHoja ?: ids.delTicket(contenido), impresiones = impresiones.delModulo, impresionesControlPrint = impresiones.controlPrint,
    )

    /**
     * Al abrir la hoja (y con «Volver a intentar»): primero, lo que salió antes sin respuesta; luego en qué caja puede entrar
     * y lo que costaría. Mientras se cobra, nada: la hoja enseña ese cobro, que sigue aunque se haya cerrado y vuelto a abrir.
     */
    fun abrir(ticket: ListaLecturas, catalogo: CatalogoDeProductos, impresiones: ImpresionesDelTicket = ImpresionesDelTicket.NINGUNA) {
        if (_estado.value.cobrando) return
        trabajo?.cancel()
        renglones = renglonesParaMandar(ticket, catalogo)
        this.ticket = ticket
        this.impresiones = impresiones
        // Su Id, antes de preguntar por lo de antes: el que ya tenía o, si regresó con «Deshacer» (sus renglones tal cual),
        // el de lo que quedó en duda. Uno escaneado otra vez es otro ticket: se pregunta por el anterior y se dice.
        idDeLaHoja = ids.delTicket(contenido)
        val antes = _estado.value
        val soloEfectivo = soloEfectivoDeLaTienda()
        _estado.value = EstadoCobro(
            totalLocal = totalDe(ticket, catalogo) + impresiones.totalCentavos,
            articulos = ticket.total,
            trabajos = impresiones.lista.size,
            // Lo elegido se conserva al volver a intentar: no se le pregunta otra vez cómo paga. En piloto solo efectivo.
            forma = if (soloEfectivo) FormaDePago.EFECTIVO else (antes.forma.takeIf { antes.cobrada == null } ?: FormaDePago.EFECTIVO),
            elegida = antes.elegida ?: ultima(),
            // Otro ticket: como diga Ajustes. El mismo, al volver a intentar: como se dejó.
            imprimir = if (antes.cobrada == null && antes.error != null) antes.imprimir else imprimirDeFabrica(),
            soloEfectivo = soloEfectivo,
        )
        trabajo = alcance.launch {
            try {
                // Lo que salió sin respuesta, antes de cotizar: si este ticket ya se cobró, se enseña y no se cobra otra vez.
                if (preguntarPorLoDeAntes()) return@launch
                val solicitud = cotizacion()
                // Una tras otra: la primera llamada con la llave hace que la dirección pruebe quién es (Conexion), y dos a la
                // vez se estorbaban en esa comprobación (visto en el emulador: «No se encontró la caja principal»).
                val lista = canal.cajasParaMandar()
                // Una impresión del ticket ya se cobró en otro (409 también al cotizar): sale del ticket y se cotiza sin ella.
                var avisoDeImpresiones: String? = null
                val c = try {
                    canal.cotizar(solicitud)
                } catch (ex: NoSeMando) {
                    avisoDeImpresiones = ajusteDeImpresiones(ex) ?: throw ex
                    canal.cotizar(cotizacion())
                }
                _estado.update { e ->
                    val conTurno = lista.filter { it.turnoAbierto }
                    e.copy(
                        cotizacion = c,
                        cajas = lista,
                        elegida = conTurno.firstOrNull { it.id.equals(e.elegida, ignoreCase = true) }?.id ?: conTurno.singleOrNull()?.id,
                        error = if (conTurno.isEmpty()) SIN_TURNO_PARA_COBRAR else avisoDeImpresiones,
                        totalLocal = c.totalCentavos,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoSeMando) {
                _estado.update { it.copy(error = mensajeDe(e), otraSucursal = e.sinRed && !ids.enDuda()) }
            }
        }
    }

    /**
     * Pregunta al servicio por cada Id que salió sin respuesta en esta sucursal (auditoría 2, A5-01). Ya cobrado: se anota,
     * sale del ticket lo que llevaba y, si era el ticket de ahora, la hoja pasa a «Ya estaba cobrado» (true). No cobrado (el
     * servicio lo dijo): deja de estar en duda. Sin respuesta, o un servicio que no tiene la ruta: sigue en duda, con su Id;
     * se dice que no se sabe, nunca que no se cobró. Nada de esto detiene el cobro.
     */
    private suspend fun preguntarPorLoDeAntes(): Boolean {
        val delTicket = ids.ticket()
        val notas = ArrayList<String>()
        // Este ticket salió a cobrar en otra sucursal y no se sabe si se cobró: aquí no se puede preguntar por él.
        if (ids.enDudaEnOtraSucursal(contenido)) notas += EN_DUDA_EN_OTRA_SUCURSAL
        var sinGuardar = false
        for ((id, salidas) in ids.porPreguntar()) {
            // Ya se cobró en este proceso y salió del ticket; solo falta que el ticket y el cierre queden en el disco.
            if (ids.yaQuitado(id)) {
                withContext(NonCancellable) {
                    if (!ticketEnDisco() || !ids.cerrar(id)) sinGuardar = true
                }
                continue
            }
            val r = try {
                canal.estadoDelCobro(id)
            } catch (e: NoSeMando) {
                null
            }?.takeIf { it.id.equals(id, ignoreCase = true) }
            val venta = r?.venta
            when {
                r?.cobrado == true && venta != null -> {
                    // Ya es una venta: ese Id no se vuelve a cobrar, aunque la hayan cancelado en la caja (eso se dice).
                    val esteTicket = id == delTicket
                    val suyas = ids.salidasDe(id)
                    val cobrado = LoCobrado.de(venta, suyas, ensenar = esteTicket)
                    val todoEstaba = alCobrarse(cobrado)
                    // A «Lo que cobré» solo lo que cobró el celular: una mandada a una caja y cobrada allá, no.
                    if (!venta.cancelada && suyas.any { it.cobro }) anotar(venta)
                    if (esteTicket) {
                        _estado.update {
                            it.copy(cobrada = venta, impresion = venta.impresion, errorDeImpresion = null, cobradoExacto = cobrado.exacto && todoEstaba)
                        }
                    }
                    // Primero el ticket sin lo cobrado en el disco, y después se cierra el Id (sin cortarse a la mitad si la hoja
                    // se vuelve a abrir). Si no quedó en el disco, el Id sigue en duda ahí; en este proceso ya salió.
                    val quedo = withContext(NonCancellable) {
                        val guardado = ticketEnDisco() && ids.cerrar(id)
                        if (!guardado) ids.sinTicketEnDisco(id)
                        guardado
                    }
                    if (esteTicket) {
                        if (!quedo) _estado.update { it.copy(ticketSinGuardar = true) }
                        return true
                    }
                    if (!quedo) sinGuardar = true
                    notas += if (venta.cancelada) "El ticket anterior se cobró con el folio ${venta.folio} y la cancelaron en la ${venta.caja}."
                    else "El ticket anterior sí se cobró: folio ${venta.folio} · ${pesos(venta.cobradoCentavos)}."
                }
                // Un «no» cuenta solo si ese cobro ya tiene un rato: recién salido, todavía puede ir en camino.
                r?.cobrado == false && ids.puedeNegar(id) -> {
                    // Uno mandado a una caja puede estar en su espera: de ese no se dice nada (si se cobra, es con su Id).
                    val cobro = ids.noSeCobro(id).lastOrNull { it.cobro }
                    if (id != delTicket && cobro != null) notas += "El ticket anterior (${cobro.contenido.articulos} art.) no se cobró."
                }
                id == delTicket -> notas += EN_DUDA
                salidas.any { it.cobro } -> notas += "No se sabe si se cobró el ticket anterior: revísalo en las ventas del día de la caja."
            }
        }
        if (sinGuardar) notas += TICKET_SIN_GUARDAR
        _estado.update { it.copy(nota = notas.joinToString(" ").ifEmpty { null }) }
        return false
    }

    fun elegirForma(forma: FormaDePago) = _estado.update {
        if (it.cobrando || (it.soloEfectivo && forma != FormaDePago.EFECTIVO)) it
        else it.copy(forma = forma, error = it.error.takeIf { _ -> it.cotizacion == null })
    }

    /** Lo que entregó el cliente en efectivo; null: exacto. */
    fun recibir(centavos: Long?) = _estado.update { if (it.cobrando) it else it.copy(recibidoCentavos = centavos?.takeIf { c -> c > 0 }) }

    fun referencia(texto: String) = _estado.update { it.copy(referencia = texto.take(LARGO_REFERENCIA)) }

    /** La casilla «Imprimir ticket», solo para esta venta. */
    fun imprimir(si: Boolean) = _estado.update { if (it.cobrando) it else it.copy(imprimir = si) }

    fun elegirCaja(id: String) = _estado.update { if (it.cobrando) it else it.copy(elegida = id, error = null) }

    /**
     * Cobra. Si el servicio lo cobró, [alCobrarse] (la pantalla quita del ticket lo cobrado y enseña «Cobrado») y [alCobrar];
     * si no, el error se queda en la hoja y el ticket, en el celular. Antes de mandarlo se anota que salió: si no contesta
     * (o Android cierra la app), queda en duda con su Id. Si eso no queda en el disco, no se manda ([SIN_DISCO]).
     */
    fun cobrar(alCobrar: (VentaCobradaDto) -> Unit = {}) {
        val e = _estado.value
        val caja = e.cajaDelCobro ?: return
        if (!e.puedeCobrar) return
        val cobro = when (e.forma) {
            FormaDePago.EFECTIVO -> CobroPedido(e.forma.numero, e.recibido)
            FormaDePago.TARJETA -> CobroPedido(e.forma.numero, e.total, e.referencia.trim().ifEmpty { null })
            FormaDePago.TRANSFERENCIA -> CobroPedido(e.forma.numero, e.total)
        }
        val lleva = contenido
        val solicitud = SolicitudCobrar(
            ids.delTicket(lleva), renglones, listOf(cobro), caja = caja.id, totalVisto = e.total, imprimir = e.pideTicket,
            impresiones = impresiones.delModulo, impresionesControlPrint = impresiones.controlPrint,
        )
        val salida = ids.salio(solicitud.id, cobro = true, lleva, e.total) ?: run {
            _estado.update { it.copy(error = SIN_DISCO) }
            return
        }
        _estado.update { it.copy(cobrando = true, error = null) }
        trabajo = alcance.launch {
            try {
                val venta = canal.cobrar(solicitud)
                guardarUltima(caja.id)
                if (venta.id.isNotEmpty() && !venta.id.equals(solicitud.id, ignoreCase = true)) {
                    // El Id de la venta es el del ticket: otra no es lo que se cobró. No se concluye nada; sigue en duda.
                    _estado.update { it.copy(cobrando = false, error = "La caja principal contestó con otra venta (folio ${venta.folio}). $EN_DUDA") }
                    return@launch
                }
                // Nuevo: se cobró justo esto. Ya estaba: lo de una salida de antes con ese Id (la del total que cobró).
                val salidas = ids.salidasDe(solicitud.id)
                val cobrado = if (venta.yaCobrada) LoCobrado.de(venta, salidas) else LoCobrado(venta, lleva)
                val todoEstaba = alCobrarse(cobrado)
                // Una que ya estaba y la cancelaron en la caja: no se cobró otra vez, pero tampoco cuenta como cobrada. Una que
                // ya estaba porque se mandó a una caja y se cobró allá (sin otro cobro de aquí con ese Id), tampoco.
                val deAntes = salidas.filter { it.n != salida.n }
                if (!venta.cancelada && (!venta.yaCobrada || deAntes.isEmpty() || deAntes.any { it.cobro })) anotar(venta)
                _estado.update {
                    it.copy(
                        cobrando = false, cobrada = venta, impresion = venta.impresion, errorDeImpresion = null, nota = null,
                        cobradoExacto = cobrado.exacto && todoEstaba,
                    )
                }
                alCobrar(venta)
                // Primero el ticket sin lo cobrado en el disco, y después se cierra el Id (sin cortarse a la mitad si la hoja
                // se vuelve a abrir). Si no quedó en el disco, el Id sigue en duda ahí (en este proceso ya salió) y
                // «Cobrado» lo dice.
                withContext(NonCancellable) {
                    val quedo = ticketEnDisco() && ids.cerrar(solicitud.id)
                    if (!quedo) {
                        ids.sinTicketEnDisco(solicitud.id)
                        _estado.update { it.copy(ticketSinGuardar = true) }
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: NoSeMando) {
                // Rechazado: no se cobró nada con esta salida. Lo demás (sin red, un error sin código) queda en duda, con su Id.
                if (ex.rechazado) ids.contesto(salida)
                val ajuste = ajusteDeImpresiones(ex)
                _estado.update { it.copy(cobrando = false, error = ajuste ?: mensajeDe(ex), otraSucursal = false) }
                // El total del servicio es otro (cambió un precio, una promoción o una impresión): se vuelve a cotizar.
                if (ex.codigo == "total-distinto" || ajuste != null) recotizar()
            }
        }
    }

    /**
     * «Imprimir el ticket» en «Cobrado»: no salió al cobrar, o no se pidió y ahora sí lo quieren. Cada toque es una petición
     * nueva (con su Id: si la respuesta se pierde, la misma no saca otro papel).
     */
    fun imprimirTicket(nuevoId: () -> String = { java.util.UUID.randomUUID().toString() }) {
        val e = _estado.value
        val venta = e.cobrada ?: return
        if (e.imprimiendo) return
        _estado.update { it.copy(imprimiendo = true, errorDeImpresion = null) }
        alcance.launch {
            try {
                val r = canal.imprimir(venta.id, SolicitudImprimir(nuevoId()))
                _estado.update { it.copy(imprimiendo = false, impresion = r) }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: NoSeMando) {
                _estado.update { it.copy(imprimiendo = false, errorDeImpresion = if (ex.http == 404 && ex.codigo == null) POS_SIN_TICKET else ex.message) }
            }
        }
    }

    /**
     * El 409 de las impresiones (paso 13): no se cobró nada. Quita del ticket las que dice y pone los precios de ahora de
     * Control Print; el ticket sigue con el mismo Id. Devuelve lo que se dice, o null si el error es otro.
     */
    private fun ajusteDeImpresiones(ex: NoSeMando): String? {
        val antes = impresiones
        val (ahora, mensaje) = when (ex.codigo) {
            CODIGO_IMPRESIONES -> {
                val r = leer(ex.cuerpo, ImpresionesAlCobrarDto.serializer()) ?: ImpresionesAlCobrarDto(ex.message.orEmpty())
                antes.ajustar(quitarDelModulo = r.quitar) to r.mensaje
            }
            CODIGO_CONTROL_PRINT -> {
                val r = leer(ex.cuerpo, ControlPrintAlCobrarDto.serializer()) ?: ControlPrintAlCobrarDto(ex.message.orEmpty())
                antes.ajustar(quitarDeControlPrint = r.quitar, precios = r.precios) to r.mensaje
            }
            else -> return null
        }
        val quitadas = antes.lista.size - ahora.lista.size
        val cambiaron = ahora.lista.count { i -> antes.lista.any { it.clave == i.clave && it.precioCentavos != i.precioCentavos } }
        // El ticket sigue con su Id: no depende de lo que lleva.
        impresiones = ahora
        ajustarImpresiones(ahora)
        _estado.update { it.copy(trabajos = ahora.lista.size) }
        val que = listOfNotNull(
            when (quitadas) {
                0 -> null
                1 -> "Se quitó 1 impresión del ticket"
                else -> "Se quitaron $quitadas impresiones del ticket"
            },
            when (cambiaron) {
                0 -> null
                1 -> "1 impresión tiene otro precio"
                else -> "$cambiaron impresiones tienen otro precio"
            },
        ).joinToString(" y ")
        val base = mensaje.ifBlank { ex.message.orEmpty() }.trim()
        return listOf(base, if (que.isEmpty()) "Revisa el total y vuelve a cobrar." else "$que: revisa el total y vuelve a cobrar.")
            .filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun <T> leer(texto: String?, serializador: kotlinx.serialization.KSerializer<T>): T? = try {
        texto?.let { JsonDelPos.decodeFromString(serializador, it) }
    } catch (e: Exception) {
        null
    }

    private suspend fun recotizar() {
        try {
            val c = canal.cotizar(cotizacion())
            _estado.update { it.copy(cotizacion = c, recibidoCentavos = null, totalLocal = c.totalCentavos) }
        } catch (e: NoSeMando) {
            // El aviso del total distinto ya está a la vista; con «Volver a intentar» se cotiza otra vez.
        }
    }

    private fun mensajeDe(e: NoSeMando): String = when {
        e.http == 404 && e.codigo == null -> POS_SIN_COBRO
        e.codigo == "demasiados" && renglones.size <= 2_000 ->
            "La caja principal en su versión actual solo cobra hasta 200 renglones: actualízala o mándalo a una caja."
        // Sin respuesta al cobrar (o un error sin código): no se sabe si se cobró. Con el mismo Id (guardado con el ticket),
        // volver a cobrar no cobra dos veces. Lo que dijo el servicio también se enseña: puede repetirse en cada intento.
        _estado.value.cobrando && !e.rechazado -> listOfNotNull(e.message?.takeIf { it.isNotBlank() }, EN_DUDA).joinToString(" ")
        else -> e.message ?: "La caja principal no lo aceptó."
    }

    companion object {
        /** Lo que se dice de un cobro que no contestó. No dice «no se cobró»: no se sabe. */
        const val EN_DUDA = "No se sabe si se cobró. Vuelve a tocar «Cobrar»: va con el mismo número de ticket y no se cobra dos veces."

        /** Lo que se dice de un ticket que salió a cobrar en otra sucursal sin respuesta: aquí sería otra venta. */
        const val EN_DUDA_EN_OTRA_SUCURSAL =
            "Este ticket salió a cobrar en otra sucursal y no se sabe si se cobró: revísalo allá antes de cobrarlo aquí."

        /**
         * El celular no pudo guardar que el cobro sale (sin espacio, un error de Android): no se manda, y se dice cómo seguir.
         * Si la app se cerrara con un cobro mandado sin guardar, no quedaría en duda y se podría cobrar otra vez.
         */
        const val SIN_DISCO =
            "No se cobró: el celular no pudo guardar el cobro antes de mandarlo (¿sin espacio?). Libera espacio y vuelve a tocar «Cobrar», o cóbralo en la caja."

        /** Se cobró, pero el ticket sin lo cobrado no quedó guardado en el celular: lo dicen «Cobrado» y la nota de «Cobrar». */
        const val TICKET_SIN_GUARDAR = "El celular no pudo guardar el ticket después del cobro (¿sin espacio?): libera espacio."

        const val CODIGO_IMPRESIONES = "impresiones"
        const val CODIGO_CONTROL_PRINT = "control-print"

        /** «Efectivo», «Tarjeta» o «Transferencia por verificar», como lo dice «Cobrado». */
        fun comoPago(venta: VentaCobradaDto): String = venta.cobros.mapNotNull { c ->
            when (FormaDePago.deNumero(c.forma)) {
                FormaDePago.EFECTIVO -> "efectivo"
                FormaDePago.TARJETA -> "tarjeta"
                FormaDePago.TRANSFERENCIA -> "transferencia, por verificar"
                null -> null
            }
        }.distinct().joinToString(" y ").ifEmpty { "cobrado" }
    }
}
