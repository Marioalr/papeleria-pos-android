package mx.papeleriapos.android.cobros

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import mx.papeleriapos.android.caja.CobroHechoDto
import mx.papeleriapos.android.caja.VentaCobradaDto
import mx.papeleriapos.android.tema.TemaEscaner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * «Lo que cobré» (el encargo del POS del 2026-11-28): tres cobros suman bien, el mismo Id no se cuenta dos veces, cada
 * sucursal lo suyo, el día es el de la tienda y lo de ayer no se mezcla.
 */
@RunWith(AndroidJUnit4::class)
class RegistroDeCobrosTest {
    @get:Rule
    val compose = createComposeRule()

    private val carpeta = File(System.getProperty("java.io.tmpdir"), "cobros-${System.nanoTime()}")
    /** 2026-11-28 14:00 en la tienda (20:00 UTC). */
    private var ahora = 1_795_896_000_000L
    private val registro = RegistroDeCobros(carpeta) { ahora }

    @After
    fun limpiar() {
        carpeta.deleteRecursively()
    }

    private fun venta(id: String, folio: String, cobrado: Long, forma: Int = 0) = VentaCobradaDto(
        id = id, folio = folio, caja = "Caja 1", cajero = "Ana", totalCentavos = cobrado - 20, cobradoCentavos = cobrado,
        cobros = listOf(CobroHechoDto(forma, cobrado)),
    )

    @Test
    fun `tres cobros suman bien, por forma de pago, y el mismo id no se cuenta dos veces`() {
        assertTrue(registro.anotar("cel-m", venta("v1", "A-000101", 10_000)))
        ahora += 60_000
        registro.anotar("cel-m", venta("v2", "A-000102", 5_000, forma = 1))
        ahora += 60_000
        registro.anotar("cel-m", venta("v3", "A-000103", 2_500))
        assertFalse("Se repitió el envío: el servicio dijo que ya estaba cobrada", registro.anotar("cel-m", venta("v3", "A-000103", 2_500).copy(yaCobrada = true)))
        val r = registro.resumen("cel-m")
        assertEquals("2026-11-28", r.dia)
        assertEquals(3, r.ventas)
        assertEquals(17_500L, r.totalCentavos)
        assertEquals(listOf(FormaCobrada(0, 12_500), FormaCobrada(1, 5_000)), r.porForma)
        assertEquals("Lo más nuevo arriba", "A-000103", r.cobros.first().folio)
    }

    @Test
    fun `cada sucursal ensena lo suyo`() {
        registro.anotar("cel-m", venta("v1", "A-000101", 10_000))
        registro.anotar("cel-s2", venta("w1", "B-000001", 3_000))
        assertEquals(10_000L, registro.resumen("cel-m").totalCentavos)
        assertEquals(3_000L, registro.resumen("cel-s2").totalCentavos)
    }

    @Test
    fun `el dia es el de la tienda, manana empieza en cero y lo viejo se borra`() {
        // 23:30 en la tienda ya es otro día en UTC: sigue contando para hoy.
        ahora = 1_795_930_200_000L
        registro.anotar("cel-m", venta("v1", "A-000101", 10_000))
        assertEquals("2026-11-28", registro.resumen("cel-m").dia)
        assertEquals(1, registro.resumen("cel-m").ventas)
        ahora += 60 * 60 * 1000L
        assertEquals("2026-11-29", registro.resumen("cel-m").dia)
        assertEquals(0, registro.resumen("cel-m").ventas)
        assertEquals(listOf("2026-11-29", "2026-11-28"), registro.dias("cel-m"))
        assertEquals(1, registro.resumen("cel-m", "2026-11-28").ventas)
        // Diez días después, al anotar otro, lo de entonces ya no se guarda.
        ahora += 10L * 24 * 60 * 60 * 1000
        registro.anotar("cel-m", venta("v9", "A-000200", 1_000))
        assertEquals(listOf("v9"), registro.leer("cel-m").map { it.id })
    }

    @Test
    fun `la vista dice el total, las ventas y que no es el corte`() {
        registro.anotar("cel-m", venta("v1", "A-000101", 10_000))
        registro.anotar("cel-m", venta("v2", "A-000102", 5_000, forma = 1))
        val r = registro.resumen("cel-m")
        compose.setContent { TemaEscaner { ContenidoCobros(listOf(r.dia), r, "Matriz", hoy = r.dia) {} } }
        compose.onNodeWithText("Hoy · Matriz").assertExists()
        compose.onNodeWithText("$150.00").assertExists()
        compose.onNodeWithText("2 ventas").assertExists()
        compose.onNodeWithText("Tarjeta").assertExists()
        compose.onNodeWithTag("cobros-nota").assertExists()
        assertEquals("Ayer", nombreDelDia("2026-11-27", "2026-11-28"))
    }
}
