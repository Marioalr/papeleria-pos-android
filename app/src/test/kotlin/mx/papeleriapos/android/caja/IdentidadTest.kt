package mx.papeleriapos.android.caja

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

/** La prueba de que un servicio encontrado en la red es la caja principal de este celular (`Descubrimiento.cs` del POS). */
class IdentidadTest {
    private val servicio = ServicioDePrueba()
    private val cajaId = "0190C5A2-0000-7000-8000-00000000C0A1"
    private val direccion = Direccion("192.168.0.10", 5080)

    @Test
    fun `la huella y la prueba se calculan como en el POS`() {
        // SHA-256 de «abc», en mayúsculas: lo que guarda el servicio de la llave.
        assertEquals("BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD", Identidad.huellaDeLaLlave("abc"))
        val prueba = Identidad.pruebaEsperada("abc", cajaId, "reto-de-prueba-1234", direccion)
        assertEquals(64, prueba.length)
        assertTrue(prueba.all { it.isDigit() || it in 'A'..'F' })
        // El id de la caja va en minúsculas (Guid «D»), así que da lo mismo cómo lo escriba la app.
        assertEquals(prueba, Identidad.pruebaEsperada("abc", cajaId.lowercase(), "reto-de-prueba-1234", direccion))
    }

    @Test
    fun `acepta la respuesta del servicio de verdad y rechaza las demas`() {
        val reto = Identidad.nuevoReto()
        assertTrue(reto.length in 16..128 && reto.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        val buena = servicio.identidad(cajaId, reto, direccion)
        assertTrue(Identidad.esLaCajaPrincipal(buena, servicio.llaveDeLaCaja, servicio.llavePublica, cajaId, reto, direccion))
        // Otro reto (una respuesta repetida), otra dirección (alguien en medio), otra llave de caja: no.
        assertFalse(Identidad.esLaCajaPrincipal(buena, servicio.llaveDeLaCaja, servicio.llavePublica, cajaId, Identidad.nuevoReto(), direccion))
        assertFalse(Identidad.esLaCajaPrincipal(buena, servicio.llaveDeLaCaja, servicio.llavePublica, cajaId, reto, Direccion("192.168.0.11", 5080)))
        assertFalse(Identidad.esLaCajaPrincipal(buena, "otra-llave", servicio.llavePublica, cajaId, reto, direccion))
        // La prueba bien pero firmada por otro servicio (una copia de la base en otra PC): no.
        val otra = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val firmadaPorOtro = servicio.identidad(cajaId, reto, direccion, otraLlave = otra)
        assertFalse(Identidad.esLaCajaPrincipal(firmadaPorOtro, servicio.llaveDeLaCaja, servicio.llavePublica, cajaId, reto, direccion))
        // Sin firma, o con basura, tampoco.
        assertFalse(Identidad.esLaCajaPrincipal(buena.copy(firma = null), servicio.llaveDeLaCaja, servicio.llavePublica, cajaId, reto, direccion))
        assertFalse(Identidad.esLaCajaPrincipal(buena.copy(firma = "no-es-base64!"), servicio.llaveDeLaCaja, servicio.llavePublica, cajaId, reto, direccion))
        assertFalse(Identidad.esLaCajaPrincipal(servicio.identidad(cajaId, reto, direccion, pruebaMal = true), servicio.llaveDeLaCaja, servicio.llavePublica, cajaId, reto, direccion))
    }

    // ---- La red cifrada (auditoría 2, A6-12): los mismos casos que el POS ----

    @Test
    fun `la huella larga y la huella sin tipo dan lo mismo que en el pos`() {
        // HuellaLargaTests e IdentidadDosTests del POS.
        assertEquals("9TVG-TAZK-H3SR-NSHS-7F3R", HuellaLarga.de("AQID"))
        assertEquals("7TCC-NJFA-NCKS-272X-Q4T2", HuellaLarga.de("bGxhdmUtcHVibGljYS1kZS1wcnVlYmE="))
        assertEquals("5RQ0ktL4w_PDvT8wz8DjXjf_lUr8w33JF04PZasNbXE", LlaveCaja.huellaSinTipo("llave-de-prueba-1"))
        assertEquals("fPzGkbh7kzcP2gWOCjt6uet3c2OaHafM1TMashRcKTY", LlaveCaja.huellaSinTipo("otra-llave-de-prueba"))
        // La de antes, la misma de siempre.
        assertEquals(Identidad.huellaDeLaLlave("abc"), LlaveCaja.huellaDeAntes("abc"))
        // Veinte letras sin las que se confunden; sin llave (o lo que no es base64, como lo lee .NET), no hay.
        val huella = HuellaLarga.de(servicio.llavePublica)!!
        assertTrue(huella, Regex("^[0-9A-HJKMNP-TV-Z]{4}(-[0-9A-HJKMNP-TV-Z]{4}){4}$").matches(huella))
        assertNull(HuellaLarga.de(null))
        assertNull(HuellaLarga.de(""))
        assertNull(HuellaLarga.de("esto no es base64"))
        assertNull("Okio lee el de URL; .NET no", HuellaLarga.de("AQI_"))
        assertEquals("Los espacios no cuentan, como en .NET", HuellaLarga.de("AQID"), HuellaLarga.de(" AQ ID\n"))
        // Una llave nueva: 32 bytes al azar en base64 para URL, sin «=».
        val nueva = LlaveCaja.nueva()
        assertTrue(nueva, nueva.length == 43 && nueva.all { it.isLetterOrDigit() || it == '-' || it == '_' })
    }

    /** La caja con una llave de la forma nueva, en la red cifrada de una caja principal en TEST-NET. */
    private val llaveNueva = "llave-nueva-de-prueba-" + "y".repeat(30)
    private val cifrada = Direccion("192.0.2.10", 5082)

    @Test
    fun `la version 2 prueba con la llave del certificado y el puerto tls`() {
        val reto = Identidad.nuevoReto()
        val buena = servicio.identidadDos(cajaId, reto, cifrada, llaveNueva)
        assertEquals(
            Identidad.ResultadoDos.Probo(servicio.llavePublica),
            Identidad.revisarDos(buena, servicio.llavePublica, llaveNueva, servicio.llavePublica, cajaId, reto, cifrada),
        )
        // Sin llave guardada todavía (no pasa con un alta por TLS), se acepta la que se vio si la prueba y la firma cuadran.
        assertEquals(Identidad.ResultadoDos.Probo(servicio.llavePublica), Identidad.revisarDos(buena, servicio.llavePublica, llaveNueva, null, cajaId, reto, cifrada))

        // Alguien en medio con su propio certificado le pasa la pregunta al servicio de verdad: la llave que se vio no es la de la
        // respuesta. Y si la cambia por la suya, la prueba (hecha por el servicio con la de él) ya no cuadra.
        val enMedio = ServicioDePrueba(llaveNueva)
        assertEquals(Identidad.ResultadoDos.NoProbo, Identidad.revisarDos(buena, enMedio.llavePublica, llaveNueva, servicio.llavePublica, cajaId, reto, cifrada))
        assertEquals(
            Identidad.ResultadoDos.NoProbo,
            Identidad.revisarDos(buena.copy(llaveDelServicio = enMedio.llavePublica), enMedio.llavePublica, llaveNueva, servicio.llavePublica, cajaId, reto, cifrada),
        )
        // Otro puerto, otra IP, otro reto, otra llave de caja (o la huella de antes): no.
        assertEquals(Identidad.ResultadoDos.NoProbo, Identidad.revisarDos(buena, servicio.llavePublica, llaveNueva, servicio.llavePublica, cajaId, reto, Direccion("192.0.2.10", 5083)))
        assertEquals(Identidad.ResultadoDos.NoProbo, Identidad.revisarDos(buena, servicio.llavePublica, llaveNueva, servicio.llavePublica, cajaId, reto, Direccion("192.0.2.11", 5082)))
        assertEquals(Identidad.ResultadoDos.NoProbo, Identidad.revisarDos(buena, servicio.llavePublica, llaveNueva, servicio.llavePublica, cajaId, Identidad.nuevoReto(), cifrada))
        assertEquals(Identidad.ResultadoDos.NoProbo, Identidad.revisarDos(buena, servicio.llavePublica, "otra-llave", servicio.llavePublica, cajaId, reto, cifrada))
        val conLaDeAntes = buena.copy(prueba = Identidad.pruebaDos(LlaveCaja.huellaDeAntes(llaveNueva), cajaId, reto, cifrada.firmable, servicio.llavePublica, 5082))
        assertEquals(Identidad.ResultadoDos.NoProbo, Identidad.revisarDos(conLaDeAntes, servicio.llavePublica, llaveNueva, servicio.llavePublica, cajaId, reto, cifrada))
        // Una firma de la versión 1 no sirve como la de la 2 (cada uso, su prefijo); sin firma, tampoco.
        val deLaUno = servicio.firmar("papeleria-pos/identidad-del-servicio/1\n$cajaId\n$reto\n${cifrada.firmable}\n${buena.prueba}".toByteArray())
        assertEquals(Identidad.ResultadoDos.NoProbo, Identidad.revisarDos(buena.copy(firma = deLaUno), servicio.llavePublica, llaveNueva, servicio.llavePublica, cajaId, reto, cifrada))
        assertEquals(Identidad.ResultadoDos.NoProbo, Identidad.revisarDos(buena.copy(firma = null), servicio.llavePublica, llaveNueva, servicio.llavePublica, cajaId, reto, cifrada))
        // Una copia de la base en otra PC: sabe la huella, firma con otra llave sin un cambio firmado: otra caja principal.
        val otraPc = ServicioDePrueba(llaveNueva)
        val deOtra = otraPc.identidadDos(cajaId, reto, cifrada, llaveNueva)
        assertEquals(Identidad.ResultadoDos.OtraLlave, Identidad.revisarDos(deOtra, otraPc.llavePublica, llaveNueva, servicio.llavePublica, cajaId, reto, cifrada))
    }

    @Test
    fun `un cambio de llave del servicio firmado por la anterior se acepta, y sin esa firma no`() {
        val reto = Identidad.nuevoReto()
        val nuevo = ServicioDePrueba(llaveNueva)
        fun revisar(r: IdentidadServicioDosDto) = Identidad.revisarDos(r, nuevo.llavePublica, llaveNueva, servicio.llavePublica, cajaId, reto, cifrada)

        // Planeado: la nueva viene con la de antes y su firma.
        assertEquals(Identidad.ResultadoDos.CambioDeLlave(nuevo.llavePublica), revisar(nuevo.identidadDos(cajaId, reto, cifrada, llaveNueva, anterior = servicio)))
        // Sin la firma del cambio, con la firma de otra llave, o diciendo otra «anterior»: otra caja principal.
        assertEquals(Identidad.ResultadoDos.OtraLlave, revisar(nuevo.identidadDos(cajaId, reto, cifrada, llaveNueva, anterior = servicio, firmaDelCambio = null)))
        val intrusa = ServicioDePrueba()
        assertEquals(Identidad.ResultadoDos.OtraLlave, revisar(nuevo.identidadDos(cajaId, reto, cifrada, llaveNueva, anterior = servicio, firmaDelCambio = intrusa.firmarCambioA(nuevo))))
        assertEquals(Identidad.ResultadoDos.OtraLlave, revisar(nuevo.identidadDos(cajaId, reto, cifrada, llaveNueva, anterior = intrusa)))
        // La firma de un cambio hacia otra llave no sirve para esta.
        assertEquals(Identidad.ResultadoDos.OtraLlave, revisar(nuevo.identidadDos(cajaId, reto, cifrada, llaveNueva, anterior = servicio, firmaDelCambio = servicio.firmarCambioA(intrusa))))
        // La misma llave no es un cambio, y una firma de la identidad no sirve como cambio de llave.
        assertFalse(Identidad.cambioDeLlaveValido(servicio.llavePublica, servicio.llavePublica, servicio.firmarCambioA(servicio)))
        val deIdentidad = nuevo.identidadDos(cajaId, reto, cifrada, llaveNueva).firma
        assertFalse(Identidad.cambioDeLlaveValido(servicio.llavePublica, nuevo.llavePublica, deIdentidad))
        assertTrue(Identidad.cambioDeLlaveValido(servicio.llavePublica, nuevo.llavePublica, servicio.firmarCambioA(nuevo)))
    }

    @Test
    fun `con un servicio de antes, sin llave publica guardada, basta la prueba`() {
        val reto = Identidad.nuevoReto()
        val respuesta = servicio.identidad(cajaId, reto, direccion).copy(firma = null, llaveDelServicio = null)
        assertTrue(Identidad.esLaCajaPrincipal(respuesta, servicio.llaveDeLaCaja, null, cajaId, reto, direccion))
        assertFalse(Identidad.esLaCajaPrincipal(respuesta.copy(prueba = "00"), servicio.llaveDeLaCaja, null, cajaId, reto, direccion))
    }
}
