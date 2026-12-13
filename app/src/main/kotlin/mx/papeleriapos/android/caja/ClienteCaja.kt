package mx.papeleriapos.android.caja

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.decodeFromStream
import mx.papeleriapos.android.BuildConfig
import mx.papeleriapos.android.copia.Copia
import mx.papeleriapos.android.impresiones.ImpresionesDelCelularDto
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** El servicio contestó que no: su mensaje está escrito para enseñarse tal cual; [codigo] dice qué fue (puede venir vacío). */
/** [cuerpo]: lo que contestó, para los errores que traen más que el mensaje (el 409 de las impresiones). */
class ErrorDelPos(val http: Int, mensaje: String, val codigo: String? = null, val cuerpo: String? = null) : Exception(mensaje) {
    /** 401 «caja-sin-alta»: el dueño le quitó la llave a este celular (o la caja principal es otra base). */
    val sinAlta: Boolean get() = http == 401 && codigo == CAJA_SIN_ALTA

    /** 426 «actualiza-app»: la caja principal rechazó esta versión de la app. */
    val actualizaApp: Boolean get() = http == 426 || codigo == ACTUALIZA_APP

    companion object {
        const val CAJA_SIN_ALTA = "caja-sin-alta"
        const val UNA_SOLA_CAJA = "una-sola-caja"
        const val ACTUALIZA_APP = "actualiza-app"
    }
}

/**
 * Las llamadas a la API de la caja principal (docs/celular-como-caja.md, «La secuencia de la app»): JSON, la llave en el
 * encabezado `X-Caja-Llave`. Cada una bloquea en el hilo de entrada y salida y lanza [ErrorDelPos] si el servicio contestó
 * que no, o [IOException] si no contestó (sin red, otra IP, tiempo agotado, un certificado con otra llave). Nada de lo que
 * viaja se escribe en el registro.
 *
 * Por TLS cuando la [Direccion] trae la llave del servicio ([Direccion.llaveFijada]; auditoría 2, A6-12): solo con esa llave
 * ([LlaveFijada]), con sus propias conexiones, que se tiran al cambiar la llave. Sin ella, el HTTP de antes (una caja principal
 * que todavía no habla cifrado). El alta, solo por TLS. Ninguna llamada lleva el id de una persona: el celular no habla por
 * nadie (decisión 4 del POS).
 *
 * @param msRespuesta Lo que se espera a que empiece a contestar en las llamadas cortas: con esto se decide si la red
 * está buena, lenta o caída ([Conexion]).
 * @param msSaludo Lo más que se espera el saludo TLS de una conexión nueva ([LlaveFijada.MS_SALUDO]); las pruebas lo acortan.
 */
class ClienteCaja(
    private val base: OkHttpClient = clienteBase(),
    private val msRespuesta: Long = MS_RESPUESTA,
    private val msSaludo: Long = LlaveFijada.MS_SALUDO,
    private val appVersion: String = BuildConfig.VERSION_NAME,
    private val protocoloApp: Int = PROTOCOLO_APP,
) {
    private val _posDesactualizado = MutableStateFlow(false)
    /** True cuando la última respuesta del servicio no trajo protocolo compatible (POS anterior a 3E). */
    val posDesactualizado: StateFlow<Boolean> = _posDesactualizado.asStateFlow()
    /** El cliente fijado a la llave del servicio de la última llamada por TLS; otro (y las conexiones de antes se tiran) si cambia. */
    private var fijado: Pair<String, OkHttpClient>? = null
    private val candado = Any()

    /** Lo que tardan la primera y la segunda conexión TLS de este cliente (uno por proceso), al registro. */
    private val medidor = MedidorDelSaludo()

    /** El de [direccion]: el fijado a su llave por TLS, o el de siempre por HTTP. */
    private fun clienteDe(direccion: Direccion): OkHttpClient {
        val llave = direccion.llaveFijada ?: return base
        synchronized(candado) {
            fijado?.let { (deEsa, cliente) -> if (deEsa == llave) return cliente }
            // Otra llave (otra sucursal, o la caja principal cambió la suya): lo abierto con la de antes no se vuelve a usar.
            fijado?.second?.connectionPool?.evictAll()
            val nuevo = LlaveFijada.cliente(base, llave, msSaludo).newBuilder().eventListenerFactory { medidor }.build()
            fijado = llave to nuevo
            return nuevo
        }
    }

    /**
     * Con [msLeer] de plazo para contestar. Por TLS, el plazo de toda la llamada suma el del saludo ([msSaludo]): una conexión nueva
     * nunca se corta con el plazo corto mientras saluda; leer sigue con [msLeer].
     */
    private fun conTiempo(direccion: Direccion, msLeer: Long): OkHttpClient {
        val saludo = if (direccion.llaveFijada != null) msSaludo else 0L
        return clienteDe(direccion).newBuilder().readTimeout(msLeer, TimeUnit.MILLISECONDS)
            .callTimeout(msLeer + MS_CONEXION + saludo, TimeUnit.MILLISECONDS).build()
    }

    /** Cierra las conexiones inactivas del pool (al cambiar de red Wi-Fi, auditoría 2, A5-10). */
    fun cerrarConexiones() {
        base.connectionPool.evictAll()
        synchronized(candado) { fijado?.second?.connectionPool?.evictAll() }
    }

    /** `GET /api/estado`: sin llave dice si es el POS; con la llave y [cajaId], el latido. */
    suspend fun estado(direccion: Direccion, llave: String? = null, cajaId: String? = null, msEspera: Long = msRespuesta): EstadoServicioDto {
        val ruta = if (cajaId != null) "api/estado?caja=$cajaId" else "api/estado"
        return pedir(direccion, ruta, llave, msEspera)
    }

    // ---- El alta, solo por TLS (decisión 1 del POS, «El alta de una caja o un celular nuevo») ----

    /**
     * El primer contacto del alta: `GET api/estado` por TLS en [ip] y [puertoCifrado], sin llave guardada todavía. Por aquí no
     * viaja nada secreto; lo que importa es la llave del certificado que se vio, cuya huella larga compara el dueño antes de
     * escribir su PIN. Si la red cifrada no contesta, [IOException]: el alta nunca baja a HTTP.
     */
    suspend fun abrirAlta(ip: String, puertoCifrado: Int): EstadoCifrado = withContext(Dispatchers.IO) {
        val contacto = LlaveFijada.primerContacto(base, msSaludo)
        try {
            val cliente = contacto.cliente.newBuilder().readTimeout(msRespuesta, TimeUnit.MILLISECONDS)
                .callTimeout(msRespuesta + MS_CONEXION + msSaludo, TimeUnit.MILLISECONDS).build()
            val peticion = Request.Builder().url(Direccion(ip, puertoCifrado).urlCifrada + "api/estado").conVersionApp().build()
            val (estado, posViejo) = cliente.newCall(peticion).execute().use { resp ->
                val viejo = protocoloIncompatible(resp)
                leer<EstadoServicioDto>(resp) to viejo
            }
            EstadoCifrado(estado, contacto.llave ?: throw IOException("La caja principal no dio su llave."), posViejo)
        } finally {
            contacto.cerrar()
        }
    }

    /**
     * `POST /api/alta/opciones`: las sucursales con sus cajas, solo con el usuario y el PIN de quien da de alta. Solo por TLS, con
     * la llave que se vio al abrir el alta ([abrirAlta]).
     */
    suspend fun opcionesDeAlta(direccion: Direccion, usuario: String, pin: String): List<SucursalAltaDto> {
        require(direccion.llaveFijada != null) { "El alta solo va cifrada." }
        return pedir(direccion, "api/alta/opciones", null, MS_ALTA, cuerpo = JsonDelPos.encodeToString(SolicitudCredenciales.serializer(), SolicitudCredenciales(usuario, pin)))
    }

    /**
     * `POST /api/alta?tipo=celular`: la caja nueva con su llave (de la forma nueva). Solo por TLS; la llave del servicio que
     * contesta tiene que ser la del certificado de esta conexión ([Direccion.llaveFijada]), o no se guarda nada ([NoSeMando]),
     * como `AltaCifrada.AltaAsync` de la caja.
     */
    suspend fun darDeAlta(direccion: Direccion, solicitud: SolicitudAltaCaja): AltaCajaDto {
        val llave = requireNotNull(direccion.llaveFijada) { "El alta solo va cifrada." }
        val alta: AltaCajaDto = pedir(direccion, "api/alta?tipo=celular", null, MS_ALTA, cuerpo = JsonDelPos.encodeToString(SolicitudAltaCaja.serializer(), solicitud))
        if (alta.llaveDelServicio != llave) throw NoSeMando(OTRA_LLAVE_EN_EL_ALTA, codigo = "otra-llave")
        return alta
    }

    // ---- Quién es la caja principal ----

    /** `GET /api/identidad`: la prueba de que ese servicio dio de alta a esta caja ([Identidad]); sin llave, por HTTP. */
    suspend fun identidad(direccion: Direccion, cajaId: String, reto: String): IdentidadServicioDto =
        pedir(direccion, "api/identidad?caja=$cajaId&reto=$reto", null, msRespuesta)

    /**
     * `GET /api/identidad/2` por TLS en [cifrada] (la IP y el puerto TLS, sin llave): la prueba de la versión 2 y la llave del
     * certificado que se vio en ese saludo ([Identidad.revisarDos] revisa una con otra). Como `RevisarDosAsync` de la caja, aquí el
     * certificado no se fija: se anota, y una caja principal que firma con otra llave sale como otra, no como «no contestó». Nada
     * secreto viaja en la pregunta.
     */
    suspend fun identidadDos(cifrada: Direccion, cajaId: String, reto: String): IdentidadVista = withContext(Dispatchers.IO) {
        val contacto = LlaveFijada.primerContacto(base, msSaludo)
        try {
            val cliente = contacto.cliente.newBuilder().readTimeout(msRespuesta, TimeUnit.MILLISECONDS)
                .callTimeout(msRespuesta + MS_CONEXION + msSaludo, TimeUnit.MILLISECONDS).build()
            val peticion = Request.Builder().url(cifrada.urlCifrada + "api/identidad/2?caja=$cajaId&reto=$reto").conVersionApp().build()
            val respuesta = cliente.newCall(peticion).execute().use { leer<IdentidadServicioDosDto>(it) }
            IdentidadVista(respuesta, contacto.llave ?: throw IOException("La caja principal no dio su llave."))
        } finally {
            contacto.cerrar()
        }
    }

    // ---- Estrenar la llave de este celular (decisión 2 del POS, a) ----

    /**
     * El primer paso: con la llave de ahora, por TLS, la huella sin tipo de la nueva (`POST api/cajas/{id}/llave-nueva`). El
     * servicio la anota como pendiente y la de ahora sigue sirviendo. Contesta 202, sin cuerpo.
     */
    suspend fun pedirLlaveNueva(direccion: Direccion, llave: String, cajaId: String, huellaSinTipo: String) {
        enviar(direccion, "api/cajas/$cajaId/llave-nueva", llave, MS_ESTRENO, JsonDelPos.encodeToString(SolicitudLlaveNueva.serializer(), SolicitudLlaveNueva(huellaSinTipo)))
    }

    /**
     * El segundo paso, ya con la llave nueva en `X-Caja-Llave` y el cuerpo vacío (`POST …/llave-nueva/confirmar`): desde aquí la
     * nueva es la de esta caja y la de antes ya no sirve. Dice el tipo de equipo con que quedó.
     */
    suspend fun confirmarLlaveNueva(direccion: Direccion, llaveNueva: String, cajaId: String): LlaveEstrenadaDto =
        pedir(direccion, "api/cajas/$cajaId/llave-nueva/confirmar", llaveNueva, MS_ESTRENO, cuerpo = "", sinTipo = true)

    /** `GET api/cajas/equipos` con [llave]: solo para saber si una llave por estrenar ya sirve (el servicio la conoce). */
    suspend fun equipos(direccion: Direccion, llave: String): List<EquipoDeCajaDto> =
        pedir(direccion, "api/cajas/equipos", llave, MS_ESTRENO)

    /** `GET /api/cajas/{id}/paquete`: la copia completa, que pesa varios MB. */
    suspend fun paquete(direccion: Direccion, llave: String, cajaId: String): PaqueteDto =
        pedir(direccion, "api/cajas/$cajaId/paquete", llave, MS_PAQUETE)

    /** `GET /api/cajas/{id}/cambios`: lo que cambió desde las versiones de [copia]. */
    suspend fun cambios(direccion: Direccion, llave: String, copia: Copia): CambiosDto {
        val ruta = "api/cajas/${copia.caja.id}/cambios?desde=${copia.version}&existencias=${copia.versionExistencias}" +
            "&base=${copia.base.orEmpty()}&formato=${copia.formato ?: 0}&vendidos=${copia.versionVendidos}&elegidos=${copia.versionElegidos}" +
            (copia.huellaPromociones?.let { "&promociones=$it" } ?: "")
        return pedir(direccion, ruta, llave, MS_CAMBIOS)
    }

    /** `GET /api/cajas/{id}/para-mandar`: las cajas a las que se puede mandar el ticket. */
    suspend fun paraMandar(direccion: Direccion, llave: String, cajaId: String): List<CajaParaMandarDto> =
        pedir(direccion, "api/cajas/$cajaId/para-mandar", llave, msRespuesta)

    /** `POST /api/cajas/{id}/mandar`: el servicio espera a que la caja lo guarde (hasta 10 s), así que se le dan [MS_MANDAR]. */
    suspend fun mandar(direccion: Direccion, llave: String, cajaId: String, solicitud: SolicitudMandarTicket): TicketMandadoDto =
        pedir(direccion, "api/cajas/$cajaId/mandar", llave, MS_MANDAR, cuerpo = JsonDelPos.encodeToString(SolicitudMandarTicket.serializer(), solicitud))

    @OptIn(ExperimentalSerializationApi::class)
    /** `POST /api/cajas/{id}/cotizar`: lo que costaría el ticket, sin cobrarlo. */
    suspend fun cotizar(direccion: Direccion, llave: String, cajaId: String, solicitud: SolicitudCotizar): CotizacionDto =
        pedir(direccion, "api/cajas/$cajaId/cotizar", llave, msRespuesta, cuerpo = JsonDelPos.encodeToString(SolicitudCotizar.serializer(), solicitud))

    /** `POST /api/cajas/{id}/cobrar`: en el piloto el servicio espera a eleventa, así que se le dan [MS_COBRAR]. */
    suspend fun cobrar(direccion: Direccion, llave: String, cajaId: String, solicitud: SolicitudCobrar): VentaCobradaDto =
        pedir(direccion, "api/cajas/$cajaId/cobrar", llave, MS_COBRAR, cuerpo = JsonDelPos.encodeToString(SolicitudCobrar.serializer(), solicitud))

    /** `GET /api/cajas/{id}/cobrar/{ticketId}`: si el ticket con ese Id ya es una venta. Un POS de antes contesta 404. */
    suspend fun estadoDelCobro(direccion: Direccion, llave: String, cajaId: String, id: String): EstadoDelCobroDto =
        pedir(direccion, "api/cajas/$cajaId/cobrar/$id", llave, msRespuesta)

    /** `POST /api/cajas/{id}/ventas/{ventaId}/imprimir`: el ticket de una venta ya cobrada. Que no salga no es un error: lo dice. */
    suspend fun imprimirVenta(direccion: Direccion, llave: String, cajaId: String, ventaId: String, solicitud: SolicitudImprimir): ImpresionDto =
        pedir(direccion, "api/cajas/$cajaId/ventas/$ventaId/imprimir", llave, MS_COBRAR, cuerpo = JsonDelPos.encodeToString(SolicitudImprimir.serializer(), solicitud))

    // ---- Mandar un conteo a una caja ----

    /** `GET /api/cajas/{id}/para-contar`: las cajas de la sucursal y si reciben conteos. */
    suspend fun paraContar(direccion: Direccion, llave: String, cajaId: String): List<CajaParaContarDto> =
        pedir(direccion, "api/cajas/$cajaId/para-contar", llave, msRespuesta)

    /** `POST /api/cajas/{id}/mandar-conteo`: la lista queda guardada en la caja principal (hasta 500 renglones). */
    suspend fun mandarConteo(direccion: Direccion, llave: String, cajaId: String, solicitud: SolicitudMandarConteo): ConteoMandadoDto =
        pedir(direccion, "api/cajas/$cajaId/mandar-conteo", llave, MS_MANDAR, cuerpo = JsonDelPos.encodeToString(SolicitudMandarConteo.serializer(), solicitud))

    /** `GET /api/cajas/{id}/conteos`: las últimas 20 listas de este celular, de la más reciente. */
    suspend fun conteos(direccion: Direccion, llave: String, cajaId: String): List<ConteoMandadoDto> =
        pedir(direccion, "api/cajas/$cajaId/conteos", llave, msRespuesta)

    // ---- Las impresiones por cobrar (encargo al POS, 2026-11-28) ----

    /**
     * `GET /api/cajas/{id}/impresiones[?firma=]`: las del módulo de la sucursal y la cola de Control Print, sin costos. null:
     * con [firma] igual a la de ahora, no cambió nada (204).
     */
    suspend fun impresiones(direccion: Direccion, llave: String, cajaId: String, firma: Long? = null): ImpresionesDelCelularDto? {
        val ruta = "api/cajas/$cajaId/impresiones" + (firma?.let { "?firma=$it" } ?: "")
        return pedirOVacio(direccion, ruta, llave, msRespuesta)
    }

    /** `GET /api/cajas/{id}/impresiones/cuantas`: cuántas faltan cobrar, para el número del botón. */
    suspend fun cuantasImpresiones(direccion: Direccion, llave: String, cajaId: String): mx.papeleriapos.android.impresiones.CuantasImpresionesDto =
        pedir(direccion, "api/cajas/$cajaId/impresiones/cuantas", llave, msRespuesta)

    /**
     * La miniatura de una tarjeta (PNG): `…/impresiones/{id}/miniatura` o `…/impresiones/control-print/{n}/miniatura`. null si
     * no tiene (204 o 404).
     */
    suspend fun miniaturaDeImpresion(direccion: Direccion, llave: String, cajaId: String, ruta: String): ByteArray? = withContext(Dispatchers.IO) {
        val peticion = Request.Builder().url(direccion.url + "api/cajas/$cajaId/impresiones/$ruta/miniatura").conVersionApp().header(ENCABEZADO_LLAVE, llave).build()
        conTiempo(direccion, msRespuesta).newCall(peticion).execute().use { respuesta ->
            if (respuesta.code == 204 || respuesta.code == 404) {
                revisarProtocoloPos(respuesta)
                return@use null
            }
            if (!respuesta.isSuccessful) throw errorDe(respuesta)
            revisarProtocoloPos(respuesta)
            val cuerpo = respuesta.body ?: return@use null
            cuerpo.source().use { fuente ->
                if (fuente.request(MAXIMO_FOTO + 1)) throw IOException("La miniatura pesa demasiado")
                fuente.readByteArray()
            }
        }
    }

    // ---- La foto del producto (paso 12) ----

    /** `PUT /api/fotos/{varianteId}`: el servicio las prepara de una en una y cada una espera su turno hasta 30 s. */
    suspend fun ponerFoto(direccion: Direccion, llave: String, varianteId: String, solicitud: SolicitudFoto): FotoGuardadaDto =
        pedir(direccion, "api/fotos/$varianteId", llave, MS_FOTO, cuerpo = JsonDelPos.encodeToString(SolicitudFoto.serializer(), solicitud), metodo = "PUT")

    /** `POST /api/fotos/{varianteId}/quitar` con `{}`: contesta 204 sin cuerpo, también si no tenía foto. */
    suspend fun quitarFoto(direccion: Direccion, llave: String, varianteId: String) = withContext(Dispatchers.IO) {
        val peticion = Request.Builder().url(direccion.url + "api/fotos/$varianteId/quitar").conVersionApp().header(ENCABEZADO_LLAVE, llave).post("{}".toRequestBody(JSON)).build()
        conTiempo(direccion, msRespuesta).newCall(peticion).execute().use {
            if (!it.isSuccessful) throw errorDe(it)
            revisarProtocoloPos(it)
        }
    }

    /** `GET /api/fotos/{varianteId}`: el JPEG guardado (unos 20 KB); null si ese producto no tiene foto (404). */
    suspend fun bajarFoto(direccion: Direccion, llave: String, varianteId: String): ByteArray? = withContext(Dispatchers.IO) {
        val peticion = Request.Builder().url(direccion.url + "api/fotos/$varianteId").conVersionApp().header(ENCABEZADO_LLAVE, llave).build()
        conTiempo(direccion, msRespuesta).newCall(peticion).execute().use { respuesta ->
            if (respuesta.code == 404) {
                revisarProtocoloPos(respuesta)
                return@use null
            }
            if (!respuesta.isSuccessful) throw errorDe(respuesta)
            revisarProtocoloPos(respuesta)
            val cuerpo = respuesta.body ?: throw IOException("Sin respuesta")
            // Una foto guardada pesa unos 20 KB: más de 1 MB no es una foto del POS.
            if (cuerpo.contentLength() > MAXIMO_FOTO) throw IOException("La foto pesa demasiado")
            cuerpo.source().use { fuente ->
                if (fuente.request(MAXIMO_FOTO + 1)) throw IOException("La foto pesa demasiado")
                fuente.readByteArray()
            }
        }
    }

    /** [sinTipo]: el cuerpo va tal cual, sin `Content-Type` (el segundo paso de estrenar la llave manda uno vacío). */
    private suspend inline fun <reified T> pedir(
        direccion: Direccion,
        ruta: String,
        llave: String?,
        msLeer: Long,
        cuerpo: String? = null,
        metodo: String = "POST",
        sinTipo: Boolean = false,
    ): T = withContext(Dispatchers.IO) {
        val peticion = Request.Builder().url(direccion.url + ruta).conVersionApp().apply {
            if (llave != null) header(ENCABEZADO_LLAVE, llave)
            if (cuerpo != null) method(metodo, cuerpo.toRequestBody(if (sinTipo) null else JSON))
        }.build()
        conTiempo(direccion, msLeer).newCall(peticion).execute().use { leer<T>(it) }
    }

    /** Un POST cuya respuesta no trae nada que leer (202, 204): solo si dijo que sí. */
    private suspend fun enviar(direccion: Direccion, ruta: String, llave: String, msLeer: Long, cuerpo: String) = withContext(Dispatchers.IO) {
        val peticion = Request.Builder().url(direccion.url + ruta).conVersionApp().header(ENCABEZADO_LLAVE, llave).post(cuerpo.toRequestBody(JSON)).build()
        conTiempo(direccion, msLeer).newCall(peticion).execute().use {
            if (!it.isSuccessful) throw errorDe(it)
            revisarProtocoloPos(it)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private inline fun <reified T> leer(respuesta: Response): T {
        if (!respuesta.isSuccessful) throw errorDe(respuesta)
        revisarProtocoloPos(respuesta)
        val flujo = respuesta.body?.byteStream() ?: throw IOException("Sin respuesta")
        return try {
            JsonDelPos.decodeFromStream<T>(flujo)
        } catch (e: SerializationException) {
            throw IOException("No se entendió lo que contestó el servicio", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("No se entendió lo que contestó el servicio", e)
        }
    }

    /** Un GET que puede contestar 204 (sin cambios): entonces null. */
    private suspend inline fun <reified T> pedirOVacio(direccion: Direccion, ruta: String, llave: String, msLeer: Long): T? =
        withContext(Dispatchers.IO) {
            val peticion = Request.Builder().url(direccion.url + ruta).conVersionApp().header(ENCABEZADO_LLAVE, llave).build()
            conTiempo(direccion, msLeer).newCall(peticion).execute().use { respuesta ->
                if (respuesta.code == 204) {
                    revisarProtocoloPos(respuesta)
                    null
                } else {
                    leer<T>(respuesta)
                }
            }
        }

    private fun Request.Builder.conVersionApp(): Request.Builder =
        header(ENCABEZADO_APP_PROTOCOLO, protocoloApp.toString()).header(ENCABEZADO_APP_VERSION, appVersion)

    private fun protocoloIncompatible(respuesta: Response): Boolean {
        val protocolo = respuesta.header(ENCABEZADO_POS_PROTOCOLO)?.trim()?.toIntOrNull()
        return protocolo == null || protocolo < PROTOCOLO_MINIMO_POS
    }

    private fun revisarProtocoloPos(respuesta: Response) {
        _posDesactualizado.value = protocoloIncompatible(respuesta)
    }

    private fun errorDe(respuesta: Response): ErrorDelPos {
        val texto = try {
            respuesta.body?.string().orEmpty()
        } catch (e: IOException) {
            ""
        }
        val error = try {
            JsonDelPos.decodeFromString(ErrorDto.serializer(), texto)
        } catch (e: Exception) {
            ErrorDto()
        }
        val mensaje = error.mensaje.ifBlank {
            when (respuesta.code) {
                401 -> "El servicio no reconoce la llave de este celular."
                403 -> "El servicio no lo permite."
                404 -> "No está."
                426 -> ACTUALIZA_APP
                else -> "El servicio contestó ${respuesta.code}."
            }
        }
        val codigo = error.codigo?.ifBlank { null } ?: if (respuesta.code == 426) ErrorDelPos.ACTUALIZA_APP else null
        return ErrorDelPos(respuesta.code, mensaje, codigo, texto.takeIf { respuesta.code == 409 })
    }

    companion object {
        const val ENCABEZADO_LLAVE = "X-Caja-Llave"
        const val ENCABEZADO_APP_PROTOCOLO = "X-App-Protocolo"
        const val ENCABEZADO_APP_VERSION = "X-App-Version"
        const val ENCABEZADO_POS_PROTOCOLO = "X-Pos-Protocolo"
        const val ENCABEZADO_POS_MIN_APP = "X-Pos-Min-App"
        const val PROTOCOLO_APP = 2
        const val PROTOCOLO_MINIMO_POS = 2
        const val ACTUALIZA_APP = "Actualiza la app del celular: esta versión ya no es compatible con Papelería POS."

        /** Lo que se dice si la llave del servicio en la respuesta del alta no es la del certificado (como `AltaCifrada.AltaAsync`). */
        const val OTRA_LLAVE_EN_EL_ALTA = "La caja principal contestó el alta con otra llave: no se guardó nada. Vuelve a empezar."

        /** Cada paso de estrenar la llave: puede ser la primera conexión TLS (el saludo va aparte, [msSaludo]). */
        const val MS_ESTRENO = 5_000L
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /** Conectar: en la red de la tienda es cosa de milisegundos; más que esto es que no está. */
        const val MS_CONEXION = 3_000L

        /** Las llamadas cortas (el latido, la identidad): más de esto y la red está lenta ([Conexion.LENTA_MS] la mide aparte). */
        const val MS_RESPUESTA = 5_000L
        const val MS_ALTA = 15_000L
        const val MS_CAMBIOS = 10_000L
        const val MS_PAQUETE = 60_000L
        const val MS_MANDAR = 15_000L

        /** Subir una foto: hasta 30 s de fila en el servicio, más lo que tarde en llegar por el Wi-Fi. */
        const val MS_FOTO = 45_000L
        const val MAXIMO_FOTO = 1_000_000L

        /** El servicio contesta el cobro en hasta unos 15 s y, con el ticket, la app espera hasta 25 s (pasos 10 y 11); un poco más. */
        const val MS_COBRAR = 30_000L

        /**
         * Un solo cliente por proceso (sus hilos y su piscina de conexiones); cada llamada ajusta su tiempo de lectura. Sin proxy:
         * la llave del celular va directo a la caja principal, nunca a un proxy de la red. Sin redirecciones: cuenta lo que contesta
         * la caja principal, no a dónde mande.
         */
        fun clienteBase(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(MS_CONEXION, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .proxy(Proxy.NO_PROXY)
            .build()

        /**
         * Lo que tardan la primera y la segunda conexión TLS (conectar y saludar), al registro (docs/propuestas/sesion-y-tls.md del
         * POS, «Los números se fijan con lo medido en la tienda»). Nada de lo que viaja: solo los milisegundos.
         */
        private class MedidorDelSaludo : EventListener() {
            /** Cuántas se han medido: solo se anotan las dos primeras. */
            private val medidas = AtomicInteger()
            private val desde = java.util.concurrent.ConcurrentHashMap<Call, Long>()

            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                if (medidas.get() < 2) desde[call] = System.nanoTime()
            }

            override fun secureConnectEnd(call: Call, handshake: Handshake?) {
                val inicio = desde.remove(call) ?: return
                val cual = medidas.incrementAndGet()
                if (cual > 2) return
                val ms = (System.nanoTime() - inicio) / 1_000_000
                Conexion.registrar("La ${if (cual == 1) "primera" else "segunda"} conexión cifrada con la caja principal tardó $ms ms (conectar y saludar).", aviso = false)
            }

            override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: okhttp3.Protocol?, ioe: IOException) {
                desde.remove(call)
            }

            override fun callEnd(call: Call) {
                desde.remove(call)
            }

            override fun callFailed(call: Call, ioe: IOException) {
                desde.remove(call)
            }
        }
    }
}

/** Lo que contestó `api/estado` en el primer contacto del alta por TLS, y la llave del certificado de ese saludo. */
data class EstadoCifrado(val estado: EstadoServicioDto, val llaveVista: String, val posDesactualizado: Boolean = false)

/** Lo que contestó `api/identidad/2`, y la llave del certificado del saludo en que contestó. */
data class IdentidadVista(val respuesta: IdentidadServicioDosDto, val llaveVista: String)
