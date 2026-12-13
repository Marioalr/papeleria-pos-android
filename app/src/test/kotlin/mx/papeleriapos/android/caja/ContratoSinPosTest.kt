package mx.papeleriapos.android.caja

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mx.papeleriapos.android.copia.AlmacenCopia
import mx.papeleriapos.android.copia.Copia
import mx.papeleriapos.android.copia.CopiaTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * A5-12: pruebas de contrato del protocolo HTTP/TLS entre la app y el servicio del POS que corren siempre en `./gradlew test`
 * sin depender de que haya un POS levantado en `POS_URL`. Cubren alta, `pilotoEleventa`, paquete, cambios parciales, cobro,
 * estado del cobro y conteo.
 */
@RunWith(AndroidJUnit4::class)
class ContratoSinPosTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val servicio = ServicioDePrueba()
    private val servidor = MockWebServer()
    private lateinit var direccion: Direccion
    private val cajaId = "0190c5a2-0000-7000-8000-00000000c0b2"
    private var estadoCobroBody = """{"id":"v1","cobrado":false,"venta":null}"""
    private var conteosBody = "[]"

    @Before
    fun iniciar() {
        servidor.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val ruta = request.path.orEmpty()
                val body = request.body.readUtf8()
                return when {
                    ruta.startsWith("/api/estado") -> MockResponse().setBody(
                        """{"servicio":"Papelería POS","version":"1.0.200","sucursales":["Matriz"],"versionDatos":41,"versionExistencias":8,"base":"b1","formatoCopia":5,"pilotoEleventa":true}""",
                    )
                    ruta == "/api/alta/opciones" -> MockResponse().setBody(
                        """[{"id":"s1","nombre":"Matriz","cajas":[{"id":"c1","nombre":"Caja 1","serie":"A"}]}]""",
                    )
                    ruta == "/api/alta?tipo=celular" -> MockResponse().setBody(
                        """{"caja":{"id":"$cajaId","nombre":"Celular de prueba","serie":"CEL","sucursalId":"s1","sucursal":"Matriz"},"llave":"${servicio.llaveDeLaCaja}","llaveDelServicio":"${servicio.llavePublica}"}""",
                    )
                    ruta.endsWith("/paquete") -> MockResponse().setBody(CopiaTest.textoDelPaquete())
                    ruta.contains("/cambios") -> MockResponse().setBody(
                        """{"paqueteCompleto":null,"version":41,"versionExistencias":8,"ultimoFolio":0,"productos":[],"quitados":[],"codigos":[],"existencias":[{"varianteId":"0190c5a2-0000-7000-8000-000000000001","cantidad":25.0}]}""",
                    )
                    request.method == "POST" && ruta.endsWith("/cobrar") -> {
                        val req = JsonDelPos.decodeFromString(SolicitudCobrar.serializer(), body)
                        val total = req.totalVisto ?: 0L
                        val ventaJson = """{"id":"${req.id}","folio":"F-10","folioEleventa":501,"cajaId":"c1","caja":"Caja 1","cajero":"Ana","renglones":${req.renglones.size},"articulos":1.0,"totalCentavos":$total,"redondeoCentavos":0,"cobradoCentavos":$total,"recibidoCentavos":$total,"cambioCentavos":0,"cobros":[{"forma":0,"montoCentavos":$total,"recibidoCentavos":$total,"cambioCentavos":0}],"yaCobrada":false,"impresion":{"estado":"impreso","codigo":null,"mensaje":"Salió en la impresora.","salio":true}}"""
                        estadoCobroBody = """{"id":"${req.id}","cobrado":true,"venta":$ventaJson}"""
                        MockResponse().setBody(ventaJson)
                    }
                    request.method == "GET" && ruta.contains("/cobrar/") -> MockResponse().setBody(estadoCobroBody)
                    request.method == "POST" && ruta.endsWith("/mandar-conteo") -> {
                        conteosBody = """[{"id":"ct-1","destino":"c1","caja":"Caja 1","estado":"recibida","productos":1,"aplicados":0,"contadoUtc":"2026-12-10T15:00:00Z","renglones":[]}]"""
                        MockResponse().setBody(conteosBody.removePrefix("[").removeSuffix("]"))
                    }
                    request.method == "GET" && ruta.endsWith("/conteos") -> MockResponse().setBody(conteosBody)
                    else -> MockResponse().setResponseCode(404).setBody("""{"mensaje":"No está"}""")
                }
            }
        }
        servicio.usarTls(servidor)
        servidor.start()
        direccion = Direccion("127.0.0.1", servidor.port, servicio.llavePublica)
    }

    @After
    fun cerrar() {
        servidor.shutdown()
    }

    @Test
    fun `contrato completo de estado con pilotoEleventa, paquete, cambios parciales, cobro y conteo`() = runBlocking {
        val cliente = ClienteCaja(msRespuesta = 2_000)
        val estado = cliente.estado(direccion)
        assertEquals(Conexion.SERVICIO, estado.servicio)
        assertTrue(estado.pilotoEleventa)

        val abierta = cliente.abrirAlta("127.0.0.1", servidor.port)
        assertTrue(abierta.estado.pilotoEleventa)
        val opciones = cliente.opcionesDeAlta(direccion.cifrada(servidor.port, abierta.llaveVista), "dueno", "3333")
        assertEquals("s1", opciones.single().id)
        val alta = cliente.darDeAlta(
            direccion.cifrada(servidor.port, abierta.llaveVista),
            SolicitudAltaCaja("dueno", "3333", "s1", null, "Celular de prueba", "CEL", "Prueba"),
        )
        assertEquals(cajaId, alta.caja.id)

        val copia = Copia.dePaquete(cliente.paquete(direccion, alta.llave, cajaId), 1_000L)
        assertTrue(copia.productos.isNotEmpty())
        val cambios = cliente.cambios(direccion, alta.llave, copia)
        val res = copia.aplicarClasificado(cambios, 2_000L)
        assertTrue(res is Copia.ResultadoCambios.SoloExistencias)

        val cobrado = cliente.cobrar(
            direccion,
            alta.llave,
            cajaId,
            SolicitudCobrar("v1", listOf(RenglonMandado(copia.productos.first().varianteId, null, null, 1000)), listOf(CobroPedido(0, 4600)), caja = "c1", totalVisto = 4600),
        )
        assertEquals("F-10", cobrado.folio)
        assertNotNull(cobrado.impresion)
        assertEquals(true, cliente.estadoDelCobro(direccion, alta.llave, cajaId, "v1").cobrado)

        val conteo = cliente.mandarConteo(
            direccion,
            alta.llave,
            cajaId,
            SolicitudMandarConteo("ct-1", "c1", "2026-12-10T15:00:00Z", renglones = listOf(RenglonContado(copia.productos.first().varianteId, null, null, 5000))),
        )
        assertEquals("recibida", conteo.estado)
        assertFalse(cliente.conteos(direccion, alta.llave, cajaId).isEmpty())
    }
}
