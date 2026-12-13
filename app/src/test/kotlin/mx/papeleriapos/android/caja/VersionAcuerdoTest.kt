package mx.papeleriapos.android.caja

import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mx.papeleriapos.android.ajustes.textoConexion
import mx.papeleriapos.android.copia.AlmacenCopia
import mx.papeleriapos.android.copia.CopiaTest
import mx.papeleriapos.android.tema.TemaEscaner
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * Acuerdo de versiones entre la app y el servicio del POS (auditoría 2, A5-05): encabezados de protocolo/versión en
 * cliente y servidor, detección de POS anterior, rechazo 426 «actualiza-app» y avisos visibles no bloqueantes.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class VersionAcuerdoTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val app: Context = ApplicationProvider.getApplicationContext()
    private val servidor = MockWebServer()
    private val carpeta = File(app.cacheDir, "copia-ver-${System.nanoTime()}")
    private val prefs = app.getSharedPreferences("conexion-ver-${System.nanoTime()}", Context.MODE_PRIVATE)

    @After
    fun limpiar() {
        runCatching { servidor.shutdown() }
        carpeta.deleteRecursively()
    }

    @Test
    fun `cliente envia encabezados de version, detecta POS viejo y entiende 426 actualiza-app`() = runBlocking {
        servidor.start()
        val dir = Direccion("127.0.0.1", servidor.port)
        val cliente = ClienteCaja(msRespuesta = 2_000, appVersion = "0.5.12", protocoloApp = 2)

        // 1) POS sin encabezado X-Pos-Protocolo → marca posDesactualizado = true.
        servidor.enqueue(MockResponse().setBody("""{"servicio":"Papelería POS","version":"0.5.10","sucursales":["Matriz"]}"""))
        val eViejo = cliente.estado(dir)
        assertEquals("0.5.10", eViejo.version)
        assertTrue(cliente.posDesactualizado.value)
        val req1 = servidor.takeRequest()
        assertEquals("2", req1.getHeader(ClienteCaja.ENCABEZADO_APP_PROTOCOLO))
        assertEquals("0.5.12", req1.getHeader(ClienteCaja.ENCABEZADO_APP_VERSION))

        // 2) POS con X-Pos-Protocolo >= 2 → limpia posDesactualizado.
        servidor.enqueue(
            MockResponse()
                .addHeader(ClienteCaja.ENCABEZADO_POS_PROTOCOLO, "2")
                .addHeader(ClienteCaja.ENCABEZADO_POS_MIN_APP, "0.5.12")
                .setBody("""{"servicio":"Papelería POS","version":"0.5.12","sucursales":["Matriz"]}"""),
        )
        cliente.estado(dir)
        assertFalse(cliente.posDesactualizado.value)

        // 3) POS rechaza app vieja con 426 + codigo "actualiza-app".
        servidor.enqueue(
            MockResponse()
                .setResponseCode(426)
                .addHeader(ClienteCaja.ENCABEZADO_POS_PROTOCOLO, "2")
                .setBody("""{"mensaje":"Actualiza la app del celular para seguir hablando con esta versión del POS.","codigo":"actualiza-app"}"""),
        )
        try {
            cliente.estado(dir)
            fail("Debió lanzar ErrorDelPos")
        } catch (e: ErrorDelPos) {
            assertEquals(426, e.http)
            assertTrue(e.actualizaApp)
            assertTrue(e.message!!.contains("Actualiza la app del celular"))
        }
    }

    @Test
    fun `conexion actualiza avisos ante POS viejo y ante 426, y se ven en la pantalla de conexion y ajustes`() = runBlocking {
        val firma = ServicioDePrueba()
        var conProtocolo = false
        var rechazarCon426 = false
        var formatoCopia = 5
        servidor.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val r = request.path.orEmpty()
                if (rechazarCon426) {
                    return MockResponse()
                        .setResponseCode(426)
                        .addHeader(ClienteCaja.ENCABEZADO_POS_PROTOCOLO, "2")
                        .setBody("""{"mensaje":"Actualiza la app del celular.","codigo":"actualiza-app"}""")
                }
                val resp = when {
                    r.startsWith("/api/estado") -> MockResponse().setBody(
                        """{"servicio":"Papelería POS","version":"0.5.10","sucursales":["Matriz"],"versionDatos":1,"versionExistencias":1,"base":"0190c5a2-0000-7000-8000-00000000ba5e","formatoCopia":$formatoCopia}""",
                    )
                    r.startsWith("/api/identidad") -> firma.contestarIdentidad(r, "c1", Direccion("127.0.0.1", servidor.port, firma.llavePublica))
                    r.endsWith("/cambios") || r.contains("/cambios?") -> MockResponse().setBody(
                        """{"paqueteCompleto":null,"version":1,"versionExistencias":1,"ultimoFolio":0,"productos":[],"quitados":[],"codigos":[],"existencias":[]}""",
                    )
                    r.endsWith("/paquete") -> MockResponse().setBody(CopiaTest.textoDelPaquete())
                    else -> MockResponse().setResponseCode(404)
                }
                if (conProtocolo) resp.addHeader(ClienteCaja.ENCABEZADO_POS_PROTOCOLO, "2")
                return resp
            }
        }
        firma.usarTls(servidor)
        servidor.start()
        val almacen = AlmacenAlta(prefs, Cifrador.Transparente)
        val alta = Alta(
            direccion = Direccion("127.0.0.1", servidor.port),
            caja = CajaDto("c1", "Celular de prueba", "CEL", "s1", "Matriz", "JVM"),
            equipo = "JVM",
            usuario = "luis",
            llave = firma.llaveDeLaCaja,
            llaveDelServicio = firma.llavePublica,
            altaEn = 1_000L,
            puertoCifrado = servidor.port,
            llaveNueva = true,
            yaHabloTls = true,
        )
        almacen.guardar(alta)
        val c = Conexion(almacen, AlmacenCopia(carpeta), ClienteCaja(), "JVM", descubrir = { emptyList() }, hilo = Dispatchers.Unconfined)
        c.precargar()
        c.latir()
        assertTrue(c.estado.value.posDesactualizado)
        assertFalse(c.estado.value.actualizaApp)
        assertEquals(Conexion.AVISO_ACTUALIZA_POS, c.estado.value.avisoVersion)
        assertEquals("0.5.10", c.estado.value.versionPos)
        assertTrue(textoConexion(c.estado.value, productos = null, dePrueba = false).contains(Conexion.AVISO_ACTUALIZA_POS))

        // Render de ContenidoConexion con POS desactualizado.
        val estadoActual = c.estado.value
        compose.setContent {
            TemaEscaner {
                ContenidoConexion(
                    estado = estadoActual,
                    paso = PasoAlta.Listo(alta),
                    hayBloqueo = true,
                    alAbrirSeguridad = {},
                    acciones = AccionesAlta(),
                )
            }
        }
        compose.onNodeWithTag("conexion-pos-desactualizado").assertIsDisplayed()
        compose.onNodeWithText("0.5.10").assertIsDisplayed()

        // Ahora el POS responde con 426 «actualiza-app».
        rechazarCon426 = true
        c.latir()
        assertTrue(c.estado.value.actualizaApp)
        assertEquals(Conexion.AVISO_ACTUALIZA_APP, c.estado.value.avisoVersion)

        // Si el POS vuelve compatible con X-Pos-Protocolo: 2 y formato conocido, ambos avisos desaparecen y se guarda la copia.
        rechazarCon426 = false
        conProtocolo = true
        c.latir()
        assertFalse(c.estado.value.posDesactualizado)
        assertFalse(c.estado.value.actualizaApp)
        assertNull(c.estado.value.avisoVersion)
        val copiaGuardada = c.copia.value!!
        assertEquals(5, copiaGuardada.formato)

        // Si un POS futuro anuncia formatoCopia > FORMATO_MAXIMO, pide actualizar la app y NO sobrescribe la copia guardada.
        formatoCopia = 6
        c.latir()
        assertTrue(c.estado.value.actualizaApp)
        assertEquals(Conexion.AVISO_ACTUALIZA_APP, c.estado.value.avisoVersion)
        assertEquals(5, c.copia.value?.formato)
    }
}
