package mx.papeleriapos.android.principal

import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import mx.papeleriapos.android.caja.ImpresionPosibleDto
import mx.papeleriapos.android.caja.ImpresionDto
import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import mx.papeleriapos.android.caja.CajaParaMandarDto
import mx.papeleriapos.android.caja.CobroHechoDto
import mx.papeleriapos.android.caja.CotizacionDto
import mx.papeleriapos.android.caja.VentaCobradaDto
import mx.papeleriapos.android.tema.TemaEscaner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** La hoja de cobro y «Cobrado», dibujadas: el total, lo que entregó el cliente, el cambio y los toques de rebote. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, qualifiers = "w448dp-h949dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HojaCobrarTest {
    @get:Rule
    val compose = createComposeRule()

    private val caja1 = CajaParaMandarDto("c1", "Caja 1", "A", recibe = true, turnoAbierto = true)
    private val caja2 = CajaParaMandarDto("c2", "Caja 2", "B", turnoAbierto = true)

    /** $159.50, también en efectivo (exacto desde el 2026-12-05). */
    private val listo = EstadoCobro(
        totalLocal = 15_950, articulos = 8,
        cotizacion = CotizacionDto(totalCentavos = 15_950, efectivoCentavos = 15_950),
        cajas = listOf(caja1), elegida = "c1",
    )

    private var estado by mutableStateOf(listo)
    private var cobros = 0
    private var mandar = 0

    private fun abrir(inicial: EstadoCobro = listo) {
        estado = inicial
        val acciones = AccionesCobro(
            forma = { estado = estado.copy(forma = it) },
            recibir = { estado = estado.copy(recibidoCentavos = it) },
            referencia = { estado = estado.copy(referencia = it) },
            caja = { estado = estado.copy(elegida = it) },
            imprimir = { estado = estado.copy(imprimir = it) },
            cobrar = { cobros++ },
            mandar = { mandar++ },
        )
        compose.setContent { TemaEscaner(oscuro = false) { HojaCobrar(estado, acciones) {} } }
        compose.waitForIdle()
    }

    private fun pasarElRebote() {
        compose.mainClock.advanceTimeBy(MS_REBOTE_COBRAR + 50)
        compose.waitForIdle()
    }

    @Test
    fun `efectivo y exacto ya vienen elegidos y el total va exacto, sin redondeo`() {
        abrir()
        compose.onNodeWithTag("cobro-total").assertTextEquals("\$159.50")
        compose.onNodeWithTag("cobro-detalle").assertDoesNotExist()
        compose.onNodeWithTag("cobro-cambio", useUnmergedTree = true).assertTextEquals("\$0.00")
        compose.onNodeWithTag("cobro-caja").assertTextEquals("Entra al turno de la Caja 1: el efectivo va a su cajón.")
        pasarElRebote()
        compose.onNodeWithTag("cobrar-ahora").assertIsEnabled().assertTextEquals("Cobrar \$159.50")
        compose.onNodeWithTag("cobrar-ahora").performClick()
        assertEquals(1, cobros)
    }

    @Test
    fun `con un POS de antes que cobra al peso se cobra lo que dice y se ensena el exacto`() {
        abrir(listo.copy(cotizacion = CotizacionDto(totalCentavos = 15_950, efectivoCentavos = 16_000, redondeoCentavos = 50)))
        compose.onNodeWithTag("cobro-total").assertTextEquals("\$160.00")
        compose.onNodeWithTag("cobro-detalle")
            .assertTextEquals("La caja principal todavía lo cobra al peso (hay que actualizarla): el exacto es \$159.50")
        pasarElRebote()
        compose.onNodeWithTag("cobrar-ahora").assertIsEnabled().assertTextEquals("Cobrar \$160.00")
    }

    @Test
    fun `cobrar no acepta el toque de rebote al abrirse`() {
        compose.mainClock.autoAdvance = false
        abrir()
        compose.onNodeWithTag("cobrar-ahora").assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(MS_REBOTE_COBRAR + 50)
        compose.onNodeWithTag("cobrar-ahora").assertIsEnabled()
    }

    @Test
    fun `con el billete que entrego sale el cambio, y con otro monto se teclea`() {
        abrir()
        // Los tres billetes que siguen a $159.50.
        for (b in listOf("200", "500", "1000")) compose.onNodeWithTag("recibido-$b").assertIsDisplayed()
        compose.onNodeWithTag("recibido-500").performClick()
        compose.onNodeWithTag("cobro-cambio", useUnmergedTree = true).assertTextEquals("\$340.50")
        // Otro monto: el teclado, en la misma hoja.
        compose.onNodeWithTag("recibido-otro").performClick()
        for (t in listOf("tecla-1", "tecla-7", "tecla-0")) compose.onNodeWithTag(t).performClick()
        pasarElRebote()
        compose.onNodeWithTag("cobrar-ahora").assertIsNotEnabled()
        compose.onNodeWithTag("recibido-listo").performClick()
        assertEquals(17_000L, estado.recibidoCentavos)
        compose.onNodeWithTag("cobro-cambio", useUnmergedTree = true).assertTextEquals("\$10.50")
        compose.onNodeWithTag("recibido-otro").assertTextEquals("\$170.00")
        // De menos: dice cuánto falta y no deja cobrar.
        compose.onNodeWithTag("recibido-otro").performClick()
        for (t in listOf("tecla-1", "tecla-0", "tecla-0")) compose.onNodeWithTag(t).performClick()
        compose.onNodeWithTag("recibido-listo").performClick()
        compose.onNodeWithTag("cobro-cambio", useUnmergedTree = true).assertTextEquals("\$59.50")
        compose.onNodeWithTag("cobrar-ahora").assertIsNotEnabled()
        // Y de vuelta a exacto.
        compose.onNodeWithTag("recibido-exacto").performClick()
        assertNull(estado.recibidoCentavos)
        compose.onNodeWithTag("cobrar-ahora").assertIsEnabled()
    }

    @Test
    fun `tarjeta y transferencia cobran el exacto`() {
        abrir()
        compose.onNodeWithTag("forma-TARJETA").performClick()
        compose.onNodeWithTag("cobro-total").assertTextEquals("\$159.50")
        compose.onNodeWithTag("cobro-referencia").assertIsDisplayed()
        compose.onNodeWithTag("cobro-caja").assertTextEquals("Entra al turno de la Caja 1.")
        pasarElRebote()
        compose.onNodeWithTag("cobrar-ahora").assertTextEquals("Cobrar \$159.50")
        compose.onNodeWithTag("forma-TRANSFERENCIA").performClick()
        compose.onNodeWithTag("cobro-total").assertTextEquals("\$159.50")
    }

    @Test
    fun `mientras contesta la caja principal lo dice y no deja cobrar, y los errores se ensenan`() {
        abrir(EstadoCobro(totalLocal = 15_950, articulos = 8))
        compose.onNodeWithTag("cobro-detalle").assertTextEquals("Confirmando el total con la caja principal…")
        pasarElRebote()
        compose.onNodeWithTag("cobrar-ahora").assertIsNotEnabled()
        estado = estado.copy(error = SIN_TURNO_PARA_COBRAR, cotizacion = listo.cotizacion, cajas = emptyList())
        compose.waitForIdle()
        compose.onNodeWithTag("cobro-error").assertTextEquals(SIN_TURNO_PARA_COBRAR)
        compose.onNodeWithTag("cobro-reintentar").assertIsDisplayed()
        compose.onNodeWithTag("cobrar-ahora").assertIsNotEnabled()
        compose.onNodeWithTag("cobro-mandar").performClick()
        assertEquals(1, mandar)
    }

    @Test
    fun `con dos cajas con turno se elige en cual entra`() {
        abrir(listo.copy(cajas = listOf(caja1, caja2), elegida = null))
        pasarElRebote()
        compose.onNodeWithTag("cobrar-ahora").assertIsNotEnabled()
        compose.onNodeWithTag("caja-cobro-B").performScrollTo().performClick()
        assertEquals("c2", estado.elegida)
        compose.onNodeWithTag("cobro-caja").assertTextEquals("Entra al turno de la Caja 2: el efectivo va a su cajón.")
        compose.onNodeWithTag("cobrar-ahora").assertIsEnabled()
    }

    @Test
    fun `cobrado ensena el cambio en grande, el folio y donde dejar el efectivo`() {
        val venta = VentaCobradaDto(
            id = "t1", folio = "A-000124", caja = "Caja 1", articulos = 8.0, totalCentavos = 15_950,
            cobradoCentavos = 15_950, recibidoCentavos = 50_000, cambioCentavos = 34_050,
            cobros = listOf(CobroHechoDto(0, 15_950, 50_000, 34_050)),
        )
        var cerrada = 0
        compose.mainClock.autoAdvance = false
        compose.setContent { TemaEscaner(oscuro = false) { HojaCobrado(venta) { cerrada++ } } }
        compose.onNodeWithTag("cobrado-cambio").assertTextEquals("\$340.50")
        compose.onNodeWithTag("cobrado-detalle").assertTextEquals("\$159.50 · 8 art. · efectivo")
        compose.onNodeWithTag("cobrado-folio").assertTextEquals("Folio A-000124 · Caja 1")
        // «Siguiente cliente» sale donde estaba «Cobrar»: no acepta el toque de rebote.
        compose.onNodeWithTag("siguiente-cliente").assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(MS_REBOTE_COBRADO + 50)
        compose.onNodeWithTag("siguiente-cliente").assertIsEnabled().performClick()
        assertEquals(1, cerrada)
    }

    @Test
    fun `imprimir ticket sale marcada y se quita con un toque`() {
        abrir()
        compose.onNodeWithTag("cobro-imprimir").assertIsDisplayed()
        assertEquals(true, estado.imprimir)
        compose.onNodeWithTag("cobro-imprimir").performClick()
        assertEquals(false, estado.imprimir)
        compose.onNodeWithTag("cobro-imprimir").performClick()
        assertEquals(true, estado.imprimir)
    }

    @Test
    fun `lo que se sabe de un cobro de antes se dice sin detener el cobro`() {
        abrir(listo.copy(nota = Cobrador.EN_DUDA))
        compose.onNodeWithTag("cobro-nota").assertTextEquals(Cobrador.EN_DUDA)
        pasarElRebote()
        compose.onNodeWithTag("cobrar-ahora").assertIsEnabled().performClick()
        assertEquals(1, cobros)
    }

    @Test
    fun `cobrado dice lo que quedo en el ticket sin cobrar`() {
        val venta = VentaCobradaDto(id = "v", folio = "7", caja = "Caja 1", totalCentavos = 4600, cobradoCentavos = 4600)
        val quedan = mutableStateOf(1)
        val exacto = mutableStateOf(true)
        compose.setContent { TemaEscaner(oscuro = false) { HojaCobrado(venta, quedan = quedan.value, exacto = exacto.value) {} } }
        compose.onNodeWithTag("cobrado-quedan").assertTextEquals("En el ticket queda 1 artículo que no entró en este cobro.")
        quedan.value = 3
        compose.onNodeWithTag("cobrado-quedan").assertTextEquals("En el ticket quedan 3 artículos que no entraron en este cobro.")
        exacto.value = false
        compose.onNodeWithTag("cobrado-quedan").assertTextEquals("Revisa el ticket con el cliente: no se sabe qué parte ya entró en esta venta.")
        quedan.value = 0
        compose.onNodeWithTag("cobrado-quedan").assertDoesNotExist()
    }

    @Test
    fun `cobrado dice cuando el ticket no quedo guardado en el celular`() {
        val venta = VentaCobradaDto(id = "v", folio = "7", caja = "Caja 1", totalCentavos = 4600, cobradoCentavos = 4600)
        val sinGuardar = mutableStateOf(false)
        compose.setContent { TemaEscaner(oscuro = false) { HojaCobrado(venta, sinGuardar = sinGuardar.value) {} } }
        compose.onNodeWithTag("cobrado-sin-guardar").assertDoesNotExist()
        sinGuardar.value = true
        compose.onNodeWithTag("cobrado-sin-guardar").assertTextEquals(Cobrador.TICKET_SIN_GUARDAR)
        compose.onNodeWithTag("cobrado-titulo").assertTextEquals("Cobrado")
    }

    @Test
    fun `una venta que cancelaron en la caja dice lo que paso, sin cambio ni ticket que pedir`() {
        val venta = VentaCobradaDto(
            id = "v", folio = "7", caja = "Caja 1", articulos = 1.0, totalCentavos = 4600, cobradoCentavos = 5000, cambioCentavos = 400,
            cobros = listOf(CobroHechoDto(0, 4600, 5000, 400)), yaCobrada = true, cancelada = true,
            impresion = ImpresionDto("no-pedida", null, "Su ticket no ha salido: pídelo aquí si lo quieren."),
        )
        compose.setContent { TemaEscaner(oscuro = false) { HojaCobrado(venta) {} } }
        compose.onNodeWithTag("cobrado-titulo").assertTextEquals("Se canceló en la caja")
        compose.onNodeWithTag("cobrado-cancelada").assertTextEquals(
            "Se cobró con el folio 7 y la cancelaron en la Caja 1: no se vuelve a cobrar. "
                + "Si el cliente todavía no paga, revísalo con la caja antes de cobrarlo de nuevo.",
        )
        compose.onNodeWithTag("cobrado-folio").assertTextEquals("Folio 7 · Caja 1")
        compose.onNodeWithTag("cobrado-cambio").assertDoesNotExist()
        compose.onNodeWithTag("cobrado-detalle").assertDoesNotExist()
        compose.onNodeWithTag("cobrado-ticket").assertDoesNotExist()
        compose.onNodeWithTag("imprimir-ticket").assertDoesNotExist()
        compose.onNodeWithTag("siguiente-cliente").assertExists()
    }

    @Test
    fun `cobrado dice si se pidio el ticket`() {
        val venta = VentaCobradaDto(folio = "A-000124", caja = "Caja 1", articulos = 1.0, cobradoCentavos = 2300, cobros = listOf(CobroHechoDto(1, 2300)))
        var pidio by mutableStateOf(true)
        compose.setContent { TemaEscaner(oscuro = false) { HojaCobrado(venta, pidioImprimir = pidio) {} } }
        compose.onNodeWithTag("cobrado-ticket").assertTextEquals("Se pidió imprimir el ticket. Si no sale, imprímelo en la Caja 1, desde sus ventas del día.")
        pidio = false
        compose.onNodeWithTag("cobrado-ticket").assertTextEquals("Sin ticket. Si lo piden, se imprime en la Caja 1, desde sus ventas del día.")
    }

    @Test
    fun `la casilla dice donde sale el ticket, o sale apagada con su razon`() {
        abrir(listo.copy(cajas = listOf(caja1.copy(impresion = ImpresionPosibleDto(puede = true, por = "red", mensaje = "Sale en la impresora de la Caja 1.")))))
        compose.onNodeWithTag("cobro-imprimir-donde", useUnmergedTree = true).assertTextEquals("Sale en la impresora de la Caja 1.")
        compose.onNodeWithTag("cobro-imprimir").assertIsEnabled()
        estado = estado.copy(cajas = listOf(caja1.copy(impresion = ImpresionPosibleDto(puede = false, codigo = "ventana-cerrada", mensaje = "La Caja 1 no tiene su ventana abierta (o está apagada): ábrela para que imprima."))))
        compose.waitForIdle()
        compose.onNodeWithTag("cobro-imprimir").assertIsNotEnabled()
        compose.onNodeWithTag("cobro-imprimir-donde", useUnmergedTree = true).assertTextEquals("La Caja 1 no tiene su ventana abierta (o está apagada): ábrela para que imprima.")
        assertFalse(estado.pideTicket)
    }

    @Test
    fun `cobrado dice lo que paso con el ticket y deja pedirlo mientras no haya salido`() {
        val venta = VentaCobradaDto(id = "t1", folio = "000123", caja = "Caja 1", articulos = 1.0, cobradoCentavos = 2300, cobros = listOf(CobroHechoDto(1, 2300)))
        var impresion by mutableStateOf(ImpresionDto("no-impreso", "sin-papel", "Se acabó el papel de la impresora de la Caja 1: pon papel y pídelo otra vez."))
        var pedidas = 0
        compose.setContent { TemaEscaner(oscuro = false) { HojaCobrado(venta, pidioImprimir = true, impresion = impresion, alImprimir = { pedidas++ }) {} } }
        compose.mainClock.advanceTimeBy(MS_REBOTE_COBRADO + 50)
        compose.onNodeWithTag("cobrado-ticket").assertTextEquals("Se acabó el papel de la impresora de la Caja 1: pon papel y pídelo otra vez.")
        compose.onNodeWithTag("imprimir-ticket").assertTextEquals("Imprimir otra vez").performClick()
        assertEquals(1, pedidas)
        // Ya salió: lo dice y ya no ofrece otro (sería una reimpresión, que se hace en la caja).
        impresion = ImpresionDto("impreso", mensaje = "Salió en la impresora de la Caja 1.", salio = true)
        compose.onNodeWithTag("cobrado-ticket").assertTextEquals("Salió en la impresora de la Caja 1.")
        assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasTestTag("imprimir-ticket")).fetchSemanticsNodes().isEmpty())
        // No se pidió: se puede pedir ahora.
        impresion = ImpresionDto("no-pedida", mensaje = "No se pidió imprimir el ticket.")
        compose.onNodeWithTag("imprimir-ticket").assertTextEquals("Imprimir el ticket")
    }

    @Test
    fun `en el piloto solo efectivo se ocultan tarjeta y transferencia antes de tocar cobrar`() {
        abrir(listo.copy(soloEfectivo = true))
        compose.onNodeWithTag("cobro-solo-efectivo").assertIsDisplayed()
        compose.onNodeWithTag("forma-TARJETA").assertDoesNotExist()
        compose.onNodeWithTag("forma-TRANSFERENCIA").assertDoesNotExist()
        compose.onNodeWithTag("forma-EFECTIVO").assertDoesNotExist()
        pasarElRebote()
        compose.onNodeWithTag("cobrar-ahora").assertIsEnabled().performClick()
        assertEquals(1, cobros)
    }
}
