package mx.papeleriapos.android.caja

import kotlinx.coroutines.runBlocking
import mx.papeleriapos.android.actualizar.ClienteGithub
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.security.cert.X509Certificate
import javax.net.ssl.SSLHandshakeException
import kotlin.concurrent.thread

/**
 * TLS con la caja principal y la llave del servicio fijada (auditoría 2, A6-12; docs/propuestas/sesion-y-tls.md del POS,
 * decisión 1): contra una caja principal de mentira con certificados de verdad (okhttp-tls). Lo que cuenta es la llave: con la
 * guardada conecta aunque el nombre y las fechas no cuadren; con otra no, aunque el nombre, las fechas y la cadena estén bien.
 * El cliente de GitHub sigue con la validación normal.
 */
class LlaveFijadaTest {
    private val servicio = ServicioDePrueba()
    private val servidor = MockWebServer()
    private val cliente = ClienteCaja(msRespuesta = 2_000, msSaludo = 2_000)
    private val estado = """{"servicio":"Papelería POS","version":"1.0"}"""

    @After
    fun apagar() = servidor.shutdown()

    private fun conCertificado(certificado: HeldCertificate, vararg cadena: X509Certificate) {
        servidor.useHttps(HandshakeCertificates.Builder().heldCertificate(certificado, *cadena).build().sslSocketFactory(), false)
        arrancarEn(servidor, 1)
    }

    /** La caja principal en la red cifrada, solo con [llave]. */
    private fun fijada(llave: String = servicio.llavePublica) = Direccion("127.0.0.1", servidor.port, llave)

    @Test
    fun `la llave de un certificado se lee y se compara como la guarda el celular`() {
        val certificado = servicio.certificado.certificate
        assertEquals(servicio.llavePublica, LlaveFijada.llaveDe(certificado))
        assertTrue(LlaveFijada.esLaLlave(certificado, servicio.llavePublica))
        assertFalse(LlaveFijada.esLaLlave(certificado, ServicioDePrueba().llavePublica))
        assertFalse(LlaveFijada.esLaLlave(certificado, null))
        assertFalse(LlaveFijada.esLaLlave(certificado, ""))
        assertFalse(LlaveFijada.esLaLlave(certificado, "no es base64"))
        assertFalse(LlaveFijada.esLaLlave(null, servicio.llavePublica))
    }

    @Test
    fun `con la llave guardada conecta aunque el nombre y las fechas no cuadren`() = runBlocking {
        // Otro nombre, otra IP en el certificado y vencido hace años: la PC puede no tener la hora bien y la IP cambia.
        val vencido = HeldCertificate.Builder().keyPair(servicio.llaves).commonName("otro-equipo")
            .addSubjectAlternativeName("198.51.100.7")
            .validityInterval(1_577_836_800_000L, 1_577_923_200_000L) // 2020-01-01 a 2020-01-02.
            .build()
        conCertificado(vencido)
        servidor.enqueue(MockResponse().setBody(estado))
        assertEquals("Papelería POS", cliente.estado(fijada(), "LLAVE-DE-LA-CAJA", "c1").servicio)
        assertEquals("LLAVE-DE-LA-CAJA", servidor.takeRequest().getHeader(ClienteCaja.ENCABEZADO_LLAVE))
    }

    @Test
    fun `con otra llave no conecta aunque el nombre, las fechas y la cadena esten bien, y la llave de la caja no sale`() = runBlocking {
        val raiz = HeldCertificate.Builder().certificateAuthority(0).commonName("Raíz de prueba").build()
        val otro = HeldCertificate.Builder().signedBy(raiz).commonName("127.0.0.1")
            .addSubjectAlternativeName("127.0.0.1").addSubjectAlternativeName("localhost").build()
        conCertificado(otro, raiz.certificate)
        // Para la validación normal, con esa raíz, el certificado es bueno.
        val confia = HandshakeCertificates.Builder().addTrustedCertificate(raiz.certificate).build()
        val normal = OkHttpClient.Builder().sslSocketFactory(confia.sslSocketFactory(), confia.trustManager).build()
        servidor.enqueue(MockResponse().setBody(estado))
        normal.newCall(Request.Builder().url("https://127.0.0.1:${servidor.port}/api/estado").build()).execute().use { assertTrue(it.isSuccessful) }
        // Con la llave del servicio fijada, no.
        try {
            cliente.estado(fijada(), "LLAVE-DE-LA-CAJA", "c1")
            fail("Aceptó un certificado con otra llave")
        } catch (e: IOException) {
            assertTrue("$e", LlaveFijada.esOtraLlave(e))
        }
        assertEquals("Solo llegó la petición del cliente normal: la llave de la caja nunca salió", 1, servidor.requestCount)
    }

    @Test
    fun `github sigue con la validacion normal y no acepta el certificado de la caja principal`() = runBlocking {
        conCertificado(servicio.certificado)
        servidor.enqueue(MockResponse().setBody(estado))
        assertEquals("Con la llave fijada, sí", "Papelería POS", cliente.estado(fijada()).servicio)
        // El cliente de GitHub, y el de la caja sin llave fijada, validan como siempre: un certificado firmado por sí mismo, no.
        for (normal in listOf(ClienteGithub.clienteBase(), ClienteCaja.clienteBase())) {
            try {
                normal.newCall(Request.Builder().url("https://127.0.0.1:${servidor.port}/api/estado").build()).execute().close()
                fail("La validación normal aceptó el certificado de la caja principal")
            } catch (e: SSLHandshakeException) {
                assertFalse(LlaveFijada.esOtraLlave(e))
            }
        }
    }

    @Test
    fun `no sigue redirecciones ni usa proxy`() = runBlocking {
        val otro = MockWebServer()
        servicio.usarTls(otro)
        arrancarEn(otro, 2)
        try {
            conCertificado(servicio.certificado)
            servidor.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://127.0.0.2:${otro.port}/api/estado"))
            try {
                cliente.estado(fijada(), "LLAVE", "c1")
                fail("Siguió la redirección")
            } catch (e: ErrorDelPos) {
                assertEquals(302, e.http)
            }
            assertEquals(0, otro.requestCount)
        } finally {
            otro.shutdown()
        }
        val base = ClienteCaja.clienteBase()
        val fijado = LlaveFijada.cliente(base, servicio.llavePublica)
        for (c in listOf(base, fijado)) {
            assertEquals(Proxy.NO_PROXY, c.proxy)
            assertFalse(c.followRedirects)
            assertFalse(c.followSslRedirects)
        }
        assertEquals("TLS 1.2 y 1.3, nada más viejo", listOf(ConnectionSpec.MODERN_TLS), fijado.connectionSpecs)
        assertEquals(listOf(Protocol.HTTP_1_1), fijado.protocols)
    }

    @Test
    fun `el primer contacto anota la llave que vio, sin llave de la caja, y su conexion no sirve para lo demas`() = runBlocking {
        conCertificado(servicio.certificado)
        servidor.enqueue(MockResponse().setBody(estado))
        val visto = cliente.abrirAlta("127.0.0.1", servidor.port)
        assertEquals(servicio.llavePublica, visto.llaveVista)
        assertEquals(HuellaLarga.de(servicio.llavePublica), HuellaLarga.de(visto.llaveVista))
        assertNull(servidor.takeRequest().getHeader(ClienteCaja.ENCABEZADO_LLAVE))
        // Con otra llave guardada, el cliente fijado no reúsa esa conexión: saluda otra vez y no la acepta.
        try {
            cliente.estado(fijada(ServicioDePrueba().llavePublica), "LLAVE", "c1")
            fail()
        } catch (e: IOException) {
            assertTrue(LlaveFijada.esOtraLlave(e))
        }
        assertEquals(1, servidor.requestCount)
    }

    @Test
    fun `el saludo tiene su propio plazo, aparte de conectar y de leer`() {
        // Un equipo que acepta la conexión y nunca saluda: se deja de esperar en el plazo del saludo (300 ms), no en el de leer (10 s).
        ServerSocket(0, 50, maquina(1)).use { mudo ->
            val corto = ClienteCaja(msRespuesta = 10_000, msSaludo = 300)
            val desde = System.nanoTime()
            try {
                runBlocking { corto.estado(Direccion("127.0.0.1", mudo.localPort, servicio.llavePublica)) }
                fail()
            } catch (e: IOException) {
                // Tiempo agotado.
            }
            val ms = (System.nanoTime() - desde) / 1_000_000
            assertTrue("Tardó $ms ms", ms < 5_000)
        }
        // Un saludo lento (1 s, como la primera conexión de la caja principal en Windows): más que el plazo de leer (300 ms), pero
        // dentro del del saludo. Llega, y lo que sigue ya va con el de leer.
        conCertificado(servicio.certificado)
        servidor.enqueue(MockResponse().setBody(estado))
        Retardo(servidor.port, 1_000).use { lento ->
            val paciente = ClienteCaja(msRespuesta = 300, msSaludo = 5_000)
            assertEquals("Papelería POS", runBlocking { paciente.estado(Direccion("127.0.0.1", lento.puerto, servicio.llavePublica)) }.servicio)
        }
    }

    /** Pasa lo que llega a [puerto] de la «PC» 1, pero cada conexión empieza [ms] después: un saludo que tarda. */
    private class Retardo(private val destino: Int, private val ms: Long) : Closeable {
        private val escucha = ServerSocket(0, 50, maquina(1))
        val puerto: Int get() = escucha.localPort

        init {
            thread(isDaemon = true) {
                try {
                    while (true) {
                        val entrante = escucha.accept()
                        thread(isDaemon = true) {
                            Thread.sleep(ms)
                            val saliente = Socket(maquina(1), destino)
                            thread(isDaemon = true) { pasar(entrante.getInputStream(), saliente.getOutputStream(), saliente) }
                            pasar(saliente.getInputStream(), entrante.getOutputStream(), entrante)
                        }
                    }
                } catch (e: IOException) {
                    // Se cerró.
                }
            }
        }

        private fun pasar(de: InputStream, a: OutputStream, cerrar: Socket) {
            try {
                val buffer = ByteArray(8192)
                while (true) {
                    val n = de.read(buffer)
                    if (n < 0) break
                    a.write(buffer, 0, n)
                    a.flush()
                }
            } catch (e: IOException) {
                // Se cortó.
            } finally {
                runCatching { cerrar.close() }
            }
        }

        override fun close() = escucha.close()
    }
}
