package mx.papeleriapos.android.principal

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import mx.papeleriapos.android.caja.CajaParaMandarDto
import mx.papeleriapos.android.caja.CanalDeCobrar
import mx.papeleriapos.android.caja.CotizacionDto
import mx.papeleriapos.android.caja.NoSeMando
import mx.papeleriapos.android.caja.SolicitudCobrar
import mx.papeleriapos.android.caja.SolicitudCotizar
import mx.papeleriapos.android.caja.VentaCobradaDto
import mx.papeleriapos.android.catalogo.CatalogoDeProductos
import mx.papeleriapos.android.catalogo.Escala
import mx.papeleriapos.android.catalogo.Producto
import mx.papeleriapos.android.impresiones.ImpresionDeControlPrintElegida
import mx.papeleriapos.android.impresiones.ImpresionEnTicket
import mx.papeleriapos.android.impresiones.ImpresionesDelTicket
import mx.papeleriapos.android.lista.ListaLecturas
import mx.papeleriapos.escaner.nucleo.Simbologia
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Las impresiones en el ticket al cotizar y cobrar (paso 13 del POS): lo que viaja, el 409 y el mismo Id. */
@OptIn(ExperimentalCoroutinesApi::class)
class CobroConImpresionesTest {
    private val lapiz = Producto("7509990100026", "Lápiz HB No. 2", "Escolar", listOf(Escala(1, 550)), 140.0)
    private val catalogo = CatalogoDeProductos(listOf(lapiz))
    private fun ticket() = ListaLecturas().sumar(lapiz.clave, Simbologia.EAN_13, 1L, clave = lapiz.clave)

    private val tesis = ImpresionEnTicket("m:aaa", "tesis.pdf", precioCentavos = 2400, delModulo = "AAA")
    private val portada = ImpresionEnTicket("cp:2481", "#2481 · portada", precioCentavos = 800, deControlPrint = 2481)
    private val conDos = ImpresionesDelTicket("c-celular", listOf(tesis, portada))

    private class Canal : CanalDeCobrar {
        val cotizadas = ArrayList<SolicitudCotizar>()
        val cobradas = ArrayList<SolicitudCobrar>()
        val fallas = ArrayDeque<NoSeMando>()
        val fallasAlCotizar = ArrayDeque<NoSeMando>()

        override suspend fun cajasParaMandar() = listOf(CajaParaMandarDto("c1", "Caja 1", "A", recibe = true, turnoAbierto = true))

        override suspend fun cotizar(solicitud: SolicitudCotizar): CotizacionDto {
            cotizadas.add(solicitud)
            fallasAlCotizar.removeFirstOrNull()?.let { throw it }
            val imp = (if (solicitud.impresiones?.isNotEmpty() == true) 2400L else 0L) + solicitud.impresionesControlPrint.orEmpty().sumOf { it.precioCentavos }
            val total = 550L + imp
            // El POS redondea solo lo demás: las impresiones van exactas.
            return CotizacionDto(totalCentavos = total, efectivoCentavos = Efectivo.aCobrar(550L) + imp, impresionesCentavos = imp)
        }

        override suspend fun cobrar(solicitud: SolicitudCobrar): VentaCobradaDto {
            cobradas.add(solicitud)
            fallas.removeFirstOrNull()?.let { throw it }
            return VentaCobradaDto(id = solicitud.id, folio = "A-1", totalCentavos = solicitud.totalVisto ?: 0)
        }
    }

    private val hilo = StandardTestDispatcher()

    @Before
    fun preparar() = Dispatchers.setMain(hilo)

    @After
    fun limpiar() = Dispatchers.resetMain()

    @Test
    fun `cotizar y cobrar llevan las impresiones y el Id del ticket, el mismo en los dos`() = runTest(hilo) {
        val canal = Canal()
        val c = Cobrador(canal, this, { null }, {})
        c.abrir(ticket(), catalogo, conDos)
        assertEquals("Mientras contesta, el total del celular ya las suma", 550L + 3200L, c.estado.value.total)
        advanceUntilIdle()
        val cotizada = canal.cotizadas.single()
        assertEquals(listOf("AAA"), cotizada.impresiones)
        assertEquals(listOf(ImpresionDeControlPrintElegida(2481, 800)), cotizada.impresionesControlPrint)
        assertTrue("Con el Id, F2 las marca en el ticket de este celular", !cotizada.id.isNullOrBlank())
        assertEquals(600L + 3200L, c.estado.value.efectivo)
        c.cobrar { }
        advanceUntilIdle()
        val cobrada = canal.cobradas.single()
        assertEquals(cotizada.id, cobrada.id)
        assertEquals(listOf("AAA"), cobrada.impresiones)
        assertEquals(listOf(ImpresionDeControlPrintElegida(2481, 800)), cobrada.impresionesControlPrint)
    }

    @Test
    fun `sin impresiones no viajan los campos`() = runTest(hilo) {
        val canal = Canal()
        val c = Cobrador(canal, this, { null }, {})
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertNull(canal.cotizadas.single().impresiones)
        assertNull(canal.cotizadas.single().impresionesControlPrint)
    }

    @Test
    fun `409 de una impresion ya cobrada la quita, vuelve a cotizar y se cobra con el mismo Id`() = runTest(hilo) {
        val canal = Canal()
        var ajustadas: ImpresionesDelTicket? = null
        val c = Cobrador(canal, this, { null }, {}, ajustarImpresiones = { ajustadas = it })
        c.abrir(ticket(), catalogo, conDos)
        advanceUntilIdle()
        canal.fallas.add(
            NoSeMando(
                "Una impresión ya no está por cobrar (se cobró en otro ticket).", codigo = "impresiones", http = 409,
                cuerpo = """{"mensaje":"Una impresión ya no está por cobrar (se cobró en otro ticket).","quitar":["aaa"],"codigo":"impresiones"}""",
            ),
        )
        c.cobrar { }
        advanceUntilIdle()
        assertEquals(listOf(portada), ajustadas?.lista)
        val error = c.estado.value.error.orEmpty()
        assertTrue(error, error.startsWith("Una impresión ya no está por cobrar") && error.contains("Se quitó 1 impresión del ticket"))
        // Se volvió a cotizar sin ella.
        assertNull(canal.cotizadas.last().impresiones)
        assertEquals(550L + 800L, c.estado.value.total)
        c.cobrar { }
        advanceUntilIdle()
        assertEquals("El mismo Id, como pide el servicio", canal.cobradas[0].id, canal.cobradas[1].id)
        assertNull(canal.cobradas[1].impresiones)
        assertEquals(1350L, canal.cobradas[1].totalVisto)
    }

    @Test
    fun `409 de Control Print pone el precio de ahora y quita la que ya no esta`() = runTest(hilo) {
        val canal = Canal()
        var ajustadas: ImpresionesDelTicket? = null
        val c = Cobrador(canal, this, { null }, {}, ajustarImpresiones = { ajustadas = it })
        val conTres = conDos.copy(lista = conDos.lista + ImpresionEnTicket("cp:2490", "#2490 · mapa", precioCentavos = 400, deControlPrint = 2490))
        c.abrir(ticket(), catalogo, conTres)
        advanceUntilIdle()
        canal.fallas.add(
            NoSeMando(
                "Cambió algo en Control Print.", codigo = "control-print", http = 409,
                cuerpo = """{"mensaje":"Cambió algo en Control Print.","quitar":[2490],"precios":[{"id":2481,"precioCentavos":1000}],"codigo":"control-print"}""",
            ),
        )
        c.cobrar { }
        advanceUntilIdle()
        assertEquals(listOf("m:aaa", "cp:2481"), ajustadas?.lista?.map { it.clave })
        assertEquals(1000L, ajustadas?.lista?.last()?.precioCentavos)
        val error = c.estado.value.error.orEmpty()
        assertTrue(error, error.contains("Se quitó 1 impresión del ticket y 1 impresión tiene otro precio"))
        assertEquals(listOf(ImpresionDeControlPrintElegida(2481, 1000)), canal.cotizadas.last().impresionesControlPrint)
        c.cobrar { }
        advanceUntilIdle()
        assertEquals(canal.cobradas[0].id, canal.cobradas[1].id)
    }

    @Test
    fun `solo con impresiones tambien se cobra`() = runTest(hilo) {
        val canal = Canal()
        val c = Cobrador(canal, this, { null }, {})
        c.abrir(ListaLecturas(), catalogo, ImpresionesDelTicket("c-celular", listOf(tesis)))
        advanceUntilIdle()
        assertTrue(c.estado.value.puedeCobrar)
        c.cobrar { }
        advanceUntilIdle()
        assertTrue(canal.cobradas.single().renglones.isEmpty())
        assertEquals(listOf("AAA"), canal.cobradas.single().impresiones)
    }

    @Test
    fun `al cotizar, la que ya se cobro en otro ticket sale y se cotiza sin ella`() = runTest(hilo) {
        val canal = Canal()
        var ajustadas: ImpresionesDelTicket? = null
        canal.fallasAlCotizar.add(
            NoSeMando(
                "«tesis.pdf» ya no está por cobrar: quítala del ticket.", codigo = "impresiones", http = 409,
                cuerpo = """{"mensaje":"«tesis.pdf» ya no está por cobrar: quítala del ticket.","quitar":["aaa"],"codigo":"impresiones"}""",
            ),
        )
        val c = Cobrador(canal, this, { null }, {}, ajustarImpresiones = { ajustadas = it })
        c.abrir(ticket(), catalogo, conDos)
        advanceUntilIdle()
        assertEquals(listOf(portada), ajustadas?.lista)
        assertEquals(2, canal.cotizadas.size)
        assertNull(canal.cotizadas.last().impresiones)
        assertEquals(1350L, c.estado.value.total)
        assertTrue(c.estado.value.error.orEmpty().contains("Se quitó 1 impresión del ticket"))
        assertTrue("Se puede cobrar con lo que quedó", c.estado.value.puedeCobrar)
        c.cobrar { }
        advanceUntilIdle()
        assertEquals(canal.cotizadas.last().id, canal.cobradas.single().id)
    }
}
