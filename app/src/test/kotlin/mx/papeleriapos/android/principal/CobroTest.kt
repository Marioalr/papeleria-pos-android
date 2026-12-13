package mx.papeleriapos.android.principal

import mx.papeleriapos.android.caja.SolicitudImprimir
import mx.papeleriapos.android.caja.ImpresionPosibleDto
import mx.papeleriapos.android.caja.ImpresionDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import mx.papeleriapos.android.caja.CajaParaMandarDto
import mx.papeleriapos.android.caja.CanalDeCobrar
import mx.papeleriapos.android.caja.CobroHechoDto
import mx.papeleriapos.android.caja.CotizacionDto
import mx.papeleriapos.android.caja.NoSeMando
import mx.papeleriapos.android.caja.SolicitudCobrar
import mx.papeleriapos.android.caja.SolicitudCotizar
import mx.papeleriapos.android.caja.VentaCobradaDto
import mx.papeleriapos.android.catalogo.CatalogoDeProductos
import mx.papeleriapos.android.catalogo.Escala
import mx.papeleriapos.android.catalogo.Producto
import mx.papeleriapos.android.lista.ListaLecturas
import mx.papeleriapos.android.impresiones.ImpresionesDelTicket
import mx.papeleriapos.escaner.nucleo.Simbologia
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Cobrar en el celular (docs/celular-como-caja.md del POS, paso 10): el efectivo exacto, lo que viaja y lo que pasa cuando no se puede. */
@OptIn(ExperimentalCoroutinesApi::class)
class CobroTest {
    private val cuaderno = Producto("7509990100019", "Cuaderno profesional cuadro chico 100 hojas", "Escolar", listOf(Escala(1, 4600)), 8.0)
    private val lapiz = Producto("7509990100026", "Lápiz HB No. 2", "Escolar", listOf(Escala(1, 550)), 140.0)
    private val catalogo = CatalogoDeProductos(listOf(cuaderno, lapiz))

    /** Un cuaderno y un lápiz: $51.50, también en efectivo (desde el 2026-12-05 se cobra exacto). */
    private fun ticket() = ListaLecturas()
        .sumar(cuaderno.clave, Simbologia.EAN_13, 1L, clave = cuaderno.clave)
        .sumar(lapiz.clave, Simbologia.EAN_13, 2L, clave = lapiz.clave)

    private val caja1 = CajaParaMandarDto("c1", "Caja 1", "A", recibe = true, turnoAbierto = true)
    private val caja2 = CajaParaMandarDto("c2", "Caja 2", "B", recibe = false, turnoAbierto = true)
    private val sinTurno = CajaParaMandarDto("c3", "Caja 3", "C", recibe = false, turnoAbierto = false)

    private class Canal(var cajas: List<CajaParaMandarDto>) : CanalDeCobrar {
        var total = 5150L

        /** Un POS anterior al 2026-12-05, que todavía cobra el efectivo al peso ($51.50 → $52). */
        var alPeso = false
        private val efectivo: Long get() = if (alPeso) ((total + 50) / 100) * 100 else total
        var falla: NoSeMando? = null
        var fallaAlCobrar: NoSeMando? = null
        val cotizadas = ArrayList<SolicitudCotizar>()
        val cobradas = ArrayList<SolicitudCobrar>()

        override suspend fun cajasParaMandar(): List<CajaParaMandarDto> = cajas

        override suspend fun cotizar(solicitud: SolicitudCotizar): CotizacionDto {
            falla?.let { throw it }
            cotizadas.add(solicitud)
            return CotizacionDto(renglones = solicitud.renglones.size, articulos = 2.0, totalCentavos = total, efectivoCentavos = efectivo, redondeoCentavos = efectivo - total)
        }

        override suspend fun cobrar(solicitud: SolicitudCobrar): VentaCobradaDto {
            cobradas.add(solicitud)
            fallaAlCobrar?.let { throw it }
            val c = solicitud.cobros.single()
            return VentaCobradaDto(
                id = solicitud.id, folio = "A-000001", cajaId = solicitud.caja.orEmpty(), caja = "Caja 1", cajero = "Encargado de prueba",
                renglones = solicitud.renglones.size, articulos = 2.0, totalCentavos = total,
                cobradoCentavos = if (c.forma == 0) efectivo else total, recibidoCentavos = c.montoCentavos,
                cambioCentavos = if (c.forma == 0) c.montoCentavos - efectivo else 0,
                cobros = listOf(CobroHechoDto(c.forma, if (c.forma == 0) efectivo else total, c.montoCentavos, if (c.forma == 0) c.montoCentavos - efectivo else 0, c.referencia)),
            )
        }
    }

    private val hilo = StandardTestDispatcher()

    @Before
    fun preparar() = Dispatchers.setMain(hilo)

    @After
    fun limpiar() = Dispatchers.resetMain()

    private fun TestScope.cobrador(canal: Canal, ultima: String? = null, guardadas: MutableList<String> = ArrayList()): Cobrador {
        var n = 0
        return Cobrador(canal, this, { ultima }, { guardadas.add(it) }, IdsDeTicket { "id-${++n}" })
    }

    // ---- El efectivo, exacto como en el POS ----

    @Test
    fun `con un POS de antes que todavia cobra al peso, manda su cotizacion`() = runTest(hilo) {
        val canal = Canal(listOf(caja1)).apply { alPeso = true }
        val c = cobrador(canal)
        c.abrir(ticket(), catalogo)
        assertEquals("Mientras contesta, el total de la copia, exacto", 5150L, c.estado.value.aCobrar)
        advanceUntilIdle()
        val e = c.estado.value
        assertEquals(5200L, e.aCobrar)
        assertEquals(50L, e.redondeo)
        assertTrue(e.puedeCobrar)
        c.recibir(5_150)
        assertEquals("Lo que pide ese POS manda: con el exacto faltan 50 centavos", 50L, c.estado.value.falta)
        assertFalse(c.estado.value.puedeCobrar)
    }

    @Test
    fun `los billetes sugeridos son los tres que siguen a lo que se cobra`() {
        assertEquals(listOf(20_000L, 50_000L, 100_000L), Efectivo.sugeridos(15_900))
        assertEquals(listOf(2_000L, 5_000L, 10_000L), Efectivo.sugeridos(1_500))
        assertEquals("El billete exacto no se sugiere: para eso está «Exacto»", listOf(50_000L, 100_000L), Efectivo.sugeridos(20_000))
        assertTrue(Efectivo.sugeridos(150_000).isEmpty())
    }

    // ---- Al abrir ----

    @Test
    fun `al abrir ensena el total de la copia y luego el del servicio, con la unica caja con turno`() = runTest(hilo) {
        val canal = Canal(listOf(caja1, sinTurno))
        val c = cobrador(canal)
        c.abrir(ticket(), catalogo)
        var e = c.estado.value
        assertEquals("Mientras contesta, el de la copia", 5150L, e.total)
        assertEquals("En efectivo, exacto: sin redondeo al peso", 5150L, e.aCobrar)
        assertTrue(e.cargando)
        assertFalse("Sin la cotización no se cobra", e.puedeCobrar)
        advanceUntilIdle()
        e = c.estado.value
        assertEquals(5150L, e.cotizacion!!.totalCentavos)
        assertEquals("c1", e.cajaDelCobro!!.id)
        assertEquals(5150L, e.aCobrar)
        assertEquals(0L, e.redondeo)
        assertEquals("Efectivo y exacto ya elegidos: casi siempre es tocar «Cobrar»", 0L, e.cambio)
        assertTrue(e.puedeCobrar)
        // Lo que se cotiza: los mismos renglones que se cobran, sin precios y sin cobros.
        val cotizada = canal.cotizadas.single()
        assertEquals(listOf(1000L, 1000L), cotizada.renglones.map { it.cantidadMilesimas })
        assertNull(cotizada.cobros)
    }

    @Test
    fun `sin ninguna caja con turno lo dice y no cobra`() = runTest(hilo) {
        val c = cobrador(Canal(listOf(sinTurno)))
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertEquals(SIN_TURNO_PARA_COBRAR, c.estado.value.error)
        assertFalse(c.estado.value.puedeCobrar)
    }

    @Test
    fun `con dos cajas con turno hay que elegir, y la del ultimo cobro ya viene elegida`() = runTest(hilo) {
        val sinUltima = cobrador(Canal(listOf(caja1, caja2)))
        sinUltima.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertNull(sinUltima.estado.value.cajaDelCobro)
        assertFalse(sinUltima.estado.value.puedeCobrar)
        sinUltima.elegirCaja("c2")
        assertEquals("c2", sinUltima.estado.value.cajaDelCobro!!.id)
        assertTrue(sinUltima.estado.value.puedeCobrar)

        val conUltima = cobrador(Canal(listOf(caja1, caja2)), ultima = "c2")
        conUltima.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertEquals("c2", conUltima.estado.value.cajaDelCobro!!.id)
    }

    @Test
    fun `sin red al abrir lo dice y con volver a intentar se recupera`() = runTest(hilo) {
        val canal = Canal(listOf(caja1)).apply { falla = NoSeMando("No contestó la caja principal.", sinRed = true) }
        val c = cobrador(canal)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertEquals("No contestó la caja principal.", c.estado.value.error)
        assertFalse(c.estado.value.puedeCobrar)
        canal.falla = null
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertNull(c.estado.value.error)
        assertTrue(c.estado.value.puedeCobrar)
    }

    @Test
    fun `un pos anterior al cobro dice que hay que actualizarlo`() = runTest(hilo) {
        val canal = Canal(listOf(caja1)).apply { falla = NoSeMando("No está.", http = 404) }
        val c = cobrador(canal)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertEquals(POS_SIN_COBRO, c.estado.value.error)
    }

    // ---- Cobrar ----

    @Test
    fun `en efectivo viaja lo que entrego el cliente, la caja, el total visto y un Id nuevo`() = runTest(hilo) {
        val canal = Canal(listOf(caja1))
        val guardadas = ArrayList<String>()
        val c = cobrador(canal, guardadas = guardadas)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        c.recibir(10_000)
        assertEquals("El cambio, con centavos", 4850L, c.estado.value.cambio)
        var cobrada: VentaCobradaDto? = null
        c.cobrar { cobrada = it }
        assertTrue(c.estado.value.cobrando)
        advanceUntilIdle()
        val s = canal.cobradas.single()
        assertEquals("id-1", s.id)
        assertEquals("c1", s.caja)
        assertEquals("El exacto que se enseñó: si el del servicio es otro, no cobra", 5150L, s.totalVisto)
        // Sin sesión en el celular, cobra el cajero del turno: ningún id de persona en lo que viaja (el servicio lo rechazaría, 403).
        val json = mx.papeleriapos.android.caja.JsonDelPos.encodeToString(SolicitudCobrar.serializer(), s)
        assertFalse(json, "cajeroId" in json || "usuarioId" in json)
        assertEquals(listOf(0 to 10_000L), s.cobros.map { it.forma to it.montoCentavos })
        assertEquals(4850L, cobrada!!.cambioCentavos)
        assertEquals("A-000001", c.estado.value.cobrada!!.folio)
        assertEquals(listOf("c1"), guardadas)
        assertEquals("efectivo", Cobrador.comoPago(cobrada!!))
    }

    @Test
    fun `si faltan pesos no cobra`() = runTest(hilo) {
        val canal = Canal(listOf(caja1))
        val c = cobrador(canal)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        c.recibir(5_000)
        assertEquals(150L, c.estado.value.falta)
        assertFalse(c.estado.value.puedeCobrar)
        c.cobrar { }
        advanceUntilIdle()
        assertTrue(canal.cobradas.isEmpty())
        // De vuelta a exacto.
        c.recibir(null)
        assertTrue(c.estado.value.puedeCobrar)
    }

    @Test
    fun `tarjeta y transferencia van exactas, sin redondeo, y la tarjeta con su referencia`() = runTest(hilo) {
        val canal = Canal(listOf(caja1))
        val c = cobrador(canal)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        c.elegirForma(FormaDePago.TARJETA)
        assertEquals("Exacto, sin redondear", 5150L, c.estado.value.aCobrar)
        assertEquals(0L, c.estado.value.redondeo)
        c.referencia("  4321 ")
        c.cobrar { }
        advanceUntilIdle()
        val tarjeta = canal.cobradas.single().cobros.single()
        assertEquals(Triple(1, 5150L, "4321"), Triple(tarjeta.forma, tarjeta.montoCentavos, tarjeta.referencia))

        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        c.elegirForma(FormaDePago.TRANSFERENCIA)
        var cobrada: VentaCobradaDto? = null
        c.cobrar { cobrada = it }
        advanceUntilIdle()
        val transferencia = canal.cobradas.last().cobros.single()
        assertEquals(Triple(2, 5150L, null), Triple(transferencia.forma, transferencia.montoCentavos, transferencia.referencia))
        assertEquals("transferencia, por verificar", Cobrador.comoPago(cobrada!!))
        assertEquals("Otro ticket, otro Id", "id-2", canal.cobradas.last().id)
    }

    @Test
    fun `si se perdio la respuesta, cobrar otra vez lleva el mismo Id y no cobra dos veces`() = runTest(hilo) {
        val canal = Canal(listOf(caja1)).apply { fallaAlCobrar = NoSeMando("No contestó la caja principal.", sinRed = true) }
        val c = cobrador(canal)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        var veces = 0
        c.cobrar { veces++ }
        advanceUntilIdle()
        assertTrue(c.estado.value.error!!, c.estado.value.error!!.contains("no se cobra dos veces"))
        assertEquals(0, veces)
        assertFalse(c.estado.value.cobrando)
        canal.fallaAlCobrar = null
        c.cobrar { veces++ }
        advanceUntilIdle()
        assertEquals(listOf("id-1", "id-1"), canal.cobradas.map { it.id })
        assertEquals(1, veces)
    }

    @Test
    fun `si el total del servicio es otro no cobra, lo dice y ensena el nuevo`() = runTest(hilo) {
        val canal = Canal(listOf(caja1))
        val c = cobrador(canal)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        // Entre la cotización y el cobro cambió un precio en la caja principal.
        canal.total = 9000
        canal.fallaAlCobrar = NoSeMando("El total cambió: ahora es \$90.00 (el celular decía \$51.50). Revísalo con el cliente y vuelve a cobrar.", codigo = "total-distinto", http = 409)
        var veces = 0
        c.cobrar { veces++ }
        advanceUntilIdle()
        assertEquals(0, veces)
        assertTrue(c.estado.value.error!!.startsWith("El total cambió"))
        assertEquals("Se cotizó otra vez", 9000L, c.estado.value.total)
        assertEquals(2, canal.cotizadas.size)
        // Con el total nuevo a la vista, ahora sí.
        canal.fallaAlCobrar = null
        c.cobrar { veces++ }
        advanceUntilIdle()
        assertEquals(9000L, canal.cobradas.last().totalVisto)
        assertEquals(1, veces)
    }

    @Test
    fun `el mismo ticket mandado y luego cobrado lleva el mismo Id`() = runTest(hilo) {
        var n = 0
        val ids = IdsDeTicket { "id-${++n}" }
        val alMandar = ids.delTicket(Contenido.de(ticket()))
        val canal = Canal(listOf(caja1))
        val c = Cobrador(canal, this, { null }, {}, ids)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        c.cobrar { }
        advanceUntilIdle()
        assertEquals(alMandar, canal.cobradas.single().id)
        // Ya cobrado, el siguiente ticket (aunque traiga lo mismo) es otro.
        assertEquals("id-2", ids.delTicket(Contenido.de(ticket())))
    }

    // ---- Imprimir el ticket ----

    @Test
    fun `la casilla de imprimir sale como diga ajustes, se cambia por venta y viaja con el cobro`() = runTest(hilo) {
        val canal = Canal(listOf(caja1))
        var deFabrica = true
        val c = Cobrador(canal, this, { null }, {}, IdsDeTicket(), imprimirDeFabrica = { deFabrica })
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertTrue("De fábrica, marcada", c.estado.value.imprimir)
        c.cobrar { }
        advanceUntilIdle()
        assertEquals(true, canal.cobradas.last().imprimir)
        // En esta venta no quiere ticket: solo esta.
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        c.imprimir(false)
        c.cobrar { }
        advanceUntilIdle()
        assertEquals(false, canal.cobradas.last().imprimir)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertTrue("La siguiente venta vuelve a lo de Ajustes", c.estado.value.imprimir)
        // Con el ajuste apagado, sale sin marcar.
        deFabrica = false
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertFalse(c.estado.value.imprimir)
    }

    @Test
    fun `al volver a intentar tras un error la casilla se queda como se dejo`() = runTest(hilo) {
        val canal = Canal(listOf(caja1)).apply { falla = NoSeMando("No contestó la caja principal.", sinRed = true) }
        val c = cobrador(canal)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        c.imprimir(false)
        canal.falla = null
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertFalse(c.estado.value.imprimir)
    }

    // ---- El ticket: dónde sale, qué pasó y pedirlo después (paso 11 del POS) ----

    private class CanalConTicket(cajas: List<CajaParaMandarDto>, var alCobrar: ImpresionDto?, var despues: ImpresionDto? = null, var fallaAlImprimir: NoSeMando? = null) : CanalDeCobrar {
        private val base = Canal(cajas)
        val pedidas = ArrayList<Pair<String, String>>()
        val cobradas get() = base.cobradas
        override suspend fun cajasParaMandar() = base.cajasParaMandar()
        override suspend fun cotizar(solicitud: SolicitudCotizar) = base.cotizar(solicitud)
        override suspend fun cobrar(solicitud: SolicitudCobrar) = base.cobrar(solicitud).copy(impresion = alCobrar)
        override suspend fun imprimir(ventaId: String, solicitud: SolicitudImprimir): ImpresionDto {
            pedidas.add(ventaId to solicitud.id)
            fallaAlImprimir?.let { throw it }
            return despues!!
        }
    }

    @Test
    fun `si la caja no puede imprimir, la casilla no cuenta y el cobro no pide el ticket`() = runTest(hilo) {
        val apagada = caja1.copy(impresion = ImpresionPosibleDto(puede = false, codigo = "apagado", mensaje = "Está apagado «Imprimir lo que cobra el celular»: se prende en la caja, en Configuración › Ticket."))
        val canal = CanalConTicket(listOf(apagada), alCobrar = ImpresionDto("no-pedida", mensaje = "No se pidió imprimir el ticket."))
        val c = Cobrador(canal, this, { null }, {}, IdsDeTicket())
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertTrue("La casilla sigue como diga Ajustes", c.estado.value.imprimir)
        assertFalse(c.estado.value.pideTicket)
        c.cobrar { }
        advanceUntilIdle()
        assertEquals(false, canal.cobradas.single().imprimir)
        assertEquals("no-pedida", c.estado.value.impresion!!.estado)
    }

    @Test
    fun `cobrado sabe que paso con el ticket y lo pide otra vez con un Id nuevo cada vez`() = runTest(hilo) {
        val puede = caja1.copy(impresion = ImpresionPosibleDto(puede = true, por = "red", mensaje = "Sale en la impresora de la Caja 1."))
        val sinPapel = ImpresionDto("no-impreso", "sin-papel", "Se acabó el papel de la impresora de la Caja 1: pon papel y pídelo otra vez.")
        val canal = CanalConTicket(listOf(puede), alCobrar = sinPapel, despues = sinPapel)
        val c = Cobrador(canal, this, { null }, {}, IdsDeTicket { "venta-1" })
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertTrue(c.estado.value.pideTicket)
        c.cobrar { }
        advanceUntilIdle()
        assertEquals(true, canal.cobradas.single().imprimir)
        assertEquals("El cobro no falla por el ticket: se cobró y dice que no salió", "sin-papel", c.estado.value.impresion!!.codigo)
        // Pusieron papel: otra vez. Sigue sin salir, y luego sale.
        var n = 0
        c.imprimirTicket { "peticion-${++n}" }
        assertTrue(c.estado.value.imprimiendo)
        advanceUntilIdle()
        canal.despues = ImpresionDto("impreso", mensaje = "Salió en la impresora de la Caja 1.", salio = true)
        c.imprimirTicket { "peticion-${++n}" }
        advanceUntilIdle()
        assertEquals(listOf("venta-1" to "peticion-1", "venta-1" to "peticion-2"), canal.pedidas)
        assertTrue(c.estado.value.impresion!!.salio)
        assertFalse(c.estado.value.imprimiendo)
        // Sin red al pedirlo: lo dice y lo de antes se queda.
        canal.fallaAlImprimir = NoSeMando("No contestó la caja principal.", sinRed = true)
        c.imprimirTicket()
        advanceUntilIdle()
        assertEquals("No contestó la caja principal.", c.estado.value.errorDeImpresion)
        assertTrue(c.estado.value.impresion!!.salio)
    }

    // ---- Otra sucursal enlazada (0.5.5) ----

    @Test
    fun `sin red al abrir se ofrece cambiar de sucursal, pero no si el servicio contesto`() = runTest(hilo) {
        val canal = Canal(listOf(caja1)).apply { falla = NoSeMando("No contestó la caja principal.", sinRed = true) }
        val c = cobrador(canal)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertTrue(c.estado.value.otraSucursal)
        canal.falla = NoSeMando("El usuario no tiene permiso.")
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertFalse("Contestó: es la caja principal de aquí", c.estado.value.otraSucursal)
    }

    @Test
    fun `un cobro sin respuesta no ofrece cambiar de sucursal hasta que se sepa, porque alla se cobraria dos veces`() = runTest(hilo) {
        val canal = Canal(listOf(caja1)).apply { fallaAlCobrar = NoSeMando("No contestó la caja principal.", sinRed = true) }
        val ids = IdsDeTicket()
        val c = Cobrador(canal, this, { null }, {}, ids)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        c.cobrar {}
        advanceUntilIdle()
        assertFalse(c.estado.value.otraSucursal)
        // «Volver a intentar» y tampoco contesta: el mismo ticket sigue en duda.
        canal.falla = NoSeMando("No contestó la caja principal.", sinRed = true)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertFalse("El mismo ticket, en duda", c.estado.value.otraSucursal)
        // Se quitó el lápiz: sigue siendo ese ticket (su Id no depende de lo que lleva; auditoría 2, A5-01), en duda.
        c.abrir(ListaLecturas().sumar(cuaderno.clave, Simbologia.EAN_13, 1L, clave = cuaderno.clave), catalogo)
        advanceUntilIdle()
        assertFalse(c.estado.value.otraSucursal)
        // Vaciado, el que sigue es otro (escaneado después, con su hora): ese nunca salió.
        ids.vaciado()
        c.abrir(ListaLecturas().sumar(cuaderno.clave, Simbologia.EAN_13, 5L, clave = cuaderno.clave), catalogo)
        advanceUntilIdle()
        assertTrue(c.estado.value.otraSucursal)
    }

    // ---- Lo que cobré (0.5.7) ----

    @Test
    fun `lo cobrado se anota y lo que no se cobro no`() = runTest(hilo) {
        val anotadas = ArrayList<String>()
        val canal = Canal(listOf(caja1)).apply { fallaAlCobrar = NoSeMando("No contestó la caja principal.", sinRed = true) }
        var n = 0
        val c = Cobrador(canal, this, { null }, {}, IdsDeTicket { "id-${++n}" }, anotar = { anotadas.add(it.id) })
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        c.cobrar {}
        advanceUntilIdle()
        assertTrue("Sin respuesta no se sabe si se cobró: no se anota", anotadas.isEmpty())
        canal.fallaAlCobrar = null
        c.cobrar {}
        advanceUntilIdle()
        assertEquals(listOf("id-1"), anotadas)
    }

    @Test
    fun `un POS viejo que rechaza mas de 200 renglones muestra un aviso claro`() = runTest(hilo) {
        val canal = Canal(listOf(caja1)).apply {
            falla = NoSeMando("El ticket tiene demasiados productos (máximo 200).", codigo = "demasiados")
        }
        val c = cobrador(canal)
        c.abrir(ticket(), catalogo)
        advanceUntilIdle()
        assertTrue(c.estado.value.error!!.contains("200 renglones"))
        assertTrue(c.estado.value.error!!.contains("mándalo a una caja"))
    }
}
