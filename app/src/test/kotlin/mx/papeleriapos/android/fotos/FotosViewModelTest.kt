package mx.papeleriapos.android.fotos

import android.Manifest
import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.MutableStateFlow
import mx.papeleriapos.android.EscanerViewModel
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
import org.junit.Assert.assertNull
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

    private fun fotosVm(): FotosViewModel = FotosViewModel(
        app,
        { _, c, pantalla -> pantallaPedida = pantalla; ControladorDeMuestra(EstadoEscaner(fase = Fase.ESCANEANDO), c) },
        leerProductos = { CatalogoDelDia.de(null, copia, Fecha.de(2026, 12, 6)).catalogo },
        copia = MutableStateFlow(copia),
        reloj = { reloj },
    )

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

    private fun FotosViewModel.leer(codigo: String) {
        (controlador as ControladorDeMuestra).emitirLectura(codigo)
        idle()
    }

    private fun FotosViewModel.fase(f: Fase, ms: Long) {
        reloj = ms
        (controlador as ControladorDeMuestra).cambiar { it.copy(fase = f) }
        idle()
    }

    @Test
    fun `su visor guarda la proporcion con el nombre de Fotos, no con el de la principal`() {
        fotosVm()
        assertEquals(ControladorCamara.PANTALLA_FOTOS, pantallaPedida)
    }

    @Test
    fun `lo leido abre la ficha, y la recien cerrada no se reabre hasta que su codigo sale de la vista`() {
        val vm = fotosVm()
        vm.leer(CUADERNO_CODIGO)
        hasta { vm.lectura.value != null }
        assertEquals(LecturaEnFotos(1, DestinoDeLectura.Ficha(CUADERNO_CODIGO, CUADERNO)), vm.lectura.value)
        vm.fichaCerrada(CUADERNO_CODIGO)
        // La cámara vuelve a empezar con el código a la vista: lo vuelve a leer y no cuenta.
        vm.fase(Fase.ABRIENDO, 1_000)
        vm.fase(Fase.VIENDO, 1_100)
        vm.leer(CUADERNO_CODIGO)
        assertEquals(1, vm.lectura.value!!.numero)
        // Sale de la vista (cuadros sin código más de medio segundo) y vuelve: ahora sí.
        vm.fase(Fase.ESCANEANDO, 2_000)
        vm.fase(Fase.VIENDO, 2_700)
        vm.leer(CUADERNO_CODIGO)
        hasta { vm.lectura.value!!.numero == 2 }
    }

    @Test
    fun `al salir de Fotos suelta la camara y olvida lo leido`() {
        val vm = fotosVm()
        vm.leer(CUADERNO_CODIGO)
        hasta { vm.lectura.value != null }
        vm.soltar()
        assertNull(vm.lectura.value)
        assertEquals(1, (vm.controlador as ControladorDeMuestra).cierres)
    }

    @Test
    fun `escanear en Fotos no toca el ticket ni el conteo`() {
        val vm = EscanerViewModel(app, { _, c -> ControladorDeMuestra(config = c) }, ListasCompartidas())
        val fotos = fotosVm()
        vm.cambiarModoApp(ModoApp.VENTA)
        compose.setContent { TemaEscaner { AppEscaner(inicial = Destino.PRINCIPAL, vm = vm, fotosVm = fotos) } }
        idle()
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
        fotos.leer(CUADERNO_CODIGO)
        fotos.leer(LAPIZ_CODIGO)
        hasta { fotos.lectura.value?.numero == 2 }
        assertTrue(fotos.lectura.value!!.destino is DestinoDeLectura.Ficha)
        assertEquals("El ticket no cambia", ticket, vm.venta.value)
        assertEquals("El conteo no cambia", conteo, vm.conteo.value)
    }

    private companion object {
        const val CUADERNO = "0190c5a2-0000-7000-8000-000000000001"
        const val CUADERNO_CODIGO = "7509990100019"
        const val LAPIZ_CODIGO = "7509990100026"
    }
}
