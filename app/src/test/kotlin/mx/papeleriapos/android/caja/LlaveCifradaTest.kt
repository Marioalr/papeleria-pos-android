package mx.papeleriapos.android.caja

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * A5-07: una falla pasajera del Android Keystore reintenta antes de rendirse, nunca genera otra llave al descifrar
 * y no borra el alta guardada en disco.
 */
@RunWith(AndroidJUnit4::class)
class LlaveCifradaTest {
    private class PuertaDePrueba : CifradorKeystore.PuertaKeystore {
        var llave: SecretKey? = generarAes()
        var fallosAlBuscar = 0
        var fallosAlCifrar = 0
        var fallosAlDescifrar = 0
        var vecesGenero = 0
        var excepcionTransitoria: () -> Throwable = { ProviderException("Keystore ocupado") }
        var aeadInvalido = false

        override fun buscar(alias: String): SecretKey? {
            if (fallosAlBuscar > 0) {
                fallosAlBuscar--
                throw excepcionTransitoria()
            }
            return llave
        }

        override fun generar(alias: String): SecretKey {
            vecesGenero++
            return generarAes().also { llave = it }
        }

        override fun cifrar(llave: SecretKey, claros: ByteArray): Pair<ByteArray, ByteArray> {
            if (fallosAlCifrar > 0) {
                fallosAlCifrar--
                throw excepcionTransitoria()
            }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, llave)
            return c.iv to c.doFinal(claros)
        }

        override fun descifrar(llave: SecretKey, iv: ByteArray, cifrados: ByteArray): ByteArray {
            if (fallosAlDescifrar > 0) {
                fallosAlDescifrar--
                throw excepcionTransitoria()
            }
            if (aeadInvalido) throw AEADBadTagException("Otra llave")
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, llave, GCMParameterSpec(128, iv))
            return c.doFinal(cifrados)
        }

        override fun borrar(alias: String) {
            llave = null
        }

        companion object {
            private fun generarAes(): SecretKey =
                KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    @Test
    fun `reintenta fallas pasajeras del keystore al descifrar y al cifrar`() {
        val puerta = PuertaDePrueba()
        val esperas = ArrayList<Long>()
        val cifrador = CifradorKeystore(reintentos = 3, esperar = { esperas += it }, puerta = puerta)
        puerta.fallosAlCifrar = 1
        val cifrado = cifrador.cifrar("llave-secreta-123")
        assertEquals(listOf(60L), esperas)

        esperas.clear()
        puerta.fallosAlBuscar = 1
        puerta.fallosAlDescifrar = 1
        assertEquals("llave-secreta-123", cifrador.descifrar(cifrado))
        assertEquals(listOf(60L, 60L), esperas)
        assertEquals("Al descifrar nunca genera otra llave", 0, puerta.vecesGenero)
    }

    @Test
    fun `ante falla pasajera persistente lanza FallaPasajeraKeystore y AlmacenAlta no borra el alta`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val prefs = app.getSharedPreferences("alta-keystore-${System.nanoTime()}", Context.MODE_PRIVATE)
        val puerta = PuertaDePrueba()
        val cifrador = CifradorKeystore(reintentos = 3, esperar = {}, puerta = puerta)
        val almacen = AlmacenAlta(prefs, cifrador)
        val alta = Alta(
            Direccion("192.168.1.10"),
            CajaDto("c1", "Celular de Luis", "CEL", "s1", "Matriz"),
            "Pixel 8",
            "dueno",
            "SECRETA",
            "LLAVE-SERVICIO",
            1_000L,
            llaveNueva = true,
            yaHabloTls = true,
        )
        almacen.guardar(alta)
        assertNotNull(almacen.leer())

        // Falla temporal al leer de Keystore: lanza FallaPasajeraKeystore sin generar llave nueva ni borrar prefs.
        puerta.fallosAlBuscar = 10
        val error = runCatching { cifrador.descifrar(prefs.getString("llave.c1", "")!!) }.exceptionOrNull()
        assertTrue(error is FallaPasajeraKeystore)
        assertEquals(0, puerta.vecesGenero)

        assertNull("Mientras falla el Keystore no hay alta en memoria", almacen.leer())
        assertTrue("El alta sigue guardada en disco sin borrarse", prefs.contains("llave.c1"))
        assertTrue("Los enlaces siguen en disco", prefs.contains("enlaces"))

        // Al recuperarse el Keystore, el alta vuelve a leerse completa sin pedir alta nueva.
        puerta.fallosAlBuscar = 0
        val recuperada = almacen.leer()
        assertNotNull(recuperada)
        assertEquals("SECRETA", recuperada!!.llave)
        assertEquals("LLAVE-SERVICIO", recuperada.llaveDelServicio)
    }

    @Test
    fun `si la llave del keystore falta definitivamente o es otra, descifrar da null y AlmacenAlta quita el alta`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val prefs = app.getSharedPreferences("alta-perdida-${System.nanoTime()}", Context.MODE_PRIVATE)
        val puerta = PuertaDePrueba()
        val cifrador = CifradorKeystore(reintentos = 2, esperar = {}, puerta = puerta)
        val almacen = AlmacenAlta(prefs, cifrador)
        almacen.guardar(Alta(Direccion("192.168.1.10"), CajaDto("c1", "Celular", "CEL", "s1", "Matriz"), "Pixel 8", "dueno", "SECRETA", null, 1L))

        // Falta la llave en el Keystore: no genera otra al descifrar y devuelve null.
        puerta.llave = null
        assertNull(cifrador.descifrar(prefs.getString("llave.c1", "")!!))
        assertEquals(0, puerta.vecesGenero)
        assertNull(almacen.leer())
        assertFalse("Sin llave definitiva el alta sí se limpia", prefs.contains("llave.c1"))

        // Otra llave AES (AEADBadTagException): tampoco reintenta ni genera llave.
        puerta.llave = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        almacen.guardar(Alta(Direccion("192.168.1.10"), CajaDto("c2", "Celular", "CEL", "s1", "Matriz"), "Pixel 8", "dueno", "OTRA", null, 2L))
        puerta.aeadInvalido = true
        assertNull(cifrador.descifrar(prefs.getString("llave.c2", "")!!))
        assertNull(almacen.leer())
        assertFalse(prefs.contains("llave.c2"))
    }
}
