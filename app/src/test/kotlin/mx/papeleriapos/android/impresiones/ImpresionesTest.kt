package mx.papeleriapos.android.impresiones

import mx.papeleriapos.android.caja.JsonDelPos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Las impresiones por cobrar como las da el POS al celular (paso 13): tarjetas de las dos listas, lotes de 2 minutos y lo que no se elige. */
class ImpresionesTest {
    private val respuesta = JsonDelPos.decodeFromString(
        ImpresionesDelCelularDto.serializer(),
        """{"firma": 8812345,
            "deLaSucursal": [
              {"id": "A1", "documento": "tarea_historia.pdf", "pc": "CAJA2", "fechaLocal": "2026-11-28T14:51:00", "paginas": 3, "caras": 3,
               "color": false, "tamano": "Carta", "precioCentavos": 600, "tipo": "Impresion", "estado": "Impreso", "copias": 1, "conMiniatura": true,
               "costo": null, "enTicketDe": "Celular de Luis"},
              {"id": "A2", "documento": "examen.pdf", "pc": "CAJA2", "fechaLocal": "2026-11-28T14:31:00.5", "paginas": 1, "caras": 1,
               "color": true, "tamano": "Carta", "precioCentavos": 500, "tipo": "Impresion", "estado": "TerminoConError", "carasContadas": 0, "copias": 1},
              {"id": "A3", "documento": "", "pc": "CAJA2", "fechaLocal": "2026-11-28T10:00:00", "paginas": 4, "caras": 4, "tipo": 2, "estado": 0, "precioCentavos": 400}],
            "controlPrint": {"configurado": true, "contesta": true, "servidor": "PRINCIPAL", "version": 77,
              "trabajos": [
                {"id": 2481, "titulo": "portada", "resumen": "1 pág × 1 · Color · Carta", "horaLocal": "2026-11-28T14:50:00", "pc": "PRINCIPAL", "precioCentavos": 800, "costoCentavos": null},
                {"id": 2470, "titulo": "mapa", "resumen": "2 págs · B/N", "horaLocal": "2026-11-28T14:20:00", "pc": "PRINCIPAL", "precioCentavos": 400,
                 "revisarHojas": "contó 1 de 2"}]}}""",
    )

    @Test
    fun `las dos listas se juntan en tarjetas, lo nuevo arriba, sin costos`() {
        assertEquals(8812345L, respuesta.firma)
        val t = Impresiones.tarjetas(respuesta)
        assertEquals(listOf("m:a1", "cp:2481", "m:a2", "cp:2470", "m:a3"), t.map { it.clave })
        assertEquals("tarea_historia.pdf", t[0].titulo)
        assertEquals("3 págs · B/N · Carta", t[0].detalle)
        assertEquals("Celular de Luis", t[0].enTicketDe)
        assertEquals("#2481 · portada", t[1].titulo)
        assertTrue(t[1].color)
        assertEquals("Copias o celular", t[4].titulo)
        assertEquals(listOf("CAJA2", "PRINCIPAL"), Impresiones.pcs(t))
    }

    @Test
    fun `lo de revisar hojas no se elige, lo detenido por la impresora si, con su aviso, y la marca de otro ticket tambien`() {
        val t = Impresiones.tarjetas(respuesta).associateBy { it.clave }
        assertTrue("La marca solo avisa", t.getValue("m:a1").seElige)
        assertTrue(t.getValue("m:a2").seElige)
        assertEquals(Impresiones.DETENIDA, t.getValue("m:a2").aviso)
        assertFalse(t.getValue("cp:2470").seElige)
        assertTrue(t.getValue("cp:2470").porQueNo!!.contains("contó 1 de 2"))
    }

    @Test
    fun `en lotes de dos minutos o menos entre una y otra, y el total del lote solo con lo que se elige`() {
        val lotes = Impresiones.lotes(Impresiones.tarjetas(respuesta))
        assertEquals(listOf(listOf("m:a1", "cp:2481"), listOf("m:a2"), listOf("cp:2470"), listOf("m:a3")), lotes.map { l -> l.tarjetas.map { it.clave } })
        assertEquals(1400L, lotes[0].totalCentavos)
        assertEquals(0L, lotes[2].totalCentavos)
    }

    @Test
    fun `la hora de la tienda se lee con o sin fraccion, y mal escrita no`() {
        assertEquals(1_795_899_060_000L, Impresiones.horaLocal("2026-11-28T14:51:00"))
        assertEquals(1_795_899_060_000L, Impresiones.horaLocal("2026-11-28T14:51:00.1234567"))
        assertNull(Impresiones.horaLocal("ayer"))
    }

    @Test
    fun `las del ticket se guardan y se leen, y lo roto es ninguna`() {
        val t = Impresiones.tarjetas(respuesta)
        val ticket = ImpresionesDelTicket("c1", listOf(t[0].enTicket(), t[1].enTicket()))
        assertEquals(ticket, ImpresionesDelTicket.deTexto(ticket.texto()))
        assertEquals(ImpresionesDelTicket.NINGUNA, ImpresionesDelTicket.deTexto("{roto"))
        assertEquals(listOf(ImpresionDeControlPrintElegida(2481, 800)), ticket.controlPrint)
    }
}
