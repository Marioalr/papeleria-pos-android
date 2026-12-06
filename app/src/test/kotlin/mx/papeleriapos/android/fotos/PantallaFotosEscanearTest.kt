package mx.papeleriapos.android.fotos

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.MutableStateFlow
import mx.papeleriapos.android.caja.CanalDeFotos
import mx.papeleriapos.android.caja.FotoDto
import mx.papeleriapos.android.caja.FotoGuardadaDto
import mx.papeleriapos.android.caja.JsonDelPos
import mx.papeleriapos.android.caja.PaqueteDto
import mx.papeleriapos.android.copia.Copia
import mx.papeleriapos.android.tema.TemaEscaner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Escanear dentro de Fotos, dibujado (docs/propuesta-fotos-escanear.md): el visor arriba y la lista abajo, el código que
 * abre su ficha, el de varios productos, el que no está, el teclado (C4) y la letra grande.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, qualifiers = "w448dp-h949dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PantallaFotosEscanearTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val carpeta = TemporaryFolder()

    private val canal = object : CanalDeFotos {
        override suspend fun ponerFoto(varianteId: String, jpeg: ByteArray) = FotoGuardadaDto(varianteId, "nueva")
        override suspend fun quitarFoto(varianteId: String) {}
        override suspend fun bajarFoto(varianteId: String): ByteArray? = null
    }

    private val lectura = MutableStateFlow<LecturaEnFotos?>(null)
    private val cerradas = ArrayList<String>()
    private var numero = 0

    private fun abrir(escalaDeLetra: Float = 1f) {
        val paquete = JsonDelPos.decodeFromString(
            PaqueteDto.serializer(),
            listOf("src/test/resources/paquete-prueba.json", "app/src/test/resources/paquete-prueba.json").map(::File).first { it.isFile }.readText(),
        )
        // El cuaderno y un plumón ya tienen foto.
        val copia = Copia.dePaquete(paquete.copy(fotos = listOf(FotoDto(CUADERNO, "aaaa"), FotoDto(PLUMON, "bbbb"))), 1L)
        val fotos = Fotos(canal, AlmacenFotos(carpeta.newFolder()))
        val escaneo = EscaneoEnFotos(lectura, { l -> lectura.compareAndSet(l, null) }, { cerradas.add(it) }) { m -> Box(m.background(Color.Black)) }
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, escalaDeLetra)) {
                TemaEscaner(oscuro = false) { PantallaFotos(copia, null, fotos, escaneo = escaneo) }
            }
        }
        compose.waitForIdle()
    }

    private fun leer(destino: DestinoDeLectura) {
        lectura.value = LecturaEnFotos(++numero, destino)
        compose.waitForIdle()
    }

    private fun existe(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `el visor va arriba, en unos dos quintos del alto, y la lista abajo`() {
        abrir()
        val visor = compose.onNodeWithTag("fotos-visor").getUnclippedBoundsInRoot()
        val cuantas = compose.onNodeWithTag("fotos-cuantas").getUnclippedBoundsInRoot()
        assertEquals(0.dp, visor.top)
        assertTrue("El visor mide ${visor.height}", visor.height in 370.dp..390.dp)
        assertTrue("La lista va debajo del visor", cuantas.top >= visor.bottom)
        compose.onNodeWithTag("fotos-lista").assertIsDisplayed()
    }

    @Test
    fun `un codigo abre su ficha aunque ya tenga foto, y al cerrarla se avisa cual fue`() {
        abrir()
        leer(DestinoDeLectura.Ficha(CUADERNO_CODIGO, CUADERNO.lowercase()))
        compose.onNodeWithTag("ficha-foto").assertIsDisplayed()
        compose.onNodeWithTag("foto-tomar").assertTextEquals("Tomar otra foto")
        assertFalse("Con la ficha abierta el visor se va (y la cámara se apaga)", existe("fotos-visor"))
        compose.onNodeWithTag("ficha-regresar").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf(CUADERNO_CODIGO), cerradas)
        assertTrue("De regreso, el visor vuelve a escanear", existe("fotos-visor"))
        // La misma lectura no se atiende dos veces.
        compose.onNodeWithTag("fotos-lista").assertIsDisplayed()
    }

    @Test
    fun `la lectura se consume al atenderla, y una con un numero ya visto tambien abre su ficha`() {
        abrir()
        leer(DestinoDeLectura.Ficha(CUADERNO_CODIGO, CUADERNO.lowercase()))
        assertEquals("La pantalla la consumió", null, lectura.value)
        compose.onNodeWithTag("ficha-regresar").performScrollTo().performClick()
        compose.waitForIdle()
        // R4: Android mató la app mientras la cámara del sistema tomaba la foto; el contador del ViewModel vuelve a empezar
        // y la siguiente lectura trae otra vez el número 1. Tiene que abrir su ficha igual.
        lectura.value = LecturaEnFotos(1, DestinoDeLectura.Ficha(LAPIZ_CODIGO, LAPIZ))
        compose.waitForIdle()
        compose.onNodeWithTag("ficha-foto").assertIsDisplayed()
        compose.onNodeWithTag("ficha-estado").assertTextEquals("Sin foto")
    }

    @Test
    fun `una ficha abierta desde la lista no avisa nada al cerrarla`() {
        abrir()
        compose.onNodeWithTag("foto-de-$LAPIZ").performClick()
        compose.onNodeWithTag("ficha-regresar").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(cerradas.isEmpty())
    }

    @Test
    fun `un codigo de varios productos ensena solo esos, aun con foto y con la casilla marcada`() {
        abrir()
        leer(DestinoDeLectura.Varios(DE_DOS, setOf(PLUMON, PLUMON_OTRO)))
        compose.onNodeWithTag("fotos-varios").assertIsDisplayed()
        assertEquals(2, compose.onAllNodes(hasTestTag("fotos-lista")).fetchSemanticsNodes().single().children.size)
        assertTrue("El que ya tiene foto también sale", existe("foto-de-$PLUMON"))
        assertTrue(existe("foto-de-$PLUMON_OTRO"))
        compose.onNodeWithTag("fotos-varios-quitar").performClick()
        compose.waitForIdle()
        assertFalse(existe("fotos-varios"))
        assertFalse("Sin el filtro vuelve la lista de siempre: sin los que tienen foto", existe("foto-de-$PLUMON"))
    }

    @Test
    fun `lo que no esta lo dice y no abre nada`() {
        abrir()
        leer(DestinoDeLectura.NoEsta("7509990999998"))
        compose.onNodeWithTag("fotos-aviso").assertTextEquals("7509990999998 no está en la copia del catálogo.")
        assertFalse(existe("ficha-foto"))
    }

    @Test
    fun `con el buscador enfocado el visor se esconde`() {
        abrir()
        assertTrue(existe("fotos-visor"))
        compose.onNodeWithTag("fotos-buscar").performClick()
        compose.waitForIdle()
        assertFalse(existe("fotos-visor"))
        compose.onNodeWithTag("fotos-lista").assertIsDisplayed()
    }

    @Test
    fun `con la letra mas grande el visor cede y la lista conserva su lugar`() {
        abrir(escalaDeLetra = 2f)
        val visor = compose.onNodeWithTag("fotos-visor").getUnclippedBoundsInRoot()
        val lista = compose.onNodeWithTag("fotos-lista").getUnclippedBoundsInRoot()
        assertTrue("El visor cede: ${visor.height}", visor.height < 380.dp && visor.height >= 120.dp)
        assertTrue("A la lista le queda lugar para productos: ${lista.height}", lista.height >= 150.dp)
    }

    private companion object {
        const val CUADERNO = "0190C5A2-0000-7000-8000-000000000001"
        const val LAPIZ = "0190c5a2-0000-7000-8000-000000000002"
        const val PLUMON = "0190c5a2-0000-7000-8000-000000000005"
        const val PLUMON_OTRO = "0190c5a2-0000-7000-8000-000000000006"
        const val CUADERNO_CODIGO = "7509990100019"
        const val LAPIZ_CODIGO = "7509990100026"
        const val DE_DOS = "7509990100040"
    }
}
