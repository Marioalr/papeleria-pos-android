package mx.papeleriapos.android.principal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import mx.papeleriapos.android.impresiones.ColaControlPrintDto
import mx.papeleriapos.android.impresiones.EstadoImpresiones
import mx.papeleriapos.android.impresiones.ImpresionPorCobrarDto
import mx.papeleriapos.android.impresiones.Impresiones
import mx.papeleriapos.android.impresiones.ImpresionesDelCelularDto
import mx.papeleriapos.android.impresiones.ImpresionesDelTicket
import mx.papeleriapos.android.impresiones.ImpresionEnTicket
import mx.papeleriapos.android.impresiones.TrabajoControlPrintDto
import mx.papeleriapos.android.tema.TemaEscaner
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** La hoja de ↖ «Impresiones» dibujada: dos por renglón, las fichas por PC, lo apagado con su razón y el renglón del ticket. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = HOJA_DEL_CHICO)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HojaImpresionesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val tarjetas = Impresiones.tarjetas(
        ImpresionesDelCelularDto(
            firma = 1,
            deLaSucursal = listOf(
                ImpresionPorCobrarDto("A", "tarea_historia.pdf", "CAJA2", "2026-11-28T14:51:00", paginas = 3, tamano = "Carta", precioCentavos = 600, conMiniatura = true),
                ImpresionPorCobrarDto("B", "examen.pdf", "CAJA2", "2026-11-28T14:31:00", paginas = 1, color = true, tamano = "Carta", precioCentavos = 500, estado = kotlinx.serialization.json.JsonPrimitive(1), enTicketDe = "Celular de Luis"),
            ),
            controlPrint = ColaControlPrintDto(
                configurado = true, contesta = true,
                trabajos = listOf(
                    TrabajoControlPrintDto(2481, "portada", "1 pág · Color · Carta", "2026-11-28T14:50:00", "PRINCIPAL", precioCentavos = 800),
                    TrabajoControlPrintDto(2470, "mapa", "2 págs · B/N", "2026-11-28T14:20:00", "PRINCIPAL", precioCentavos = 400, revisarHojas = "contó 1 de 2"),
                ),
            ),
        ),
    )

    /** Una «hoja» de mentira: líneas de texto en gris. */
    private val miniatura = Bitmap.createBitmap(85, 110, Bitmap.Config.ARGB_8888).also { b ->
        val c = Canvas(b)
        c.drawColor(Color.WHITE)
        val p = Paint().apply { color = Color.rgb(60, 90, 160); strokeWidth = 4f }
        for (y in 16..96 step 10) c.drawLine(10f, y.toFloat(), if (y % 20 == 0) 60f else 75f, y.toFloat(), p)
    }.asImageBitmap()

    @Test
    fun `dos por renglon, por lotes, con lo apagado y se agrega lo elegido`() {
        val estado = mutableStateOf(EstadoImpresiones(cargando = false, tarjetas = tarjetas))
        var listo = 0
        compose.setContent {
            TemaEscaner {
                HojaImpresiones(
                    estado.value,
                    AccionesImpresiones(
                        tocar = { c -> estado.value = estado.value.let { e -> if (c in e.elegidas) e.copy(elegidas = e.elegidas - c) else e.copy(elegidas = e.elegidas + c) } },
                        filtrar = { estado.value = estado.value.copy(pc = it) },
                        listo = { listo++ },
                        miniatura = { if (it.conMiniatura) miniatura else null },
                    ),
                    ahora = Impresiones.horaLocal("2026-11-28T15:00:00")!!,
                ) {}
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Hoy 14:51 · lote de 2 · \$14.00").assertExists()
        compose.onNodeWithTag("pc-CAJA2").assertExists()
        compose.onNodeWithText("📱 En el ticket de Celular de Luis").assertDoesNotExist() // tapado por su aviso de detenida
        compose.onNodeWithTag("lista-impresiones").performScrollToNode(hasTestTag("impresion-cp:2470"))
        compose.onNodeWithTag("impresion-cp:2470").assertIsNotEnabled()
        compose.onNodeWithTag("impresiones-listo").assertIsNotEnabled()
        compose.onNodeWithTag("lista-impresiones").performScrollToIndex(0)
        compose.onNodeWithTag("impresion-m:a").performClick()
        compose.onNodeWithTag("impresion-cp:2481").performClick()
        compose.mainClock.advanceTimeBy(MS_REBOTE_MANDAR + 50)
        compose.onNodeWithText("Agregar 2 al ticket · \$14.00").assertExists()
        captura("impresiones/hoja")
        compose.onNodeWithTag("impresiones-listo").assertIsEnabled().performClick()
        assertEquals(1, listo)
        compose.onNodeWithTag("pc-PRINCIPAL").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("impresion-m:a").assertDoesNotExist()
    }

    @Test
    fun `el renglon del ticket dice cuantos y cuanto, y su bote las quita`() {
        var quitadas = 0
        var abiertas = 0
        val i = ImpresionesDelTicket("c1", listOf(ImpresionEnTicket("m:a", "tarea.pdf", precioCentavos = 600), ImpresionEnTicket("cp:2481", "#2481 · portada", precioCentavos = 800)))
        compose.setContent { TemaEscaner { RenglonDeImpresiones(i, { abiertas++ }, { quitadas++ }) } }
        compose.onNodeWithText("Impresiones · 2 trabajos").assertExists()
        compose.onNodeWithText("\$14.00").assertExists()
        compose.onNodeWithTag("renglon-impresiones").performClick()
        compose.onNodeWithTag("quitar-impresiones").performClick()
        assertEquals(1 to 1, abiertas to quitadas)
    }

    private fun captura(nombre: String) {
        compose.waitForIdle()
        val vista = compose.activity.window.decorView
        val imagen = Bitmap.createBitmap(vista.width, vista.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { vista.draw(Canvas(imagen)) }
        val archivo = File("build/capturas", "$nombre.png").apply { parentFile?.mkdirs() }
        archivo.outputStream().use { imagen.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
