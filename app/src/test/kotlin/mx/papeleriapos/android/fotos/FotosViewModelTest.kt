package mx.papeleriapos.android.fotos

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.MutableStateFlow
import mx.papeleriapos.android.EscanerViewModel
import mx.papeleriapos.android.ajustes.PreferenciasEscaner
import mx.papeleriapos.android.caja.JsonDelPos
import mx.papeleriapos.android.caja.PaqueteDto
import mx.papeleriapos.android.catalogo.CatalogoDelDia
import mx.papeleriapos.android.copia.Copia
import mx.papeleriapos.android.lista.ListasCompartidas
import mx.papeleriapos.android.principal.ModoApp
import mx.papeleriapos.android.tema.TemaEscaner
import mx.papeleriapos.android.ui.AppEscaner
import mx.papeleriapos.android.ui.Destino
import mx.papeleriapos.escaner.EstadoEscaner
import mx.papeleriapos.escaner.Fase
import mx.papeleriapos.escaner.camara.ControladorCamara
import mx.papeleriapos.escaner.ui.ControladorDeMuestra
import mx.papeleriapos.pos.precio.Fecha
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * El escáner propio de Fotos (docs/propuesta-fotos-escanear.md, C1 y C3): su pantalla guarda su proporción aparte, lo
 * leído llega solo a Fotos, nunca al ticket ni al conteo, y la ficha recién cerrada no se reabre sola.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, qualifiers = "w448dp-h949dp-xxhdpi")
class FotosViewModelTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val app = ApplicationProvider.getApplicationContext<Application>().also {
        shadowOf(it).grantPermissions(Manifest.permission.CAMERA)
    }

    private val copia = Copia.dePaquete(
        JsonDelPos.decodeFromString(
            PaqueteDto.serializer(),
            listOf("src/test/resources/paquete-prueba.json", "app/src/test/resources/paquete-prueba.json").map(::File).first { it.isFile }.readText(),
        ),
        1L,
    )

    private var reloj = 0L
    private var pantallaPedida: String? = null
    private val creados = ArrayList<ControladorDeMuestra>()
    private var catalogo = CatalogoDelDia.de(null, copia, Fecha.de(2026, 12, 6)).catalogo

    private fun fotosVm(): FotosViewModel = FotosViewModel(
        app,
        { _, c, pantalla ->
            pantallaPedida = pantalla
            ControladorDeMuestra(EstadoEscaner(fase = Fase.ESCANEANDO), c).also { creados.add(it) }
        },
        leerProductos = { catalogo },
        copia = MutableStateFlow(copia),
        reloj = { reloj },
    )

    /** Lo que hace la pantalla con cada lectura: la toma y la consume. */
    private fun FotosViewModel.tomar(): LecturaEnFotos = lectura.value!!.also { atendida(it) }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    /** Espera a [condicion], dejando correr el hilo principal (los productos se arman en otro). */
    private fun hasta(condicion: () -> Boolean) {
        val limite = System.currentTimeMillis() + 5_000
        while (!condicion()) {
            check(System.currentTimeMillis() < limite) { "No pasó a tiempo" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        idle()
    }

    private fun leer(codigo: String) {
        creados.last().emitirLectura(codigo)
        idle()
    }

    private fun fase(f: Fase, ms: Long) {
        reloj = ms
        creados.last().cambiar { it.copy(fase = f) }
        idle()
    }

    @Test
    fun `su escaner no existe hasta encenderlo, guarda su proporcion como Fotos y al soltarlo se cierra y se olvida`() {
        val vm = fotosVm()
        assertTrue("Crear el ViewModel no crea el escáner (R1)", creados.isEmpty())
        val c = vm.encender()
        assertEquals(ControladorCamara.PANTALLA_FOTOS, pantallaPedida)
        assertSame("Encenderlo otra vez da el mismo", c, vm.encender())
        vm.soltar()
        assertEquals(1, creados.single().cierres)
        // Otra vez en Fotos: uno nuevo, con los ajustes de ese momento.
        vm.encender()
        assertEquals(2, creados.size)
    }

    @Test
    fun `lee los ajustes al encenderse, no una vez por proceso`() {
        val prefs = PreferenciasEscaner(app.getSharedPreferences(PreferenciasEscaner.ARCHIVO, Context.MODE_PRIVATE))
        val vm = fotosVm()
        prefs.guardar(prefs.leer().copy(sonido = false))
        vm.encender()
        assertFalse(creados.last().config.value.sonido)
        vm.soltar()
        prefs.guardar(prefs.leer().copy(sonido = true))
        vm.encender()
        assertTrue(creados.last().config.value.sonido)
    }

    @Test
    fun `lo leido abre la ficha, y la recien cerrada no se reabre hasta que su codigo sale de la vista`() {
        val vm = fotosVm()
        vm.encender()
        leer(CUADERNO_CODIGO)
        hasta { vm.lectura.value != null }
        assertEquals(LecturaEnFotos(1, DestinoDeLectura.Ficha(CUADERNO_CODIGO, CUADERNO)), vm.tomar())
        vm.fichaCerrada(CUADERNO_CODIGO)
        // La cámara vuelve a empezar con el código a la vista; tarda un segundo en encontrarlo (R3) y lo lee: no cuenta.
        fase(Fase.ABRIENDO, 1_000)
        fase(Fase.ESCANEANDO, 1_100)
        fase(Fase.VIENDO, 2_100)
        leer(CUADERNO_CODIGO)
        assertNull(vm.lectura.value)
        // Sale de la vista (sin código más de medio segundo, ya pasado el primer tramo) y vuelve: ahora sí.
        fase(Fase.ESCANEANDO, 3_000)
        fase(Fase.VIENDO, 3_700)
        leer(CUADERNO_CODIGO)
        hasta { vm.lectura.value?.numero == 2 }
    }

    @Test
    fun `al volver a abrir Fotos, el producto de la ficha cerrada en la visita anterior se abre otra vez`() {
        val vm = fotosVm()
        vm.encender()
        leer(CUADERNO_CODIGO)
        hasta { vm.lectura.value != null }
        vm.tomar()
        vm.fichaCerrada(CUADERNO_CODIGO)
        vm.soltar()
        // Otra visita a Fotos con el mismo producto a la vista: es querer su ficha.
        vm.encender()
        leer(CUADERNO_CODIGO)
        hasta { vm.lectura.value != null }
        assertEquals(DestinoDeLectura.Ficha(CUADERNO_CODIGO, CUADERNO), vm.tomar().destino)
    }

    @Test
    fun `cada lectura usa los productos de ahora, no los primeros`() {
        val vm = fotosVm()
        vm.encender()
        // R2: con una copia sin el cuaderno, el código no está.
        catalogo = CatalogoDelDia.de(null, copia.copy(productos = copia.productos.filterNot { it.varianteId.equals(CUADERNO, ignoreCase = true) }), Fecha.de(2026, 12, 6)).catalogo
        leer(CUADERNO_CODIGO)
        hasta { vm.lectura.value != null }
        assertEquals(DestinoDeLectura.NoEsta(CUADERNO_CODIGO), vm.tomar().destino)
        // Llega otra copia que sí lo trae: la siguiente lectura ya lo encuentra.
        catalogo = CatalogoDelDia.de(null, copia, Fecha.de(2026, 12, 6)).catalogo
        leer(LAPIZ_CODIGO)
        leer(CUADERNO_CODIGO)
        hasta { vm.lectura.value?.numero == 3 }
        assertEquals(DestinoDeLectura.Ficha(CUADERNO_CODIGO, CUADERNO), vm.tomar().destino)
    }

    @Test
    fun `al salir de Fotos suelta la camara y olvida lo leido`() {
        val vm = fotosVm()
        vm.encender()
        leer(CUADERNO_CODIGO)
        hasta { vm.lectura.value != null }
        vm.soltar()
        assertNull(vm.lectura.value)
        assertEquals(1, creados.single().cierres)
    }

    @Test
    fun `escanear en Fotos no toca el ticket ni el conteo`() {
        val vm = EscanerViewModel(app, { _, c -> ControladorDeMuestra(config = c) }, ListasCompartidas())
        val fotos = fotosVm()
        vm.cambiarModoApp(ModoApp.VENTA)
        compose.setContent { TemaEscaner { AppEscaner(inicial = Destino.PRINCIPAL, vm = vm, fotosVm = fotos) } }
        idle()
        assertTrue("La principal no crea el escáner de Fotos (R1)", creados.isEmpty())
        val venta = vm.controlador as ControladorDeMuestra
        venta.emitirLectura(CUADERNO_CODIGO)
        hasta { vm.venta.value.total == 1 }
        vm.cambiarModoApp(ModoApp.CONTEO)
        idle()
        venta.emitirLectura(LAPIZ_CODIGO)
        hasta { vm.conteo.value.total == 1 }
        vm.cambiarModoApp(ModoApp.VENTA)
        idle()
        val ticket = vm.venta.value
        val conteo = vm.conteo.value
        // A Fotos por el menú, como en la tienda.
        compose.onNodeWithTag("boton-menu").performClick()
        idle()
        compose.onNodeWithTag("menu-fotos").performClick()
        idle()
        assertEquals("Al abrir Fotos se crea su escáner", 1, creados.size)
        // Sin alta, la pantalla no tiene copia (y no abre fichas): lo leído se ve en el ViewModel, que sí tiene la suya.
        leer(CUADERNO_CODIGO)
        leer(LAPIZ_CODIGO)
        hasta { fotos.lectura.value?.numero == 2 }
        assertTrue(fotos.lectura.value!!.destino is DestinoDeLectura.Ficha)
        assertEquals("El ticket no cambia", ticket, vm.venta.value)
        assertEquals("El conteo no cambia", conteo, vm.conteo.value)
        // Al salir de Fotos se suelta.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        idle()
        assertEquals(1, creados.single().cierres)
    }

    private companion object {
        const val CUADERNO = "0190c5a2-0000-7000-8000-000000000001"
        const val CUADERNO_CODIGO = "7509990100019"
        const val LAPIZ_CODIGO = "7509990100026"
    }
}
