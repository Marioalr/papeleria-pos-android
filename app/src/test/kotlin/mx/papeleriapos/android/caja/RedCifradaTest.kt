package mx.papeleriapos.android.caja

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mx.papeleriapos.android.copia.AlmacenCopia
import mx.papeleriapos.android.copia.CopiaTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import java.util.Collections

/**
 * La red cifrada de punta a punta (auditoría 2, A6-12; docs/propuestas/sesion-y-tls.md del POS, decisiones 1 y 2): una caja
 * principal de mentira en una «PC» ([maquina]) con su HTTP y su TLS, que se porta como `SeguridadCajas.cs`,
 * `ApiLlavesDeLosEquipos.cs` y `ApiRed.cs`: una llave de antes por TLS solo sirve para estrenar; una nueva por HTTP no sirve; la
 * identidad versión 1 solo para una llave de antes y la 2 solo por TLS y para una nueva. Se prueba que el celular estrena su llave
 * en dos pasos que aguantan un corte, que nunca baja a HTTP sin la firma de la llave guardada, que aprende un cambio de la llave
 * del servicio solo si viene firmado, que el alta no guarda nada si la llave de la respuesta no es la del certificado y que lo
 * de la red cifrada se guarda cifrado.
 */
@RunWith(AndroidJUnit4::class)
class RedCifradaTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val carpeta = File(app.cacheDir, "copia-red-cifrada-${System.nanoTime()}")
    private val prefs = app.getSharedPreferences("red-cifrada-${System.nanoTime()}", Context.MODE_PRIVATE)
    private val almacenAlta = AlmacenAlta(prefs, Cifrador.Transparente)
    private val almacenCopia = AlmacenCopia(carpeta)
    private val cajaId = "0190c5a2-0000-7000-8000-00000000c0a1"

    /** La llave de antes de este celular (la de un alta por HTTP): inventada. */
    private val llaveDeAntes = "llave-de-antes-" + "a".repeat(40)

    private val principales = ArrayList<Principal>()
    private var encontradas: List<Direccion> = emptyList()

    @After
    fun apagar() {
        for (p in principales) p.apagar()
        carpeta.deleteRecursively()
    }

    private fun <T> espera(bloque: suspend () -> T): T = runBlocking { withTimeout(20_000) { bloque() } }

    private fun conexion() = Conexion(
        almacenAlta, almacenCopia, ClienteCaja(msRespuesta = 2_000, msSaludo = 2_000), equipo = "Prueba",
        descubrir = { encontradas }, reloj = { 1_000L }, cronometro = { 0L }, hilo = Dispatchers.Unconfined, leerRed = { null },
    ).also { it.precargar() }

    /** Un alta guardada para la caja principal [p] (su HTTP y su puerto TLS), con la llave [llave] de este celular. */
    private fun guardarAlta(
        p: Principal,
        llave: String = llaveDeAntes,
        llaveDelServicio: String? = p.firma.llavePublica,
        llaveNueva: Boolean = false,
        yaHabloTls: Boolean = false,
    ): Alta {
        val alta = Alta(
            p.direccion, CajaDto(cajaId, "Celular de prueba", "CEL", "s1", "Sucursal de prueba"), "Prueba", "usuario-de-prueba", llave,
            llaveDelServicio, 500L, puertoCifrado = p.puertoTls, llaveNueva = llaveNueva, yaHabloTls = yaHabloTls,
        )
        almacenAlta.guardar(alta)
        return alta
    }

    /**
     * Una caja principal de mentira en la «PC» [pc]: el HTTP de siempre ([direccion]) y la red cifrada en la misma IP
     * ([puertoTls]), con el certificado de [firma]. [anterior] y [firmarCambio]: la llave del servicio cambió y la de antes firmó la
     * nueva (o no). Anota todo lo que le llega, por dónde y con qué llave ([porHttp], [porTls]).
     */
    inner class Principal(
        private val pc: Int,
        val firma: ServicioDePrueba = ServicioDePrueba(llaveDeAntes),
        private val anterior: ServicioDePrueba? = null,
        private val firmarCambio: Boolean = true,
    ) {
        private val http = MockWebServer()
        private var tls = MockWebServer()
        val direccion: Direccion
        val puertoTls: Int

        /** La llave de este celular que conoce el servicio, y si es de la forma nueva. */
        @Volatile var llaveViva: String = firma.llaveDeLaCaja
        @Volatile var nueva = false

        /** La huella sin tipo anotada en el primer paso de estrenar. */
        @Volatile var pendiente: String? = null

        /** Se reinició entre los dos pasos: la llave por estrenar se perdió (está en memoria del servicio). */
        @Volatile var olvidaLaPendiente = false

        /** Estrena la llave y se corta antes de que llegue la respuesta. */
        @Volatile var cortaAlConfirmar = false

        /** Las veces que la sonda de la llave por estrenar (`api/cajas/equipos`) contesta [sondaContesta], como un servicio que arranca. */
        @Volatile var sondaFalla = 0
        @Volatile var sondaContesta: MockResponse = MockResponse().setResponseCode(500)

        /** La llave del servicio que dice la respuesta del alta; null: la suya. */
        @Volatile var llaveEnElAlta: String? = null

        /** Para forzar un cruce: cada pregunta pasa por aquí antes de que se decida qué contestarle (puede detenerla, o contestar otra cosa). */
        @Volatile var alLlegar: ((RecordedRequest, Boolean) -> MockResponse?)? = null

        /** Con la llave ya estrenada en el servicio, antes de contestar el segundo paso. */
        @Volatile var alConfirmar: (() -> Unit)? = null

        val porHttp: MutableList<Pair<String, String?>> = Collections.synchronizedList(ArrayList())
        val porTls: MutableList<Pair<String, String?>> = Collections.synchronizedList(ArrayList())

        init {
            http.dispatcher = despachador(cifrado = false)
            direccion = arrancarEn(http, pc)
            firma.usarTls(tls)
            tls.dispatcher = despachador(cifrado = true)
            puertoTls = arrancarEn(tls, pc).puerto
            principales.add(this)
        }

        /** Una caja principal de antes: la red cifrada no contesta (el puerto queda cerrado). */
        fun cerrarTls() = tls.shutdown()

        /** La red cifrada contesta otra vez, en el mismo puerto y con el mismo certificado. */
        fun abrirTls() {
            val nuevo = MockWebServer()
            firma.usarTls(nuevo)
            nuevo.dispatcher = despachador(cifrado = true)
            arrancarEn(nuevo, pc, puertoTls)
            tls = nuevo
        }

        /** Los primeros pasos de estrenar (`POST …/llave-nueva`) que llegaron. */
        fun primerosPasos() = synchronized(porTls) { porTls.count { it.first == "/api/cajas/$cajaId/llave-nueva" } }

        /** Lo que llegó por TLS después del segundo paso, con la llave de antes: nada debería. */
        fun conLaDeAntesDespuesDeConfirmar() = synchronized(porTls) {
            porTls.dropWhile { !it.first.endsWith("/llave-nueva/confirmar") }.drop(1).filter { it.second == llaveDeAntes }
        }

        fun apagar() {
            http.shutdown()
            tls.shutdown()
        }

        /** Las rutas que llegaron por TLS con [llave]. */
        fun rutasConLlave(llave: String) = synchronized(porTls) { porTls.filter { it.second == llave }.map { it.first } }

        private fun error(http: Int, codigo: String) = MockResponse().setResponseCode(http).setBody("""{"mensaje":"No.","codigo":"$codigo"}""")

        private fun despachador(cifrado: Boolean) = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val ruta = request.path.orEmpty()
                val llave = request.getHeader(ClienteCaja.ENCABEZADO_LLAVE)
                (if (cifrado) porTls else porHttp).add(ruta to llave)
                alLlegar?.invoke(request, cifrado)?.let { return it }
                if (ruta == "/api/cajas/equipos" && sondaFalla > 0) {
                    sondaFalla--
                    return sondaContesta
                }
                // El alta ya solo va cifrada (SeguridadCajas.cs).
                if (!cifrado && ruta.startsWith("/api/alta")) return error(403, "actualiza-este-equipo")
                val conocida = llave != null && llave == llaveViva
                if (conocida && !nueva && cifrado && !ruta.endsWith("/llave-nueva")) return error(401, "estrena-tu-llave")
                if (conocida && nueva && !cifrado) return error(401, "solo-cifrado")
                val sinLlave = ruta.startsWith("/api/estado") || ruta.startsWith("/api/alta") || ruta.startsWith("/api/identidad") ||
                    (cifrado && llave != null && request.method == "POST" && ruta.endsWith("/llave-nueva/confirmar"))
                if (!conocida && !sinLlave) return error(401, "caja-sin-alta")
                val reto = ruta.substringAfter("reto=", "").substringBefore('&')
                return when {
                    ruta.startsWith("/api/identidad/2") -> when {
                        !cifrado -> error(400, "solo-cifrado")
                        !nueva -> error(404, "caja-sin-alta")
                        else -> MockResponse().setBody(
                            JsonDelPos.encodeToString(
                                IdentidadServicioDosDto.serializer(),
                                firma.identidadDos(
                                    cajaId, reto, Direccion(direccion.ip, puertoTls), llaveViva, anterior,
                                    if (firmarCambio) anterior?.firmarCambioA(firma) else null,
                                ),
                            ),
                        )
                    }
                    ruta.startsWith("/api/identidad") ->
                        if (nueva) error(404, "caja-sin-alta")
                        else MockResponse().setBody(JsonDelPos.encodeToString(IdentidadServicioDto.serializer(), firma.identidad(cajaId, reto, direccion)))
                    request.method == "POST" && ruta.endsWith("/llave-nueva") -> {
                        if (!cifrado) return error(403, "solo-cifrado")
                        pendiente = JsonDelPos.decodeFromString(SolicitudLlaveNueva.serializer(), request.body.readUtf8()).huellaSinTipo
                        MockResponse().setResponseCode(202)
                    }
                    request.method == "POST" && ruta.endsWith("/llave-nueva/confirmar") -> {
                        if (olvidaLaPendiente) pendiente = null
                        if (llave == null || pendiente == null || LlaveCaja.huellaSinTipo(llave) != pendiente) return error(409, "sin-llave-por-estrenar")
                        llaveViva = llave
                        nueva = true
                        pendiente = null
                        alConfirmar?.invoke()
                        val respuesta = MockResponse().setBody("""{"tipo":1}""")
                        if (cortaAlConfirmar) respuesta.setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) else respuesta
                    }
                    ruta == "/api/cajas/equipos" -> MockResponse().setBody("""[{"cajaId":"$cajaId","tipo":1,"llaveDeAntes":${!nueva},"llaveNuevaDesdeUtc":null}]""")
                    ruta.startsWith("/api/estado") -> MockResponse().setBody(
                        """{"servicio":"Papelería POS","version":"1.0","sucursales":["Sucursal de prueba"],"versionDatos":41,"versionExistencias":7,"base":"0190c5a2-0000-7000-8000-00000000ba5e","formatoCopia":5}""",
                    )
                    ruta.endsWith("/paquete") -> MockResponse().setBody(CopiaTest.textoDelPaquete())
                    ruta.contains("/cambios") -> MockResponse().setBody(
                        """{"paqueteCompleto":null,"version":41,"versionExistencias":7,"ultimoFolio":0,"productos":[],"quitados":[],"codigos":[],"existencias":[],"marcas":[]}""",
                    )
                    ruta == "/api/alta/opciones" -> MockResponse().setBody("""[{"id":"s1","nombre":"Sucursal de prueba","cajas":[]}]""")
                    ruta == "/api/alta?tipo=celular" -> MockResponse().setBody(
                        """{"caja":{"id":"$cajaId","nombre":"Celular de prueba","serie":"CEL","sucursalId":"s1","sucursal":"Sucursal de prueba","equipo":"Prueba"},""" +
                            """"llave":"${LlaveCaja.nueva()}","llaveDelServicio":"${llaveEnElAlta ?: firma.llavePublica}"}""",
                    )
                    else -> MockResponse().setResponseCode(404).setBody("""{"mensaje":"No está."}""")
                }
            }
        }
    }

    // ---- Estrenar la llave ----

    @Test
    fun `un alta de antes estrena su llave por TLS en dos pasos, sin tocar el HTTP, y desde entonces prueba con la version 2`() {
        val p = Principal(1)
        guardarAlta(p)
        val c = conexion()
        espera { c.latir() }
        espera { c.copia.filterNotNull().first() }

        assertTrue("Nada por HTTP: ${p.porHttp}", p.porHttp.isEmpty())
        // La llave de antes salió una sola vez, por TLS y solo al primer paso.
        assertEquals(listOf("/api/cajas/$cajaId/llave-nueva"), p.rutasConLlave(llaveDeAntes))
        val alta = almacenAlta.leer()!!
        assertNotEquals(llaveDeAntes, alta.llave)
        assertEquals("El servicio la estrenó", p.llaveViva, alta.llave)
        assertTrue(alta.llaveNueva)
        assertTrue(alta.yaHabloTls)
        assertNull(alta.llavePorEstrenar)
        assertTrue(alta.porTls)
        assertEquals(Direccion(p.direccion.ip, p.puertoTls, p.firma.llavePublica), alta.destino)
        assertFalse(c.estado.value.sinCifrar)
        val rutas = p.rutasConLlave(alta.llave)
        assertEquals("/api/cajas/$cajaId/llave-nueva/confirmar", rutas.first())
        assertTrue(rutas.any { it.startsWith("/api/estado") } && rutas.any { it.endsWith("/paquete") })

        // Otra vez abierta la app: la identidad versión 2 por TLS, sin estrenar otra vez y sin HTTP.
        val antes = p.porTls.size
        val otra = conexion()
        espera { otra.latir() }
        val despues = synchronized(p.porTls) { p.porTls.drop(antes) }
        assertTrue("$despues", despues.first().first.startsWith("/api/identidad/2?caja=$cajaId&reto="))
        assertNull("La pregunta de la identidad no lleva llave", despues.first().second)
        assertTrue(despues.none { it.first.contains("llave-nueva") })
        assertTrue(despues.any { it.first.contains("/cambios") && it.second == alta.llave })
        assertTrue(p.porHttp.isEmpty())
        assertEquals(alta, almacenAlta.leer())
    }

    @Test
    fun `si el servicio pierde la llave por estrenar, se intenta otra vez en el siguiente latido y nunca baja a HTTP`() {
        val p = Principal(1)
        guardarAlta(p)
        p.olvidaLaPendiente = true
        val c = conexion()
        espera { c.latir() }

        val aMedias = almacenAlta.leer()!!
        assertEquals("La de antes sigue", llaveDeAntes, aMedias.llave)
        val perdida = aMedias.llavePorEstrenar
        assertNotNull("La nueva quedó anotada", perdida)
        assertTrue("Ya habló TLS: no vuelve a bajar", aMedias.yaHabloTls)
        assertFalse(aMedias.llaveNueva)
        assertNotEquals(Red.BUENA, c.estado.value.red)

        p.olvidaLaPendiente = false
        espera { c.latir() }
        espera { c.copia.filterNotNull().first() }
        val alta = almacenAlta.leer()!!
        assertTrue(alta.llaveNueva)
        assertEquals(p.llaveViva, alta.llave)
        assertNotEquals("Otra llave nueva, no la que se perdió", perdida, alta.llave)
        assertNull(alta.llavePorEstrenar)
        // La perdida: el segundo paso que no se pudo y, antes de volver a empezar, si ya servía.
        assertEquals(listOf("/api/cajas/$cajaId/llave-nueva/confirmar", "/api/cajas/equipos"), p.rutasConLlave(perdida!!))
        assertEquals(2, p.rutasConLlave(llaveDeAntes).count { it.endsWith("/llave-nueva") })
        assertTrue("Nada por HTTP: ${p.porHttp}", p.porHttp.isEmpty())
    }

    @Test
    fun `si el corte llega despues de que el servicio la estreno, la siguiente vez se queda con esa sin pedir otra`() {
        val p = Principal(1)
        guardarAlta(p)
        p.cortaAlConfirmar = true
        val c = conexion()
        espera { c.latir() }

        // El servicio ya tiene la nueva; aquí la respuesta no llegó: queda anotada como por estrenar.
        assertTrue(p.nueva)
        val aMedias = almacenAlta.leer()!!
        assertEquals(llaveDeAntes, aMedias.llave)
        assertEquals(p.llaveViva, aMedias.llavePorEstrenar)

        p.cortaAlConfirmar = false
        espera { c.latir() }
        espera { c.copia.filterNotNull().first() }
        val alta = almacenAlta.leer()!!
        assertEquals(p.llaveViva, alta.llave)
        assertTrue(alta.llaveNueva)
        assertNull(alta.llavePorEstrenar)
        assertEquals("Un solo primer paso", 1, p.rutasConLlave(llaveDeAntes).size)
        assertEquals("/api/cajas/equipos", p.rutasConLlave(alta.llave)[1])
        assertTrue(p.porHttp.isEmpty())
    }

    /**
     * Revisión de la app #47, C1: la confirmación llegó y la pendiente ya es la única que sirve, pero la respuesta se perdió; en el
     * siguiente latido el servicio contesta mal a la sonda (arranca, está ocupado). Antes cualquier error ahí tiraba la pendiente: el
     * primer paso con la de antes, que ya murió, daba 401 y se olvidaba el alta. Solo «no la conozco» (401 caja-sin-alta) la tira; si
     * no, se queda y se pregunta otra vez en el siguiente latido. Lo de 401 caja-sin-alta en la sonda lo revisa «si el servicio pierde la
     * llave por estrenar».
     */
    private fun laPendienteSeQuedaSiLaSondaContesta(respuesta: MockResponse) {
        val p = Principal(1)
        guardarAlta(p)
        p.cortaAlConfirmar = true
        val c = conexion()
        espera { c.latir() }
        assertTrue(p.nueva)
        assertEquals(p.llaveViva, almacenAlta.leer()!!.llavePorEstrenar)

        // El siguiente latido: la sonda contesta mal una vez.
        p.cortaAlConfirmar = false
        p.sondaContesta = respuesta
        p.sondaFalla = 1
        espera { c.latir() }
        val sigue = almacenAlta.leer()
        assertNotNull("No se olvida el alta", sigue)
        assertEquals("La pendiente se queda", p.llaveViva, sigue!!.llavePorEstrenar)
        assertEquals(llaveDeAntes, sigue.llave)
        assertEquals("Ningún primer paso más", 1, p.rutasConLlave(llaveDeAntes).size)
        assertNotEquals(Conexion.SIN_ACCESO, c.estado.value.aviso)

        // El siguiente: contesta, y termina con esa misma.
        espera { c.latir() }
        espera { c.copia.filterNotNull().first() }
        val alta = almacenAlta.leer()!!
        assertEquals(p.llaveViva, alta.llave)
        assertTrue(alta.llaveNueva)
        assertNull(alta.llavePorEstrenar)
        assertEquals("Un solo primer paso", 1, p.rutasConLlave(llaveDeAntes).size)
        assertEquals("Dos sondas con la pendiente", 2, p.rutasConLlave(alta.llave).count { it == "/api/cajas/equipos" })
        assertTrue(p.porHttp.isEmpty())
    }

    @Test
    fun `si la sonda de la llave por estrenar da 500, la pendiente se queda y se termina con ella en el siguiente latido`() =
        laPendienteSeQuedaSiLaSondaContesta(MockResponse().setResponseCode(500))

    @Test
    fun `si la sonda de la llave por estrenar da otro error que no es caja-sin-alta, la pendiente tambien se queda`() =
        laPendienteSeQuedaSiLaSondaContesta(MockResponse().setResponseCode(401).setBody("""{"mensaje":"No.","codigo":"otra-cosa"}"""))

    @Test
    fun `si el servicio ya no conoce al celular, por TLS con su llave, se olvida el alta`() {
        val p = Principal(1)
        guardarAlta(p)
        p.llaveViva = "otra-llave-que-no-es-la-de-este-celular"
        val c = conexion()
        espera { c.latir() }
        assertNull(almacenAlta.leer())
        assertEquals(Conexion.SIN_ACCESO, c.estado.value.aviso)
        assertTrue(p.porHttp.isEmpty())
    }

    // ---- Bajar a HTTP ----

    @Test
    fun `con una caja principal de antes, sin red cifrada, baja a HTTP solo con la firma de la llave guardada`() {
        val p = Principal(1)
        p.cerrarTls()
        guardarAlta(p)
        val c = conexion()
        espera { c.latir() }
        espera { c.copia.filterNotNull().first() }

        assertTrue(c.estado.value.sinCifrar)
        assertEquals(Red.BUENA, c.estado.value.red)
        val primera = p.porHttp.first()
        assertTrue("Primero que pruebe quién es, sin llave: $primera", primera.first.startsWith("/api/identidad?caja=") && primera.second == null)
        assertTrue(p.porHttp.drop(1).all { it.second == llaveDeAntes })
        val alta = almacenAlta.leer()!!
        assertFalse(alta.yaHabloTls)
        assertFalse(alta.porTls)
    }

    @Test
    fun `sin red cifrada y con la firma de otro servicio, la llave no sale por HTTP`() {
        // En la IP guardada contesta un POS con la base copiada (sabe la prueba) pero no tiene la llave del servicio.
        val impostor = Principal(1)
        impostor.cerrarTls()
        guardarAlta(impostor, llaveDelServicio = ServicioDePrueba().llavePublica)
        val c = conexion()
        espera { c.latir() }
        espera { c.latir() }

        assertEquals(Red.CAIDA, c.estado.value.red)
        assertTrue("La llave nunca salió: ${impostor.porHttp}", impostor.porHttp.all { it.second == null })
        assertTrue(impostor.porHttp.all { it.first.startsWith("/api/identidad?") })
        assertNotNull("El alta se queda", almacenAlta.leer())
    }

    @Test
    fun `una llave nueva nunca baja a HTTP aunque la red cifrada no conteste`() {
        val p = Principal(1)
        p.llaveViva = LlaveCaja.nueva()
        p.nueva = true
        guardarAlta(p, llave = p.llaveViva, llaveNueva = true, yaHabloTls = true)
        p.cerrarTls()
        val c = conexion()
        espera { c.latir() }
        espera { c.latir() }
        try {
            espera { c.cajasParaMandar() }
            fail()
        } catch (e: NoSeMando) {
            assertTrue(e.sinRed)
        }
        assertTrue("Nada por HTTP: ${p.porHttp}", p.porHttp.isEmpty())
        assertNotNull(almacenAlta.leer())
    }

    @Test
    fun `una llave de antes que ya hablo TLS tampoco vuelve a bajar a HTTP`() {
        val p = Principal(1)
        guardarAlta(p, yaHabloTls = true)
        p.cerrarTls()
        val c = conexion()
        espera { c.latir() }
        espera { c.latir() }
        assertTrue("Nada por HTTP: ${p.porHttp}", p.porHttp.isEmpty())
        assertNotEquals(Red.BUENA, c.estado.value.red)
    }

    @Test
    fun `un certificado con otra llave no baja a HTTP ni recibe la llave`() {
        // En la IP guardada, otro servicio con TLS (otro certificado) y HTTP.
        val otro = Principal(1)
        guardarAlta(otro, llaveDelServicio = ServicioDePrueba().llavePublica)
        val c = conexion()
        espera { c.latir() }
        assertTrue("Nada por HTTP: ${otro.porHttp}", otro.porHttp.isEmpty())
        assertTrue("El saludo no pasó: ${otro.porTls}", otro.porTls.isEmpty())
        assertEquals(Red.CAIDA, c.estado.value.red)
        assertEquals(llaveDeAntes, almacenAlta.leer()!!.llave)
    }

    // ---- Cambio de la llave del servicio ----

    @Test
    fun `un cambio de la llave del servicio firmado con la de antes se aprende, y desde entonces solo la nueva`() {
        val vieja = ServicioDePrueba()
        val p = Principal(1, firma = ServicioDePrueba(llaveDeAntes), anterior = vieja, firmarCambio = true)
        p.llaveViva = LlaveCaja.nueva()
        p.nueva = true
        guardarAlta(p, llave = p.llaveViva, llaveDelServicio = vieja.llavePublica, llaveNueva = true, yaHabloTls = true)
        val c = conexion()
        espera { c.latir() }
        espera { c.copia.filterNotNull().first() }

        val alta = almacenAlta.leer()!!
        assertEquals(p.firma.llavePublica, alta.llaveDelServicio)
        assertEquals(p.firma.llavePublica, alta.destino.llaveFijada)
        assertTrue(p.rutasConLlave(p.llaveViva).any { it.startsWith("/api/estado") })
        assertTrue(p.porHttp.isEmpty())
    }

    @Test
    fun `un cambio de la llave del servicio sin la firma de la de antes no se acepta`() {
        val vieja = ServicioDePrueba()
        val p = Principal(1, firma = ServicioDePrueba(llaveDeAntes), anterior = vieja, firmarCambio = false)
        p.llaveViva = LlaveCaja.nueva()
        p.nueva = true
        guardarAlta(p, llave = p.llaveViva, llaveDelServicio = vieja.llavePublica, llaveNueva = true, yaHabloTls = true)
        val c = conexion()
        espera { c.latir() }

        assertEquals(Red.CAIDA, c.estado.value.red)
        assertEquals(vieja.llavePublica, almacenAlta.leer()!!.llaveDelServicio)
        assertTrue("La llave nunca salió: ${p.porTls}", p.porTls.all { it.second == null })
        assertTrue(p.porHttp.isEmpty())
    }

    // ---- El alta ----

    @Test
    fun `el alta no baja a HTTP con una caja principal de antes`() {
        val p = Principal(1)
        p.cerrarTls()
        val c = conexion()
        try {
            espera { c.abrirAlta(p.direccion, p.puertoTls) }
            fail()
        } catch (e: NoSeMando) {
            assertEquals(Conexion.PRINCIPAL_SIN_CIFRAR, e.message)
        }
        // Por HTTP solo se le preguntó qué es, sin nada secreto.
        assertEquals(listOf("/api/estado" to null), p.porHttp.toList())
        assertNull(almacenAlta.leer())
    }

    @Test
    fun `el alta no guarda nada si la llave del servicio en la respuesta no es la del certificado`() {
        val p = Principal(1)
        p.llaveEnElAlta = ServicioDePrueba().llavePublica
        val c = conexion()
        val abierta = espera { c.abrirAlta(p.direccion, p.puertoTls) }
        assertEquals(p.firma.llavePublica, abierta.llaveVista)
        try {
            espera { c.darDeAlta(abierta, "usuario-de-prueba", "0000", "s1", "Celular de prueba", "CEL") }
            fail()
        } catch (e: NoSeMando) {
            assertEquals(ClienteCaja.OTRA_LLAVE_EN_EL_ALTA, e.message)
        }
        assertNull(almacenAlta.leer())
        assertTrue(almacenAlta.enlaces().isEmpty())
        assertTrue(p.porHttp.isEmpty())
    }

    // ---- Lo que se guarda ----

    /** Un cifrador que marca lo cifrado y lo esconde (base64 al revés): lo que no pasa por él se ve en claro. */
    private object Marcador : Cifrador {
        override fun cifrar(texto: String) = "cifrado:" + Base64.getEncoder().encodeToString(texto.reversed().toByteArray())
        override fun descifrar(texto: String) =
            if (texto.startsWith("cifrado:")) String(Base64.getDecoder().decode(texto.removePrefix("cifrado:"))).reversed() else null
    }

    private fun altaDePrueba(llaveDelServicio: String?) = Alta(
        Direccion("192.0.2.10"), CajaDto(cajaId, "Celular de prueba", "CEL", "s1", "Sucursal de prueba", "Prueba"), "Prueba", "usuario-de-prueba",
        "llave-de-la-caja-" + "b".repeat(40), llaveDelServicio, 500L,
        puertoCifrado = 5182, llaveNueva = false, yaHabloTls = true, llavePorEstrenar = "llave-por-estrenar-" + "c".repeat(40),
    )

    @Test
    fun `la llave del servicio, la llave por estrenar y si ya hablo TLS se guardan cifradas`() {
        val p = app.getSharedPreferences("red-cifrada-marcada-${System.nanoTime()}", Context.MODE_PRIVATE)
        val almacen = AlmacenAlta(p, Marcador)
        val servicio = ServicioDePrueba().llavePublica
        val alta = altaDePrueba(servicio)
        almacen.guardar(alta)

        assertEquals(alta, almacen.leer())
        val guardado = p.all.values.map { it.toString() }
        for (secreto in listOf(servicio, alta.llave, alta.llavePorEstrenar!!, "yaHabloTls", "5182")) {
            assertTrue("«$secreto» quedó en claro", guardado.none { it.contains(secreto) })
        }
        // Sin poder descifrar la red cifrada no se sabe con qué llave fijar TLS: el alta se quita.
        p.edit().putString(p.all.keys.first { it.startsWith("red_cifrada.") }, Marcador.cifrar("no es json")).commit()
        assertNull(almacen.leer())
        assertTrue(almacen.enlaces().isEmpty())
    }

    @Test
    fun `un alta de antes con la llave del servicio en claro se lee y pasa a la red cifrada`() {
        val p = app.getSharedPreferences("red-cifrada-antes-${System.nanoTime()}", Context.MODE_PRIVATE)
        val servicio = ServicioDePrueba().llavePublica
        // Como la guardaba la app antes de la red cifrada (la 0.5.11).
        val id = cajaId
        p.edit()
            .putString("llave.$id", Marcador.cifrar("llave-de-la-caja-" + "b".repeat(40)))
            .putString("ip.$id", "192.0.2.10").putInt("puerto.$id", 5080)
            .putString("caja_id.$id", cajaId).putString("caja_nombre.$id", "Celular de prueba").putString("serie.$id", "CEL")
            .putString("sucursal_id.$id", "s1").putString("sucursal.$id", "Sucursal de prueba").putString("equipo.$id", "Prueba")
            .putString("usuario.$id", "usuario-de-prueba").putString("llave_servicio.$id", servicio).putLong("alta_en.$id", 500L)
            .putString("enlaces", id).putString("activo", id)
            .commit()
        val almacen = AlmacenAlta(p, Marcador)
        val leida = almacen.leer()!!
        assertEquals(servicio, leida.llaveDelServicio)
        assertEquals(RedLocal.PUERTO_CIFRADO, leida.puertoCifrado)
        assertFalse(leida.llaveNueva)
        assertFalse(leida.yaHabloTls)
        assertFalse(leida.porTls)

        almacen.actualizar(leida.copy(yaHabloTls = true))
        assertFalse("La de claro se fue", p.contains("llave_servicio.$id"))
        assertTrue(p.all.values.none { it.toString().contains(servicio) })
        assertEquals(leida.copy(yaHabloTls = true), almacen.leer())
    }

    // ---- Una pregunta que se cruza con el estreno (revisión de la app #47, A4) ----

    /** Como la app de verdad: el hilo de la conexión es uno solo, pero queda libre mientras una pregunta espera la red. */
    private fun conexionDeVerdad() = Conexion(
        almacenAlta, almacenCopia, ClienteCaja(msRespuesta = 5_000, msSaludo = 5_000), equipo = "Prueba",
        descubrir = { encontradas }, reloj = { 1_000L }, cronometro = { 0L }, leerRed = { null },
    ).also { it.precargar() }

    private fun CountDownLatch.esperar(que: String) = assertTrue("No llegó: $que", await(10, TimeUnit.SECONDS))

    /**
     * Al abrir la app, el latido y una pregunta prueban a la vez quién es la caja principal, y los dos estrenarían. Se fuerza el orden en
     * que se olvidaba el alta: la pregunta pide la llave pendiente del latido antes de su segundo paso (401), hace otra y manda su primer
     * paso con la de antes después de ese segundo paso (401 «caja-sin-alta»: el celular se quedaba sin alta). Ahora la pregunta espera a
     * que termine ese estreno y sigue con la llave nueva: un solo primer paso, y la de antes no sale después del segundo.
     */
    @Test
    fun `dos estrenos a la vez, el latido y una pregunta, dejan el alta y mandan un solo primer paso`() {
        val p = Principal(1)
        guardarAlta(p)
        val c = conexionDeVerdad()
        val pedidaA = CountDownLatch(1)
        val equiposDeB = CountDownLatch(1)
        val confirmadoA = CountDownLatch(1)
        val pedidas = AtomicInteger()
        val confirmares = AtomicInteger()
        p.alConfirmar = { confirmadoA.countDown() }
        p.alLlegar = { r, cifrado ->
            val ruta = r.path.orEmpty()
            when {
                cifrado && r.method == "POST" && ruta.endsWith("/llave-nueva") -> {
                    if (pedidas.incrementAndGet() == 1) pedidaA.countDown() else confirmadoA.await(10, TimeUnit.SECONDS)
                    null
                }
                cifrado && ruta == "/api/cajas/equipos" -> { equiposDeB.countDown(); null }
                // Sin el candado, la pregunta llega aquí en milisegundos; con él, no llega nunca y el segundo paso sigue a los 2 s.
                cifrado && ruta.endsWith("/llave-nueva/confirmar") -> {
                    if (confirmares.incrementAndGet() == 1) equiposDeB.await(2, TimeUnit.SECONDS)
                    null
                }
                else -> null
            }
        }
        val pregunta = runBlocking {
            withTimeout(40_000) {
                val latido = async(Dispatchers.IO) { runCatching { c.latir() } }
                withContext(Dispatchers.IO) { pedidaA.esperar("el primer paso del latido") }
                val pregunta = async(Dispatchers.IO) { runCatching { c.estadoDelCobro("uno") } }
                latido.await()
                pregunta.await()
            }
        }
        val alta = almacenAlta.leer()
        assertNotNull("Se olvidó el alta: ${p.porTls}", alta)
        assertTrue(alta!!.llaveNueva)
        assertEquals(p.llaveViva, alta.llave)
        assertFalse(c.estado.value.sinAcceso)
        assertEquals("Un solo primer paso: ${p.porTls}", 1, p.primerosPasos())
        assertEquals(listOf<Pair<String, String?>>(), p.conLaDeAntesDespuesDeConfirmar())
        // La pregunta llegó con la llave nueva, por TLS (el servicio de mentira no tiene esa ruta: «No está.»).
        assertTrue(p.porTls.any { it.first.endsWith("/cobrar/uno") && it.second == p.llaveViva })
        assertEquals("No está.", pregunta.exceptionOrNull()?.message)
    }

    /**
     * Una pregunta sale con la llave de antes y el servicio la atiende después de un estreno (antes, el celular siguió por HTTP: la red
     * cifrada no contestaba; luego una caída y el latido estrena). El 401 era para la llave de antes: no se olvida el alta, y la pregunta
     * va otra vez, una sola, con la nueva.
     */
    @Test
    fun `una pregunta con la llave de antes que el servicio atiende despues del estreno va otra vez con la nueva y el alta se queda`() {
        val p = Principal(1)
        guardarAlta(p)
        p.cerrarTls()
        val c = conexionDeVerdad()
        espera { c.latir() }
        assertTrue(c.estado.value.sinCifrar)
        p.abrirTls()
        val llegoUno = CountDownLatch(1)
        val soltarUno = CountDownLatch(1)
        p.alLlegar = { r, cifrado ->
            val ruta = r.path.orEmpty()
            when {
                !cifrado && ruta.endsWith("/cobrar/uno") -> { llegoUno.countDown(); soltarUno.await(10, TimeUnit.SECONDS); null }
                !cifrado && ruta.endsWith("/cobrar/dos") -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                else -> null
            }
        }
        val pregunta = runBlocking {
            withTimeout(40_000) {
                val uno = async(Dispatchers.IO) { runCatching { c.estadoDelCobro("uno") } }
                withContext(Dispatchers.IO) { llegoUno.esperar("la pregunta uno") }
                // Una caída: la siguiente no contesta, y el latido vuelve a probar quién es la caja principal y estrena.
                runCatching { c.estadoDelCobro("dos") }
                c.latir()
                assertTrue(almacenAlta.leer()!!.llaveNueva)
                soltarUno.countDown()
                uno.await()
            }
        }
        val alta = almacenAlta.leer()
        assertNotNull("Se olvidó el alta: ${p.porHttp} ${p.porTls}", alta)
        assertEquals(p.llaveViva, alta!!.llave)
        assertFalse(c.estado.value.sinAcceso)
        assertEquals(listOf("/api/cajas/$cajaId/cobrar/uno" to llaveDeAntes), p.porHttp.filter { it.first.endsWith("/cobrar/uno") })
        assertEquals("Otra vez, una sola, con la nueva", listOf("/api/cajas/$cajaId/cobrar/uno" to p.llaveViva), p.porTls.filter { it.first.endsWith("/cobrar/uno") })
        assertEquals("No está.", pregunta.exceptionOrNull()?.message)
    }

    /** Una baja de verdad: la caja principal ya no conoce la llave de ahora. Se olvida el alta, como siempre, y la pregunta no se repite. */
    @Test
    fun `si la caja principal ya no conoce la llave de ahora, se olvida el alta y la pregunta no se repite`() {
        val p = Principal(1)
        guardarAlta(p)
        val c = conexion()
        espera { c.latir() }
        assertTrue(almacenAlta.leer()!!.llaveNueva)
        p.llaveViva = "quitada-" + "b".repeat(40)
        val r = runCatching { espera { c.estadoDelCobro("uno") } }
        assertEquals("La caja principal ya no reconoce este celular: revisa Ajustes › La conexión.", r.exceptionOrNull()?.message)
        assertNull(almacenAlta.leer())
        assertTrue(c.estado.value.sinAcceso)
        assertEquals(Conexion.SIN_ACCESO, c.estado.value.aviso)
        assertEquals(1, p.porTls.count { it.first.endsWith("/cobrar/uno") })
    }

    /** El latido y una pregunta al abrir la app, sin forzar el orden: un solo estreno, y la llave de antes no sale después de él. */
    @Test
    fun `el latido y una pregunta al abrir la app estrenan una sola vez`() {
        val p = Principal(1)
        guardarAlta(p)
        val c = conexionDeVerdad()
        runBlocking {
            withTimeout(40_000) {
                val latido = async(Dispatchers.IO) { runCatching { c.latir() } }
                val pregunta = async(Dispatchers.IO) { runCatching { c.estadoDelCobro("uno") } }
                latido.await()
                pregunta.await()
            }
        }
        assertEquals(p.llaveViva, almacenAlta.leer()?.llave)
        assertFalse(c.estado.value.sinAcceso)
        assertEquals("Un solo primer paso: ${p.porTls}", 1, p.primerosPasos())
        assertEquals(listOf<Pair<String, String?>>(), p.conLaDeAntesDespuesDeConfirmar())
    }
}
