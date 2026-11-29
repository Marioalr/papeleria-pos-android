package mx.papeleriapos.android.impresiones

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import mx.papeleriapos.android.caja.CanalDeImpresiones
import mx.papeleriapos.android.caja.NoSeMando
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** La hoja de ↖ «Impresiones»: pide con la firma, elige por tarjeta o por lote, y enseña lo del ticket que ya no está. */
@OptIn(ExperimentalCoroutinesApi::class)
class ElegirImpresionesTest {
    private fun modulo(id: String, hora: String, precio: Long, pc: String = "CAJA2") =
        ImpresionPorCobrarDto(id, documento = "$id.pdf", pc = pc, fechaLocal = hora, paginas = 1, precioCentavos = precio)

    private val lista = ImpresionesDelCelularDto(
        firma = 7,
        deLaSucursal = listOf(modulo("A", "2026-11-28T14:51:00", 600), modulo("B", "2026-11-28T14:50:00", 500)),
        controlPrint = ColaControlPrintDto(
            configurado = true, contesta = true,
            trabajos = listOf(TrabajoControlPrintDto(2470, "mapa", horaLocal = "2026-11-28T12:00:00", pc = "PRINCIPAL", precioCentavos = 400, revisarHojas = "contó 1 de 2")),
        ),
    )

    private class Canal(var lista: ImpresionesDelCelularDto) : CanalDeImpresiones {
        val firmas = ArrayList<Long?>()
        var falla: NoSeMando? = null
        override suspend fun impresionesPorCobrar(firma: Long?): ImpresionesDelCelularDto? {
            firmas.add(firma)
            falla?.let { throw it }
            return if (firma == lista.firma) null else lista
        }
        override suspend fun miniatura(tarjeta: TarjetaImpresion): ByteArray? = null
        var contadas = 0
        override suspend fun cuantasPorCobrar(): CuantasImpresionesDto {
            contadas++
            return CuantasImpresionesDto(deLaSucursal = lista.deLaSucursal.size, deControlPrint = lista.controlPrint?.trabajos?.size ?: 0)
        }
    }

    @Test
    fun `la segunda vez pide con la firma y, sin cambios, usa la lista de antes`() = runTest(StandardTestDispatcher()) {
        val canal = Canal(lista)
        val e = ElegirImpresiones(canal, this, cajaId = { "c1" }, cronometro = { 0L })
        e.abrir(ImpresionesDelTicket.NINGUNA)
        advanceUntilIdle()
        assertEquals(listOf("m:a", "m:b", "cp:2470"), e.estado.value.tarjetas.map { it.clave })
        e.cargar()
        advanceUntilIdle()
        assertEquals(listOf(null, 7L), canal.firmas)
        assertEquals(3, e.estado.value.tarjetas.size)
        assertFalse(e.estado.value.cargando)
    }

    @Test
    fun `se elige tocando o por lote, lo de revisar hojas no, y sale lo elegido de esta sucursal`() = runTest(StandardTestDispatcher()) {
        val e = ElegirImpresiones(Canal(lista), this, cajaId = { "c1" }, cronometro = { 0L })
        e.abrir(ImpresionesDelTicket.NINGUNA)
        advanceUntilIdle()
        val lote = e.estado.value.lotes.first()
        e.elegirLote(lote)
        assertEquals(setOf("m:a", "m:b"), e.estado.value.elegidas)
        assertEquals(1100L, e.estado.value.totalCentavos)
        e.tocar("cp:2470")
        assertEquals("Revisar hojas no se elige", setOf("m:a", "m:b"), e.estado.value.elegidas)
        e.tocar("m:a")
        assertEquals(setOf("m:b"), e.estado.value.elegidas)
        val elegidas = e.elegidas()
        assertEquals("c1", elegidas.cajaId)
        assertEquals(listOf("B"), elegidas.delModulo)
        // Con todas elegidas, el lote las suelta.
        e.elegirLote(lote)
        e.elegirLote(e.estado.value.lotes.first())
        assertTrue(e.estado.value.elegidas.isEmpty())
    }

    @Test
    fun `las del ticket salen elegidas y la que ya no esta se ensena para quitarla`() = runTest(StandardTestDispatcher()) {
        val e = ElegirImpresiones(Canal(lista), this, cajaId = { "c1" }, cronometro = { 0L })
        val ticket = ImpresionesDelTicket("c1", listOf(ImpresionEnTicket("m:a", "A.pdf", precioCentavos = 600, delModulo = "A"), ImpresionEnTicket("m:z", "Z.pdf", precioCentavos = 300, delModulo = "Z")))
        e.abrir(ticket)
        advanceUntilIdle()
        val s = e.estado.value
        assertEquals(setOf("m:a", "m:z"), s.elegidas)
        assertEquals(ElegirImpresiones.YA_NO_ESTA, s.tarjetas.first { it.clave == "m:z" }.aviso)
        e.tocar("m:z")
        assertEquals(listOf("A"), e.elegidas().delModulo)
    }

    @Test
    fun `lo de otra sucursal no sale elegido y las fichas por PC filtran`() = runTest(StandardTestDispatcher()) {
        val e = ElegirImpresiones(Canal(lista), this, cajaId = { "c-sucursal-2" }, cronometro = { 0L })
        e.abrir(ImpresionesDelTicket("c1", listOf(ImpresionEnTicket("m:a", "A.pdf", delModulo = "A"))))
        advanceUntilIdle()
        assertTrue(e.estado.value.elegidas.isEmpty())
        assertEquals(listOf("CAJA2", "PRINCIPAL"), e.estado.value.pcs)
        e.filtrar("PRINCIPAL")
        assertEquals(listOf("cp:2470"), e.estado.value.visibles.map { it.clave })
    }

    @Test
    fun `sin red lo dice`() = runTest(StandardTestDispatcher()) {
        val canal = Canal(lista).apply { falla = NoSeMando("No contestó la caja principal.", sinRed = true) }
        val e = ElegirImpresiones(canal, this, cajaId = { "c1" }, cronometro = { 0L })
        e.abrir(ImpresionesDelTicket.NINGUNA)
        advanceUntilIdle()
        assertEquals("No contestó la caja principal.", e.estado.value.error)
    }

    @Test
    fun `el numero del boton se pide al abrirlo, no dos veces seguidas, y la lista lo pone al dia`() = runTest(StandardTestDispatcher()) {
        val canal = Canal(lista)
        var ahora = 0L
        val e = ElegirImpresiones(canal, this, cajaId = { "c1" }, cronometro = { ahora })
        e.contar()
        advanceUntilIdle()
        assertEquals(3, e.cuantas.value)
        ahora += 1_000
        e.contar()
        advanceUntilIdle()
        assertEquals("Abrir el botón otra vez enseguida no pregunta", 1, canal.contadas)
        // Se cobró una en la caja: la lista dice 2 y el número la sigue.
        canal.lista = lista.copy(firma = 8, deLaSucursal = lista.deLaSucursal.take(1))
        e.abrir(ImpresionesDelTicket.NINGUNA)
        advanceUntilIdle()
        assertEquals(2, e.cuantas.value)
        ahora += ElegirImpresiones.MS_ENTRE_CUENTAS + 1
        e.contar()
        advanceUntilIdle()
        assertEquals(2, canal.contadas)
    }
}
