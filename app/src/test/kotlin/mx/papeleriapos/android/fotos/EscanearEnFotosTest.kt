package mx.papeleriapos.android.fotos

import mx.papeleriapos.android.caja.JsonDelPos
import mx.papeleriapos.android.caja.PaqueteDto
import mx.papeleriapos.android.catalogo.CatalogoDelDia
import mx.papeleriapos.android.copia.Copia
import mx.papeleriapos.escaner.Fase
import mx.papeleriapos.escaner.nucleo.Simbologia
import mx.papeleriapos.pos.precio.Fecha
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Escanear dentro de Fotos (docs/propuesta-fotos-escanear.md, C2 y C3): qué ficha abre un código, con la regla de los
 * códigos de la venta, y que la ficha recién cerrada no se vuelva a abrir sola.
 */
class EscanearEnFotosTest {
    private val copia = Copia.dePaquete(
        JsonDelPos.decodeFromString(
            PaqueteDto.serializer(),
            listOf("src/test/resources/paquete-prueba.json", "app/src/test/resources/paquete-prueba.json").map(::File).first { it.isFile }.readText(),
        ),
        1L,
    )
    private val catalogo = CatalogoDelDia.de(null, copia, Fecha.de(2026, 12, 6)).catalogo

    private fun destino(codigo: String, lista: Copia = copia, simbologia: Simbologia = Simbologia.EAN_13) =
        destinoDeLectura(catalogo, lista, codigo, simbologia)

    @Test
    fun `un codigo de un producto abre la ficha de su variante, en minusculas`() {
        // En el paquete el cuaderno viene con su id en mayúsculas: la ficha lo busca sin importar eso.
        assertEquals(DestinoDeLectura.Ficha(CUADERNO_CODIGO, CUADERNO), destino(CUADERNO_CODIGO))
    }

    @Test
    fun `el codigo de un paquete abre la ficha de su producto`() {
        assertEquals(DestinoDeLectura.Ficha(CAJA_DE_LAPICES, LAPIZ), destino(CAJA_DE_LAPICES))
        assertEquals(DestinoDeLectura.Ficha(LAPIZ_SUELTO, LAPIZ), destino(LAPIZ_SUELTO))
    }

    @Test
    fun `un UPC leido con su cero adelante da con el producto, como en la venta`() {
        // En el catálogo está con sus 12 dígitos; el escáner lo da como GTIN-13.
        assertEquals(DestinoDeLectura.Ficha(PLUMON_UPC, PLUMON), destino(PLUMON_UPC))
    }

    @Test
    fun `un codigo de varios productos da todos, para elegir uno`() {
        assertEquals(DestinoDeLectura.Varios(DE_DOS, setOf(PLUMON, PLUMON_OTRO)), destino(DE_DOS))
    }

    @Test
    fun `lo que no esta en el catalogo no abre nada`() {
        assertEquals(DestinoDeLectura.NoEsta("7509990999998"), destino("7509990999998"))
    }

    @Test
    fun `lo que esta en el catalogo pero no en la lista de Fotos tampoco abre nada`() {
        val sinListon = copia.copy(productos = copia.productos.filterNot { it.varianteId.equals(LISTON, ignoreCase = true) })
        assertTrue(destino(LISTON_CODIGO) is DestinoDeLectura.Ficha)
        assertEquals(DestinoDeLectura.NoEsta(LISTON_CODIGO), destino(LISTON_CODIGO, sinListon))
    }

    @Test
    fun `de varios ensena solo esos, tengan foto o no, aunque este marcado solo los que no tienen foto`() {
        val conFoto = copia.conFoto(PLUMON, "aaaa")
        val lista = productosParaFotos(conFoto, texto = "cuaderno", soloSinFoto = true, ultimo = null, soloIds = setOf(PLUMON, PLUMON_OTRO))
        assertEquals(listOf(PLUMON, PLUMON_OTRO), lista.map { it.varianteId.lowercase() })
    }

    // ---- C3: la ficha recién cerrada ----

    @Test
    fun `la ficha recien cerrada no se reabre mientras su codigo sigue a la vista`() {
        val s = SinReabrir()
        assertTrue(s.deja(CUADERNO_CODIGO, 0))
        s.fichaCerrada(CUADERNO_CODIGO)
        // La cámara vuelve a empezar y el código sigue ahí: se ve casi de inmediato.
        s.fase(Fase.ABRIENDO, 100)
        s.fase(Fase.ESCANEANDO, 200)
        s.fase(Fase.VIENDO, 260)
        assertFalse(s.deja(CUADERNO_CODIGO, 300))
        s.fase(Fase.LEIDO, 300)
        s.fase(Fase.VIENDO, 800)
        assertFalse("Sigue a la vista", s.deja(CUADERNO_CODIGO, 2_000))
    }

    @Test
    fun `el primer tramo sin codigo al volver tolera dos segundos, porque la camara recien encendida tarda en encontrarlo`() {
        val s = SinReabrir()
        s.fichaCerrada(CUADERNO_CODIGO)
        // R3: un segundo «sin código» con el producto a la vista (la cámara enfoca), y lo encuentra: la ficha no se reabre.
        s.fase(Fase.ABRIENDO, 0)
        s.fase(Fase.ESCANEANDO, 100)
        s.fase(Fase.VIENDO, 1_100)
        assertFalse(s.deja(CUADERNO_CODIGO, 1_150))
    }

    @Test
    fun `al salir de la vista se puede volver a abrir, dos segundos el primer tramo, medio segundo despues`() {
        val s = SinReabrir()
        s.fichaCerrada(CUADERNO_CODIGO)
        s.fase(Fase.ESCANEANDO, 0)
        s.fase(Fase.VIENDO, 2_100)
        assertTrue(s.deja(CUADERNO_CODIGO, 2_200))
        // Otra ficha cerrada: su primer tramo de un segundo no basta, el siguiente de medio segundo sí.
        s.fichaCerrada(CUADERNO_CODIGO)
        s.fase(Fase.ESCANEANDO, 3_000)
        s.fase(Fase.VIENDO, 4_000)
        assertFalse(s.deja(CUADERNO_CODIGO, 4_050))
        s.fase(Fase.ESCANEANDO, 5_000)
        s.fase(Fase.VIENDO, 5_600)
        assertTrue(s.deja(CUADERNO_CODIGO, 5_650))
    }

    @Test
    fun `otro codigo deja de ignorar al de la ficha cerrada`() {
        val s = SinReabrir()
        s.fichaCerrada(CUADERNO_CODIGO)
        assertTrue(s.deja(LAPIZ_SUELTO, 100))
        assertTrue(s.deja(CUADERNO_CODIGO, 200))
    }

    @Test
    fun `sin ficha cerrada todo cuenta`() {
        val s = SinReabrir()
        s.fase(Fase.VIENDO, 0)
        assertTrue(s.deja(CUADERNO_CODIGO, 10))
        assertTrue(s.deja(CUADERNO_CODIGO, 20))
    }

    private companion object {
        const val CUADERNO = "0190c5a2-0000-7000-8000-000000000001"
        const val LAPIZ = "0190c5a2-0000-7000-8000-000000000002"
        const val LISTON = "0190c5a2-0000-7000-8000-000000000004"
        const val PLUMON = "0190c5a2-0000-7000-8000-000000000005"
        const val PLUMON_OTRO = "0190c5a2-0000-7000-8000-000000000006"
        const val CUADERNO_CODIGO = "7509990100019"
        const val LAPIZ_SUELTO = "7509990100026"
        const val CAJA_DE_LAPICES = "7509990100200"
        const val LISTON_CODIGO = "7509990100217"
        const val PLUMON_UPC = "0099999291452"
        const val DE_DOS = "7509990100040"
    }
}
