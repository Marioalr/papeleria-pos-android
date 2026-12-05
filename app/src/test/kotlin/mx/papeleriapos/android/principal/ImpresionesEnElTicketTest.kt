package mx.papeleriapos.android.principal

import kotlinx.coroutines.flow.MutableStateFlow
import mx.papeleriapos.android.catalogo.CatalogoDeProductos
import mx.papeleriapos.android.catalogo.Escala
import mx.papeleriapos.android.catalogo.Producto
import mx.papeleriapos.android.impresiones.ImpresionEnTicket
import mx.papeleriapos.android.impresiones.ImpresionesDelTicket
import mx.papeleriapos.android.lista.ListaLecturas
import mx.papeleriapos.escaner.nucleo.Simbologia
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Las impresiones del ticket en Piso: se ponen, se quitan con «Deshacer», se guardan y salen al cobrar, al mandar o en otra sucursal. */
class ImpresionesEnElTicketTest {
    private val lapiz = Producto("7509990100026", "Lápiz HB No. 2", "Escolar", listOf(Escala(1, 550)), 140.0)

    private class Almacen : AlmacenPiso {
        var impresiones: String? = null
        override fun leerModo(): ModoApp? = ModoApp.VENTA
        override fun guardarModo(modo: ModoApp) {}
        override fun leerZurdo() = false
        override fun guardarZurdo(zurdo: Boolean) {}
        override fun leerPistasVistas() = emptySet<ModoApp>()
        override fun guardarPistasVistas(modos: Set<ModoApp>) {}
        override fun leerElegidasDeslizando() = 0
        override fun guardarElegidasDeslizando(veces: Int) {}
        override fun leerContadores() = ContadoresRapido()
        override fun guardarContadores(contadores: ContadoresRapido) {}
        override fun leerImpresiones() = impresiones
        override fun guardarImpresiones(texto: String?) { impresiones = texto }
    }

    private val almacen = Almacen()
    private val venta = MutableStateFlow(ListaLecturas())
    private fun piso() = Piso(venta, MutableStateFlow(ListaLecturas()), almacen, ModoApp.VENTA) { 10_000L }
        .also { it.cargarCatalogo(CatalogoDeProductos(listOf(lapiz))) }

    private val dos = ImpresionesDelTicket(
        "c-matriz",
        listOf(
            ImpresionEnTicket("m:aaa", "tesis.pdf", precioCentavos = 2400, delModulo = "AAA"),
            ImpresionEnTicket("cp:2481", "#2481 · portada", precioCentavos = 800, deControlPrint = 2481),
        ),
    )

    @Test
    fun `ponerlas las guarda en el disco y el aviso las deshace`() {
        val p = piso()
        p.abrir(Hoja.Impresiones)
        p.ponerImpresiones(dos)
        assertNull("La hoja se cierra", p.hoja.value)
        assertEquals(dos, p.impresiones.value)
        assertEquals(dos, ImpresionesDelTicket.deTexto(almacen.impresiones))
        assertEquals("2 trabajos de impresión en el ticket · \$32.00", p.aviso.value?.texto)
        // Otro Piso (la app se cerró): siguen en el ticket.
        assertEquals(dos, piso().impresiones.value)
        p.accionDelAviso(p.aviso.value!!.id)
        assertTrue(p.impresiones.value.vacio)
        assertNull(almacen.impresiones)
    }

    @Test
    fun `quitarlas avisa con deshacer y las regresa`() {
        val p = piso()
        p.ponerImpresiones(dos)
        p.quitarImpresiones()
        assertTrue(p.impresiones.value.vacio)
        assertEquals("Quitadas las 2 impresiones del ticket", p.aviso.value?.texto)
        p.accionDelAviso(p.aviso.value!!.id)
        assertEquals(dos, p.impresiones.value)
    }

    @Test
    fun `empezar otro ticket las quita con los productos y deshacer regresa todo`() {
        val p = piso()
        venta.value = venta.value.sumar(lapiz.clave, Simbologia.EAN_13, 1L, clave = lapiz.clave)
        p.ponerImpresiones(dos)
        p.empezarOtroTicket()
        assertTrue(venta.value.renglones.isEmpty())
        assertTrue(p.impresiones.value.vacio)
        p.accionDelAviso(p.aviso.value!!.id)
        assertEquals(1, venta.value.renglones.size)
        assertEquals(dos, p.impresiones.value)
        // Solo con impresiones, también se empieza otro.
        venta.value = ListaLecturas()
        p.empezarOtroTicket()
        assertTrue(p.impresiones.value.vacio)
        assertEquals("Ticket vacío: empieza otro", p.aviso.value?.texto)
    }

    @Test
    fun `cobrado y mandado quitan las que salieron`() {
        val p = piso()
        p.ponerImpresiones(dos)
        val salieron = Contenido.de(ListaLecturas(), dos)
        p.cobrado(LoCobrado(mx.papeleriapos.android.caja.VentaCobradaDto(id = "v"), salieron))
        assertTrue(p.impresiones.value.vacio)
        p.ponerImpresiones(dos)
        p.mandado("Enviado a Caja 2", salieron)
        assertTrue(p.impresiones.value.vacio)
        assertNull(almacen.impresiones)
        // Una que se eligió mientras se cobraba (no salió) se queda.
        p.ponerImpresiones(dos)
        p.cobrado(LoCobrado(mx.papeleriapos.android.caja.VentaCobradaDto(id = "w"), Contenido(deControlPrint = listOf(2481))))
        assertEquals(listOf("AAA"), p.impresiones.value.delModulo)
    }

    @Test
    fun `en otra sucursal salen del ticket y en la misma se quedan`() {
        val p = piso()
        p.ponerImpresiones(dos)
        p.alCambiarDeSucursal("C-MATRIZ")
        assertEquals(dos, p.impresiones.value)
        p.alCambiarDeSucursal(null)
        assertEquals("Sin alta un momento (al cambiar): no se tocan", dos, p.impresiones.value)
        p.alCambiarDeSucursal("c-sucursal-2")
        assertTrue(p.impresiones.value.vacio)
        assertEquals("Las impresiones eran de la otra sucursal: salieron del ticket.", p.aviso.value?.texto)
    }

    @Test
    fun `lo que viaja y como se ajusta tras el 409`() {
        assertEquals(listOf("AAA"), dos.delModulo)
        assertEquals(3200L, dos.totalCentavos)
        assertNull(ImpresionesDelTicket.NINGUNA.delModulo)
        val ajustada = dos.ajustar(quitarDelModulo = listOf("aaa"), precios = listOf(mx.papeleriapos.android.impresiones.ImpresionDeControlPrintElegida(2481, 900)))
        assertEquals(listOf("cp:2481"), ajustada.lista.map { it.clave })
        assertEquals(900L, ajustada.totalCentavos)
        // Con otro precio sigue siendo el mismo ticket (lo que lleva, no lo que cuesta).
        assertTrue(Contenido.de(ListaLecturas(), dos).mismoQue(Contenido.de(ListaLecturas(), dos.ajustar(precios = listOf(mx.papeleriapos.android.impresiones.ImpresionDeControlPrintElegida(2481, 900))))))
    }
}
