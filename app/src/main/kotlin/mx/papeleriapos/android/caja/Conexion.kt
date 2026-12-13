package mx.papeleriapos.android.caja

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mx.papeleriapos.android.copia.AlmacenCopia
import mx.papeleriapos.android.copia.Copia
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException

/** Cómo está la red con la caja principal, por lo que tarda el latido: como la franja de la caja de Windows. */
enum class Red { SIN_PROBAR, BUENA, LENTA, CAIDA }

/**
 * Una sucursal enlazada (Ajustes › La conexión › «Sucursales enlazadas»): su caja en esa sucursal y dónde estaba su caja
 * principal la última vez. Sin la llave: es para la pantalla.
 */
data class Enlace(val cajaId: String, val sucursal: String, val caja: String, val serie: String, val direccion: Direccion)

/** Lo que Ajustes › La conexión dice de la copia. */
data class ResumenCopia(val variantes: Int, val codigos: Int, val guardadaEn: Long, val version: Long, val nombreTienda: String?, val sucursal: String)

/**
 * El estado de la conexión, para la pantalla. [alta] null: este celular no está dado de alta. [aviso]: lo último que
 * salió mal, para enseñarlo tal cual (el servicio escribe sus mensajes para eso); null si nada.
 */
data class EstadoConexion(
    val alta: Alta? = null,
    val red: Red = Red.SIN_PROBAR,
    /** La última vez que el servicio contestó (ms del reloj de pared); null si nunca en este proceso. */
    val ultimaVez: Long? = null,
    val copia: ResumenCopia? = null,
    /** Bajando la copia completa (varios MB): mientras, se sigue con la de antes si la hay. */
    val bajando: Boolean = false,
    val aviso: String? = null,
    /**
     * Con la red caída, por qué se ve que no contesta ([Diagnostico.alLatir]: sin Wi-Fi, una VPN, otra red); null si no se
     * ve nada raro en el celular o la red está bien.
     */
    val causa: String? = null,
    /**
     * La caja le quitó el acceso a este celular y el dueño todavía no lo ha visto en Ajustes › La conexión: se guarda en
     * el disco ([AlmacenAlta.leerAviso]) y la pantalla principal también lo dice, discreto.
     */
    val sinAcceso: Boolean = false,
    /** Ya se leyó el disco: antes de esto no se sabe si hay alta. */
    val leida: Boolean = false,
    /** Todas las sucursales enlazadas, la activa también, en el orden en que se dieron de alta. */
    val enlaces: List<Enlace> = emptyList(),
    /**
     * La caja principal contestó por HTTP y lo probó con su firma, porque todavía no habla cifrado (una de antes de la red cifrada,
     * auditoría 2, A6-12): «Sin cifrar: actualiza la caja principal». Falso por TLS y mientras no se sabe.
     */
    val sinCifrar: Boolean = false,
    /** El servicio de la caja principal es de una versión anterior sin acuerdo de versiones compatible (auditoría 2, A5-05). */
    val posDesactualizado: Boolean = false,
    /** La caja principal rechazó esta versión de la app (426 / actualiza-app): hay que actualizar la app. */
    val actualizaApp: Boolean = false,
    /** La versión que dijo la caja principal en el último alta o latido. */
    val versionPos: String? = null,
    /** En el piloto con eleventa, la tienda solo cobra en efectivo (auditoría 2, A5-06). */
    val soloEfectivo: Boolean = false,
) {
    /** Las sucursales enlazadas que no son la activa: a las que se puede cambiar. */
    val otras: List<Enlace> get() = enlaces.filter { e -> !e.cajaId.equals(alta?.caja?.id, ignoreCase = true) }

    /** Aviso visible (no bloqueante) cuando falta actualizar la app o el POS de la tienda. */
    val avisoVersion: String?
        get() = when {
            actualizaApp -> Conexion.AVISO_ACTUALIZA_APP
            posDesactualizado -> Conexion.AVISO_ACTUALIZA_POS
            else -> null
        }
}

/**
 * La conexión del celular con la caja principal (docs/celular-como-caja.md, «La secuencia de la app»): el alta, el
 * latido mientras la app está al frente, la copia del catálogo y sus cambios, y volver a encontrar la caja principal si
 * cambia de IP. Todo lo que cambia el alta o la copia corre en un solo hilo, en orden. Un objeto por proceso ([del]); las
 * pruebas lo arman con sus piezas.
 *
 * Lo que nunca hace: abrir turno, vender, mandar a la bandeja ni pedir la sesión de nadie. Y nunca late en segundo plano:
 * solo entre [alFrente] y [alFondo].
 *
 * La red cifrada (auditoría 2, A6-12; docs/propuestas/sesion-y-tls.md del POS, decisiones 1 y 2): con la llave del servicio
 * guardada, primero TLS con esa llave fijada ([LlaveFijada]). Un alta con llave nueva habla solo por TLS y prueba quién es con la
 * identidad versión 2; una con la llave de antes la estrena por TLS en dos pasos. Solo si la red cifrada no contesta y nunca ha
 * hablado TLS con esa caja principal, por HTTP, y solo si la versión 1 viene firmada con la llave guardada.
 */
/**
 * A dónde se manda el ticket (docs/celular-como-caja.md del POS, paso 9): [Conexion] con la llave del alta; las pruebas,
 * uno de mentiras.
 */
interface CanalDeMandar {
    suspend fun cajasParaMandar(): List<CajaParaMandarDto>
    suspend fun mandar(solicitud: SolicitudMandarTicket): TicketMandadoDto
}

/** Cobrar en el celular (paso 10): las cajas con turno, lo que costaría y el cobro. Las pruebas ponen el suyo. */
interface CanalDeCobrar {
    suspend fun cajasParaMandar(): List<CajaParaMandarDto>
    suspend fun cotizar(solicitud: SolicitudCotizar): CotizacionDto
    suspend fun cobrar(solicitud: SolicitudCobrar): VentaCobradaDto

    /** El ticket de una venta ya cobrada, en la impresora de la caja donde entró. */
    suspend fun imprimir(ventaId: String, solicitud: SolicitudImprimir): ImpresionDto = throw NoSeMando("Esta caja principal todavía no imprime lo que cobra el celular.")

    /**
     * Si el ticket con ese Id ya es una venta (auditoría 2, A5-01). Sin la ruta (un POS de antes, o las pruebas que no la
     * ponen), como ese POS: 404, y no se sabe.
     */
    suspend fun estadoDelCobro(id: String): EstadoDelCobroDto = throw NoSeMando("Esta caja principal todavía no dice si un ticket ya se cobró.", http = 404)
}

/** Mandar un conteo a una caja: a cuáles se puede, mandarlo y cómo van. Las pruebas ponen el suyo. */
interface CanalDeContar {
    suspend fun cajasParaContar(): List<CajaParaContarDto>
    suspend fun mandarConteo(solicitud: SolicitudMandarConteo): ConteoMandadoDto
    suspend fun conteosMandados(): List<ConteoMandadoDto>
}

/** Las impresiones por cobrar (encargo al POS): la lista y sus miniaturas, con la llave del celular. Las pruebas ponen el suyo. */
interface CanalDeImpresiones {
    /** null: con [firma] igual a la de ahora, no cambió nada. */
    suspend fun impresionesPorCobrar(firma: Long? = null): mx.papeleriapos.android.impresiones.ImpresionesDelCelularDto?

    /** Cuántas faltan cobrar (el número del botón); null si no se sabe. Las pruebas que no lo usan no lo ponen. */
    suspend fun cuantasPorCobrar(): mx.papeleriapos.android.impresiones.CuantasImpresionesDto? = null

    /** La miniatura de [tarjeta] (PNG), o null si no tiene. */
    suspend fun miniatura(tarjeta: mx.papeleriapos.android.impresiones.TarjetaImpresion): ByteArray?
}

/** La foto del producto (paso 12): ponerla, quitarla y bajarla, con la llave del celular. Las pruebas ponen el suyo. */
interface CanalDeFotos {
    /** Manda el JPEG ya achicado; al guardarse, la copia del celular ya dice que ese producto tiene foto. */
    suspend fun ponerFoto(varianteId: String, jpeg: ByteArray): FotoGuardadaDto
    suspend fun quitarFoto(varianteId: String)

    /** El JPEG guardado en la caja principal, o null si ese producto no tiene foto. */
    suspend fun bajarFoto(varianteId: String): ByteArray?
}

/**
 * Observa cambios de red del celular mientras la app está al frente para reconectar enseguida (auditoría 2, A5-10).
 * Las pruebas pasan su propia implementación para simular cambios de red sin Android.
 */
fun interface VigilanteDeRed {
    /** Empieza a avisar con [alCambiar] y devuelve cómo dejar de observar. */
    fun observar(alCambiar: () -> Unit): () -> Unit

    companion object {
        val NINGUNO = VigilanteDeRed { {} }

        fun de(contexto: Context): VigilanteDeRed = VigilanteDeRed { alCambiar ->
            val cm = try {
                contexto.getSystemService(ConnectivityManager::class.java)
            } catch (_: Throwable) {
                null
            } ?: return@VigilanteDeRed {}
            val redInicial = try {
                cm.activeNetwork
            } catch (_: RuntimeException) {
                null
            }
            var primerAvisoIgnorado = false
            val peticion = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val aviso = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!primerAvisoIgnorado && redInicial != null && network == redInicial) {
                        primerAvisoIgnorado = true
                        return
                    }
                    primerAvisoIgnorado = true
                    alCambiar()
                }

                override fun onLost(network: Network) {
                    primerAvisoIgnorado = true
                    alCambiar()
                }
            }
            try {
                cm.registerNetworkCallback(peticion, aviso)
            } catch (_: RuntimeException) {
                return@VigilanteDeRed {}
            }
            {
                try {
                    cm.unregisterNetworkCallback(aviso)
                } catch (_: RuntimeException) {
                }
            }
        }
    }
}

/**
 * No se pudo: el mensaje es para enseñarlo tal cual; [codigo], el del servicio si contestó; [sinRed], si no contestó;
 * [http], el estado con que contestó (404: ese servicio todavía no tiene esa ruta).
 */
/** [cuerpo]: lo que contestó el servicio en un 409, para los que traen más que el mensaje (las impresiones al cobrar). */
class NoSeMando(mensaje: String, val codigo: String? = null, val sinRed: Boolean = false, val http: Int? = null, val cuerpo: String? = null) : Exception(mensaje)

/**
 * El alta ya abierta por TLS ([Conexion.abrirAlta]): la dirección de la caja principal (su IP y el puerto HTTP, para encontrarla
 * después por UDP), el puerto TLS, lo que dijo `api/estado` y la llave del certificado de ese saludo, la única con que siguen el
 * usuario y el PIN.
 */
data class AltaAbierta(val direccion: Direccion, val puertoCifrado: Int, val llaveVista: String, val estado: EstadoServicioDto, val posDesactualizado: Boolean = false) {
    /** Lo que compara el dueño con Configuración › Cajas de la caja principal: la huella larga de [llaveVista]. */
    val huella: String get() = HuellaLarga.de(llaveVista).orEmpty()

    /** La red cifrada de la caja principal, solo con [llaveVista]. */
    val cifrada: Direccion get() = direccion.cifrada(puertoCifrado, llaveVista)
}

class Conexion(
    private val almacenAlta: AlmacenAlta,
    private val almacenCopia: AlmacenCopia,
    private val cliente: ClienteCaja,
    /** El modelo de este celular, como se verá en Configuración › Cajas. */
    val equipo: String,
    private val descubrir: suspend () -> List<Direccion> = { Descubrimiento.buscar() },
    private val reloj: () -> Long = System::currentTimeMillis,
    /** Un reloj que no retrocede, para medir el latido. */
    private val cronometro: () -> Long = SystemClock::elapsedRealtime,
    hilo: CoroutineDispatcher? = null,
    private val msEntreLatidos: Long = MS_ENTRE_LATIDOS,
    /** Las interfaces de red del celular, para decir la causa cuando no contesta ([Diagnostico]); las pruebas pasan la suya. */
    private val leerRed: () -> EstadoDeRed? = EstadoDeRed::actual,
    /** Observador de cambios de red para reconectar rápido al cambiar de Wi-Fi (auditoría 2, A5-10). */
    private val vigilanteDeRed: VigilanteDeRed = VigilanteDeRed.NINGUNO,
) : CanalDeMandar, CanalDeCobrar, CanalDeFotos, CanalDeContar, CanalDeImpresiones {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val hilo: CoroutineDispatcher = hilo ?: Dispatchers.IO.limitedParallelism(1)
    private val alcance = CoroutineScope(SupervisorJob() + this.hilo)

    private val _estado = MutableStateFlow(EstadoConexion())
    val estado: StateFlow<EstadoConexion> = _estado.asStateFlow()

    private val _copia = MutableStateFlow<Copia?>(null)
    /** La copia del catálogo; null sin alta, mientras se lee el disco o mientras baja la primera. */
    val copia: StateFlow<Copia?> = _copia.asStateFlow()

    private var leida = false
    private var alta: Alta? = null
    private var latido: Job? = null
    private var despertar: Channel<Unit>? = null
    private val candadoFrente = Any()
    private val frentes = LinkedHashSet<String>()
    private val alFrente: Boolean get() = synchronized(candadoFrente) { frentes.isNotEmpty() }
    private var dejarDeVigilarRed: (() -> Unit)? = null

    /**
     * Lo último que se escribió en el registro de una caída (sus causas): una caída que sigue igual
     * no se vuelve a escribir cada 30 s. Se borra cuando contesta.
     */
    private var caidaRegistrada: String? = null

    /** La falla con la que no contestó la identidad (para el registro): [comprobar] la traga para decidir. */
    private var fallaDeIdentidad: Throwable? = null

    /** Latidos seguidos sin respuesta: con [FALLOS_PARA_BUSCAR] se busca la caja principal por UDP por si cambió de IP. */
    private var fallos = 0

    /**
     * La dirección guardada todavía no prueba quién es ([Identidad]): al leer el alta del disco y después de cualquier
     * caída. Mientras, la llave no sale hacia ella (como la caja de Windows): en esa IP puede haber ya otro equipo.
     */
    private var sinComprobar = false

    /**
     * Cambia con cada alta y al olvidarla: lo que termina después (una copia que bajaba, una búsqueda por UDP) ve que ya
     * no es la suya y no publica nada.
     */
    private var generacion = 0L

    /** La copia completa que está bajando (una sola a la vez); no la cancela irse al fondo. */
    private var descarga: Job? = null

    /**
     * Un solo estreno a la vez ([estrenarUnaVez]). El latido y una pregunta pueden estar los dos probando quién es la caja principal (al
     * abrir la app o después de una caída), y el hilo queda libre mientras uno espera la red. Sin esto, el segundo mandaba la llave de
     * antes después de que el primero ya la había cambiado, recibía 401 «caja-sin-alta» y el celular se quedaba sin alta.
     */
    private val unEstreno = Mutex()

    // ---- Lo que se lee del disco ----

    /** Empieza a leer el alta y la copia del disco, sin esperar (al abrir la app, fuera de la apertura de la cámara). */
    fun precargar() {
        alcance.launch { leerSiFalta() }
    }

    private fun leerSiFalta() {
        if (leida) return
        leida = true
        alta = almacenAlta.leer()
        sinComprobar = alta != null
        val c = alta?.let { a -> almacenCopia.leer(a.caja.id)?.takeIf { it.caja.id.equals(a.caja.id, ignoreCase = true) } }
        _copia.value = c
        val pendiente = if (alta == null) almacenAlta.leerAviso() else null
        val enlaces = enlaces()
        _estado.update {
            if (pendiente != null) it.copy(alta = null, copia = null, aviso = pendiente, sinAcceso = true, leida = true, enlaces = enlaces)
            else it.copy(alta = alta, copia = c?.resumen(), leida = true, enlaces = enlaces)
        }
    }

    // ---- El latido ----

    /**
     * [quien] pasó al frente: late ahora y cada [msEntreLatidos] hasta que todos salgan con [alFondo].
     * Si otro dueño entra cuando ya estaba al frente (ej. el verificador de precios), despierta un latido ahora
     * para poner la copia al día (auditoría 2, A5-09).
     */
    fun alFrente(quien: String = "app") {
        synchronized(candadoFrente) {
            val nuevo = frentes.add(quien)
            if (dejarDeVigilarRed == null) {
                dejarDeVigilarRed = vigilanteDeRed.observar(::alCambiarRed)
            }
            if (latido?.isActive == true) {
                if (nuevo) despertarLatido()
                return
            }
            arrancarLatido()
        }
    }

    /** [quien] pasó a segundo plano: si nadie queda al frente, ni latidos ni cambios hasta que vuelva. */
    fun alFondo(quien: String = "app") {
        synchronized(candadoFrente) {
            frentes.remove(quien)
            if (frentes.isEmpty()) {
                latido?.cancel()
                latido = null
                dejarDeVigilarRed?.invoke()
                dejarDeVigilarRed = null
            }
        }
    }

    private fun arrancarLatido() {
        val canal = Channel<Unit>(Channel.CONFLATED)
        despertar = canal
        latido = alcance.launch {
            leerSiFalta()
            while (isActive && alFrente) {
                latir()
                withTimeoutOrNull(msEntreLatidos) { canal.receive() }
            }
        }
    }

    private fun despertarLatido(reiniciar: Boolean = false) {
        if (reiniciar) {
            latido?.cancel()
            arrancarLatido()
        } else {
            despertar?.trySend(Unit)
        }
    }

    /** Cambió la red del celular: tira conexiones viejas, marca por comprobar y despierta el latido enseguida (A5-10). */
    private fun alCambiarRed() {
        cliente.cerrarConexiones()
        alcance.launch {
            if (alta != null) sinComprobar = true
            fallos = 0
            if (alFrente) {
                synchronized(candadoFrente) {
                    if (alFrente) despertarLatido(reiniciar = true)
                }
            }
        }
    }

    /**
     * Un latido: `GET /api/estado` con la llave (antes, si hace falta, que la dirección pruebe quién es); si las versiones
     * cambiaron, los cambios (o la copia completa). Con las mismas versiones también pide los cambios, que salen casi
     * vacíos, solo para saber si la llave sigue sirviendo: `/api/estado` contesta a cualquiera, con llave o sin ella.
     */
    suspend fun latir() = withContext(hilo) { latirEnElHilo() }

    private suspend fun latirEnElHilo() {
        var a = alta ?: return
        val gen = generacion
        if (sinComprobar) {
            a = when (comprobar(a)) {
                Comprobacion.PROBADA -> alta ?: return
                Comprobacion.NO_CONTESTA -> {
                    sinContestar(a, gen, fallaDeIdentidad)
                    return
                }
                Comprobacion.OTRO -> {
                    _estado.update { it.copy(red = Red.CAIDA) }
                    reencontrar(a, gen) ?: return
                }
                Comprobacion.NO_LA_CONOCE -> {
                    if (gen == generacion) olvidarAlta(SIN_ACCESO)
                    return
                }
            }
            if (gen != generacion) return
            sinComprobar = false
        }
        val desde = cronometro()
        val estadoServicio = try {
            cliente.estado(a.destino, a.llave, a.caja.id)
        } catch (e: ErrorDelPos) {
            if (gen != generacion) return
            when {
                e.sinAlta -> sinLlave(a, gen)
                e.actualizaApp -> _estado.update { it.copy(aviso = e.message, actualizaApp = true) }
                else -> _estado.update { it.copy(aviso = e.message) }
            }
            return
        } catch (e: IOException) {
            if (gen == generacion) sinContestar(a, gen, e)
            return
        }
        if (gen != generacion) return
        fallos = 0
        contesto()
        val tardo = cronometro() - desde
        val formatoIncompatible = estadoServicio.formatoCopia?.let { it > Copia.FORMATO_MAXIMO } == true
        _estado.update {
            it.copy(
                red = if (tardo >= MS_LENTA) Red.LENTA else Red.BUENA,
                ultimaVez = reloj(),
                aviso = if (formatoIncompatible) AVISO_ACTUALIZA_APP else null,
                causa = null,
                posDesactualizado = cliente.posDesactualizado.value,
                actualizaApp = formatoIncompatible,
                versionPos = estadoServicio.version.ifBlank { it.versionPos },
                soloEfectivo = estadoServicio.pilotoEleventa,
            )
        }
        val c = _copia.value
        if (formatoIncompatible) {
            if (c != null) pedirCambios(a, c, gen, aplicar = false)
            return
        }
        when {
            c == null -> bajarCompleta(a)
            c.desactualizada(estadoServicio.versionDatos, estadoServicio.versionExistencias, estadoServicio.base, estadoServicio.formatoCopia) -> pedirCambios(a, c, gen, aplicar = true)
            else -> pedirCambios(a, c, gen, aplicar = false)
        }
    }

    /** La caja principal no contestó: la dirección queda sin comprobar y, a los [FALLOS_PARA_BUSCAR], se busca por UDP. */
    private suspend fun sinContestar(a: Alta, gen: Long, falla: Throwable?) {
        sinComprobar = true
        fallos++
        caida(a, "El latido no contestó", falla)
        if (fallos >= FALLOS_PARA_BUSCAR) {
            fallos = 0
            reencontrar(a, gen)
        }
    }

    /** Con [aplicar] falso, los cambios solo se piden para saber si la llave sigue sirviendo: no se aplica ni se guarda nada. */
    private suspend fun pedirCambios(a: Alta, c: Copia, gen: Long, aplicar: Boolean) {
        val cambios = try {
            cliente.cambios(a.destino, a.llave, c)
        } catch (e: ErrorDelPos) {
            if (gen != generacion) return
            when {
                e.sinAlta -> sinLlave(a, gen)
                e.actualizaApp -> _estado.update { it.copy(aviso = e.message, actualizaApp = true) }
                aplicar -> _estado.update { it.copy(aviso = e.message) }
            }
            return
        } catch (e: IOException) {
            if (gen == generacion) {
                sinComprobar = true
                caida(a, "Los cambios no contestaron", e)
            }
            return
        }
        if (!aplicar || gen != generacion) return
        if (cambios.paqueteCompleto != null) {
            bajarCompleta(a)
            return
        }
        when (val res = c.aplicarClasificado(cambios, reloj())) {
            is Copia.ResultadoCambios.SinCambios -> {
                if (res.copia !== c) {
                    _copia.value = res.copia
                    _estado.update { it.copy(copia = res.copia.resumen()) }
                }
            }
            is Copia.ResultadoCambios.SoloExistencias -> {
                publicarExistencias(res.copia, res.cambiadas)
            }
            is Copia.ResultadoCambios.Catalogo -> {
                publicar(res.copia)
            }
        }
    }

    /**
     * La copia completa: la primera vez, cuando los cambios dicen que se baje entera o cuando la de aquí no se pudo leer.
     * Una sola a la vez: si ya está bajando, espera a esa. Corre aparte del latido: irse al fondo no la tira.
     */
    private suspend fun bajarCompleta(a: Alta) {
        val activa = descarga?.takeIf { it.isActive } ?: iniciarDescarga(a)
        activa.join()
    }

    private fun iniciarDescarga(a: Alta): Job {
        val gen = generacion
        return alcance.launch { descargar(a, gen) }.also { descarga = it }
    }

    private suspend fun descargar(a: Alta, gen: Long) {
        _estado.update { it.copy(bajando = true) }
        try {
            val paquete = cliente.paquete(a.destino, a.llave, a.caja.id)
            if (paquete.formato != null && paquete.formato > Copia.FORMATO_MAXIMO) {
                if (gen == generacion) _estado.update { it.copy(aviso = AVISO_ACTUALIZA_APP, actualizaApp = true) }
                return
            }
            val nueva = Copia.dePaquete(paquete, reloj())
            // Mientras bajaba se olvidó el alta (o se dio otra): no es de nadie.
            if (gen != generacion) return
            publicar(nueva)
            // La copia bajó: el servicio contestó (lo que tardó no dice nada de la red, son varios MB).
            contesto()
            _estado.update { it.copy(aviso = null, causa = null, red = if (it.red == Red.LENTA) Red.LENTA else Red.BUENA, ultimaVez = reloj()) }
        } catch (e: ErrorDelPos) {
            if (gen != generacion) return
            when {
                e.sinAlta -> sinLlave(a, gen)
                e.actualizaApp -> _estado.update { it.copy(aviso = e.message, actualizaApp = true) }
                else -> _estado.update { it.copy(aviso = e.message) }
            }
        } catch (e: IOException) {
            if (gen != generacion) return
            sinComprobar = true
            caida(a, "La copia no terminó de bajar", e)
            _estado.update { it.copy(aviso = "No se pudo bajar la copia del catálogo: se vuelve a intentar.") }
        } finally {
            if (gen == generacion) _estado.update { it.copy(bajando = false) }
        }
    }

    /**
     * La caja principal no contestó: la red queda caída con su causa, si se ve una. Al registro solo va la primera vez
     * de cada caída, o si cambia la causa: no cada 30 s.
     */
    private fun caida(a: Alta, que: String, falla: Throwable?) {
        val red = leerRed()
        val causas = Diagnostico.causas(red, a.direccion.ip)
        val causa = Diagnostico.alLatir(a.direccion, red)
        _estado.update { it.copy(red = Red.CAIDA, causa = causa) }
        // Solo la causa: la clase de la falla cambia entre llamadas (sin ruta, tiempo agotado) y llenaría el registro.
        val clave = causas.joinToString()
        if (clave == caidaRegistrada) return
        caidaRegistrada = clave
        registrar("$que (${a.direccion}): ${falla?.let(Diagnostico::deLaFalla) ?: "sin respuesta"}; red: ${Diagnostico.registro(red, causas)}")
    }

    /** Contestó: si venía de una caída, el registro lo dice una vez. */
    private fun contesto() {
        if (caidaRegistrada == null) return
        caidaRegistrada = null
        registrar("La caja principal volvió a contestar", aviso = false)
    }

    /**
     * Al buscar o al escribir la IP durante el alta, cuando no contesta nadie: lee la red del celular y lo escribe en el
     * registro. [ip] es la que se escribió (null al buscar por UDP).
     */
    fun redAlFallar(que: String, ip: Direccion?, falla: Throwable?): EstadoDeRed? {
        val red = leerRed()
        registrar("$que${ip?.let { " ($it)" } ?: ""}: ${falla?.let(Diagnostico::deLaFalla) ?: "sin respuesta"}; red: ${Diagnostico.registro(red, Diagnostico.causas(red, ip?.ip))}")
        return red
    }

    private fun publicar(c: Copia) {
        almacenCopia.guardar(c)
        _copia.value = c
        _estado.update { it.copy(copia = c.resumen()) }
    }

    private fun publicarExistencias(c: Copia, cambiadas: Map<String, Double>) {
        almacenCopia.guardarExistencias(c, cambiadas)
        _copia.value = c
        _estado.update { it.copy(copia = c.resumen()) }
    }

    private enum class Comprobacion { PROBADA, NO_CONTESTA, OTRO, NO_LA_CONOCE }

    /**
     * Si en la dirección guardada sigue la caja principal ([probar]), sin mandarle la llave antes de que lo pruebe. Si lo prueba,
     * [alta] queda como la dejó la prueba (la llave del servicio nueva y firmada, la de este celular estrenada) y se guarda.
     */
    private suspend fun comprobar(a: Alta): Comprobacion = when (val p = probar(a, a.direccion)) {
        is Prueba.Es -> {
            usar(a, p)
            Comprobacion.PROBADA
        }
        Prueba.NoContesta -> Comprobacion.NO_CONTESTA
        Prueba.Otro -> Comprobacion.OTRO
        Prueba.NoLaConoce -> Comprobacion.NO_LA_CONOCE
    }

    /**
     * Un 401 «caja-sin-alta»: solo se olvida la llave si quien lo dice es la caja principal. Si la dirección guardada
     * prueba quién es, le quitaron el acceso. Si no lo prueba (en esa IP ya hay otro POS, o la caja ya no conoce a este
     * celular y no puede firmar), se busca por UDP: si la caja principal está en otra IP, se muda; si nadie lo prueba, se
     * olvida. Si no contesta nadie, se revisa en el siguiente latido.
     *
     * Se prueba con el alta de ahora, no con [a] (la de cuando salió la pregunta). Y solo se olvida si la llave rechazada sigue siendo la
     * del alta ya terminada la prueba: si un estreno la cambió mientras esa pregunta iba en camino (o mientras se esperaba a que
     * terminara), el 401 era para la de antes. Entonces no se olvida nada y regresa false: quien preguntó puede hacerlo otra vez, una
     * sola, con la de ahora ([intentar]). True si el 401 vale para la llave de ahora.
     */
    private suspend fun sinLlave(a: Alta, gen: Long): Boolean {
        val vigente = alta?.takeIf { it.caja.id.equals(a.caja.id, ignoreCase = true) } ?: a
        val prueba = comprobar(vigente)
        if (alta?.let { it.caja.id.equals(a.caja.id, ignoreCase = true) && it.llave != a.llave } == true) return false
        when (prueba) {
            Comprobacion.PROBADA, Comprobacion.NO_LA_CONOCE -> Unit
            Comprobacion.NO_CONTESTA -> {
                sinComprobar = true
                return true
            }
            Comprobacion.OTRO -> {
                sinComprobar = true
                if (reencontrar(vigente, gen) != null) return true
            }
        }
        if (gen == generacion) olvidarAlta(SIN_ACCESO)
        return true
    }

    /**
     * La caja principal cambió de IP: se busca otra vez por UDP y, antes de mandarle la llave, se le pide que pruebe quién
     * es ([probar]). Se acepta la primera que lo prueba; null si ninguna (o si mientras se olvidó el alta).
     */
    private suspend fun reencontrar(a: Alta, gen: Long): Alta? {
        val candidatas = try {
            descubrir()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        for (d in candidatas) {
            if (d == a.direccion) continue
            val p = probar(a, d) as? Prueba.Es ?: continue
            if (gen != generacion) return null
            usar(a, p)
            sinComprobar = false
            fallos = 0
            return alta
        }
        return null
    }

    // ---- Quién es la caja principal: TLS primero ----

    /** Lo que se supo de un servicio al pedirle que pruebe que es la caja principal de un alta. */
    private sealed interface Prueba {
        /** Lo probó: [alta] es como queda (en esa dirección, quizá con otra llave del servicio o la de este celular estrenada). */
        data class Es(val alta: Alta, val sinCifrar: Boolean) : Prueba

        /** No contestó (o no a tiempo). */
        data object NoContesta : Prueba

        /** Contestó, pero no probó ser la caja principal de esta alta: no se le manda la llave. */
        data object Otro : Prueba

        /** La caja principal, por TLS con su llave (así que es ella), dice que ya no conoce a este celular. */
        data object NoLaConoce : Prueba
    }

    /**
     * Si en [d] (su IP y el puerto HTTP) contesta la caja principal de [a] y lo prueba, como `ReencuentroDeLaPrincipal` de la caja:
     *
     * - con la llave nueva, solo la identidad versión 2, por TLS; nunca baja;
     * - con la llave de antes y la del servicio guardada, primero TLS con esa llave fijada, para estrenar la nueva ([estrenar]);
     * - sin llave del servicio guardada (un alta de antes de que el servicio la tuviera), no hay contra qué fijar TLS: la versión
     *   1 por HTTP, como antes. Esa alta se da de alta otra vez (Ajustes › La conexión lo dice).
     */
    private suspend fun probar(a: Alta, d: Direccion): Prueba = when {
        a.llaveDelServicio == null -> versionUno(a, d)
        a.llaveNueva -> versionDos(a, d)
        else -> estrenarUnaVez(a, d)
    }

    /**
     * [estrenar], de uno en uno ([unEstreno]). Dentro, el alta se lee otra vez: la de este celular, no la copia de quien llamó. Si otro
     * estreno terminó mientras se esperaba, ya es la nueva y se prueba con la versión 2 en [d], como lo haría [probar] con ella: no sale
     * ninguna llave, y ninguna dirección queda como probada sin probarla (también si [d] es otra, al buscar por UDP).
     */
    private suspend fun estrenarUnaVez(a: Alta, d: Direccion): Prueba = unEstreno.withLock {
        val vigente = alta?.takeIf { it.caja.id.equals(a.caja.id, ignoreCase = true) } ?: a
        if (vigente.llaveNueva) versionDos(vigente, d) else estrenar(vigente, d)
    }

    /**
     * La identidad versión 1, por HTTP en [d], sin llave en la pregunta ([Identidad.esLaCajaPrincipal]): con la llave del servicio
     * guardada, solo si la firma es de ella. Es lo único que deja hablar por HTTP (decisión 1 del POS, «Bajar a HTTP»).
     */
    private suspend fun versionUno(a: Alta, d: Direccion): Prueba {
        val reto = Identidad.nuevoReto()
        val respuesta = try {
            cliente.identidad(d, a.caja.id, reto)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            fallaDeIdentidad = e
            return Prueba.NoContesta
        } catch (e: Exception) {
            return Prueba.Otro
        }
        return if (Identidad.esLaCajaPrincipal(respuesta, a.llave, a.llaveDelServicio, a.caja.id, reto, d)) Prueba.Es(a.copy(direccion = d), sinCifrar = true) else Prueba.Otro
    }

    /**
     * La identidad versión 2, por TLS en la IP de [d] y el puerto TLS del alta ([Identidad.revisarDos]). El certificado no se fija
     * aquí, se anota: así una caja principal que cambió su llave y la firmó con la de antes se reconoce, y desde entonces solo
     * la nueva; con otra llave sin esa firma, es otra.
     */
    private suspend fun versionDos(a: Alta, d: Direccion): Prueba {
        val cifrada = Direccion(d.ip, a.puertoCifrado)
        val reto = Identidad.nuevoReto()
        val vista = try {
            cliente.identidadDos(cifrada, a.caja.id, reto)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            fallaDeIdentidad = e
            return Prueba.NoContesta
        } catch (e: Exception) {
            return Prueba.Otro
        }
        return when (val r = Identidad.revisarDos(vista.respuesta, vista.llaveVista, a.llave, a.llaveDelServicio, a.caja.id, reto, cifrada)) {
            is Identidad.ResultadoDos.Probo -> Prueba.Es(a.copy(direccion = d, yaHabloTls = true), sinCifrar = false)
            is Identidad.ResultadoDos.CambioDeLlave -> {
                registrar(
                    "La caja principal (${cifrada}) cambió su llave (${Identidad.huellaCorta(a.llaveDelServicio)} → ${Identidad.huellaCorta(r.nueva)}) " +
                        "y la nueva viene firmada con la de antes: desde ahora solo la nueva.",
                    aviso = false,
                )
                Prueba.Es(a.copy(direccion = d, llaveDelServicio = r.nueva, yaHabloTls = true), sinCifrar = false)
            }
            Identidad.ResultadoDos.OtraLlave, Identidad.ResultadoDos.NoProbo -> Prueba.Otro
        }
    }

    /**
     * Estrena la llave de este celular por TLS, con la llave del servicio fijada (decisión 2 del POS, a; `EstrenoDeLaLlave` de la
     * caja), en dos pasos que aguantan un corte: la nueva se guarda junto a la de ahora antes de pedirla; con la de ahora se le
     * pide al servicio que la acepte; y se confirma usando la nueva. Si quedó una a medias, primero se ve si ya sirve.
     *
     * Saludar con la llave guardada ya prueba que es la caja principal, y desde la primera respuesta por ahí ya habló TLS con ella:
     * no vuelve a bajar a HTTP (decisión 1 del POS, «En cuanto la ve una vez por TLS, ya no baja nunca»). Solo si la red cifrada
     * no contesta (una caja principal de antes) y nunca habló TLS con ella, la versión 1 por HTTP con la firma ([versionUno]); un
     * certificado con otra llave nunca baja.
     */
    private suspend fun estrenar(a: Alta, d: Direccion): Prueba {
        val cifrada = d.cifrada(a.puertoCifrado, a.llaveDelServicio!!)
        // Lo que va quedando guardado: si algo falla a medias, con la llave por estrenar que ya se anotó.
        var actual = a
        /** Contestó por TLS con su llave: desde ahora no baja a HTTP. */
        fun hablo() {
            if (actual.yaHabloTls) return
            actual = actual.copy(yaHabloTls = true)
            guardar(actual)
        }
        try {
            a.llavePorEstrenar?.let { pendiente ->
                try {
                    cliente.equipos(cifrada, pendiente)
                    // Ya sirve: el servicio la estrenó y aquí no se alcanzó a guardar.
                    return Prueba.Es(estrenada(actual.copy(direccion = d), pendiente), sinCifrar = false)
                } catch (e: ErrorDelPos) {
                    // Contestó por TLS con su llave: es la caja principal, y ya habló cifrado.
                    hablo()
                    // Solo si no la conoce (401 caja-sin-alta) se empieza otra vez, con una nueva. Con cualquier otra respuesta (arranca,
                    // está ocupado, algo que no se entiende) la pendiente se queda y se pregunta en el siguiente latido (revisión de la
                    // app #47, C1): si el servicio ya la estrenó y se perdió la respuesta, es la única que sirve, y cambiarla mandaría el
                    // primer paso con la de antes, que ya murió, y el celular se quedaría sin alta.
                    if (!e.sinAlta) return Prueba.NoContesta
                }
            }
            val nueva = LlaveCaja.nueva()
            actual = actual.copy(llavePorEstrenar = nueva)
            guardar(actual)
            cliente.pedirLlaveNueva(cifrada, a.llave, a.caja.id, LlaveCaja.huellaSinTipo(nueva))
            hablo()
            val estrenadaComo = cliente.confirmarLlaveNueva(cifrada, nueva, a.caja.id)
            val lista = estrenada(actual.copy(direccion = d), nueva)
            registrar("Este celular estrenó su llave por la red cifrada (${cifrada}), como ${if (estrenadaComo.tipo == 1) "celular" else "caja"}.", aviso = false)
            return Prueba.Es(lista, sinCifrar = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ErrorDelPos) {
            // Contestó por TLS con su llave: es la caja principal, y ya habló cifrado.
            hablo()
            // Ya no conoce a este celular (401 caja-sin-alta): se olvida el alta, lo único de aquí que no se deshace. Otro 401 no.
            if (e.sinAlta) return Prueba.NoLaConoce
            // No pudo estrenarla ahora (se reinició entre los dos pasos, 409): la de ahora sigue en el servicio, pero por TLS solo
            // sirve para estrenar. Se vuelve a intentar en el siguiente latido; mientras, la copia.
            return Prueba.NoContesta
        } catch (e: IOException) {
            fallaDeIdentidad = e
            // Un certificado con otra llave: otro, o alguien en medio. Nunca se baja a HTTP por eso.
            if (LlaveFijada.esOtraLlave(e)) return Prueba.Otro
            // Algo saludó y se cortó: no se sabe que no hable TLS.
            if (e is javax.net.ssl.SSLException) return Prueba.NoContesta
            // La red cifrada no contesta: una caja principal de antes. Solo si nunca habló TLS con ella, y solo con su firma.
            return if (actual.yaHabloTls) Prueba.NoContesta else versionUno(actual, d)
        }
    }

    /** Lo de [a] con la llave nueva ya estrenada: desde ahora solo TLS. Se guarda. */
    private fun estrenada(a: Alta, nueva: String): Alta {
        val lista = a.copy(llave = nueva, llavePorEstrenar = null, llaveNueva = true, yaHabloTls = true)
        guardar(lista)
        return lista
    }

    /** Guarda [nueva] en el disco y, si es el alta activa, también aquí: lo que se haga después ya va con ella. */
    private fun guardar(nueva: Alta) {
        almacenAlta.actualizar(nueva)
        if (alta?.caja?.id.equals(nueva.caja.id, ignoreCase = true)) alta = nueva
    }

    /** Lo que dejó una prueba que sí probó: se guarda si cambió algo y, si es el alta activa, desde ahora es esa. */
    private fun usar(antes: Alta, p: Prueba.Es) {
        if (p.alta != antes) guardar(p.alta)
        if (alta?.caja?.id.equals(p.alta.caja.id, ignoreCase = true)) {
            alta = p.alta
            _estado.update { it.copy(alta = p.alta, sinCifrar = p.sinCifrar, enlaces = enlaces()) }
        }
    }

    // ---- Las sucursales enlazadas ----

    private fun enlaces(): List<Enlace> = almacenAlta.enlaces().map { Enlace(it.caja.id, it.caja.sucursal, it.caja.nombre, it.caja.serie, it.direccion) }

    /**
     * Usa la sucursal enlazada de [cajaId] (la eligió el dueño): su alta y su copia, que ya está en el disco, así que Precio
     * y Buscar siguen al instante aunque su caja principal no haya contestado. Nada se borra. La dirección queda sin
     * comprobar: la llave sale hasta que su caja principal pruebe quién es. false si ese enlace ya no está.
     */
    suspend fun cambiarA(cajaId: String): Boolean = withContext(hilo) {
        leerSiFalta()
        if (alta?.caja?.id.equals(cajaId, ignoreCase = true)) return@withContext true
        if (!almacenAlta.activar(cajaId)) return@withContext false
        val nueva = almacenAlta.leer() ?: return@withContext false
        activar(nueva, comprobada = false)
        true
    }

    /** Deja [nueva] como el alta activa, con su copia del disco; el latido empieza otra vez con ella. */
    private fun activar(nueva: Alta, comprobada: Boolean, sinCifrar: Boolean = false) {
        generacion++
        descarga?.cancel()
        alta = nueva
        sinComprobar = !comprobada
        fallos = 0
        caidaRegistrada = null
        val c = almacenCopia.leer(nueva.caja.id)?.takeIf { it.caja.id.equals(nueva.caja.id, ignoreCase = true) }
        _copia.value = c
        _estado.value = EstadoConexion(alta = nueva, copia = c?.resumen(), leida = true, enlaces = enlaces(), sinCifrar = sinCifrar)
        registrar("Ahora con la sucursal ${nueva.caja.sucursal.ifBlank { nueva.caja.id }} (${nueva.direccion})", aviso = false)
        // El latido de la otra se tira; con esta empieza ahora, no en 30 s.
        synchronized(candadoFrente) {
            if (frentes.isNotEmpty()) despertarLatido()
        }
    }

    /**
     * «¿Estás en Sucursal 2? Cambiar»: solo al tocarlo, una vez, se busca la caja principal de ese enlace (en su dirección
     * guardada y, si ahí no, por UDP) y debe probar quién es con la llave de ese enlace. Si lo prueba, se cambia a ella; si
     * no, [NoSeMando] con lo que se le dice al dueño. Nunca se cambia solo.
     */
    suspend fun buscarYCambiarA(cajaId: String): Alta = withContext(hilo) {
        leerSiFalta()
        val e = almacenAlta.enlaces().firstOrNull { it.caja.id.equals(cajaId, ignoreCase = true) }
            ?: throw NoSeMando("Esa sucursal ya no está enlazada en este celular.")
        val probo = probar(e, e.direccion) as? Prueba.Es ?: run {
            val candidatas = try {
                descubrir()
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                emptyList()
            }
            var encontrada: Prueba.Es? = null
            for (d in candidatas) {
                if (d == e.direccion) continue
                encontrada = probar(e, d) as? Prueba.Es ?: continue
                break
            }
            encontrada
        } ?: throw NoSeMando(
            "No se encontró la caja principal de ${e.caja.sucursal.ifBlank { "esa sucursal" }} en esta red: revisa que el celular esté en su Wi-Fi y que esté encendida, con Papelería POS abierto.",
            sinRed = true,
        )
        val nueva = probo.alta
        if (nueva != e) almacenAlta.actualizar(nueva)
        almacenAlta.activar(e.caja.id)
        activar(nueva, comprobada = true, sinCifrar = probo.sinCifrar)
        nueva
    }

    // ---- Mandar el ticket a una caja ----

    /** Las cajas de la sucursal a las que se puede mandar (las que tienen turno), con si tienen la venta abierta. */
    override suspend fun cajasParaMandar(): List<CajaParaMandarDto> = withContext(hilo) {
        conLlave("Las cajas no contestaron") { a -> cliente.paraMandar(a.destino, a.llave, a.caja.id) }
    }

    /** Manda el ticket; el servicio contesta cuando la caja ya lo guardó en su espera. */
    override suspend fun mandar(solicitud: SolicitudMandarTicket): TicketMandadoDto = withContext(hilo) {
        conLlave("Mandar el ticket no contestó") { a -> cliente.mandar(a.destino, a.llave, a.caja.id, solicitud) }
    }

    // ---- Mandar un conteo a una caja ----

    override suspend fun cajasParaContar(): List<CajaParaContarDto> = withContext(hilo) {
        conLlave("Las cajas no contestaron") { a -> cliente.paraContar(a.destino, a.llave, a.caja.id) }
    }

    override suspend fun mandarConteo(solicitud: SolicitudMandarConteo): ConteoMandadoDto = withContext(hilo) {
        conLlave("Mandar el conteo no contestó") { a -> cliente.mandarConteo(a.destino, a.llave, a.caja.id, solicitud) }
    }

    override suspend fun conteosMandados(): List<ConteoMandadoDto> = withContext(hilo) {
        conLlave("Los conteos no contestaron") { a -> cliente.conteos(a.destino, a.llave, a.caja.id) }
    }

    // ---- Las impresiones por cobrar ----

    /** Con un POS que todavía no las da al celular (404 sin código), lo dice así. */
    override suspend fun impresionesPorCobrar(firma: Long?): mx.papeleriapos.android.impresiones.ImpresionesDelCelularDto? = withContext(hilo) {
        try {
            conLlave("Las impresiones no contestaron") { a -> cliente.impresiones(a.destino, a.llave, a.caja.id, firma) }
        } catch (e: NoSeMando) {
            if (e.http == 404 && e.codigo == null) throw NoSeMando(POS_SIN_IMPRESIONES, http = 404) else throw e
        }
    }

    override suspend fun cuantasPorCobrar(): mx.papeleriapos.android.impresiones.CuantasImpresionesDto? = withContext(hilo) {
        conLlave("Las impresiones no contestaron") { a -> cliente.cuantasImpresiones(a.destino, a.llave, a.caja.id) }
    }

    override suspend fun miniatura(tarjeta: mx.papeleriapos.android.impresiones.TarjetaImpresion): ByteArray? = withContext(hilo) {
        val ruta = tarjeta.delModulo ?: tarjeta.deControlPrint?.let { "control-print/$it" } ?: return@withContext null
        conLlave("La miniatura no contestó") { a -> cliente.miniaturaDeImpresion(a.destino, a.llave, a.caja.id, ruta) }
    }

    // ---- La foto del producto ----

    override suspend fun ponerFoto(varianteId: String, jpeg: ByteArray): FotoGuardadaDto = withContext(hilo) {
        val solicitud = SolicitudFoto(okio.ByteString.of(*jpeg).base64())
        val guardada = conLlave("Guardar la foto no contestó") { a -> cliente.ponerFoto(a.destino, a.llave, varianteId, solicitud) }
        // La copia ya lo dice, sin esperar al latido (que traerá lo mismo).
        _copia.value?.let { publicar(it.conFoto(varianteId, guardada.huella)) }
        guardada
    }

    override suspend fun quitarFoto(varianteId: String) = withContext(hilo) {
        conLlave("Quitar la foto no contestó") { a -> cliente.quitarFoto(a.destino, a.llave, varianteId) }
        _copia.value?.let { c -> c.sinFoto(varianteId).takeIf { it !== c }?.let(::publicar) }
        Unit
    }

    override suspend fun bajarFoto(varianteId: String): ByteArray? = withContext(hilo) {
        conLlave("Bajar la foto no contestó") { a -> cliente.bajarFoto(a.destino, a.llave, varianteId) }
    }

    // ---- Cobrar en el celular ----

    /** Lo que costaría el ticket con los precios y las promociones de hoy del servicio; no cobra nada. */
    override suspend fun cotizar(solicitud: SolicitudCotizar): CotizacionDto = withContext(hilo) {
        conLlave("Cotizar el ticket no contestó") { a -> cliente.cotizar(a.destino, a.llave, a.caja.id, solicitud) }
    }

    /** Cobra el ticket: entra al turno abierto de una caja de la sucursal. El mismo Id otra vez no cobra dos veces. */
    override suspend fun cobrar(solicitud: SolicitudCobrar): VentaCobradaDto = withContext(hilo) {
        conLlave("Cobrar el ticket no contestó") { a -> cliente.cobrar(a.destino, a.llave, a.caja.id, solicitud) }
    }

    override suspend fun imprimir(ventaId: String, solicitud: SolicitudImprimir): ImpresionDto = withContext(hilo) {
        conLlave("Pedir el ticket no contestó") { a -> cliente.imprimirVenta(a.destino, a.llave, a.caja.id, ventaId, solicitud) }
    }

    override suspend fun estadoDelCobro(id: String): EstadoDelCobroDto = withContext(hilo) {
        conLlave("Preguntar por el cobro no contestó") { a -> cliente.estadoDelCobro(a.destino, a.llave, a.caja.id, id) }
    }

    /**
     * Una llamada con la llave, como el latido: antes, si hace falta, la dirección prueba quién es (la llave nunca sale hacia
     * otro equipo). Lo que sale mal regresa como [NoSeMando], con un mensaje para enseñarlo tal cual.
     */
    private suspend fun <T> conLlave(que: String, llamada: suspend (Alta) -> T): T {
        leerSiFalta()
        var a = alta ?: throw NoSeMando(SIN_ALTA_PARA_MANDAR)
        val gen = generacion
        if (sinComprobar) {
            a = when (comprobar(a)) {
                Comprobacion.PROBADA -> alta ?: throw NoSeMando(SIN_ALTA_PARA_MANDAR)
                Comprobacion.NO_CONTESTA -> throw noContesto(a, que, fallaDeIdentidad)
                Comprobacion.OTRO -> reencontrar(a, gen) ?: throw NoSeMando("No se encontró la caja principal en esta red: revisa que esté encendida, con Papelería POS abierto.", sinRed = true)
                Comprobacion.NO_LA_CONOCE -> {
                    if (gen == generacion) olvidarAlta(SIN_ACCESO)
                    throw NoSeMando("La caja principal ya no reconoce este celular: revisa Ajustes › La conexión.", ErrorDelPos.CAJA_SIN_ALTA)
                }
            }
            if (gen != generacion) throw NoSeMando(SIN_ALTA_PARA_MANDAR)
            sinComprobar = false
        }
        return intentar(que, a, gen, llamada, otraVez = true)
    }

    /**
     * La llamada de [conLlave]. Un 401 «caja-sin-alta» para una llave que un estreno ya cambió mientras iba ([sinLlave] da false): otra
     * vez, una sola, con el alta de ahora. Se puede: el servicio contesta ese 401 en la puerta (`SeguridadCajas`) o, en las rutas del
     * celular que también lo dan, al revisar lo que llegó, antes de escribir nada. La segunda vez, un 401 ya es para la llave de ahora.
     */
    private suspend fun <T> intentar(que: String, a: Alta, gen: Long, llamada: suspend (Alta) -> T, otraVez: Boolean): T = try {
        llamada(a)
    } catch (e: ErrorDelPos) {
        if (e.actualizaApp && gen == generacion) _estado.update { it.copy(aviso = e.message, actualizaApp = true) }
        if (!e.sinAlta) throw NoSeMando(e.message ?: "La caja principal no lo aceptó.", e.codigo, http = e.http, cuerpo = e.cuerpo)
        val laDeAhora = if (!sinLlave(a, gen) && otraVez && gen == generacion) alta else null
        if (laDeAhora != null) intentar(que, laDeAhora, gen, llamada, otraVez = false)
        else throw NoSeMando("La caja principal ya no reconoce este celular: revisa Ajustes › La conexión.", e.codigo)
    } catch (e: IOException) {
        if (gen == generacion) sinComprobar = true
        throw noContesto(a, que, e)
    }

    private fun noContesto(a: Alta, que: String, falla: Throwable?): NoSeMando {
        caida(a, que, falla)
        val causa = Diagnostico.alLatir(a.direccion, leerRed())
        return NoSeMando(causa ?: "No contestó la caja principal: revisa que el celular esté en el Wi-Fi de la tienda y vuelve a intentar.", sinRed = true)
    }

    // ---- El alta ----

    /** Las cajas principales que contestan en la red (puede haber una de prueba): el dueño elige o escribe la IP. */
    suspend fun buscarCajas(): List<Direccion> = descubrir()

    /**
     * El primer paso del alta, siempre por TLS (decisión 1 del POS, «El alta de una caja o un celular nuevo»; `AltaCifrada` de la
     * caja): en la IP de [direccion] y [puertoCifrado], `api/estado` sin llave dice si ahí hay un POS y si da de alta, y la llave del
     * certificado de ese saludo es la que se fija para el usuario y el PIN. Todavía no hay llave guardada con qué compararla: el
     * dueño compara su huella larga ([AltaAbierta.huella]) con la de Configuración › Cajas de la caja principal antes de escribir
     * su PIN. Un alta nunca baja a HTTP: si la red cifrada no contesta y por HTTP sí hay un POS, es uno de antes ([NoSeMando]).
     */
    suspend fun abrirAlta(direccion: Direccion, puertoCifrado: Int = RedLocal.PUERTO_CIFRADO): AltaAbierta {
        val contesto = try {
            cliente.abrirAlta(direccion.ip, puertoCifrado)
        } catch (e: IOException) {
            // Si ni siquiera conectó por TCP (tiempo agotado al conectar), el servicio HTTP tampoco contestará: no esperar doble.
            val timeoutConexion = e is SocketTimeoutException && e.message?.contains("connect", ignoreCase = true) == true
            if (timeoutConexion) throw e
            // ¿Un POS que todavía no habla cifrado? Por HTTP solo se le pregunta qué es, sin nada secreto.
            val deAntes = try {
                cliente.estado(direccion, msEspera = 2_000L).servicio == SERVICIO
            } catch (x: CancellationException) {
                throw x
            } catch (x: Exception) {
                false
            }
            if (deAntes) throw NoSeMando(PRINCIPAL_SIN_CIFRAR, codigo = "sin-red-cifrada")
            throw e
        }
        if (contesto.estado.servicio != SERVICIO) throw IOException("Ahí no contesta el POS.")
        return AltaAbierta(direccion, puertoCifrado, contesto.llaveVista, contesto.estado, contesto.posDesactualizado)
    }

    /**
     * Las sucursales con sus cajas, con el usuario y el PIN de quien da de alta (el servicio dice si no puede), por TLS con la
     * llave que se vio al abrir el alta.
     */
    suspend fun opcionesDeAlta(abierta: AltaAbierta, usuario: String, pin: String): List<SucursalAltaDto> =
        cliente.opcionesDeAlta(abierta.cifrada, usuario.trim(), pin.trim())

    /**
     * Da de alta este celular como una caja nueva de [sucursalId] y guarda su llave; después baja la copia. [nombre] y
     * [serie] como los pide la caja de Windows (la serie, de 1 a 3 letras; nunca se usa: el celular no vende). Por TLS con la
     * llave que se vio al abrir el alta: la del servicio que llega en la respuesta tiene que ser esa, o no se guarda nada
     * ([ClienteCaja.darDeAlta]). La llave de este celular nace de la forma nueva: desde ahora solo habla por TLS.
     */
    suspend fun darDeAlta(abierta: AltaAbierta, usuario: String, pin: String, sucursalId: String, nombre: String, serie: String): Alta {
        val desde = cronometro()
        val respuesta = cliente.darDeAlta(
            abierta.cifrada,
            SolicitudAltaCaja(usuario.trim(), pin.trim(), sucursalId, cajaId = null, nombre = nombre.trim(), serie = serie.trim().uppercase(), equipo = equipo),
        )
        // El alta ya habló con el servicio: la red se sabe desde ahora, sin esperar al primer latido (30 s).
        val red = if (cronometro() - desde >= MS_LENTA) Red.LENTA else Red.BUENA
        val nueva = Alta(
            abierta.direccion, respuesta.caja, equipo, usuario.trim(), respuesta.llave, abierta.llaveVista, reloj(),
            puertoCifrado = abierta.puertoCifrado, llaveNueva = true, yaHabloTls = true,
        )
        withContext(hilo) {
            leerSiFalta()
            // Otra sucursal (o la misma con otra caja): las altas que ya había se quedan, con sus copias.
            almacenCopia.borrar(nueva.caja.id)
            almacenAlta.guardar(nueva)
            generacion++
            descarga?.cancel()
            alta = nueva
            fallos = 0
            sinComprobar = false
            _copia.value = null
            _estado.update {
                EstadoConexion(
                    alta = nueva,
                    red = red,
                    ultimaVez = nueva.altaEn,
                    leida = true,
                    enlaces = enlaces(),
                    posDesactualizado = abierta.posDesactualizado,
                    versionPos = abierta.estado.version.ifBlank { null },
                    soloEfectivo = abierta.estado.pilotoEleventa,
                )
            }
            iniciarDescarga(nueva)
        }
        return nueva
    }

    /**
     * Borra la llave y la copia del alta activa: su caja le quitó el acceso a este celular (401 «caja-sin-alta»), o se
     * quiere empezar de nuevo. Las otras sucursales enlazadas se quedan, pero ninguna queda activa: el dueño elige en
     * Ajustes. [aviso] se guarda (solo el aviso, nada de la caja) y se enseña en Ajustes hasta que el dueño lo ve
     * ([avisoVisto]) o vuelve a dar de alta: puede llegar con la entrada con la huella tapando todo, o reiniciarse la app.
     */
    suspend fun olvidarAlta(aviso: String? = null) = withContext(hilo) {
        generacion++
        descarga?.cancel()
        alta?.let { a ->
            almacenAlta.quitar(a.caja.id, aviso)
            almacenCopia.borrar(a.caja.id)
        }
        alta = null
        sinComprobar = false
        _copia.value = null
        _estado.value = EstadoConexion(aviso = aviso, sinAcceso = aviso != null, leida = true, enlaces = enlaces())
    }

    /**
     * Ajustes › La conexión enseñó el aviso de sin acceso: ya no se guarda ni sale en la pantalla principal. En La conexión
     * se sigue leyendo mientras la app siga abierta.
     */
    fun avisoVisto() {
        alcance.launch {
            if (!_estado.value.sinAcceso) return@launch
            almacenAlta.borrarAviso()
            _estado.update { it.copy(sinAcceso = false) }
        }
    }

    private fun Copia.resumen() = ResumenCopia(productos.size, codigos.size, guardadaEn, version, nombreTienda, caja.sucursal)

    companion object {
        const val SERVICIO = "Papelería POS"

        /** Cada 30 s al frente (la caja de Windows late cada 5; el celular no lo necesita tan seguido). */
        const val MS_ENTRE_LATIDOS = 30_000L

        /** Un latido que tarda más que esto es red lenta; más que lo que espera el cliente, caída. */
        const val MS_LENTA = 1_500L

        /** Latidos seguidos sin respuesta antes de buscar la caja principal por UDP por si cambió de IP. */
        const val FALLOS_PARA_BUSCAR = 2

        /** La etiqueta del registro: `adb logcat -s Conexion`. Nunca la llave, el PIN ni el cuerpo de lo que viaja. */
        const val ETIQUETA = "Conexion"

        /** Al registro de Android; en la JVM sin Robolectric (`Log` sin implementar) no escribe nada. */
        internal fun registrar(texto: String, aviso: Boolean = true) {
            try {
                if (aviso) Log.w(ETIQUETA, texto) else Log.i(ETIQUETA, texto)
            } catch (e: RuntimeException) {
                // Pruebas en la JVM pura.
            }
        }

        const val POS_SIN_IMPRESIONES = "Esta caja principal todavía no le da las impresiones al celular: agrégalas en la caja con F2."

        const val SIN_ALTA_PARA_MANDAR = "Este celular no está dado de alta: dalo de alta en Ajustes › La conexión."

        /** Al dar de alta, si la caja principal no contesta cifrado pero sí por HTTP (`AltaCifrada.SinCifrar` de la caja). */
        const val PRINCIPAL_SIN_CIFRAR = "La caja principal no contesta por la red cifrada. Actualízala primero: el alta de un celular ya solo va cifrada."
        const val SIN_ACCESO = "Este celular ya no tiene acceso: la caja le quitó la llave. Para volver a usarlo, se da de alta otra vez."
        const val AVISO_ACTUALIZA_POS = "Actualiza el POS de la tienda: la caja principal tiene una versión anterior."
        const val AVISO_ACTUALIZA_APP = ClienteCaja.ACTUALIZA_APP

        @Volatile private var proceso: Conexion? = null

        /** La del proceso: la usan la app, el escaneo rápido y Ajustes. */
        fun del(contexto: Context): Conexion = proceso ?: synchronized(this) {
            proceso ?: crear(contexto.applicationContext).also { proceso = it }
        }

        /** Para las pruebas: como un proceso nuevo (la siguiente [del] crea otra y vuelve a leer el disco), o con [otra]. */
        internal fun reiniciar(otra: Conexion? = null) {
            proceso = otra
        }

        private fun crear(app: Context) = Conexion(
            almacenAlta = AlmacenAlta(app.getSharedPreferences(AlmacenAlta.ARCHIVO, Context.MODE_PRIVATE), CifradorKeystore()),
            almacenCopia = AlmacenCopia(File(app.filesDir, AlmacenCopia.CARPETA)),
            cliente = ClienteCaja(),
            equipo = equipoDeEsteCelular(),
            vigilanteDeRed = VigilanteDeRed.de(app),
        )

        /** «Pixel 8 Pro» (el fabricante solo si el modelo no lo trae). */
        fun equipoDeEsteCelular(): String {
            val modelo = Build.MODEL.orEmpty().trim()
            val marca = Build.MANUFACTURER.orEmpty().trim().replaceFirstChar { it.uppercase() }
            return if (modelo.startsWith(marca, ignoreCase = true) || marca.isEmpty()) modelo.ifEmpty { "Celular" } else "$marca $modelo"
        }

        /** La serie que se propone: CEL si está libre; si no, CEA, CEB… (el servicio pide de 1 a 3 letras, solo letras). */
        fun seriePropuesta(cajas: List<CajaAltaDto>): String {
            val usadas = cajas.map { it.serie.uppercase() }.toSet()
            if ("CEL" !in usadas) return "CEL"
            for (c in 'A'..'Z') if ("CE$c" !in usadas) return "CE$c"
            for (c in 'A'..'Z') for (d in 'A'..'Z') if ("C$c$d" !in usadas) return "C$c$d"
            return "CEL"
        }

        /** «Celular de Luis», con el usuario que da de alta; si ya hay una caja igual, agrega un número para distinguirlas. */
        fun nombrePropuesto(usuario: String): String {
            val u = usuario.trim()
            return if (u.isEmpty()) "Celular" else "Celular de ${u.replaceFirstChar { it.uppercase() }}"
        }

        fun nombrePropuesto(usuario: String, cajas: List<CajaAltaDto>): String {
            val base = nombrePropuesto(usuario)
            val usadas = cajas.map { it.nombre.trim() }.toHashSet()
            if (usadas.none { it.equals(base, ignoreCase = true) }) return base
            var n = 2
            while (usadas.any { it.equals("$base $n", ignoreCase = true) }) n++
            return "$base $n"
        }
    }
}
