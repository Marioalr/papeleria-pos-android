package mx.papeleriapos.android.principal

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import mx.papeleriapos.android.caja.CajaParaContarDto
import mx.papeleriapos.android.caja.CajaParaMandarDto
import mx.papeleriapos.android.caja.CanalDeCobrar
import mx.papeleriapos.android.caja.CanalDeContar
import mx.papeleriapos.android.caja.CanalDeMandar
import mx.papeleriapos.android.caja.CobroHechoDto
import mx.papeleriapos.android.caja.ConteoMandadoDto
import mx.papeleriapos.android.caja.CotizacionDto
import mx.papeleriapos.android.caja.EstadoDelCobroDto
import mx.papeleriapos.android.caja.JsonDelPos
import mx.papeleriapos.android.caja.NoSeMando
import mx.papeleriapos.android.caja.RenglonMandado
import mx.papeleriapos.android.caja.SolicitudCobrar
import mx.papeleriapos.android.caja.SolicitudCotizar
import mx.papeleriapos.android.caja.SolicitudMandarConteo
import mx.papeleriapos.android.caja.SolicitudMandarTicket
import mx.papeleriapos.android.caja.TicketMandadoDto
import mx.papeleriapos.android.caja.VentaCobradaDto
import mx.papeleriapos.android.catalogo.CatalogoDeProductos
import mx.papeleriapos.android.catalogo.Escala
import mx.papeleriapos.android.catalogo.Producto
import mx.papeleriapos.android.lista.ListaLecturas
import mx.papeleriapos.android.lista.ListasCompartidas
import mx.papeleriapos.escaner.nucleo.Modo
import mx.papeleriapos.escaner.nucleo.Simbologia
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Un ticket se cobra una sola vez (auditoría 2, A5-01, A5-02 y A5-03): el Id del ticket se guarda con él y no depende del
 * orden; lo que salió sin respuesta se anota y, antes de usar otro Id, se pregunta al servicio; al contestar sale del ticket
 * solo lo cobrado (o lo mandado, o lo contado). Con la pantalla ([Piso]) y el cobro ([Cobrador]) conectados como en la app.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UnSoloCobroTest {
    private val cuaderno = Producto("7509990100019", "Cuaderno de prueba", "Escolar", listOf(Escala(1, 4600)), 8.0)
    private val lapiz = Producto("7509990100026", "Lápiz de prueba", "Escolar", listOf(Escala(1, 550)), 140.0)
    private val catalogo = CatalogoDeProductos(listOf(cuaderno, lapiz))
    private val caja1 = CajaParaMandarDto("c1", "Caja 1", "A", recibe = true, turnoAbierto = true)

    private class Almacen : AlmacenPiso {
        override fun leerModo(): ModoApp? = null
        override fun guardarModo(modo: ModoApp) {}
        override fun leerZurdo() = false
        override fun guardarZurdo(zurdo: Boolean) {}
        override fun leerPistasVistas() = emptySet<ModoApp>()
        override fun guardarPistasVistas(modos: Set<ModoApp>) {}
        override fun leerElegidasDeslizando() = 0
        override fun guardarElegidasDeslizando(veces: Int) {}
        override fun leerContadores() = ContadoresRapido()
        override fun guardarContadores(contadores: ContadoresRapido) {}
    }

    /**
     * Un servicio como el POS: una venta por Id (el mismo Id otra vez contesta la que ya estaba, aunque traiga otra cosa), y
     * cobra antes de contestar, así que una respuesta perdida deja la venta hecha. Al preguntar por un Id contesta como
     * [preguntar] diga: de fábrica, como un POS sin la ruta (404, el de la tienda hoy).
     */
    private inner class Servicio : CanalDeCobrar {
        /** Id → lo que se cobró con él. */
        val ventas = LinkedHashMap<String, SolicitudCobrar>()
        val cobros = ArrayList<SolicitudCobrar>()
        val preguntas = ArrayList<String>()

        /** Los siguientes cobros que se cobran y no contestan (la respuesta se pierde en el Wi-Fi). */
        var sinRespuesta = 0

        /** Los siguientes cobros que no llegan (no se cobra nada) ni contestan. */
        var noLlegan = 0

        /** Los siguientes cobros que no contestan y siguen en camino: se cobran después, con [llegan]. */
        var enCamino = 0
        private val enEspera = ArrayList<SolicitudCobrar>()

        /** Lo que seguía en camino llega y se cobra (si su Id no es ya una venta). */
        fun llegan() {
            enEspera.forEach { ventas.putIfAbsent(it.id, it) }
            enEspera.clear()
        }

        /** Mientras no se complete, el cobro no contesta (eleventa o la impresora tardando). */
        var soltar: CompletableDeferred<Unit>? = null

        /** El siguiente cobro contesta este error, sin cobrar nada. */
        var error: NoSeMando? = null

        /** Mientras no se complete, la pregunta por un Id no contesta. */
        var soltarPregunta: CompletableDeferred<Unit>? = null
        var preguntar: (String) -> EstadoDelCobroDto = { throw NoSeMando("No está.", http = 404) }

        /** Las ventas que se cobraron y después cancelaron en una caja (el POS lo dice con `cancelada`). */
        val canceladas = HashSet<String>()

        /** false: un POS de antes del campo `cancelada`, que contesta la venta cancelada sin decirlo. */
        var diceCancelada = true

        fun precio(r: RenglonMandado): Long = if (r.codigo == cuaderno.clave) 4600 else 550
        fun total(renglones: List<RenglonMandado>): Long = renglones.sumOf { precio(it) * it.cantidadMilesimas / 1000 }

        fun venta(id: String, yaCobrada: Boolean): VentaCobradaDto {
            val total = total(ventas.getValue(id).renglones)
            val efectivo = total
            return VentaCobradaDto(
                id = id, folio = "${ventas.keys.indexOf(id) + 1}", caja = "Caja 1", totalCentavos = total, cobradoCentavos = efectivo,
                recibidoCentavos = efectivo, yaCobrada = yaCobrada, cobros = listOf(CobroHechoDto(0, efectivo, efectivo, 0)),
                cancelada = diceCancelada && id in canceladas,
            )
        }

        /** Lo que contesta la ruta nueva. */
        fun comoLaRuta(id: String): EstadoDelCobroDto = EstadoDelCobroDto(id, ventas.containsKey(id), ventas[id]?.let { venta(id, yaCobrada = true) })

        override suspend fun cajasParaMandar() = listOf(caja1)

        override suspend fun cotizar(solicitud: SolicitudCotizar): CotizacionDto {
            val total = total(solicitud.renglones)
            return CotizacionDto(totalCentavos = total, efectivoCentavos = total)
        }

        override suspend fun cobrar(solicitud: SolicitudCobrar): VentaCobradaDto {
            cobros += solicitud
            error?.let {
                error = null
                throw it
            }
            if (noLlegan > 0) {
                noLlegan--
                throw NoSeMando("No contestó la caja principal.", sinRed = true)
            }
            if (enCamino > 0) {
                enCamino--
                enEspera += solicitud
                throw NoSeMando("No contestó la caja principal.", sinRed = true)
            }
            val ya = ventas.containsKey(solicitud.id)
            if (!ya) ventas[solicitud.id] = solicitud
            soltar?.await()
            if (sinRespuesta > 0) {
                sinRespuesta--
                throw NoSeMando("No contestó la caja principal.", sinRed = true)
            }
            return venta(solicitud.id, ya)
        }

        override suspend fun estadoDelCobro(id: String): EstadoDelCobroDto {
            preguntas += id
            soltarPregunta?.await()
            return preguntar(id)
        }
    }

    private val hilo = StandardTestDispatcher()

    @Before
    fun preparar() = Dispatchers.setMain(hilo)

    @After
    fun limpiar() = Dispatchers.resetMain()

    private val venta = MutableStateFlow(ListaLecturas())
    private val conteo = MutableStateFlow(ListaLecturas())
    private var hora = 10_000L
    private val p = Piso(venta, conteo, Almacen(), ModoApp.VENTA) { hora }.also { it.cargarCatalogo(catalogo) }

    /** Lo que está en el disco del celular: el texto de [IdsDeTicket]. Sobrevive a [IdsDeTicket] nuevos, como a cerrar la app. */
    private var disco: String? = null

    /** Lo que `commit()` deja en su mapa en memoria aunque no escriba: lo que lee otro [IdsDeTicket] en el mismo proceso. */
    private var mapa: String? = null
    private var dados = 0

    /** El reloj de [IdsDeTicket]: la hora de cada salida (el plazo y la espera para negar). */
    private var ahora = System.currentTimeMillis()

    /** Como en la app: la pantalla avisa al vaciarse el ticket ([Piso.alVaciarse]) y el siguiente lleva otro Id. */
    private fun ids(caja: () -> String? = { null }) =
        IdsDeTicket(leer = { disco }, guardar = { disco = it; true }, caja = caja, reloj = { ahora }) { "id-${++dados}" }.also { p.alVaciarse = it::vaciado }

    private fun TestScope.cobrador(s: Servicio, ids: IdsDeTicket) = Cobrador(s, this, { null }, {}, ids, alCobrarse = p::cobrado)

    private fun leer(producto: Producto) = assertTrue("La lectura cuenta", p.alLeer(producto.clave, Simbologia.EAN_13, ++hora))

    /** Como la pantalla: abre «Cobrar» (y pide lo que costaría) y, si se puede, cobra en efectivo exacto. */
    private fun TestScope.abrirYCobrar(c: Cobrador) {
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo, p.impresiones.value)
        advanceUntilIdle()
        c.cobrar()
        advanceUntilIdle()
    }

    private fun EstadoCobro.textos() = listOfNotNull(nota, error).joinToString(" ")

    // ---- El Id del ticket ----

    @Test
    fun `el Id del ticket no depende del orden de sus renglones`() = runTest(hilo) {
        leer(cuaderno)
        leer(lapiz)
        val s = Servicio().apply { sinRespuesta = 1 }
        val c = cobrador(s, ids())
        abrirYCobrar(c)
        assertTrue(c.estado.value.error!!.contains(Cobrador.EN_DUDA))
        // Tocar un renglón lo sube: el mismo ticket en otro orden.
        p.cerrarHoja()
        p.subir(venta.value.renglones.last().id)
        abrirYCobrar(c)
        assertEquals("El mismo Id", s.cobros[0].id, s.cobros[1].id)
        assertEquals("Una sola venta", 1, s.ventas.size)
        assertTrue(c.estado.value.cobrada!!.yaCobrada)
        assertTrue("Lo cobrado salió del ticket", venta.value.renglones.isEmpty())
    }

    @Test
    fun `el Id del ticket y lo que salio sin respuesta se guardan en el disco`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply { sinRespuesta = 1 }
        abrirYCobrar(cobrador(s, ids()))
        // Android cierra la app (o se actualiza): todo lo de memoria se pierde, el disco no.
        val otraVez = cobrador(s, ids())
        p.cerrarHoja()
        abrirYCobrar(otraVez)
        assertEquals(s.cobros[0].id, s.cobros[1].id)
        assertEquals(1, s.ventas.size)
        assertTrue(otraVez.estado.value.cobrada!!.yaCobrada)
    }

    @Test
    fun `un ticket que regresa con Deshacer despues de vaciarlo lleva el Id de lo que quedo en duda`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply { sinRespuesta = 1 }
        val ids = ids()
        val c = cobrador(s, ids)
        abrirYCobrar(c)
        p.cerrarHoja()
        p.empezarOtroTicket()
        p.accionDelAviso(p.aviso.value!!.id) // «Deshacer»
        assertEquals(listOf(cuaderno.clave), venta.value.renglones.map { it.codigo })
        abrirYCobrar(c)
        assertEquals(s.cobros[0].id, s.cobros[1].id)
        assertEquals(1, s.ventas.size)
        assertTrue(venta.value.renglones.isEmpty())
    }

    @Test
    fun `un ticket vaciado y escaneado otra vez es otro, y antes de cobrarlo se dice que el anterior no se sabe`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply { sinRespuesta = 1 }
        val ids = ids()
        val c = cobrador(s, ids)
        abrirYCobrar(c)
        p.cerrarHoja()
        p.empezarOtroTicket()
        // Lo mismo, escaneado de nuevo: puede ser otro cliente que lleva lo mismo.
        leer(cuaderno)
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals("No se sabe si se cobró el ticket anterior: revísalo en las ventas del día de la caja.", c.estado.value.nota)
        assertNotEquals(s.cobros[0].id, ids.ticket())
    }

    // ---- Lo que entra al ticket mientras sale el cobro ----

    @Test
    fun `lo escaneado mientras se cobraba se queda en el ticket, con otro Id`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply { soltar = CompletableDeferred() }
        val c = cobrador(s, ids())
        abrirYCobrar(c)
        assertTrue(c.estado.value.cobrando)
        p.cerrarHoja()
        leer(lapiz)
        s.soltar!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(Hoja.Cobrado, p.hoja.value)
        assertEquals("Solo el cuaderno se cobró", listOf(cuaderno.clave), s.ventas.values.single().renglones.map { it.codigo })
        assertEquals("El lápiz sigue en el ticket", listOf(lapiz.clave), venta.value.renglones.map { it.codigo })
        assertFalse("Sin «Deshacer» que regrese lo cobrado", venta.value.puedeDeshacer)

        // El lápiz es el ticket que sigue: se cobra aparte, con otro Id.
        s.soltar = null
        p.cerrarHoja()
        abrirYCobrar(c)
        assertEquals(2, s.ventas.size)
        assertNotEquals(s.cobros[0].id, s.cobros[1].id)
        assertEquals(listOf(lapiz.clave), s.ventas.values.last().renglones.map { it.codigo })
        assertTrue(venta.value.renglones.isEmpty())
    }

    @Test
    fun `volver a abrir Cobrar mientras cobra no manda otro cobro`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply { soltar = CompletableDeferred() }
        val c = cobrador(s, ids())
        abrirYCobrar(c)
        p.cerrarHoja()
        leer(lapiz)
        abrirYCobrar(c)
        assertTrue("Sigue el mismo cobro", c.estado.value.cobrando)
        assertEquals(1, s.cobros.size)
        s.soltar!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, s.cobros.size)
        assertEquals(1, s.ventas.size)
        assertEquals(listOf(lapiz.clave), venta.value.renglones.map { it.codigo })
    }

    // ---- Preguntar por el Id antes de usar otro ----

    @Test
    fun `tras un cobro sin respuesta pregunta primero por su Id y si ya es venta no cobra otra vez`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply {
            sinRespuesta = 1
            preguntar = ::comoLaRuta
        }
        val c = cobrador(s, ids())
        abrirYCobrar(c)
        val id = s.cobros.single().id
        p.cerrarHoja()
        leer(lapiz)
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals(listOf(id), s.preguntas)
        assertEquals("No se cobró otra vez", 1, s.cobros.size)
        assertEquals(Hoja.Cobrado, p.hoja.value)
        assertTrue(c.estado.value.cobrada!!.yaCobrada)
        assertTrue(c.estado.value.cobradoExacto)
        assertEquals("Salió el cuaderno; el lápiz se queda", listOf(lapiz.clave), venta.value.renglones.map { it.codigo })
    }

    @Test
    fun `contra un servicio que contesta 404 al preguntar, el ticket sigue en duda con el mismo Id y nunca dice que no se cobro`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply { sinRespuesta = 1 } // de fábrica, preguntar contesta 404, como 1.0.157
        val ids = ids()
        val c = cobrador(s, ids)
        abrirYCobrar(c)
        val id = s.cobros.single().id
        assertTrue(ids.enDuda())

        p.cerrarHoja()
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals("Preguntó", listOf(id), s.preguntas)
        assertTrue("Sigue en duda", ids.enDuda())
        assertEquals("Con el mismo Id", id, ids.ticket())
        assertEquals(Cobrador.EN_DUDA, c.estado.value.nota)
        assertFalse(c.estado.value.textos().contains("no se cobró", ignoreCase = true))
        assertTrue("No detiene el cobro", c.estado.value.puedeCobrar)
        assertEquals("Ni cobró ni concluyó nada", 1, s.cobros.size)

        // Sin red al preguntar: lo mismo.
        s.preguntar = { throw NoSeMando("No contestó la caja principal.", sinRed = true) }
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertTrue(ids.enDuda())
        assertEquals(id, ids.ticket())
        assertFalse(c.estado.value.textos().contains("no se cobró", ignoreCase = true))

        // Un 200 que no lo dice (otra cosa contestó), o que es de otro Id: tampoco se concluye.
        s.preguntar = { EstadoDelCobroDto() }
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        s.preguntar = { EstadoDelCobroDto("otro", cobrado = false) }
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertTrue(ids.enDuda())
        assertFalse(c.estado.value.textos().contains("no se cobró", ignoreCase = true))

        // Cobrar otra vez va con el mismo Id: el servicio contesta la venta que ya estaba.
        c.cobrar()
        advanceUntilIdle()
        assertEquals(id, s.cobros.last().id)
        assertEquals(1, s.ventas.size)
        assertTrue(c.estado.value.cobrada!!.yaCobrada)
        assertFalse(ids.enDuda())
    }

    @Test
    fun `contra un servicio que contesta 404, el ticket anterior en duda no se da por no cobrado`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply { sinRespuesta = 1 }
        val ids = ids()
        val c = cobrador(s, ids)
        abrirYCobrar(c)
        p.cerrarHoja()
        p.empezarOtroTicket()
        leer(lapiz)
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals(listOf(s.cobros[0].id), s.preguntas)
        assertEquals("No se sabe si se cobró el ticket anterior: revísalo en las ventas del día de la caja.", c.estado.value.nota)
        assertFalse(c.estado.value.textos().contains("no se cobró", ignoreCase = true))
        // Se cobra el de ahora, sin esperar.
        c.cobrar()
        advanceUntilIdle()
        assertEquals(2, s.ventas.size)
        assertNotEquals(s.cobros[0].id, s.cobros[1].id)
    }

    @Test
    fun `si el servicio dice que no se cobro, deja de estar en duda y se cobra con el mismo Id`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply {
            noLlegan = 1
            preguntar = ::comoLaRuta
        }
        val ids = ids()
        val c = cobrador(s, ids)
        abrirYCobrar(c)
        assertTrue(ids.enDuda())
        p.cerrarHoja()
        ahora += IdsDeTicket.ESPERA_PARA_NEGAR_MS // el «no» cuenta: ese cobro ya tiene un rato
        abrirYCobrar(c)
        assertNull(c.estado.value.nota)
        assertEquals(s.cobros[0].id, s.cobros[1].id)
        assertEquals(1, s.ventas.size)
        assertFalse(c.estado.value.cobrada!!.yaCobrada)
    }

    @Test
    fun `tras un no del servicio, lo que seguia en camino y se cobro despues no se cobra otra vez`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply {
            enCamino = 1
            preguntar = ::comoLaRuta
        }
        val ids = ids()
        val anotadas = ArrayList<VentaCobradaDto>()
        val c = Cobrador(s, this, { null }, {}, ids, anotar = { anotadas += it }, alCobrarse = p::cobrado)
        abrirYCobrar(c)
        val id = s.cobros.single().id
        p.cerrarHoja()
        ahora += IdsDeTicket.ESPERA_PARA_NEGAR_MS
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals("Todavía no es venta: el servicio dice que no", listOf(id), s.preguntas)
        assertFalse(ids.enDuda())
        assertEquals("El ticket sigue con su Id", id, ids.ticket())

        s.llegan() // el primer cobro seguía en camino y se cobra ahora
        c.cobrar()
        advanceUntilIdle()
        assertEquals("Con el mismo Id, nunca uno nuevo", listOf(id, id), s.cobros.map { it.id })
        assertEquals("Una sola venta", 1, s.ventas.size)
        assertTrue(c.estado.value.cobrada!!.yaCobrada)
        assertTrue(c.estado.value.cobradoExacto)
        assertEquals(Hoja.Cobrado, p.hoja.value)
        assertTrue(venta.value.renglones.isEmpty())
        assertEquals("Se anota una vez", 1, anotadas.size)
        assertTrue(ids.porPreguntar().isEmpty())
    }

    @Test
    fun `tras un no del servicio y con el ticket cambiado, si lo de antes se cobro despues sale solo eso`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply {
            enCamino = 1
            preguntar = ::comoLaRuta
        }
        val ids = ids()
        val c = cobrador(s, ids)
        abrirYCobrar(c)
        val id = s.cobros.single().id
        p.cerrarHoja()
        ahora += IdsDeTicket.ESPERA_PARA_NEGAR_MS
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertFalse(ids.enDuda())

        p.cerrarHoja()
        leer(lapiz) // el cliente agrega otra cosa
        s.llegan()
        abrirYCobrar(c)
        assertEquals("Con el mismo Id", id, s.cobros.last().id)
        assertEquals(1, s.ventas.size)
        assertTrue(c.estado.value.cobrada!!.yaCobrada)
        assertTrue("Se sabe qué entró: lo de la salida con el total que cobró", c.estado.value.cobradoExacto)
        assertEquals("Salió el cuaderno; el lápiz se queda", listOf(lapiz.clave), venta.value.renglones.map { it.codigo })

        // Lo que quedó es otro cobro, con otro Id.
        p.cerrarHoja()
        abrirYCobrar(c)
        assertEquals(2, s.ventas.size)
        assertNotEquals(id, s.cobros.last().id)
        assertTrue(venta.value.renglones.isEmpty())
    }

    @Test
    fun `de lo que el servicio nego se guardan solo las ultimas salidas`() {
        val ids = ids()
        repeat(IdsDeTicket.NEGADAS_GUARDADAS + 5) { i ->
            ids.salio("negado-$i", cobro = true, Contenido(), 100)
            ids.noSeCobro("negado-$i")
        }
        ids.salio("otro", cobro = true, Contenido(), 100)
        val guardado = IdsDeTicket(leer = { disco }, guardar = { true })
        assertEquals(listOf("otro"), guardado.porPreguntar().keys.toList())
        val negadas = JsonDelPos.decodeFromString(IdsGuardados.serializer(), disco!!).sinRespuesta.filter { it.negada }
        assertEquals(IdsDeTicket.NEGADAS_GUARDADAS, negadas.size)
        assertEquals("Las más nuevas", "negado-${IdsDeTicket.NEGADAS_GUARDADAS + 4}", negadas.last().id)
    }

    @Test
    fun `antes de cobrar otro ticket pregunta por el anterior y dice si se cobro`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply {
            sinRespuesta = 1
            preguntar = ::comoLaRuta
        }
        val ids = ids()
        val anotadas = ArrayList<String>()
        val c = Cobrador(s, this, { null }, {}, ids, anotar = { anotadas += it.id }, alCobrarse = p::cobrado)
        abrirYCobrar(c)
        p.cerrarHoja()
        p.empezarOtroTicket()
        leer(lapiz)
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals("El ticket anterior sí se cobró: folio 1 · \$46.00.", c.estado.value.nota)
        assertEquals("Sigue el cobro de ahora", Hoja.Cobrar, p.hoja.value)
        assertEquals("En «Lo que cobré»", listOf(s.cobros[0].id), anotadas)
        c.cobrar()
        advanceUntilIdle()
        assertEquals(2, s.ventas.size)
        assertEquals(listOf(lapiz.clave), s.ventas.values.last().renglones.map { it.codigo })
    }

    @Test
    fun `si ya estaba cobrado con otro contenido sale del ticket solo lo que se cobro`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply { sinRespuesta = 1 } // sin la ruta: el cobro repetido lo resuelve
        val c = cobrador(s, ids())
        abrirYCobrar(c)
        p.cerrarHoja()
        leer(lapiz)
        abrirYCobrar(c)
        assertEquals("El mismo Id", s.cobros[0].id, s.cobros[1].id)
        assertEquals(1, s.ventas.size)
        val cobrada = c.estado.value.cobrada!!
        assertTrue(cobrada.yaCobrada)
        assertEquals(4600L, cobrada.totalCentavos)
        assertTrue(c.estado.value.cobradoExacto)
        assertEquals("El lápiz no entró en esa venta: se queda", listOf(lapiz.clave), venta.value.renglones.map { it.codigo })
    }

    // ---- Una venta que se cobró y la cancelaron en la caja ----

    @Test
    fun `una venta cobrada y cancelada en la caja no se cobra otra vez, no se anota y se dice`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply {
            sinRespuesta = 1
            preguntar = ::comoLaRuta
        }
        val ids = ids()
        val anotadas = ArrayList<VentaCobradaDto>()
        val c = Cobrador(s, this, { null }, {}, ids, anotar = { anotadas += it }, alCobrarse = p::cobrado)
        abrirYCobrar(c)
        val id = s.cobros.single().id
        s.canceladas += id // en la caja vieron la venta y la cancelaron

        p.cerrarHoja()
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals("No se cobró otra vez", 1, s.cobros.size)
        assertTrue(c.estado.value.cobrada!!.cancelada)
        assertEquals("La hoja dice lo que pasó", Hoja.Cobrado, p.hoja.value)
        assertTrue("No cuenta en «Lo que cobré»", anotadas.isEmpty())
        assertTrue("Sale del ticket: volver a cobrarlo es escanearlo otra vez", venta.value.renglones.isEmpty())
        assertTrue(ids.porPreguntar().isEmpty())

        // Si el cliente todavía va a pagar: escanearlo otra vez es otro ticket, con otro Id.
        p.cerrarHoja()
        leer(cuaderno)
        abrirYCobrar(c)
        assertNotEquals(id, s.cobros.last().id)
        assertEquals(2, s.ventas.size)
        assertEquals(1, anotadas.size)
    }

    @Test
    fun `cobrar otra vez una venta que cancelaron en la caja contesta esa, sin cobrar otra ni anotarla`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply { sinRespuesta = 1 } // un POS sin la ruta: se sabe al cobrar con el mismo Id
        val ids = ids()
        val anotadas = ArrayList<VentaCobradaDto>()
        val c = Cobrador(s, this, { null }, {}, ids, anotar = { anotadas += it }, alCobrarse = p::cobrado)
        abrirYCobrar(c)
        val id = s.cobros.single().id
        s.canceladas += id
        p.cerrarHoja()
        abrirYCobrar(c)
        assertEquals("El mismo Id", listOf(id, id), s.cobros.map { it.id })
        assertEquals(1, s.ventas.size)
        val v = c.estado.value.cobrada!!
        assertTrue(v.yaCobrada && v.cancelada)
        assertTrue(anotadas.isEmpty())
        assertEquals(Hoja.Cobrado, p.hoja.value)
        assertTrue(venta.value.renglones.isEmpty())
    }

    @Test
    fun `con un POS que no dice si se cancelo, la venta sale como cobrada y no se cobra otra vez`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply {
            sinRespuesta = 1
            preguntar = ::comoLaRuta
            diceCancelada = false
        }
        val ids = ids()
        val anotadas = ArrayList<VentaCobradaDto>()
        val c = Cobrador(s, this, { null }, {}, ids, anotar = { anotadas += it }, alCobrarse = p::cobrado)
        abrirYCobrar(c)
        val id = s.cobros.single().id
        s.canceladas += id // la cancelaron, pero este POS no lo manda

        p.cerrarHoja()
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals("No se cobró otra vez", 1, s.cobros.size)
        val v = c.estado.value.cobrada!!
        assertTrue("Como cobrada", v.yaCobrada && !v.cancelada)
        assertEquals(Hoja.Cobrado, p.hoja.value)
        assertEquals("Como cualquier cobrada, se anota", 1, anotadas.size)
        assertTrue(venta.value.renglones.isEmpty())
        assertTrue(ids.porPreguntar().isEmpty())
    }

    @Test
    fun `de un ticket anterior cobrado y cancelado en la caja se dice antes de cobrar el siguiente`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply {
            sinRespuesta = 1
            preguntar = ::comoLaRuta
        }
        val ids = ids()
        val anotadas = ArrayList<VentaCobradaDto>()
        val c = Cobrador(s, this, { null }, {}, ids, anotar = { anotadas += it }, alCobrarse = p::cobrado)
        abrirYCobrar(c)
        s.canceladas += s.cobros.single().id
        p.cerrarHoja()
        p.empezarOtroTicket()
        leer(lapiz)
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals("El ticket anterior se cobró con el folio 1 y la cancelaron en la Caja 1.", c.estado.value.nota)
        assertTrue(anotadas.isEmpty())
        assertEquals("El ticket de ahora sigue", listOf(lapiz.clave), venta.value.renglones.map { it.codigo })
        assertTrue(c.estado.value.puedeCobrar)
    }

    // ---- Mandar a una caja ----

    private class Caja : CanalDeMandar {
        val mandadas = ArrayList<SolicitudMandarTicket>()
        var soltar: CompletableDeferred<Unit>? = null

        /** El siguiente envío contesta este error. */
        var error: NoSeMando? = null
        override suspend fun cajasParaMandar() = listOf(CajaParaMandarDto("c2", "Caja 2", "B", recibe = true))
        override suspend fun mandar(solicitud: SolicitudMandarTicket): TicketMandadoDto {
            mandadas += solicitud
            error?.let {
                error = null
                throw it
            }
            soltar?.await()
            return TicketMandadoDto(solicitud.id, solicitud.destino, "Caja 2", solicitud.renglones.size, 1.0, 4600, recibido = true)
        }
    }

    @Test
    fun `lo escaneado mientras se mandaba a una caja se queda en el ticket`() = runTest(hilo) {
        leer(cuaderno)
        val caja = Caja().apply { soltar = CompletableDeferred() }
        val m = Mandador(caja, this, { null }, {}, ids())
        p.abrir(Hoja.Mandar)
        m.cargar()
        advanceUntilIdle()
        m.mandar(venta.value, catalogo, p.impresiones.value, p::mandado)
        advanceUntilIdle()
        assertTrue(m.estado.value.mandando)
        p.cerrarHoja()
        leer(lapiz)
        // Volver a abrir la hoja no corta el envío.
        p.abrir(Hoja.Mandar)
        m.cargar()
        caja.soltar!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, caja.mandadas.size)
        assertEquals(listOf(lapiz.clave), venta.value.renglones.map { it.codigo })
        assertEquals("Enviado a Caja 2 · 1 art. · \$46.00 · queda 1 art. en el ticket", p.aviso.value?.texto)
    }

    // ---- El conteo ----

    private class Contar : CanalDeContar {
        val mandadas = ArrayList<SolicitudMandarConteo>()
        var soltar: CompletableDeferred<Unit>? = null
        override suspend fun cajasParaContar() = listOf(CajaParaContarDto("c2", "Caja 2", "B", recibe = true))
        override suspend fun mandarConteo(solicitud: SolicitudMandarConteo): ConteoMandadoDto {
            mandadas += solicitud
            soltar?.await()
            return ConteoMandadoDto(solicitud.id, solicitud.destino, caja = "Caja 2", estado = "recibida", productos = solicitud.renglones.size)
        }
        override suspend fun conteosMandados() = emptyList<ConteoMandadoDto>()
    }

    @Test
    fun `lo contado mientras se mandaba el conteo se queda y se sigue contando`() = runTest(hilo) {
        p.cambiarModo(ModoApp.CONTEO)
        leer(cuaderno)
        leer(lapiz)
        val canal = Contar().apply { soltar = CompletableDeferred() }
        val c = Contador(canal, this, { null }, {}, IdDeConteo.enMemoria())
        p.abrir(Hoja.MandarConteo)
        c.cargar()
        advanceUntilIdle()
        var aVender = false
        c.mandar(conteo.value, catalogo) { r, mandados -> aVender = p.conteoMandado(Contador.textoMandado(r, mandados.size), mandados) }
        advanceUntilIdle()
        p.cerrarHoja()
        leer(lapiz) // el lápiz otra vez: ahora son 2
        p.abrir(Hoja.MandarConteo)
        c.cargar()
        canal.soltar!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, canal.mandadas.size)
        assertEquals("El lápiz se volvió a contar: se queda completo", listOf(lapiz.clave to 2), conteo.value.renglones.map { it.codigo to it.cantidad })
        assertFalse("Se sigue contando", aVender)
        assertEquals("Conteo mandado a Caja 2 · 2 productos · queda 1 producto por mandar", p.aviso.value?.texto)
    }

    @Test
    fun `el conteo lleva el mismo id en cualquier orden`() {
        val ids = IdDeConteo.enMemoria()
        val lista = ListaLecturas().sumar(cuaderno.clave, Simbologia.EAN_13, 1L, clave = cuaderno.clave).sumar(lapiz.clave, Simbologia.EAN_13, 2L, clave = lapiz.clave)
        val antes = ids.de(renglonesDelConteo(lista, catalogo))
        val subido = lista.subir(lista.renglones.last().id)
        assertNotEquals(lista.renglones.map { it.codigo }, subido.renglones.map { it.codigo })
        assertEquals(antes, ids.de(renglonesDelConteo(subido, catalogo)))
    }

    // ---- Lo que se guarda ----

    @Test
    fun `lo guardado se lee igual y uno danado empieza de cero`() {
        val a = ids()
        val id = a.delTicket(Contenido.de(ListaLecturas().sumar(cuaderno.clave, Simbologia.EAN_13, 1L)))
        a.salio(id, cobro = true, Contenido(), 4600)
        val b = ids()
        assertEquals(id, b.ticket())
        assertTrue(b.enDuda())
        disco = "{no es json"
        val c = ids()
        assertNull(c.ticket())
        assertFalse(c.enDuda())
    }

    @Test
    fun `solo se pregunta en la sucursal donde salio`() {
        var caja: String? = "cel-matriz"
        val ids = IdsDeTicket(leer = { disco }, guardar = { disco = it; true }, caja = { caja }) { "id-${++dados}" }
        val contenido = Contenido.de(ListaLecturas().sumar(cuaderno.clave, Simbologia.EAN_13, 1L))
        val id = ids.delTicket(contenido)
        ids.salio(id, cobro = true, contenido, 4600)
        assertEquals(listOf(id), ids.porPreguntar().keys.toList())
        caja = "cel-sucursal-2"
        assertTrue("En otra sucursal no se pregunta: allá ese Id no existe", ids.porPreguntar().isEmpty())
        ids.vaciado()
        assertNotEquals("Ni se reusa su Id", id, ids.delTicket(contenido))
    }

    // ---- Revisión del PR: el orden en el disco ----

    /** Espera algo que hace otro hilo (el disco), dejando correr lo que vuelve a este. */
    private fun TestScope.esperar(que: String, condicion: () -> Boolean) {
        val hasta = System.currentTimeMillis() + 10_000
        while (true) {
            testScheduler.advanceUntilIdle()
            if (condicion()) return
            check(System.currentTimeMillis() < hasta) { "No pasó a tiempo: $que" }
            Thread.sleep(5)
        }
    }

    /**
     * Si la app se cierra justo cuando se cierra el Id del ticket cobrado, en el disco queda la lista de ese momento y los
     * Ids de antes. El Id se cierra después de que el ticket sin lo cobrado está en el disco: al volver, se pregunta por el
     * cobro (sigue en duda) y no se cobra otra vez. Con la lista y los Ids leídos otra vez del disco, como al abrir la app.
     */
    @Test
    fun `si la app se cierra al cerrar el Id, el ticket ya esta en el disco sin lo cobrado y no se cobra otra vez`() = runTest(hilo) {
        val carpeta = java.nio.file.Files.createTempDirectory("cobro-en-disco").toFile()
        val abiertas = ArrayList<ListasCompartidas>()
        try {
            val archivoIds = java.io.File(carpeta, "ids.json")
            val listaEnDisco = java.io.File(carpeta, "venta.csv")
            // Cada vez que se guardan los Ids: lo que había en el disco justo antes (la lista y los Ids).
            val momentos = ArrayList<Triple<String?, String?, String>>()
            val listas = ListasCompartidas.enCarpeta(carpeta).also { abiertas += it }
            esperar("leer las listas") { listas.cargadas }
            val piso = Piso(listas.venta, listas.conteo, Almacen(), ModoApp.VENTA) { hora }.also { it.cargarCatalogo(catalogo) }
            val ids = IdsDeTicket(
                leer = { archivoIds.takeIf { it.exists() }?.readText() },
                guardar = { texto ->
                    momentos += Triple(listaEnDisco.takeIf { it.exists() }?.readText(), archivoIds.takeIf { it.exists() }?.readText(), texto!!)
                    archivoIds.writeText(texto)
                    true
                },
                reloj = { ahora },
            ) { "id-${++dados}" }
            piso.alVaciarse = ids::vaciado
            val s = Servicio().apply { preguntar = ::comoLaRuta }
            val c = Cobrador(s, this, { null }, {}, ids, alCobrarse = piso::cobrado, ticketEnDisco = { listas.guardarYa(Modo.VENTA) })
            assertTrue(piso.alLeer(cuaderno.clave, Simbologia.EAN_13, ++hora))
            listas.guardarYa(Modo.VENTA)
            val listaAntesDelCobro = listaEnDisco.readText()
            piso.abrir(Hoja.Cobrar)
            c.abrir(listas.venta.value, catalogo, piso.impresiones.value)
            esperar("la cotización") { c.estado.value.cotizacion != null }
            c.cobrar()
            esperar("el cobro") { c.estado.value.cobrada != null && ids.porPreguntar().isEmpty() }
            val id = s.cobros.single().id
            fun guardados(texto: String?) = texto?.let { JsonDelPos.decodeFromString(IdsGuardados.serializer(), it) }
            fun conSuSalida(texto: String?) = guardados(texto)?.sinRespuesta?.any { it.id == id } == true
            val (lista, idsAntes, _) = momentos.single { (_, antes, despues) -> conSuSalida(antes) && !conSuSalida(despues) }
            assertFalse("Al cerrar el Id, el ticket ya estaba en el disco sin el cuaderno", lista.orEmpty().contains(cuaderno.clave))

            /** La app se abre otra vez con [lista] e [idsTexto] en el disco: su lista, sus Ids, la pantalla y el cobro. */
            fun reabrir(nombre: String, lista: String?, idsTexto: String?): Reabierta {
                val dir = java.io.File(carpeta, nombre).apply { mkdirs() }
                lista?.let { java.io.File(dir, "venta.csv").writeText(it) }
                var texto = idsTexto
                val l = ListasCompartidas.enCarpeta(dir).also { abiertas += it }
                esperar("leer las listas en $nombre") { l.cargadas }
                val pantalla = Piso(l.venta, l.conteo, Almacen(), ModoApp.VENTA) { hora }.also { it.cargarCatalogo(catalogo) }
                val i = IdsDeTicket(leer = { texto }, guardar = { texto = it; true }, reloj = { ahora }) { "id-${++dados}" }
                pantalla.alVaciarse = i::vaciado
                assertTrue("Lo cobrado sigue en duda", i.porPreguntar().containsKey(id))
                return Reabierta(l, pantalla, i, Cobrador(s, this, { null }, {}, i, alCobrarse = pantalla::cobrado, ticketEnDisco = { l.guardarYa(Modo.VENTA) }))
            }

            // Se cerró justo cuando el ticket, ya vacío, soltó su Id (antes de escribirse la lista): el disco tiene los Ids sin
            // ticket y, a lo más, la lista de antes del cobro, con el cuaderno. Al abrir «Cobrar», ese renglón tal cual
            // regresa al Id que quedó en duda: «Ya estaba cobrado», sin otra venta.
            val (_, _, sinTicket) = momentos.single { (_, antes, despues) -> guardados(antes)?.ticket == id && guardados(despues)?.ticket == null }
            assertTrue("Todavía en duda", conSuSalida(sinTicket))
            val (listas3, piso3, ids3, c3) = reabrir("sin-ticket", listaAntesDelCobro, sinTicket)
            assertEquals(listOf(cuaderno.clave), listas3.venta.value.renglones.map { it.codigo })
            piso3.abrir(Hoja.Cobrar)
            c3.abrir(listas3.venta.value, catalogo, piso3.impresiones.value)
            esperar("la pregunta") { c3.estado.value.cobrada != null && ids3.porPreguntar().isEmpty() }
            assertTrue("Ya estaba cobrado", c3.estado.value.cobrada!!.yaCobrada)
            assertEquals(Hoja.Cobrado, piso3.hoja.value)
            assertEquals("Sin otra venta", 1, s.ventas.size)
            assertTrue(listas3.venta.value.renglones.isEmpty())

            // Se cerró al cerrar el Id: se abre otra vez con lo que quedó en el disco.
            val (listas2, piso2, ids2, c2) = reabrir("otra", lista, idsAntes)
            assertTrue(piso2.alLeer(lapiz.clave, Simbologia.EAN_13, ++hora))
            piso2.abrir(Hoja.Cobrar)
            c2.abrir(listas2.venta.value, catalogo, piso2.impresiones.value)
            esperar("la cotización otra vez") { c2.estado.value.cotizacion != null }
            assertEquals("El ticket anterior sí se cobró: folio 1 · \$46.00.", c2.estado.value.nota)
            c2.cobrar()
            // El cobro termina al cerrar su Id, después de escribir el ticket: no basta con que la hoja ya diga «cobrada».
            esperar("el segundo cobro") { c2.estado.value.cobrada != null && ids2.porPreguntar().isEmpty() }
            assertEquals("El cuaderno se cobró una sola vez", 1, s.ventas.values.count { v -> v.renglones.any { it.codigo == cuaderno.clave } })
            assertEquals(listOf(listOf(cuaderno.clave), listOf(lapiz.clave)), s.ventas.values.map { v -> v.renglones.map { it.codigo } })
        } finally {
            // El hilo del disco va en orden: pasar por él una vez más deja terminada cualquier escritura de antes. Si no, una
            // que siguiera a medias chocaría con el borrado de la carpeta.
            withContext(NonCancellable) { abiertas.forEach { it.guardarYa(Modo.VENTA) } }
            carpeta.deleteRecursively()
        }
    }

    /** Lo que se vuelve a abrir del disco en la prueba de arriba. */
    private data class Reabierta(val listas: ListasCompartidas, val piso: Piso, val ids: IdsDeTicket, val cobro: Cobrador)

    // ---- 0.5.11: lo que no queda en el disco ----

    /**
     * El almacenamiento falla al guardar el ticket cobrado (sin espacio, un error de Android): el Id no se cierra, sigue en
     * duda, y la lista se vuelve a escribir sola cuando se puede. Si la app se cerrara mientras, al volver se preguntaría
     * por ese cobro en lugar de cobrarlo otra vez. Con la lista en una carpeta de verdad.
     */
    @Test
    fun `si el ticket cobrado no queda en el disco, su Id sigue en duda y la lista se vuelve a escribir`() = runTest(hilo) {
        val carpeta = java.nio.file.Files.createTempDirectory("sin-espacio").toFile()
        // Un archivo donde va la carpeta de las listas: ahí no se puede escribir, como con el almacenamiento lleno.
        val bloqueada = java.io.File(carpeta, "listas").apply { writeText("") }
        val listaEnDisco = java.io.File(bloqueada, "venta.csv")
        val fallas = java.util.concurrent.CopyOnWriteArrayList<String>()
        val listas = ListasCompartidas.enCarpeta(bloqueada, reintentoMs = 20) { texto, _ -> fallas += texto }
        try {
            esperar("leer las listas") { listas.cargadas }
            val piso = Piso(listas.venta, listas.conteo, Almacen(), ModoApp.VENTA) { hora }.also { it.cargarCatalogo(catalogo) }
            val ids = IdsDeTicket(leer = { disco }, guardar = { disco = it; true }, reloj = { ahora }) { "id-${++dados}" }
            piso.alVaciarse = ids::vaciado
            val s = Servicio().apply { preguntar = ::comoLaRuta }
            // Lo que contestó cada escritura del ticket (true: quedó en el disco).
            val escritos = ArrayList<Boolean>()
            val c = Cobrador(s, this, { null }, {}, ids, alCobrarse = piso::cobrado, ticketEnDisco = { listas.guardarYa(Modo.VENTA).also { escritos += it } })

            assertTrue(piso.alLeer(cuaderno.clave, Simbologia.EAN_13, ++hora))
            piso.abrir(Hoja.Cobrar)
            c.abrir(listas.venta.value, catalogo, piso.impresiones.value)
            esperar("la cotización") { c.estado.value.cotizacion != null }
            c.cobrar()
            esperar("el cobro") { c.estado.value.cobrada != null && escritos.size == 1 }
            val id = s.cobros.single().id
            assertEquals("El ticket no quedó en el disco", listOf(false), escritos)
            assertTrue("Quedó en el registro", fallas.isNotEmpty())
            assertTrue("«Cobrado» lo dice", c.estado.value.ticketSinGuardar)
            assertTrue("Su Id sigue en duda", ids.porPreguntar().containsKey(id))
            assertTrue(listas.venta.value.renglones.isEmpty())

            // Otro ticket, todavía sin espacio: aquel ya salió en este proceso, así que no se pregunta por él; se intenta
            // guardar otra vez, sigue en duda y la nota dice por qué.
            piso.cerrarHoja()
            assertTrue(piso.alLeer(lapiz.clave, Simbologia.EAN_13, ++hora))
            piso.abrir(Hoja.Cobrar)
            c.abrir(listas.venta.value, catalogo, piso.impresiones.value)
            esperar("abrir sin espacio") { c.estado.value.cotizacion != null && escritos.size == 2 }
            assertEquals(listOf(false, false), escritos)
            assertTrue("No se preguntó", s.preguntas.isEmpty())
            assertEquals(Cobrador.TICKET_SIN_GUARDAR, c.estado.value.nota)
            assertTrue("Sigue en duda", ids.porPreguntar().containsKey(id))
            assertNotEquals("El ticket que sigue lleva otro Id", id, ids.ticket())

            // Ya hay espacio: la lista se vuelve a escribir sola, sin otro cambio.
            assertTrue(bloqueada.delete())
            esperar("la lista otra vez en el disco") { listaEnDisco.exists() }
            assertEquals(listOf(lapiz.clave), ListaLecturas.deTexto(listaEnDisco.readText()).renglones.map { it.codigo })

            // Al volver a abrir «Cobrar», el ticket ya queda en el disco y el Id se cierra.
            piso.cerrarHoja()
            piso.abrir(Hoja.Cobrar)
            c.abrir(listas.venta.value, catalogo, piso.impresiones.value)
            esperar("abrir con espacio") { c.estado.value.cotizacion != null && escritos.size == 3 }
            assertEquals(listOf(false, false, true), escritos)
            assertNull(c.estado.value.nota)
            assertTrue("Ya no está en duda", ids.porPreguntar().isEmpty())
            assertEquals("El cuaderno se cobró una sola vez", 1, s.ventas.size)
            assertEquals(listOf(lapiz.clave), listas.venta.value.renglones.map { it.codigo })
        } finally {
            withContext(NonCancellable) { listas.guardarYa(Modo.VENTA) }
            carpeta.deleteRecursively()
        }
    }

    /**
     * Un [IdsDeTicket] cuyo disco guarda solo mientras [hayEspacio]. Sin espacio falla como `commit()`: da false, pero su mapa
     * en memoria ([mapa], lo que lee otro en el mismo proceso) se queda con el texto nuevo.
     */
    private fun idsConDisco(hayEspacio: () -> Boolean) =
        IdsDeTicket(
            leer = { mapa },
            guardar = { texto ->
                mapa = texto
                hayEspacio().also { if (it) disco = texto }
            },
            reloj = { ahora },
        ) { "id-${++dados}" }.also { p.alVaciarse = it::vaciado }

    /** Lo que vería otro [IdsDeTicket] del mismo proceso (otra pantalla): lo que quedó en [mapa]. */
    private fun enElMismoProceso() = IdsDeTicket(leer = { mapa }, reloj = { ahora })

    /** Sin espacio para guardar que sale (`commit()` en false): no se cobra, y la hoja dice que no se cobró y cómo seguir. */
    @Test
    fun `sin espacio para guardar que sale el cobro, no se manda y la hoja dice que no se cobro y como seguir`() = runTest(hilo) {
        val ids = idsConDisco { false }
        leer(cuaderno)
        val s = Servicio()
        val c = cobrador(s, ids)
        abrirYCobrar(c)
        assertTrue("No se mandó", s.cobros.isEmpty())
        val error = c.estado.value.error!!
        assertEquals(Cobrador.SIN_DISCO, error)
        assertTrue("Dice que no se cobró", error.startsWith("No se cobró"))
        assertTrue("Y cómo seguir", error.contains("Libera espacio") && error.contains("cóbralo en la caja"))
        assertFalse(c.estado.value.cobrando)
        assertNull(c.estado.value.cobrada)
        assertTrue("Nada en duda: no salió", ids.porPreguntar().isEmpty())
        assertNull("Nada en el disco", disco)
        assertTrue("Ni en lo que lee otra pantalla del mismo proceso", enElMismoProceso().porPreguntar().isEmpty())
        assertEquals("El ticket se queda como estaba", listOf(cuaderno.clave), venta.value.renglones.map { it.codigo })
    }

    /** Lo mismo al mandar a una caja, que usa los mismos Ids: no se manda, y el envío dice cómo seguir. */
    @Test
    fun `sin espacio para guardar que sale el ticket a una caja, no se manda y dice como seguir`() = runTest(hilo) {
        var hayEspacio = false
        val ids = idsConDisco { hayEspacio }
        leer(cuaderno)
        val caja = Caja()
        val m = Mandador(caja, this, { null }, {}, ids)
        p.abrir(Hoja.Mandar)
        m.cargar()
        advanceUntilIdle()
        m.mandar(venta.value, catalogo, p.impresiones.value, p::mandado)
        advanceUntilIdle()
        assertTrue("No se mandó", caja.mandadas.isEmpty())
        val error = m.estado.value.error!!
        assertEquals(Mandador.SIN_DISCO, error)
        assertTrue(error.startsWith("No se mandó") && error.contains("Libera espacio") && error.contains("cóbralo en la caja"))
        assertFalse(m.estado.value.mandando)
        assertTrue(ids.porPreguntar().isEmpty())
        assertTrue(enElMismoProceso().porPreguntar().isEmpty())
        assertEquals(listOf(cuaderno.clave), venta.value.renglones.map { it.codigo })
        // Con espacio otra vez, sale normal y una sola vez.
        hayEspacio = true
        m.mandar(venta.value, catalogo, p.impresiones.value, p::mandado)
        advanceUntilIdle()
        assertEquals(1, caja.mandadas.size)
        assertTrue(venta.value.renglones.isEmpty())
    }

    /** El ticket no se queda atorado: liberado el espacio, el siguiente intento cobra normal, una sola vez, sin preguntas. */
    @Test
    fun `con espacio otra vez, el ticket que no salio se cobra normal y una sola vez`() = runTest(hilo) {
        var hayEspacio = false
        val ids = idsConDisco { hayEspacio }
        leer(cuaderno)
        val s = Servicio().apply { preguntar = ::comoLaRuta }
        val c = cobrador(s, ids)
        abrirYCobrar(c)
        assertEquals(Cobrador.SIN_DISCO, c.estado.value.error)
        assertTrue(enElMismoProceso().porPreguntar().isEmpty())
        hayEspacio = true
        // Como el cajero: vuelve a tocar «Cobrar» (la hoja se vuelve a abrir) y cobra.
        p.cerrarHoja()
        abrirYCobrar(c)
        assertTrue("No había nada que preguntar", s.preguntas.isEmpty())
        assertEquals(1, s.cobros.size)
        assertEquals(1, s.ventas.size)
        assertNotNull(c.estado.value.cobrada)
        assertNull(c.estado.value.error)
        assertTrue(venta.value.renglones.isEmpty())
        assertTrue("Y su Id se cerró", ids.porPreguntar().isEmpty())
    }

    /**
     * Se cobró, el ticket sin lo cobrado no quedó en el disco y la app se cerró. Al abrir, el ticket de antes toma su Id en
     * duda en cuanto se lee ([IdsDeTicket.ligarAlAbrir], como `EscanerViewModel`). Aunque luego se toque (el siguiente
     * cliente lleva lo mismo), al abrir «Cobrar» sale lo ya cobrado por su número y se cobra solo lo nuevo.
     */
    @Test
    fun `tras cerrarse la app con el ticket cobrado sin guardar, aunque se toque se cobra solo lo nuevo`() = runTest(hilo) {
        val carpeta = java.nio.file.Files.createTempDirectory("ticket-sin-guardar").toFile()
        // Un directorio donde va el temporal de la lista: ahí no se puede escribir, como con el almacenamiento lleno.
        val bloqueo = java.io.File(carpeta, "venta.csv.tmp")
        val abiertas = ArrayList<ListasCompartidas>()
        try {
            val listas = ListasCompartidas.enCarpeta(carpeta, reintentoMs = 20) { _, _ -> }.also { abiertas += it }
            esperar("leer las listas") { listas.cargadas }
            val piso = Piso(listas.venta, listas.conteo, Almacen(), ModoApp.VENTA) { hora }.also { it.cargarCatalogo(catalogo) }
            var idsEnDisco: String? = null
            val ids = IdsDeTicket(leer = { idsEnDisco }, guardar = { idsEnDisco = it; true }, reloj = { ahora }) { "id-${++dados}" }
            piso.alVaciarse = ids::vaciado
            val s = Servicio().apply { preguntar = ::comoLaRuta }
            val c = Cobrador(s, this, { null }, {}, ids, alCobrarse = piso::cobrado, ticketEnDisco = { listas.guardarYa(Modo.VENTA) })
            assertTrue(piso.alLeer(cuaderno.clave, Simbologia.EAN_13, ++hora))
            assertTrue("El ticket ya está en el disco", listas.guardarYa(Modo.VENTA))
            bloqueo.mkdirs()
            piso.abrir(Hoja.Cobrar)
            c.abrir(listas.venta.value, catalogo, piso.impresiones.value)
            esperar("la cotización") { c.estado.value.cotizacion != null }
            c.cobrar()
            esperar("el cobro sin guardar") { c.estado.value.ticketSinGuardar }
            assertNotNull(c.estado.value.cobrada)
            // La app se cierra aquí: en el disco quedan el ticket de antes del cobro y los Ids con ese cobro en duda.
            val listaEnDisco = java.io.File(carpeta, "venta.csv").readText()
            assertTrue(listaEnDisco.contains(cuaderno.clave))
            var idsOtra = idsEnDisco

            // Se abre otra vez con lo del disco y, como la app, el ticket recién leído toma su Id.
            val otra = java.io.File(carpeta, "otra").apply { mkdirs() }
            java.io.File(otra, "venta.csv").writeText(listaEnDisco)
            val listas2 = ListasCompartidas.enCarpeta(otra).also { abiertas += it }
            esperar("leer las listas otra vez") { listas2.cargadas }
            val ids2 = IdsDeTicket(leer = { idsOtra }, guardar = { idsOtra = it; true }, reloj = { ahora }) { "id-${++dados}" }
            ids2.ligarAlAbrir(Contenido.de(listas2.venta.value))
            val piso2 = Piso(listas2.venta, listas2.conteo, Almacen(), ModoApp.VENTA) { hora }.also { it.cargarCatalogo(catalogo) }
            piso2.alVaciarse = ids2::vaciado
            // El siguiente cliente lleva otro cuaderno: el renglón cambia.
            assertTrue(piso2.alLeer(cuaderno.clave, Simbologia.EAN_13, ++hora))
            assertEquals(1, listas2.venta.value.renglones.size)
            assertEquals(2, listas2.venta.value.total)
            val c2 = Cobrador(s, this, { null }, {}, ids2, alCobrarse = piso2::cobrado, ticketEnDisco = { listas2.guardarYa(Modo.VENTA) })
            piso2.abrir(Hoja.Cobrar)
            c2.abrir(listas2.venta.value, catalogo, piso2.impresiones.value)
            esperar("la pregunta") { c2.estado.value.cobrada != null && ids2.porPreguntar().isEmpty() }
            assertTrue("Ya estaba cobrado", c2.estado.value.cobrada!!.yaCobrada)
            assertEquals("Sale lo ya cobrado; queda el nuevo", 1, listas2.venta.value.total)

            // Se cobra lo que queda.
            piso2.cerrarHoja()
            piso2.abrir(Hoja.Cobrar)
            c2.abrir(listas2.venta.value, catalogo, piso2.impresiones.value)
            esperar("la cotización del nuevo") { c2.estado.value.cotizacion != null }
            c2.cobrar()
            esperar("el cobro del nuevo") { c2.estado.value.cobrada?.yaCobrada == false && ids2.porPreguntar().isEmpty() }
            assertEquals(2, s.ventas.size)
            val cuadernos = s.ventas.values.sumOf { v -> v.renglones.filter { it.codigo == cuaderno.clave }.sumOf { it.cantidadMilesimas } }
            assertEquals("Dos cuadernos, cada uno cobrado una vez", 2_000L, cuadernos)
        } finally {
            bloqueo.delete()
            withContext(NonCancellable) { abiertas.forEach { it.guardarYa(Modo.VENTA) } }
            carpeta.deleteRecursively()
        }
    }

    /** Al preguntar por un cobro sin respuesta, ya estaba cobrado, pero el ticket sin lo cobrado no queda en el disco. */
    @Test
    fun `si al preguntar por un cobro ya hecho el ticket no queda en el disco, su Id sigue en duda`() = runTest(hilo) {
        leer(cuaderno)
        val ids = ids()
        val s = Servicio().apply { preguntar = ::comoLaRuta; sinRespuesta = 1 }
        abrirYCobrar(cobrador(s, ids))
        val id = s.cobros.single().id
        assertTrue(ids.porPreguntar().containsKey(id))
        var hayEspacio = false
        val c = Cobrador(s, this, { null }, {}, ids, alCobrarse = p::cobrado, ticketEnDisco = { hayEspacio })
        p.cerrarHoja()
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo, p.impresiones.value)
        advanceUntilIdle()
        assertTrue(c.estado.value.cobrada!!.yaCobrada)
        assertTrue("«Cobrado» lo dice", c.estado.value.ticketSinGuardar)
        assertTrue("Sigue en duda", ids.porPreguntar().containsKey(id))
        assertTrue("En este proceso ya salió", ids.yaQuitado(id))
        assertEquals(1, s.preguntas.size)
        // Con espacio, al abrir «Cobrar» otra vez se guarda y se cierra, sin volver a preguntar.
        hayEspacio = true
        p.cerrarHoja()
        leer(lapiz)
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo, p.impresiones.value)
        advanceUntilIdle()
        assertEquals(1, s.preguntas.size)
        assertTrue(ids.porPreguntar().isEmpty())
        assertEquals(listOf(lapiz.clave), venta.value.renglones.map { it.codigo })
    }

    @Test
    fun `al abrir, el ticket que trae tal cual lo que salio en duda toma su Id, aunque tenga mas de un dia`() {
        val ids = ids()
        leer(cuaderno)
        val contenido = Contenido.de(venta.value)
        val id = ids.delTicket(contenido)
        ids.salio(id, cobro = true, contenido, 4600)
        ids.vaciado()
        ahora += IdsDeTicket.PLAZO_MS + 60_000
        val otra = IdsDeTicket(leer = { disco }, guardar = { disco = it; true }, reloj = { ahora }) { "id-${++dados}" }
        otra.ligarAlAbrir(Contenido())
        assertNull("Un ticket vacío no toma Id", otra.ticket())
        otra.ligarAlAbrir(contenido)
        assertEquals(id, otra.ticket())
        assertEquals("Lo del ticket de ahora no se suelta al día", listOf(id), otra.porPreguntar().keys.toList())
        // Un ticket que ya tiene Id no cambia.
        val nuevo = IdsDeTicket(leer = { null }, guardar = { true }) { "otro" }.apply { delTicket(Contenido()) }
        nuevo.ligarAlAbrir(contenido)
        assertEquals("otro", nuevo.ticket())
    }

    /**
     * Sin guardar el ticket tras cobrar y sin cerrar la app: lo escaneado mientras se cobraba se queda y se cobra aparte. Lo
     * cobrado ya salió del ticket en este proceso: no se pregunta por su Id ni se vuelve a quitar nada.
     */
    @Test
    fun `sin guardar el ticket tras cobrar, lo escaneado mientras se cobraba no se quita otra vez y se cobra aparte`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply { preguntar = ::comoLaRuta; soltar = CompletableDeferred() }
        val c = Cobrador(s, this, { null }, {}, ids(), alCobrarse = p::cobrado, ticketEnDisco = { false })
        abrirYCobrar(c)
        assertTrue(c.estado.value.cobrando)
        p.cerrarHoja()
        leer(cuaderno)
        s.soltar!!.complete(Unit)
        advanceUntilIdle()
        assertTrue(c.estado.value.ticketSinGuardar)
        assertEquals("Queda la pieza que no entró", 1, venta.value.total)
        s.soltar = null
        p.cerrarHoja()
        abrirYCobrar(c)
        assertTrue("No se preguntó por lo que ya salió", s.preguntas.isEmpty())
        assertEquals(2, s.ventas.size)
        assertNotEquals(s.cobros[0].id, s.cobros[1].id)
        val cuadernos = s.ventas.values.sumOf { v -> v.renglones.filter { it.codigo == cuaderno.clave }.sumOf { it.cantidadMilesimas } }
        assertEquals("Cada pieza, cobrada una vez", 2_000L, cuadernos)
        assertTrue(venta.value.renglones.isEmpty())
    }

    @Test
    fun `una lista que no quedo en el disco se escribe en cuanto cambia, sin esperar el reintento`() = runTest(hilo) {
        val carpeta = java.nio.file.Files.createTempDirectory("reintento").toFile()
        val bloqueo = java.io.File(carpeta, "venta.csv.tmp")
        val fallas = java.util.concurrent.CopyOnWriteArrayList<String>()
        val listas = ListasCompartidas.enCarpeta(carpeta, reintentoMs = 60_000) { texto, _ -> fallas += texto }
        try {
            esperar("leer las listas") { listas.cargadas }
            bloqueo.mkdirs()
            listas.venta.update { it.sumar(cuaderno.clave, Simbologia.EAN_13, ++hora) }
            esperar("el primer intento") { fallas.isNotEmpty() }
            // Ya se puede escribir, pero el reintento tardaría un minuto: un cambio nuevo corta la espera.
            bloqueo.delete()
            listas.venta.update { it.sumar(lapiz.clave, Simbologia.EAN_13, ++hora) }
            val enDisco = java.io.File(carpeta, "venta.csv")
            esperar("la lista nueva en el disco") { enDisco.exists() && enDisco.readText().contains(lapiz.clave) }
            assertTrue(enDisco.readText().contains(cuaderno.clave))
        } finally {
            bloqueo.delete()
            withContext(NonCancellable) { listas.guardarYa(Modo.VENTA) }
            carpeta.deleteRecursively()
        }
    }

    @Test
    fun `si el ticket mandado no queda en el disco, su Id sigue en duda`() = runTest(hilo) {
        val ids = ids()
        leer(cuaderno)
        val caja = Caja()
        val m = Mandador(caja, this, { null }, {}, ids, ticketEnDisco = { false })
        p.abrir(Hoja.Mandar)
        m.cargar()
        advanceUntilIdle()
        m.mandar(venta.value, catalogo, p.impresiones.value, p::mandado)
        advanceUntilIdle()
        assertEquals(1, caja.mandadas.size)
        assertTrue(venta.value.renglones.isEmpty())
        val id = caja.mandadas.single().id
        assertEquals("En el disco sigue en duda", listOf(id), ids.porPreguntar().keys.toList())
        assertTrue("En este proceso ya salió", ids.yaQuitado(id))
        assertNull("El ticket que sigue lleva otro Id", ids.ticket())
    }

    // ---- Revisión del PR: otra sucursal ----

    @Test
    fun `cambiar de sucursal con el ticket en duda y sin vaciarlo no lleva su Id ni borra la duda de la primera`() = runTest(hilo) {
        var caja: String? = "cel-matriz"
        val ids = ids { caja }
        leer(cuaderno)
        val matriz = Servicio().apply {
            sinRespuesta = 1
            preguntar = ::comoLaRuta
        }
        abrirYCobrar(cobrador(matriz, ids))
        val enMatriz = matriz.cobros.single().id
        assertTrue(ids.enDuda())
        p.cerrarHoja()

        // Ajustes › La conexión › «Usar esta»: la otra sucursal, con el mismo ticket.
        caja = "cel-sucursal-2"
        assertFalse("Allá el ticket no está en duda: no tiene Id todavía", ids.enDuda())
        val otra = Servicio().apply { preguntar = ::comoLaRuta }
        val enLaOtra = cobrador(otra, ids)
        p.abrir(Hoja.Cobrar)
        enLaOtra.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals(Cobrador.EN_DUDA_EN_OTRA_SUCURSAL, enLaOtra.estado.value.nota)
        assertTrue("Allá no se pregunta por lo de aquí", otra.preguntas.isEmpty())
        enLaOtra.cobrar()
        advanceUntilIdle()
        assertNotEquals("El Id no viaja a la otra sucursal", enMatriz, otra.cobros.single().id)

        // De regreso: la duda de la primera sigue, y al preguntar se sabe que también se cobró aquí.
        caja = "cel-matriz"
        assertEquals(listOf(enMatriz), ids.porPreguntar().keys.toList())
        p.cerrarHoja()
        leer(lapiz)
        val deRegreso = cobrador(matriz, ids)
        p.abrir(Hoja.Cobrar)
        deRegreso.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals("El ticket anterior sí se cobró: folio 1 · \$46.00.", deRegreso.estado.value.nota)
    }

    // ---- Revisión del PR: la hora de lo que salió ----

    @Test
    fun `lo que salio hace mas de un dia ya no se pregunta ni se avisa, y se suelta`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply { sinRespuesta = 1 } // un POS sin la ruta, como el de la tienda hoy
        val ids = ids()
        val c = cobrador(s, ids)
        abrirYCobrar(c)
        p.cerrarHoja()
        p.empezarOtroTicket()
        leer(lapiz)
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals("No se sabe si se cobró el ticket anterior: revísalo en las ventas del día de la caja.", c.estado.value.nota)

        ahora += IdsDeTicket.PLAZO_MS
        s.preguntas.clear()
        p.cerrarHoja()
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertNull("Pasado un día ya no se avisa", c.estado.value.nota)
        assertTrue("Ni se pregunta", s.preguntas.isEmpty())
        assertTrue("Y se soltó del disco", JsonDelPos.decodeFromString(IdsGuardados.serializer(), disco!!).sinRespuesta.isEmpty())
    }

    @Test
    fun `un no del servicio sobre un cobro recien salido todavia no cuenta, y si ese cobro entra despues se dice`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply {
            enCamino = 1
            preguntar = ::comoLaRuta
        }
        val ids = ids()
        val c = cobrador(s, ids)
        abrirYCobrar(c)
        p.cerrarHoja()
        p.empezarOtroTicket()
        leer(lapiz)
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals("Dice que no, pero ese cobro acaba de salir", "No se sabe si se cobró el ticket anterior: revísalo en las ventas del día de la caja.", c.estado.value.nota)
        assertEquals("Sigue por preguntar", 1, ids.porPreguntar().size)

        s.llegan() // aquel cobro seguía en camino y entra ahora
        p.cerrarHoja()
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals("El ticket anterior sí se cobró: folio 1 · \$46.00.", c.estado.value.nota)
        assertEquals(2, s.preguntas.size)
    }

    // ---- Revisión del PR: lo que se dice ----

    @Test
    fun `un error sin codigo al cobrar ensena lo que dijo el servicio y que no se sabe si se cobro`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply { error = NoSeMando("La venta no se pudo guardar.", http = 400) }
        val ids = ids()
        val c = cobrador(s, ids)
        abrirYCobrar(c)
        assertEquals("La venta no se pudo guardar. ${Cobrador.EN_DUDA}", c.estado.value.error)
        assertTrue("Sigue en duda, con su Id", ids.enDuda())
    }

    @Test
    fun `si algo de lo cobrado ya no esta tal cual en el ticket, Cobrado pide revisarlo con el cliente`() = runTest(hilo) {
        leer(cuaderno)
        leer(lapiz)
        val s = Servicio().apply { sinRespuesta = 1 }
        val c = cobrador(s, ids())
        abrirYCobrar(c)
        p.cerrarHoja()
        // Se quita el cuaderno y se vuelve a escanear: otro renglón, aunque sea el mismo producto.
        p.quitar(venta.value.renglones.first { it.codigo == cuaderno.clave }.id)
        leer(cuaderno)
        abrirYCobrar(c)
        assertTrue(c.estado.value.cobrada!!.yaCobrada)
        assertEquals("El cuaderno nuevo se queda", listOf(cuaderno.clave), venta.value.renglones.map { it.codigo })
        assertFalse("No se sabe qué de lo que queda ya entró: se revisa con el cliente", c.estado.value.cobradoExacto)
        assertEquals(1, s.ventas.size)
    }

    // ---- Revisión del PR: el ticket que se vacía ----

    @Test
    fun `el ticket avisa cada vez que se vacia, por cualquier camino, y solo entonces`() = runTest(hilo) {
        var vaciados = 0
        p.alVaciarse = { vaciados++ }
        leer(cuaderno)
        leer(lapiz)
        p.quitar(venta.value.renglones.first().id)
        assertEquals("Quitar uno de dos no lo vacía", 0, vaciados)
        p.quitar(venta.value.renglones.single().id)
        assertEquals("Deslizar el último", 1, vaciados)
        leer(cuaderno)
        p.menosUno(venta.value.renglones.single().id)
        assertEquals("Uno menos al que tenía uno", 2, vaciados)
        leer(cuaderno)
        p.conCantidad(venta.value.renglones.single().id, 0)
        assertEquals("Cantidad cero", 3, vaciados)
        leer(cuaderno)
        p.empezarOtroTicket()
        assertEquals("Empezar otro ticket", 4, vaciados)
        p.cambiarModo(ModoApp.CONTEO)
        leer(cuaderno)
        p.quitar(conteo.value.renglones.single().id)
        assertEquals("El conteo no es el ticket", 4, vaciados)
    }

    @Test
    fun `vaciar el ticket y escanear enseguida ya es otro ticket, con otro Id`() = runTest(hilo) {
        val ids = ids()
        leer(cuaderno)
        val primero = ids.delTicket(Contenido.de(venta.value))
        p.empezarOtroTicket()
        leer(cuaderno) // enseguida: nadie alcanza a ver la lista vacía
        assertNotEquals(primero, ids.delTicket(Contenido.de(venta.value)))
    }

    // ---- Revisión del PR: las pruebas que faltaban ----

    @Test
    fun `con salidas del mismo Id que no se distinguen por el total no se sabe que entro`() {
        val venta = VentaCobradaDto(id = "t", totalCentavos = 4600)
        val a = Salida("t", 1, cobro = false, Contenido(listOf(Pieza(1, cuaderno.clave, 1))))
        val b = Salida("t", 2, cobro = false, Contenido(listOf(Pieza(2, lapiz.clave, 1))))
        val lo = LoCobrado.de(venta, listOf(a, b))
        assertFalse(lo.exacto)
        assertTrue("Sale solo lo que está en las dos: nada", lo.contenido.vacio)
        assertEquals("Pudo entrar cualquiera", 2, lo.pudoEntrar.piezas.size)
    }

    @Test
    fun `de un ticket anterior ya vaciado solo sale el renglon tal cual, no otro que tomo su numero`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply {
            sinRespuesta = 1
            preguntar = ::comoLaRuta
        }
        val c = cobrador(s, ids())
        abrirYCobrar(c)
        p.cerrarHoja()
        p.empezarOtroTicket()
        // La lista empezó de nuevo (la app se cerró): el cuaderno escaneado otra vez toma el mismo número, con otra hora.
        venta.value = ListaLecturas()
        leer(cuaderno)
        val ahoraEnElTicket = venta.value.renglones.single()
        val salio = JsonDelPos.decodeFromString(IdsGuardados.serializer(), disco!!).sinRespuesta.single().contenido.piezas.single()
        assertEquals("El mismo número de renglón", salio.renglon, ahoraEnElTicket.id)
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals("El ticket anterior sí se cobró: folio 1 · \$46.00.", c.estado.value.nota)
        assertEquals("El cuaderno de ahora se queda", listOf(ahoraEnElTicket), venta.value.renglones)
    }

    @Test
    fun `un rechazo con su codigo solo saca de la duda su propia salida`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply { noLlegan = 1 }
        val ids = ids()
        val c = cobrador(s, ids)
        abrirYCobrar(c)
        val id = s.cobros.single().id
        p.cerrarHoja()
        s.error = NoSeMando("El total cambió: revisa el total y vuelve a cobrar.", codigo = "total-distinto", http = 409)
        abrirYCobrar(c)
        assertEquals("Con el mismo Id", listOf(id, id), s.cobros.map { it.id })
        assertTrue("El primer cobro sigue en duda", ids.enDuda())
        assertEquals(1, ids.porPreguntar().getValue(id).size)
    }

    @Test
    fun `mandar a una caja un ticket que ya se cobro lo dice, y Cobrar lo encuentra`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply {
            sinRespuesta = 1
            preguntar = ::comoLaRuta
        }
        val ids = ids()
        val c = cobrador(s, ids)
        abrirYCobrar(c)
        val id = s.cobros.single().id
        p.cerrarHoja()
        val caja = Caja().apply { error = NoSeMando("Ese ticket ya se cobró.", codigo = "ya-cobrado", http = 409) }
        val m = Mandador(caja, this, { null }, {}, ids)
        p.abrir(Hoja.Mandar)
        m.cargar()
        advanceUntilIdle()
        m.mandar(venta.value, catalogo, p.impresiones.value, p::mandado)
        advanceUntilIdle()
        assertEquals("Con el mismo Id", id, caja.mandadas.single().id)
        assertEquals("Ese ticket ya se cobró. Ábrelo en «Cobrar» para ver qué se cobró.", m.estado.value.error)
        assertEquals("Sigue en el ticket", listOf(cuaderno.clave), venta.value.renglones.map { it.codigo })
        assertTrue("El cobro de antes sigue en duda", ids.enDuda())
        p.cerrarHoja()
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals(Hoja.Cobrado, p.hoja.value)
        assertTrue(venta.value.renglones.isEmpty())
        assertEquals("No se cobró otra vez", 1, s.cobros.size)
    }

    @Test
    fun `si el ticket cambia mientras se pregunta por su Id, al contestar sale solo lo cobrado`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio().apply {
            sinRespuesta = 1
            preguntar = ::comoLaRuta
        }
        val c = cobrador(s, ids())
        abrirYCobrar(c)
        p.cerrarHoja()
        s.soltarPregunta = CompletableDeferred()
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        p.cerrarHoja()
        leer(lapiz) // mientras la pregunta no contesta
        s.soltarPregunta!!.complete(Unit)
        advanceUntilIdle()
        assertTrue(c.estado.value.cobrada!!.yaCobrada)
        assertTrue(c.estado.value.cobradoExacto)
        assertEquals("Salió el cuaderno; el lápiz se queda", listOf(lapiz.clave), venta.value.renglones.map { it.codigo })
        assertEquals(1, s.cobros.size)
    }

    @Test
    fun `una venta mandada a una caja y cobrada alla no entra en Lo que cobre`() = runTest(hilo) {
        leer(cuaderno)
        val ids = ids()
        // Se mandó a una caja y no contestó; la caja la cobró con ese Id.
        val caja = Caja().apply { error = NoSeMando("No contestó la caja principal.", sinRed = true) }
        val m = Mandador(caja, this, { null }, {}, ids)
        p.abrir(Hoja.Mandar)
        m.cargar()
        advanceUntilIdle()
        m.mandar(venta.value, catalogo, p.impresiones.value, p::mandado)
        advanceUntilIdle()
        val id = caja.mandadas.single().id
        val s = Servicio().apply { preguntar = ::comoLaRuta }
        s.ventas[id] = SolicitudCobrar(id, renglonesParaMandar(venta.value, catalogo), emptyList(), caja = "c1", totalVisto = 4600)
        val anotadas = ArrayList<VentaCobradaDto>()
        val c = Cobrador(s, this, { null }, {}, ids, anotar = { anotadas += it }, alCobrarse = p::cobrado)
        p.cerrarHoja()
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals(Hoja.Cobrado, p.hoja.value)
        assertTrue("No la cobró el celular", anotadas.isEmpty())
    }

    @Test
    fun `A5-06 en piloto solo efectivo no deja elegir tarjeta ni transferencia y cobra en efectivo`() = runTest(hilo) {
        leer(cuaderno)
        val s = Servicio()
        val c = Cobrador(s, this, { null }, {}, ids(), alCobrarse = p::cobrado, soloEfectivoDeLaTienda = { true })
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertTrue(c.estado.value.soloEfectivo)
        c.elegirForma(FormaDePago.TARJETA)
        assertEquals(FormaDePago.EFECTIVO, c.estado.value.forma)
        c.elegirForma(FormaDePago.TRANSFERENCIA)
        assertEquals(FormaDePago.EFECTIVO, c.estado.value.forma)
        c.cobrar()
        advanceUntilIdle()
        assertEquals(FormaDePago.EFECTIVO.numero, s.cobros.single().cobros.single().forma)
    }

    @Test
    fun `R1 si cerrar falla al guardar en disco tras cobrar, no pierde la salida ni reutiliza el Id en el renglon que quedo`() = runTest(hilo) {
        leer(cuaderno)
        var puedeEscribir = true
        val ids = IdsDeTicket(
            leer = { disco },
            guardar = { t ->
                if (!puedeEscribir) false
                else {
                    disco = t
                    true
                }
            },
            caja = { "c1" },
            reloj = { ahora },
        )
        val s = Servicio().apply {
            soltar = CompletableDeferred()
            preguntar = ::comoLaRuta
        }
        val c = cobrador(s, ids)
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        c.cobrar()
        advanceUntilIdle()
        val idCobrado = s.cobros.single().id

        // Mientras se cobra se escanea otro producto (lápiz), y falla commit() al intentar cerrar el Id cobrado.
        p.cerrarHoja()
        leer(lapiz)
        puedeEscribir = false
        s.soltar!!.complete(Unit)
        advanceUntilIdle()

        assertTrue("Se cobró el cuaderno y el lápiz sigue", listOf(lapiz.clave) == venta.value.renglones.map { it.codigo })
        assertTrue("Cobrado avisa que no quedó guardado", c.estado.value.ticketSinGuardar)
        assertTrue("El Id cobrado sigue marcado en quitados", ids.yaQuitado(idCobrado))

        // En disco no se perdió la salida pendiente y el lápiz que quedó toma un Id nuevo sin borrarse al reabrir Cobrar.
        val guardadoEnDisco = JsonDelPos.decodeFromString(IdsGuardados.serializer(), disco!!)
        assertEquals(1, guardadoEnDisco.sinRespuesta.size)
        val idDelLapiz = ids.delTicket(Contenido.de(venta.value))
        org.junit.Assert.assertNotEquals("El lápiz no hereda el Id ya cobrado", idCobrado, idDelLapiz)

        // Al recuperarse el disco y abrir Cobrar de nuevo, cierra la duda pendiente sin borrar el lápiz.
        puedeEscribir = true
        p.abrir(Hoja.Cobrar)
        c.abrir(venta.value, catalogo)
        advanceUntilIdle()
        assertEquals(listOf(lapiz.clave), venta.value.renglones.map { it.codigo })
        assertFalse("Ya pudo cerrar el Id pendiente", ids.yaQuitado(idCobrado))
        assertTrue(JsonDelPos.decodeFromString(IdsGuardados.serializer(), disco!!).sinRespuesta.isEmpty())
    }

    @Test
    fun `R2 al arrancar en frio ligarAlAbrir corre antes de exponer la lista aunque entre otro escaneo enseguida`() = runTest(hilo) {
        val carpeta = java.nio.file.Files.createTempDirectory("listas-r2").toFile()
        var previa: ListasCompartidas? = null
        var reabiertas: ListasCompartidas? = null
        try {
            previa = ListasCompartidas.enCarpeta(carpeta) { _, _ -> }
            previa.esperarCarga()
            previa.venta.value = ListaLecturas().agregarDelCatalogo(cuaderno.clave, 1L)
            assertTrue(previa.guardarYa(Modo.VENTA))

            val ids = IdsDeTicket(leer = { disco }, guardar = { disco = it; true }, caja = { "c1" }, reloj = { ahora })
            val idEnDuda = ids.delTicket(Contenido.de(previa.venta.value))
            ids.salio(idEnDuda, cobro = true, Contenido.de(previa.venta.value), 4600)
            // En disco quedó la lista de venta con el cuaderno, pero sin ticket activo guardado.
            ids.sinTicketEnDisco(idEnDuda)
            assertNull(ids.ticket())

            reabiertas = ListasCompartidas.enCarpeta(carpeta) { _, _ -> }
            // Simula otro escaneo entrando apenas inicia el arranque en frío.
            reabiertas.venta.update { it.agregarDelCatalogo(lapiz.clave, 2L) }
            reabiertas.alAbrirVenta { guardada -> ids.ligarAlAbrir(Contenido.de(guardada)) }
            reabiertas.esperarCarga()

            assertEquals("Quedó ligado al Id de la salida en duda aunque entró el lápiz", idEnDuda, ids.ticket())
            assertEquals(2, reabiertas.venta.value.renglones.size)
        } finally {
            withContext(NonCancellable) {
                reabiertas?.guardarYa(Modo.VENTA)
                previa?.guardarYa(Modo.VENTA)
            }
            carpeta.deleteRecursively()
        }
    }
}
