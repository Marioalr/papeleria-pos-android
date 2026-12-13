package mx.papeleriapos.android.caja

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * La conexión con una caja principal de mentira ([MockWebServer]) que ya habla TLS con su certificado: el alta baja la copia,
 * el latido pide los cambios solo cuando hay, un 401 «caja-sin-alta» borra todo, y si la caja principal cambia de IP se vuelve
 * a encontrar solo cuando prueba quién es (identidad versión 2). Cada «PC» es una IP de la interfaz local ([maquina]).
 */
@RunWith(AndroidJUnit4::class)
class ConexionTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val servicio = ServicioDePrueba()
    private val principal = MockWebServer()
    private val carpeta = File(app.cacheDir, "copia-prueba-${System.nanoTime()}")
    private val prefs = app.getSharedPreferences("conexion-prueba-${System.nanoTime()}", Context.MODE_PRIVATE)
    private val almacenAlta = AlmacenAlta(prefs, Cifrador.Transparente)
    private val almacenCopia = AlmacenCopia(carpeta)
    private val cajaId = "0190c5a2-0000-7000-8000-00000000c0a1"

    /** Lo que contesta la caja principal de mentira; las pruebas lo cambian. */
    private var versionDatos = 41L
    private var versionExistencias = 7L
    private var pilotoEleventa = false
    private var cambios = """{"paqueteCompleto":null,"version":42,"versionExistencias":7,"ultimoFolio":0,"productos":[],"quitados":[],"codigos":[],"existencias":[],"marcas":["SOLO-UNA"]}"""
    private var llaveValida = true
    private val pedidos = ArrayList<String>()
    private var encontradas: List<Direccion> = emptyList()

    /** Lo que contesta `POST …/mandar` y lo que le llegó (el cuerpo, tal cual). */
    private var respuestaMandar: MockResponse = MockResponse().setBody(
        """{"id":"t1","destino":"c2","caja":"Caja 2","renglones":1,"articulos":3.0,"totalCentavos":7050,"recibido":true}""",
    )
    private val mandados = ArrayList<String>()

    /** Lo que contesta `GET …/cobrar/{id}`; null: como un POS sin esa ruta (el de la tienda hoy), 404. */
    private var estadoDelCobro: MockResponse? = null

    /** Lo que contesta `POST …/cobrar`; null: 404. */
    private var respuestaCobrar: MockResponse? = null

    /**
     * Como el servicio de verdad (`SeguridadCajas.cs`): `/api/estado`, el alta y la identidad contestan a cualquiera; lo
     * demás, 401 «caja-sin-alta» a una llave que no conoce. [llaves] anota las llaves que le llegan a ese servidor.
     */
    private fun despachador(firma: ServicioDePrueba, llaves: MutableList<String> = ArrayList(), direccionDelServidor: () -> Direccion) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val ruta = request.path.orEmpty()
            synchronized(pedidos) { pedidos.add(ruta) }
            val conLlave = request.getHeader(ClienteCaja.ENCABEZADO_LLAVE)
            conLlave?.let { synchronized(llaves) { llaves.add(it) } }
            val abierta = ruta.startsWith("/api/estado") || ruta.startsWith("/api/alta") || ruta.startsWith("/api/identidad")
            if (!abierta && (conLlave == null || !llaveValida || conLlave != firma.llaveDeLaCaja)) {
                return MockResponse().setResponseCode(401).setBody("""{"mensaje":"Esta PC no está dada de alta como caja.","codigo":"caja-sin-alta"}""")
            }
            return when {
                ruta.startsWith("/api/estado") -> MockResponse().setBody(
                    """{"servicio":"Papelería POS","version":"1.0","sucursales":["Matriz"],"versionDatos":$versionDatos,"versionExistencias":$versionExistencias,"base":"0190c5a2-0000-7000-8000-00000000ba5e","formatoCopia":5,"pilotoEleventa":$pilotoEleventa}""",
                )
                ruta == "/api/alta/opciones" -> MockResponse().setBody("""[{"id":"s1","nombre":"Matriz","cajas":[{"id":"c1","nombre":"Caja 1","serie":"A","equipo":"PC"}]}]""")
                ruta == "/api/alta?tipo=celular" -> MockResponse().setBody(
                    """{"caja":{"id":"$cajaId","nombre":"Celular de Luis","serie":"CEL","sucursalId":"s1","sucursal":"Matriz","equipo":"Prueba"},"llave":"${servicio.llaveDeLaCaja}","llaveDelServicio":"${servicio.llavePublica}"}""",
                )
                ruta.endsWith("/para-mandar") -> MockResponse().setBody(
                    """[{"id":"c2","nombre":"Caja 2","serie":"B","recibe":true,"atiende":"Ana","esperan":1},{"id":"c1","nombre":"Caja 1","serie":"A","recibe":false,"atiende":null,"esperan":null}]""",
                )
                ruta.endsWith("/mandar") -> {
                    synchronized(mandados) { mandados.add(request.body.readUtf8()) }
                    respuestaMandar
                }
                request.method == "GET" && ruta.contains("/cobrar/") -> estadoDelCobro ?: MockResponse().setResponseCode(404)
                request.method == "POST" && ruta.endsWith("/cobrar") -> respuestaCobrar ?: MockResponse().setResponseCode(404)
                ruta.endsWith("/paquete") -> MockResponse().setBody(CopiaTest.textoDelPaquete())
                ruta.contains("/cambios") -> MockResponse().setBody(cambios)
                ruta.startsWith("/api/identidad") -> firma.contestarIdentidad(ruta, cajaId, direccionDelServidor())
                else -> MockResponse().setResponseCode(404).setBody("""{"mensaje":"No está."}""")
            }
        }
    }

    private lateinit var direccion: Direccion
    private lateinit var conexion: Conexion

    /** La red del celular que ve la conexión; las pruebas la cambian. */
    private var red: EstadoDeRed? = EstadoDeRed(listOf(InterfazDeRed("wlan0", true, listOf(IpConPrefijo("192.168.1.34", 24)))))

    @Before
    fun arrancar() {
        principal.dispatcher = despachador(servicio) { direccion }
        servicio.usarTls(principal)
        direccion = arrancarEn(principal, 1)
        conexion = Conexion(
            almacenAlta, almacenCopia, ClienteCaja(msRespuesta = 2_000), equipo = "Prueba",
            descubrir = { encontradas }, reloj = { 1_000L }, cronometro = { 0L }, hilo = Dispatchers.Unconfined, leerRed = { red },
        )
    }

    @After
    fun apagar() {
        principal.shutdown()
        carpeta.deleteRecursively()
    }

    private fun <T> espera(bloque: suspend () -> T): T = runBlocking { withTimeout(10_000) { bloque() } }

    private fun darDeAlta(): Alta = espera {
        // Por TLS: el dueño ya comparó la huella de lo que se vio con la de la caja principal.
        val abierta = conexion.abrirAlta(direccion, principal.port)
        assertEquals(HuellaLarga.de(servicio.llavePublica), abierta.huella)
        val alta = conexion.darDeAlta(abierta, "luis", "1234", "s1", "Celular de Luis", "CEL")
        conexion.copia.filterNotNull().first()
        // La copia sale antes de que la descarga, en su hilo, anote lo demás (el resumen, la red y que ya no está bajando): con la
        // PC cargada, la prueba alcanzaba a leer el estado a la mitad (estado.copia vacía, NullPointerException, 2026-12-03).
        conexion.estado.first { it.copia != null && !it.bajando }
        alta
    }

    @Test
    fun `sin alta no se llama a nadie y el estado lo dice`() = espera {
        conexion.precargar()
        val estado = conexion.estado.first { it.leida }
        assertNull(estado.alta)
        conexion.latir()
        assertTrue(pedidos.isEmpty())
    }

    @Test
    fun `el alta guarda la llave cifrada, baja la copia y la deja en el disco`() {
        val alta = darDeAlta()
        assertEquals("Celular de Luis", alta.caja.nombre)
        assertEquals(servicio.llaveDeLaCaja, alta.llave)
        assertEquals(servicio.llavePublica, alta.llaveDelServicio)
        assertEquals("luis", alta.usuario)
        assertTrue("Una llave dada por TLS ya es nueva y no baja a HTTP", alta.llaveNueva && alta.yaHabloTls && alta.porTls)
        assertEquals(principal.port, alta.puertoCifrado)
        assertEquals(alta, almacenAlta.leer())
        val estado = conexion.estado.value
        assertEquals(6, estado.copia!!.variantes)
        assertEquals(41L, estado.copia!!.version)
        assertFalse(estado.bajando)
        assertEquals("La copia quedó en el disco", 41L, almacenCopia.leer(cajaId)!!.version)
        assertTrue(pedidos.any { it.endsWith("/paquete") })
        // El PIN no quedó en ningún lado.
        assertFalse(prefs.all.values.any { it.toString().contains("1234") })
    }

    @Test
    fun `justo despues del alta la red ya sale buena, sin esperar al primer latido`() {
        darDeAlta()
        // Regresión: salía «Sin probar todavía» hasta el primer latido, aunque el alta y la copia ya habían hablado con el servicio.
        assertEquals(Red.BUENA, conexion.estado.value.red)
        assertEquals(1_000L, conexion.estado.value.ultimaVez)
        assertTrue("Nada de latidos todavía", pedidos.none { it.startsWith("/api/estado?caja") })
    }

    @Test
    fun `el latido aplica los cambios solo cuando las versiones cambian`() {
        darDeAlta()
        pedidos.clear()
        val guardada = File(carpeta, "copia.json").takeIf { it.exists() }?.lastModified()
        espera { conexion.latir() }
        // Mismas versiones: el latido y los cambios solo para saber si la llave sirve (/api/estado contesta a cualquiera).
        assertEquals(pedidos.toString(), 2, pedidos.size)
        assertEquals("/api/estado?caja=$cajaId", pedidos[0])
        assertTrue(pedidos[1], pedidos[1].startsWith("/api/cajas/$cajaId/cambios?desde=41&existencias=7"))
        assertEquals("Y no se aplica nada", 41L, conexion.copia.value!!.version)
        assertEquals(guardada, File(carpeta, "copia.json").takeIf { it.exists() }?.lastModified())
        assertEquals(Red.BUENA, conexion.estado.value.red)
        assertEquals(1_000L, conexion.estado.value.ultimaVez)

        versionDatos = 42
        pedidos.clear()
        espera { conexion.latir() }
        assertTrue(pedidos.toString(), pedidos.any { it.contains("/cambios?desde=41&existencias=7") })
        assertEquals(42L, conexion.copia.value!!.version)
        assertEquals(listOf("SOLO-UNA"), conexion.copia.value!!.marcas)
        assertEquals(42L, almacenCopia.leer(cajaId)!!.version)

        // Si los cambios dicen que se baje entera, se baja.
        versionDatos = 43
        cambios = """{"paqueteCompleto":"otra base","version":0,"versionExistencias":0,"ultimoFolio":0,"productos":[],"quitados":[],"codigos":[],"existencias":[]}"""
        pedidos.clear()
        espera { conexion.latir() }
        assertTrue(pedidos.any { it.endsWith("/paquete") })
        assertEquals(41L, conexion.copia.value!!.version)
    }

    @Test
    fun `si el latido no contesta dice la causa y la escribe en el registro una vez por caida`() {
        val alta = darDeAlta()
        org.robolectric.shadows.ShadowLog.clear()
        principal.shutdown()
        // El caso del 2026-11-21: datos móviles y Proton VPN, sin Wi-Fi.
        red = EstadoDeRed(listOf(InterfazDeRed("rmnet_data1", true, listOf(IpConPrefijo("10.150.20.7", 30))), InterfazDeRed("tun0", true, listOf(IpConPrefijo("10.2.0.2", 32)))))
        repeat(3) { espera { conexion.latir() } }
        val estado = conexion.estado.value
        assertEquals(Red.CAIDA, estado.red)
        assertEquals(Diagnostico.alLatir(alta.direccion, red), estado.causa)
        assertTrue(estado.causa!!.startsWith("El celular no está conectado al Wi-Fi de la tienda"))
        fun registro() = org.robolectric.shadows.ShadowLog.getLogsForTag(Conexion.ETIQUETA)
        assertEquals("Una caída que sigue igual no se escribe cada 30 s", 1, registro().size)
        val linea = registro()[0]
        assertEquals(android.util.Log.WARN, linea.type)
        assertTrue(linea.msg, linea.msg.contains("sin-wifi,vpn") && linea.msg.contains("tun0") && linea.msg.contains("Exception"))
        // Vuelve el Wi-Fi pero sigue la VPN: otra causa, otra línea.
        red = EstadoDeRed(listOf(InterfazDeRed("wlan0", true, listOf(IpConPrefijo("192.168.1.34", 24))), InterfazDeRed("tun0", true, listOf(IpConPrefijo("10.2.0.2", 32)))))
        espera { conexion.latir() }
        assertEquals(Diagnostico.vpn(Diagnostico.Donde.LATIDO), conexion.estado.value.causa)
        assertEquals(2, registro().size)
        // Nada de la llave en el registro.
        assertFalse(registro().any { it.msg.contains(servicio.llaveDeLaCaja) || it.msg.contains("X-Caja-Llave") })
    }

    @Test
    fun `al buscar o escribir la ip la conexion lee la red y lo registra`() {
        red = null
        assertNull(conexion.redAlFallar("Nadie contestó al buscar por UDP", null, null))
        val linea = org.robolectric.shadows.ShadowLog.getLogsForTag(Conexion.ETIQUETA).last()
        assertTrue(linea.msg, linea.msg.contains("sin respuesta") && linea.msg.contains("no se pudieron leer las interfaces"))
    }

    @Test
    fun `un 401 sin alta borra la llave y la copia y lo dice`() {
        darDeAlta()
        llaveValida = false
        espera { conexion.latir() }
        val estado = conexion.estado.value
        assertNull(estado.alta)
        assertEquals(Conexion.SIN_ACCESO, estado.aviso)
        assertNull(conexion.copia.value)
        assertNull(almacenAlta.leer())
        assertNull(almacenCopia.leer(cajaId))
        assertTrue(estado.sinAcceso)
    }

    /** Otra conexión sobre el mismo disco: como si la app se reiniciara. */
    private fun alReabrir(): EstadoConexion {
        val otra = Conexion(almacenAlta, almacenCopia, ClienteCaja(msRespuesta = 500), "Prueba", descubrir = { emptyList() }, hilo = Dispatchers.Unconfined)
        otra.precargar()
        return espera { otra.estado.first { it.leida } }.also { reabierta = otra }
    }

    private var reabierta: Conexion? = null

    @Test
    fun `el aviso de sin acceso se guarda hasta que se ve, sin nada de la caja`() {
        darDeAlta()
        llaveValida = false
        espera { conexion.latir() }
        // Regresión: con la huella tapando todo o al reiniciar la app, el aviso se perdía y La conexión solo ofrecía el alta.
        val alAbrir = alReabrir()
        assertNull(alAbrir.alta)
        assertEquals(Conexion.SIN_ACCESO, alAbrir.aviso)
        assertTrue(alAbrir.sinAcceso)
        // Solo el aviso: ni la llave ni nada de la caja.
        assertEquals(setOf("aviso"), prefs.all.keys)
        assertFalse(prefs.all.values.any { it.toString().contains(servicio.llaveDeLaCaja) || it.toString().contains(cajaId) })

        // El dueño lo ve en La conexión: en esa pantalla sigue, pero ya no se guarda ni sale en la principal.
        reabierta!!.avisoVisto()
        assertFalse(reabierta!!.estado.value.sinAcceso)
        assertEquals(Conexion.SIN_ACCESO, reabierta!!.estado.value.aviso)
        val otraVez = alReabrir()
        assertNull(otraVez.aviso)
        assertFalse(otraVez.sinAcceso)
    }

    @Test
    fun `el aviso de sin acceso se borra al volver a dar de alta`() {
        darDeAlta()
        llaveValida = false
        espera { conexion.latir() }
        llaveValida = true
        darDeAlta()
        assertFalse(conexion.estado.value.sinAcceso)
        assertNull(conexion.estado.value.aviso)
        val alAbrir = alReabrir()
        assertNotNull(alAbrir.alta)
        assertNull(alAbrir.aviso)
        assertFalse(alAbrir.sinAcceso)
    }

    @Test
    fun `si la caja principal cambia de ip se vuelve a encontrar solo cuando prueba quien es`() {
        darDeAlta()
        // La caja principal «se muda»: otro servidor con la misma base; el de antes se apaga.
        val mudada = MockWebServer()
        val otraPc = ServicioDePrueba(servicio.llaveDeLaCaja) // Una copia de la base en otra PC: sabe la huella, no firma igual.
        lateinit var direccionMudada: Direccion
        lateinit var direccionImpostora: Direccion
        val impostora = MockWebServer()
        val llavesDeLaImpostora = ArrayList<String>()
        mudada.dispatcher = despachador(servicio) { direccionMudada }
        impostora.dispatcher = despachador(otraPc, llavesDeLaImpostora) { direccionImpostora }
        servicio.usarTls(mudada)
        otraPc.usarTls(impostora)
        // Otras PC, con el mismo puerto TLS.
        direccionMudada = arrancarEn(mudada, 2, principal.port)
        direccionImpostora = arrancarEn(impostora, 3, principal.port)
        principal.shutdown()
        try {
            encontradas = listOf(direccionImpostora, direccionMudada)
            espera { conexion.latir() }
            assertEquals(Red.CAIDA, conexion.estado.value.red)
            assertEquals("Con un fallo todavía no se busca", direccion, conexion.estado.value.alta!!.direccion)
            espera { conexion.latir() }
            assertEquals(direccionMudada, conexion.estado.value.alta!!.direccion)
            assertEquals(direccionMudada, almacenAlta.leer()!!.direccion)
            // Y a la impostora nunca se le mandó la llave.
            assertTrue("$llavesDeLaImpostora", synchronized(llavesDeLaImpostora) { llavesDeLaImpostora.isEmpty() })
            pedidos.clear()
            espera { conexion.latir() }
            assertEquals(Red.BUENA, conexion.estado.value.red)
        } finally {
            mudada.shutdown()
            impostora.shutdown()
        }
    }

    @Test
    fun `al abrir con alta, la copia del disco se lee sin red`() {
        darDeAlta()
        principal.shutdown()
        val otra = Conexion(almacenAlta, almacenCopia, ClienteCaja(msRespuesta = 500), "Prueba", descubrir = { emptyList() }, hilo = Dispatchers.Unconfined)
        otra.precargar()
        val estado = espera { otra.estado.first { it.leida } }
        assertNotNull(estado.alta)
        assertEquals(6, estado.copia!!.variantes)
        assertEquals(41L, otra.copia.value!!.version)
        espera { otra.latir() }
        assertEquals(Red.CAIDA, otra.estado.value.red)
        assertEquals("Sin red se sigue con la copia", 41L, otra.copia.value!!.version)
    }

    @Test
    fun `manda el ticket con la llave, despues de que la caja principal pruebe quien es`() {
        darDeAlta()
        // Un proceso nuevo: la dirección guardada todavía no prueba quién es.
        val otra = Conexion(
            almacenAlta, almacenCopia, ClienteCaja(msRespuesta = 2_000), equipo = "Prueba",
            descubrir = { encontradas }, reloj = { 1_000L }, cronometro = { 0L }, hilo = Dispatchers.Unconfined, leerRed = { red },
        )
        synchronized(pedidos) { pedidos.clear() }
        val cajas = espera { otra.cajasParaMandar() }
        assertEquals(listOf("Caja 2" to true, "Caja 1" to false), cajas.map { it.nombre to it.recibe })
        assertEquals("Ana", cajas[0].atiende)
        val antes = synchronized(pedidos) { pedidos.toList() }
        assertTrue("Primero la identidad: ${antes}", antes.first().startsWith("/api/identidad"))
        assertEquals("/api/cajas/$cajaId/para-mandar", antes[1])

        val r = espera {
            otra.mandar(SolicitudMandarTicket("t1", "c2", listOf(RenglonMandado("v1", "p1", "7501", 3000))))
        }
        assertEquals(("Caja 2" to 7050L), r.caja to r.totalCentavos)
        // Lo que viaja: qué y cuánto, sin precios, en camelCase como lo lee el POS.
        assertEquals(
            """{"id":"t1","destino":"c2","renglones":[{"varianteId":"v1","presentacionId":"p1","codigo":"7501","cantidadMilesimas":3000}]}""",
            mandados.single(),
        )
    }

    @Test
    fun `preguntar si un ticket ya se cobro, a una caja principal sin la ruta y a una con ella`() {
        darDeAlta()
        // Sin la ruta (el POS de la tienda hoy): 404 sin código. La app no concluye nada con eso.
        val viejo = runCatching { espera { conexion.estadoDelCobro("t1") } }.exceptionOrNull() as NoSeMando
        assertEquals(404, viejo.http)
        assertNull(viejo.codigo)
        assertFalse(viejo.sinRed)
        assertTrue(pedidos.any { it.endsWith("/cobrar/t1") })
        // Con la ruta: lo que dice, tal cual.
        estadoDelCobro = MockResponse().setBody("""{"id":"t1","cobrado":false,"venta":null}""")
        assertEquals(EstadoDelCobroDto("t1", cobrado = false), espera { conexion.estadoDelCobro("t1") })
        estadoDelCobro = MockResponse().setBody(
            """{"id":"t1","cobrado":true,"venta":{"id":"t1","folio":"7","cajaId":"c1","caja":"Caja 1","cajero":"Ana","renglones":1,"articulos":2,"totalCentavos":4700,"redondeoCentavos":0,"cobradoCentavos":4700,"recibidoCentavos":5000,"cambioCentavos":300,"cobros":[],"yaCobrada":true,"impresion":{"estado":"no-pedida","codigo":null,"mensaje":"Su ticket no ha salido: pídelo aquí si lo quieren."}}}""",
        )
        val cobrado = espera { conexion.estadoDelCobro("t1") }
        assertEquals(true, cobrado.cobrado)
        assertEquals(Triple("7", 4700L, true), Triple(cobrado.venta!!.folio, cobrado.venta!!.totalCentavos, cobrado.venta!!.yaCobrada))
        assertFalse("Un POS que no lo dice: no cancelada", cobrado.venta!!.cancelada)
        estadoDelCobro = MockResponse().setBody("""{"id":"t1","cobrado":true,"venta":{"id":"t1","folio":"7","caja":"Caja 1","yaCobrada":true,"cancelada":true}}""")
        assertTrue("Cobrada y cancelada en la caja", espera { conexion.estadoDelCobro("t1") }.venta!!.cancelada)
        // Algo que contesta 200 sin decirlo (una página, otra cosa): no se concluye; como sin red.
        estadoDelCobro = MockResponse().setBody("<html>no</html>")
        val raro = runCatching { espera { conexion.estadoDelCobro("t1") } }.exceptionOrNull() as NoSeMando
        assertTrue(raro.sinRed)
    }

    /**
     * En el piloto con eleventa, el POS manda el folio que dio eleventa como número (`int?` en `CobroDelCelularDto`), al
     * cobrar y al preguntar. La app lo leía como texto y no entendía esa respuesta: el ticket se quedaba «no se sabe».
     */
    @Test
    fun `el folio de eleventa llega como numero al cobrar y al preguntar, y se entiende`() {
        darDeAlta()
        val venta = """{"id":"t1","folio":"7","folioEleventa":41,"cajaId":"c1","caja":"Caja 1","cajero":"Ana","renglones":1,"articulos":1,""" +
            """"totalCentavos":4600,"redondeoCentavos":0,"cobradoCentavos":4600,"recibidoCentavos":5000,"cambioCentavos":400,"cobros":[],"yaCobrada":false}"""
        respuestaCobrar = MockResponse().setBody(venta)
        val solicitud = SolicitudCobrar("t1", listOf(RenglonMandado("v1", null, null, 1000)), listOf(CobroPedido(0, 5000)), caja = "c1", totalVisto = 4600)
        val cobrada = espera { conexion.cobrar(solicitud) }
        assertEquals("7", cobrada.folio)
        assertEquals("41", cobrada.folioEleventa?.toString())
        // El cobro repetido (se perdió la respuesta) y la pregunta por su Id traen la misma venta, con el mismo folio.
        respuestaCobrar = MockResponse().setBody(venta.replace(""""yaCobrada":false""", """"yaCobrada":true"""))
        assertTrue(espera { conexion.cobrar(solicitud) }.yaCobrada)
        estadoDelCobro = MockResponse().setBody("""{"id":"t1","cobrado":true,"venta":${venta.replace(""""yaCobrada":false""", """"yaCobrada":true""")}}""")
        val estado = espera { conexion.estadoDelCobro("t1") }
        assertEquals(true, estado.cobrado)
        assertEquals("41", estado.venta!!.folioEleventa?.toString())
    }

    @Test
    fun `lo que el servicio no acepta llega con su mensaje y sin red dice la causa`() {
        darDeAlta()
        respuestaMandar = MockResponse().setResponseCode(409)
            .setBody("""{"mensaje":"La Caja 2 no tiene la venta abierta (o está apagada): que entren a vender ahí y vuelve a mandarlo.","codigo":"caja-no-recibe"}""")
        val solicitud = SolicitudMandarTicket("t1", "c2", listOf(RenglonMandado("v1", null, null, 1000)))
        val e = runCatching { espera { conexion.mandar(solicitud) } }.exceptionOrNull() as NoSeMando
        assertEquals("caja-no-recibe", e.codigo)
        assertTrue(e.message!!.startsWith("La Caja 2 no tiene la venta abierta"))
        assertNotNull("El alta sigue", conexion.estado.value.alta)

        // La caja principal se apaga, con una VPN en el celular: la causa, en español.
        principal.shutdown()
        red = EstadoDeRed(listOf(InterfazDeRed("wlan0", true, listOf(IpConPrefijo("192.168.1.34", 24))), InterfazDeRed("tun0", true, listOf(IpConPrefijo("10.2.0.2", 32)))))
        val sinRed = runCatching { espera { conexion.mandar(solicitud) } }.exceptionOrNull() as NoSeMando
        assertTrue(sinRed.sinRed)
        assertTrue(sinRed.message, sinRed.message!!.contains("VPN"))
    }

    @Test
    fun `A5-06 pilotoEleventa del estado activa soloEfectivo en EstadoConexion`() {
        pilotoEleventa = true
        darDeAlta()
        assertTrue(conexion.estado.value.soloEfectivo)
        pilotoEleventa = false
        espera { conexion.latir() }
        assertFalse(conexion.estado.value.soloEfectivo)
    }

    @Test
    fun `A5-11 solo existencias guarda delta sin reescribir copia completa ni nada cuando no hay cambios`() {
        darDeAlta()
        val copiaArchivo = File(carpeta, "${cajaId.lowercase()}/copia.json")
        assertTrue(copiaArchivo.isFile)
        val modificadaEn = copiaArchivo.lastModified()
        val bytesAntes = copiaArchivo.readBytes()

        // Latido con versión de existencias nueva y un cambio de existencia real: guarda existencias.json sin tocar copia.json.
        versionExistencias = 8L
        val lapizId = conexion.copia.value!!.productos.first { it.descripcion == "Lápiz HB No. 2" }.varianteId
        cambios = """{"paqueteCompleto":null,"version":41,"versionExistencias":8,"ultimoFolio":0,"productos":[],"quitados":[],"codigos":[],"existencias":[{"varianteId":"$lapizId","cantidad":42.0}]}"""
        espera { conexion.latir() }

        val deltaArchivo = File(carpeta, "${cajaId.lowercase()}/existencias.json")
        assertTrue("Se escribió el delta existencias.json", deltaArchivo.isFile)
        assertEquals("copia.json no se reescribió", modificadaEn, copiaArchivo.lastModified())
        assertTrue("copia.json sigue idéntico", bytesAntes.contentEquals(copiaArchivo.readBytes()))
        val releida = almacenCopia.leer(cajaId)!!
        assertEquals(42.0, releida.productos.first { it.varianteId == lapizId }.existencia!!, 0.0)

        // Sin cambios reales: tampoco toca existencias.json ni copia.json.
        val deltaMod = deltaArchivo.lastModified()
        versionExistencias = 9L
        cambios = """{"paqueteCompleto":null,"version":41,"versionExistencias":9,"ultimoFolio":0,"productos":[],"quitados":[],"codigos":[],"existencias":[]}"""
        espera { conexion.latir() }
        assertEquals(deltaMod, deltaArchivo.lastModified())
        assertEquals(modificadaEn, copiaArchivo.lastModified())
    }

    @Test
    fun `A5-10 y A5-09 cambio de red y segundo dueno en alFrente despiertan latido inmediato sin esperar 30 s`() {
        darDeAlta()
        var avisarRed: (() -> Unit)? = null
        var desuscrito = false
        val vigilante = VigilanteDeRed { cb ->
            avisarRed = cb
            { desuscrito = true }
        }
        val conVigilante = Conexion(
            almacenAlta,
            almacenCopia,
            ClienteCaja(msRespuesta = 2_000),
            equipo = "Prueba",
            descubrir = { encontradas },
            reloj = { 2_000L },
            cronometro = { 0L },
            hilo = Dispatchers.Unconfined,
            msEntreLatidos = 60_000L,
            leerRed = { red },
            vigilanteDeRed = vigilante,
        )
        fun cuantos(prefijo: String) = synchronized(pedidos) { pedidos.count { it.startsWith(prefijo) } }
        fun esperarHasta(condicion: () -> Boolean) = espera {
            while (!condicion()) kotlinx.coroutines.delay(10)
        }

        pedidos.clear()
        conVigilante.alFrente("app")
        assertNotNull(avisarRed)
        esperarHasta { cuantos("/api/estado") >= 1 }
        val pedidosIniciales = cuantos("/api/estado")

        // A5-09: abre el verificador rápido mientras la app ya está al frente -> despierta latido inmediato.
        conVigilante.alFrente("rapido")
        esperarHasta { cuantos("/api/estado") > pedidosIniciales }
        val trasRapido = cuantos("/api/estado")

        // A5-09: al cerrar el verificador rápido, "app" sigue al frente y no se desuscribe todavía.
        conVigilante.alFondo("rapido")
        assertFalse(desuscrito)

        // A5-10: cambia la red -> marca sinComprobar (pide identidad) y late de inmediato sin esperar 60 s.
        val identidadesAntes = cuantos("/api/identidad")
        avisarRed!!.invoke()
        esperarHasta { cuantos("/api/identidad") > identidadesAntes && cuantos("/api/estado") > trasRapido }

        conVigilante.alFondo("app")
        assertTrue(desuscrito)
    }

    @Test
    fun `A5-O05 nombrePropuesto evita repetir el nombre de una caja existente`() {
        val cajas = listOf(CajaAltaDto("c1", "Celular de Luis", "CEL"), CajaAltaDto("c2", "Celular de Luis 2", "CEA"))
        assertEquals("Celular de Luis 3", Conexion.nombrePropuesto("luis", cajas))
        assertEquals("Celular de Ana", Conexion.nombrePropuesto("ana", cajas))
    }
}
