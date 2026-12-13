package mx.papeleriapos.android.caja

import org.junit.Assert.assertNull
import org.junit.Assert.fail
import mx.papeleriapos.android.principal.totalDe
import mx.papeleriapos.android.principal.renglonesParaMandar
import mx.papeleriapos.android.principal.Cobrador
import mx.papeleriapos.android.lista.ListaLecturas
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import mx.papeleriapos.android.copia.Copia
import mx.papeleriapos.android.copia.ProductosDeLaCopia
import mx.papeleriapos.escaner.nucleo.Simbologia
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Contra un servicio del POS de verdad (docs/pruebas.md, «La conexión con el POS»): solo corre con `POS_URL`
 * (`POS_URL=http://127.0.0.1:5080 POS_USUARIO=dueno POS_PIN=3333 ./gradlew :app:testDebugUnitTest --tests '*ContraElPos*'`),
 * contra la base ficticia, nunca contra la tienda. Desde la red cifrada todo va por TLS en la misma IP, en `POS_PUERTO_CIFRADO`
 * (o el HTTP + 2: 5082). Da de alta una caja nueva cada vez (serie libre) y revisa que lo que
 * contesta el POS se entienda tal cual: el alta, el paquete, los productos y los cambios.
 */
class ContraElPosTest {
    private val url = System.getenv("POS_URL")
    private val usuario = System.getenv("POS_USUARIO") ?: "dueno"
    private val pin = System.getenv("POS_PIN") ?: "3333"

    @Test
    fun `el alta, el paquete y los cambios se entienden tal cual`() = runBlocking {
        assumeTrue("Sin POS_URL no corre", url != null)
        val cliente = ClienteCaja()
        // Por TLS (auditoría 2, A6-12), con la llave del certificado que se vio: el alta ya solo va cifrada.
        val direccion = cliente.cifradaDe(RedLocal.direccionDe(url!!)!!)
        val estado = cliente.estado(direccion)
        assertEquals(Conexion.SERVICIO, estado.servicio)
        assertFalse(estado.tiendaNueva)
        val sucursales = cliente.opcionesDeAlta(direccion, usuario, pin)
        assertTrue(sucursales.isNotEmpty())
        val sucursal = sucursales[0]
        val serie = Conexion.seriePropuesta(sucursal.cajas)
        val alta = cliente.darDeAlta(direccion, SolicitudAltaCaja(usuario, pin, sucursal.id, null, "Celular de prueba", serie, "Prueba JVM"))
        assertTrue(alta.llave.isNotBlank())
        assertNotNull("El servicio manda su llave pública", alta.llaveDelServicio)
        assertEquals(serie, alta.caja.serie)

        // El latido con la llave (el alta sube la versión del catálogo: la copia trae la caja nueva).
        val latido = cliente.estado(direccion, alta.llave, alta.caja.id)
        assertTrue(latido.versionDatos >= estado.versionDatos)

        val paquete = cliente.paquete(direccion, alta.llave, alta.caja.id)
        val copia = Copia.dePaquete(paquete, System.currentTimeMillis())
        println("Paquete: ${copia.productos.size} productos, ${copia.codigos.size} códigos, ${copia.marcas.size} marcas, ${copia.sinonimos.size} sinónimos, ${copia.promociones.size} promociones, versión ${copia.version}, formato ${copia.formato}")
        assertTrue(copia.productos.isNotEmpty())
        assertTrue(copia.codigos.isNotEmpty())
        assertEquals(alta.caja.id.lowercase(), copia.caja.id.lowercase())
        assertFalse(copia.desactualizada(latido.versionDatos, latido.versionExistencias, latido.base, latido.formatoCopia))

        val desde = System.nanoTime()
        val productos = ProductosDeLaCopia.armar(copia)
        println("Productos armados en ${(System.nanoTime() - desde) / 1_000_000} ms: ${productos.tamano} (variantes ${productos.variantes})")
        val conCodigo = copia.codigos.first { it.codigo.length == 13 && it.codigo.all(Char::isDigit) }
        val p = productos.porLectura(conCodigo.codigo, Simbologia.EAN_13)
        assertTrue("Lo que el POS encuentra por código, la copia también (o es de varios)", p != null || productos.deVarios(conCodigo.codigo, Simbologia.EAN_13))
        // Lo que contesta el POS por código, con la misma regla, da el mismo producto.
        if (p != null) {
            val texto = productos.buscar(p.nombre.split(' ').take(2).joinToString(" "))
            assertTrue(texto.isNotEmpty())
        }

        val cambios = cliente.cambios(direccion, alta.llave, copia)
        println("Cambios: paqueteCompleto=${cambios.paqueteCompleto}, versión ${cambios.version}, ${cambios.productos.size} productos")
        assertEquals(null, cambios.paqueteCompleto)
        assertEquals(copia.version, cambios.version)
        val igual = copia.aplicar(cambios, System.currentTimeMillis())
        assertEquals(copia.productos.size, igual.productos.size)

        // Mandar a la caja (POS con la rama celular/mandar-a-la-caja): las cajas se entienden y, sin una caja con la venta
        // abierta, mandar dice por qué, en español, con su código.
        val cajas = cliente.paraMandar(direccion, alta.llave, alta.caja.id)
        println("Cajas para mandar: ${cajas.map { "${it.nombre} (recibe=${it.recibe})" }}")
        assertTrue(cajas.none { it.id.equals(alta.caja.id, ignoreCase = true) })
        cajas.firstOrNull { !it.recibe }?.let { apagada ->
            val p0 = copia.productos.first()
            val e = runCatching {
                cliente.mandar(direccion, alta.llave, alta.caja.id, SolicitudMandarTicket(java.util.UUID.randomUUID().toString(), apagada.id, listOf(RenglonMandado(p0.varianteId, null, null, 1000))))
            }.exceptionOrNull() as ErrorDelPos
            assertEquals("caja-no-recibe", e.codigo)
        }

        // La identidad, como si hubiera cambiado de IP: la versión 2, por TLS (la llave del alta ya es de la forma nueva).
        val reto = Identidad.nuevoReto()
        val sinLlave = Direccion(direccion.ip, direccion.puerto)
        val identidad = cliente.identidadDos(sinLlave, alta.caja.id, reto)
        assertEquals(
            "El servicio prueba quién es",
            Identidad.ResultadoDos.Probo(alta.llaveDelServicio!!),
            Identidad.revisarDos(identidad.respuesta, identidad.llaveVista, alta.llave, alta.llaveDelServicio, alta.caja.id, reto, sinLlave),
        )
    }

    /**
     * Cobrar en el celular (docs/celular-como-caja.md del POS, paso 10), contra el servicio de verdad. Necesita una caja con
     * turno abierto en la base de prueba (ese documento dice cómo abrirlo con curl); sin él, no corre.
     */
    @Test
    fun `cotizar y cobrar se entienden tal cual y el total de la copia es el del servicio`() = runBlocking {
        assumeTrue("Sin POS_URL no corre", url != null)
        val cliente = ClienteCaja()
        // Por TLS (auditoría 2, A6-12), con la llave del certificado que se vio: el alta ya solo va cifrada.
        val direccion = cliente.cifradaDe(RedLocal.direccionDe(url!!)!!)
        val sucursal = cliente.opcionesDeAlta(direccion, usuario, pin)[0]
        val alta = cliente.darDeAlta(direccion, SolicitudAltaCaja(usuario, pin, sucursal.id, null, "Celular de prueba", Conexion.seriePropuesta(sucursal.cajas), "Prueba JVM"))
        val celular = alta.caja.id
        val cajas = cliente.paraMandar(direccion, alta.llave, celular)
        val conTurno = cajas.filter { it.turnoAbierto }
        println("Cajas: " + cajas.joinToString { "${it.nombre} (turno ${it.turnoAbierto}, recibe ${it.recibe})" })
        assumeTrue("Sin una caja con turno abierto no se puede cobrar", conTurno.isNotEmpty())

        // El ticket, armado como en la app: tres de un producto de la copia y un artículo común de $35.50.
        val copia = Copia.dePaquete(cliente.paquete(direccion, alta.llave, celular), System.currentTimeMillis())
        val productos = ProductosDeLaCopia.armar(copia)
        val producto = productos.productos.first { it.cobro != null && it.base == null && it.precio in 100..50_000 && it.promocion == null }
        var ticket = ListaLecturas().agregarDelCatalogo(producto.clave, 1L, cantidad = 3).agregarComun(3550, 2L)
        val renglones = renglonesParaMandar(ticket, productos)
        val local = totalDe(ticket, productos)

        val cotizacion = cliente.cotizar(direccion, alta.llave, celular, SolicitudCotizar(renglones))
        println("Cotización: total ${cotizacion.totalCentavos}, efectivo ${cotizacion.efectivoCentavos}, redondeo ${cotizacion.redondeoCentavos}; la copia dice $local")
        assertEquals("El total que enseña la app con su copia es el del servicio", cotizacion.totalCentavos, local)
        assertEquals("El efectivo va exacto, sin redondeo al peso (2026-12-05)", cotizacion.totalCentavos, cotizacion.efectivoCentavos)
        assertEquals(0L, cotizacion.redondeoCentavos)
        assertEquals(listOf(false, true), cotizacion.lineas.map { it.articuloComun })
        assertEquals(4.0, cotizacion.articulos, 0.0)

        // Con el total que no es, no cobra: lo dice y no pasa nada.
        val id = UUID.randomUUID().toString()
        val recibido = cotizacion.efectivoCentavos + 5_000
        try {
            cliente.cobrar(direccion, alta.llave, celular, SolicitudCobrar(id, renglones, listOf(CobroPedido(0, recibido)), caja = conTurno[0].id, totalVisto = local + 100))
            fail("Con otro total no debió cobrar")
        } catch (e: ErrorDelPos) {
            assertEquals("total-distinto", e.codigo)
            println("Total distinto: ${e.message}")
        }

        // En efectivo, con $50 de más: el cambio.
        val solicitud = SolicitudCobrar(id, renglones, listOf(CobroPedido(0, recibido)), caja = conTurno[0].id, totalVisto = local, imprimir = true)
        val venta = cliente.cobrar(direccion, alta.llave, celular, solicitud)
        println("Cobrado: folio ${venta.folio} en ${venta.caja}, cajero ${venta.cajero}, cobrado ${venta.cobradoCentavos}, cambio ${venta.cambioCentavos}")
        assertTrue(venta.folio.isNotBlank())
        assertEquals(conTurno[0].nombre, venta.caja)
        assertEquals(cotizacion.totalCentavos, venta.totalCentavos)
        assertEquals(cotizacion.efectivoCentavos, venta.cobradoCentavos)
        assertEquals(5_000L, venta.cambioCentavos)
        assertFalse(venta.yaCobrada)
        assertEquals("efectivo", Cobrador.comoPago(venta))

        // El ticket (paso 11): las cajas dicen si pueden imprimirlo, el cobro dice qué pasó y se puede pedir después.
        println("Impresión posible: ${conTurno[0].impresion}; al cobrar: ${venta.impresion}")
        if (venta.impresion != null) {
            assertNotNull("Con un POS que imprime, cada caja dice si puede", conTurno[0].impresion)
            assertTrue(venta.impresion!!.estado in setOf("impreso", "en-camino", "no-pedida", "no-impreso"))
            val despues = cliente.imprimirVenta(direccion, alta.llave, celular, venta.id, SolicitudImprimir(UUID.randomUUID().toString()))
            println("Pedido después: ${despues.estado} ${despues.codigo}: ${despues.mensaje}")
            assertTrue(despues.mensaje.isNotBlank())
        }

        // El mismo Id otra vez (se perdió la respuesta): la misma venta, sin cobrar dos veces.
        val otraVez = cliente.cobrar(direccion, alta.llave, celular, solicitud)
        assertTrue(otraVez.yaCobrada)
        assertEquals(venta.folio, otraVez.folio)

        // Con tarjeta, exacto y con su referencia; es otro ticket, con otro Id y otro folio.
        ticket = ListaLecturas().agregarDelCatalogo(producto.clave, 3L)
        val deTarjeta = renglonesParaMandar(ticket, productos)
        val exacto = totalDe(ticket, productos)
        val conTarjeta = cliente.cobrar(
            direccion, alta.llave, celular,
            SolicitudCobrar(UUID.randomUUID().toString(), deTarjeta, listOf(CobroPedido(1, exacto, "4321")), caja = conTurno[0].id, totalVisto = exacto),
        )
        println("Con tarjeta: folio ${conTarjeta.folio}, cobrado ${conTarjeta.cobradoCentavos}")
        assertEquals(exacto, conTarjeta.cobradoCentavos)
        assertEquals("4321", conTarjeta.cobros.single().referencia)
        assertTrue(conTarjeta.folio != venta.folio)

        // Y mandar a una caja un ticket con artículo común ya no lo rechaza por él.
        try {
            val mandado = cliente.mandar(direccion, alta.llave, celular, SolicitudMandarTicket(UUID.randomUUID().toString(), conTurno[0].id, renglones))
            println("Mandado con artículo común: recibido ${mandado.recibido}, total ${mandado.totalCentavos}")
        } catch (e: ErrorDelPos) {
            println("Mandar con artículo común: ${e.codigo}: ${e.message}")
            assertEquals("Sin la venta abierta en esa caja no lo recoge, pero el artículo común ya no es el problema", "caja-no-recibe", e.codigo)
        }
    }

    /**
     * Preguntar si un ticket ya se cobró (auditoría 2, A5-01), contra el servicio de verdad. Un POS sin la ruta (1.0.157 y
     * los de antes) contesta 404 sin código: con eso la app no concluye nada. Con la ruta, dice que no y, ya cobrado, la
     * venta como la contesta el cobro repetido. Para cobrar necesita una caja con turno abierto.
     */
    @Test
    fun `preguntar si un ticket ya se cobro se entiende tal cual, y un POS sin la ruta contesta 404`() = runBlocking {
        assumeTrue("Sin POS_URL no corre", url != null)
        val cliente = ClienteCaja()
        // Por TLS (auditoría 2, A6-12), con la llave del certificado que se vio: el alta ya solo va cifrada.
        val direccion = cliente.cifradaDe(RedLocal.direccionDe(url!!)!!)
        val sucursal = cliente.opcionesDeAlta(direccion, usuario, pin)[0]
        val alta = cliente.darDeAlta(direccion, SolicitudAltaCaja(usuario, pin, sucursal.id, null, "Celular de prueba", Conexion.seriePropuesta(sucursal.cajas), "Prueba JVM"))
        val celular = alta.caja.id
        val id = UUID.randomUUID().toString()
        val antes = try {
            cliente.estadoDelCobro(direccion, alta.llave, celular, id)
        } catch (e: ErrorDelPos) {
            println("POS sin la ruta: ${e.http} ${e.codigo}: ${e.message}")
            assertEquals(404, e.http)
            assertNull(e.codigo)
            null
        }
        if (antes == null) return@runBlocking
        println("Antes de cobrar: $antes")
        assertEquals(EstadoDelCobroDto(id, cobrado = false), antes.copy(id = antes.id.lowercase()))

        val conTurno = cliente.paraMandar(direccion, alta.llave, celular).filter { it.turnoAbierto }
        assumeTrue("Sin una caja con turno abierto no se puede cobrar", conTurno.isNotEmpty())
        val productos = ProductosDeLaCopia.armar(Copia.dePaquete(cliente.paquete(direccion, alta.llave, celular), System.currentTimeMillis()))
        val producto = productos.productos.first { it.cobro != null && it.base == null && it.precio in 100..50_000 && it.promocion == null }
        val ticket = ListaLecturas().agregarDelCatalogo(producto.clave, 1L, cantidad = 2)
        val total = totalDe(ticket, productos)
        val venta = cliente.cobrar(
            direccion, alta.llave, celular,
            SolicitudCobrar(id, renglonesParaMandar(ticket, productos), listOf(CobroPedido(0, total)), caja = conTurno[0].id, totalVisto = total, imprimir = false),
        )
        val despues = cliente.estadoDelCobro(direccion, alta.llave, celular, id)
        println("Ya cobrado: cobrado ${despues.cobrado}, folio ${despues.venta?.folio}, ticket ${despues.venta?.impresion}")
        assertEquals(true, despues.cobrado)
        val v = despues.venta!!
        assertTrue(v.yaCobrada)
        assertEquals(Triple(venta.folio, venta.totalCentavos, venta.cobradoCentavos), Triple(v.folio, v.totalCentavos, v.cobradoCentavos))
        assertEquals("Sin pedirlo, su ticket no ha salido", "no-pedida", v.impresion?.estado)
        // Preguntar no cobró otra: el cobro repetido sigue contestando la misma.
        assertEquals(venta.folio, cliente.cobrar(direccion, alta.llave, celular,
            SolicitudCobrar(id, renglonesParaMandar(ticket, productos), listOf(CobroPedido(0, total)), caja = conTurno[0].id, totalVisto = total)).folio)
    }

    /**
     * Una venta del celular que después cancelan en la caja (revisión de A5-01): la pregunta y el cobro repetido la
     * contestan con `cancelada`. Cancelar lo hace la caja con su propia llave, así que corre solo con `POS_CAJA_ID` y
     * `POS_CAJA_LLAVE` de una caja con turno abierto en la base de prueba. Un POS que todavía no manda el campo la contesta
     * como cobrada: se revisa eso y la prueba se salta.
     */
    @Test
    fun `una venta cobrada y despues cancelada en la caja se entiende tal cual`() = runBlocking {
        assumeTrue("Sin POS_URL no corre", url != null)
        val cajaId = System.getenv("POS_CAJA_ID")
        val llaveCaja = System.getenv("POS_CAJA_LLAVE")
        assumeTrue("Cancelar lo hace la caja: sin POS_CAJA_ID y POS_CAJA_LLAVE no corre", cajaId != null && llaveCaja != null)
        val cliente = ClienteCaja()
        // Por TLS (auditoría 2, A6-12), con la llave del certificado que se vio: el alta ya solo va cifrada.
        val direccion = cliente.cifradaDe(RedLocal.direccionDe(url!!)!!)
        val sucursal = cliente.opcionesDeAlta(direccion, usuario, pin)[0]
        val alta = cliente.darDeAlta(direccion, SolicitudAltaCaja(usuario, pin, sucursal.id, null, "Celular de prueba", Conexion.seriePropuesta(sucursal.cajas), "Prueba JVM"))
        val celular = alta.caja.id
        val caja = cliente.paraMandar(direccion, alta.llave, celular).firstOrNull { it.id.equals(cajaId, ignoreCase = true) }
        assumeTrue("Esa caja necesita su turno abierto", caja?.turnoAbierto == true)
        val productos = ProductosDeLaCopia.armar(Copia.dePaquete(cliente.paquete(direccion, alta.llave, celular), System.currentTimeMillis()))
        val producto = productos.productos.first { it.cobro != null && it.base == null && it.precio in 100..50_000 && it.promocion == null }
        val ticket = ListaLecturas().agregarDelCatalogo(producto.clave, 1L, cantidad = 2)
        val total = totalDe(ticket, productos)
        val id = UUID.randomUUID().toString()
        val solicitud = SolicitudCobrar(id, renglonesParaMandar(ticket, productos), listOf(CobroPedido(0, total)), caja = caja!!.id, totalVisto = total, imprimir = false)
        val venta = cliente.cobrar(direccion, alta.llave, celular, solicitud)
        assertFalse(venta.cancelada)
        try {
            assertFalse("Recién cobrada no está cancelada", cliente.estadoDelCobro(direccion, alta.llave, celular, id).venta!!.cancelada)
        } catch (e: ErrorDelPos) {
            assumeTrue("Este POS no tiene la ruta para preguntar: ${e.http}", false)
        }

        // La caja la cancela, con su llave y la sesión de quien entró (auditoría 2, 2G, decisión 4). Escribiendo el usuario
        // (`api/sesion`) solo se entra desde la misma PC del servicio, que es donde corre esta prueba (POS_URL en 127.0.0.1); desde
        // otro equipo la caja entra con su ficha (`api/cajas/{id}/sesion`), por TLS. La sesión vuelve en `X-Sesion`.
        val (entrada, sesion) = comoLaCaja("api/sesion", llaveCaja!!, """{"usuario":"$usuario","pin":"$pin"}""")
        val usuarioId = JsonDelPos.parseToJsonElement(entrada).jsonObject.getValue("usuarioId").jsonPrimitive.content
        comoLaCaja("api/ventas/${venta.id}/cancelacion", llaveCaja, """{"usuarioId":"$usuarioId","cajaId":"$cajaId","motivo":"Prueba"}""", sesion)

        val despues = cliente.estadoDelCobro(direccion, alta.llave, celular, id)
        val otraVez = cliente.cobrar(direccion, alta.llave, celular, solicitud)
        println("Cancelada en la caja: cobrado ${despues.cobrado}, cancelada ${despues.venta?.cancelada}; cobrar otra vez: yaCobrada ${otraVez.yaCobrada}, cancelada ${otraVez.cancelada}")
        assertEquals(true, despues.cobrado)
        assertTrue(despues.venta!!.yaCobrada)
        assertEquals(venta.folio, despues.venta!!.folio)
        // Cobrar otra vez con el mismo Id contesta la misma venta, sin cobrar otra.
        assertTrue(otraVez.yaCobrada)
        assertEquals(venta.folio, otraVez.folio)
        assumeTrue("Este POS todavía no dice si se canceló: la venta sale como cobrada y no se cobra otra vez", despues.venta!!.cancelada || otraVez.cancelada)
        assertTrue(despues.venta!!.cancelada)
        assertTrue(otraVez.cancelada)
    }

    /**
     * Una llamada como la hace la caja, con su llave (y [sesion], la de quien entró, si la hay): lo que el celular no hace (abrir
     * sesión, cancelar). Lo que contestó y la sesión que vino en `X-Sesion`, si vino.
     */
    private fun comoLaCaja(ruta: String, llave: String, cuerpo: String, sesion: String? = null): Pair<String, String?> {
        val pedido = Request.Builder().url(url!!.trimEnd('/') + "/" + ruta)
            .header(ClienteCaja.ENCABEZADO_LLAVE, llave)
            .apply { if (sesion != null) header("X-Sesion", sesion) }
            .post(cuerpo.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return ClienteCaja.clienteBase().newCall(pedido).execute().use { r ->
            val texto = r.body?.string().orEmpty()
            assertTrue("La caja, en $ruta: ${r.code} $texto", r.isSuccessful)
            texto to r.header("X-Sesion")
        }
    }

    /** La foto del producto (docs/celular-como-caja.md del POS, paso 12), contra el servicio de verdad: con la llave del celular. */
    @Test
    fun `poner, ver, bajar y quitar la foto de un producto se entienden tal cual`() = runBlocking {
        assumeTrue("Sin POS_URL no corre", url != null)
        val cliente = ClienteCaja()
        // Por TLS (auditoría 2, A6-12), con la llave del certificado que se vio: el alta ya solo va cifrada.
        val direccion = cliente.cifradaDe(RedLocal.direccionDe(url!!)!!)
        val sucursal = cliente.opcionesDeAlta(direccion, usuario, pin)[0]
        val alta = cliente.darDeAlta(direccion, SolicitudAltaCaja(usuario, pin, sucursal.id, null, "Celular de prueba", Conexion.seriePropuesta(sucursal.cajas), "Prueba JVM"))
        val celular = alta.caja.id
        val antes = Copia.dePaquete(cliente.paquete(direccion, alta.llave, celular), 1L)
        val variante = antes.productos.first { antes.huellaDe(it.varianteId) == null }.varianteId

        // Una imagen cualquiera, del tamaño que manda la app: 960 × 720 en JPEG.
        val imagen = java.awt.image.BufferedImage(960, 720, java.awt.image.BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().run { color = java.awt.Color(40, 120, 200); fillRect(0, 0, 960, 720); color = java.awt.Color.WHITE; fillOval(300, 200, 360, 320); dispose() }
        }
        val jpeg = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(imagen, "jpg", it) }.toByteArray()
        val guardada = try {
            cliente.ponerFoto(direccion, alta.llave, variante, SolicitudFoto(java.util.Base64.getEncoder().encodeToString(jpeg)))
        } catch (e: ErrorDelPos) {
            assumeTrue("Este POS todavía no acepta la foto con la llave del celular: ${e.http} ${e.message}", false)
            throw e
        }
        println("Foto guardada: huella ${guardada.huella}, ${guardada.ancho} × ${guardada.alto}, ${guardada.bytes} bytes")
        assertEquals(16, guardada.huella.length)
        assertEquals("Queda de 240 px por su lado más largo", 240, guardada.ancho)
        assertEquals(180, guardada.alto)
        assertTrue(guardada.jpegBase64.isNotEmpty())

        // La misma otra vez (se perdió la respuesta): contesta lo mismo.
        assertEquals(guardada.huella, cliente.ponerFoto(direccion, alta.llave, variante, SolicitudFoto(java.util.Base64.getEncoder().encodeToString(jpeg))).huella)

        // Bajarla: el JPEG guardado.
        val bajada = cliente.bajarFoto(direccion, alta.llave, variante)!!
        assertEquals(guardada.bytes, bajada.size)
        assertEquals("Empieza como un JPEG", listOf(0xFF.toByte(), 0xD8.toByte()), bajada.take(2))

        // La copia ya lo dice: en los cambios (solo esa) y en la copia completa.
        val cambios = cliente.cambios(direccion, alta.llave, antes)
        println("Cambios tras la foto: paqueteCompleto=${cambios.paqueteCompleto}, fotos=${cambios.fotos?.size}")
        if (cambios.paqueteCompleto == null) assertEquals(guardada.huella, antes.aplicar(cambios, 2L).huellaDe(variante))
        assertEquals(guardada.huella, Copia.dePaquete(cliente.paquete(direccion, alta.llave, celular), 3L).huellaDe(variante))

        // Quitarla: 204, y ya no está; quitarla otra vez tampoco es un error.
        cliente.quitarFoto(direccion, alta.llave, variante)
        assertNull(cliente.bajarFoto(direccion, alta.llave, variante))
        cliente.quitarFoto(direccion, alta.llave, variante)
        assertNull(Copia.dePaquete(cliente.paquete(direccion, alta.llave, celular), 4L).huellaDe(variante))

        // Lo que no es una imagen lo dice con su código.
        try {
            cliente.ponerFoto(direccion, alta.llave, variante, SolicitudFoto("QUJD"))
            fail("Tres letras no son una foto")
        } catch (e: ErrorDelPos) {
            println("No es una imagen: ${e.codigo}: ${e.message}")
            assertEquals("imagen", e.codigo)
        }
    }

    /**
     * Acuerdo de versiones (A5-05) y tickets con más de 200 renglones (A5-04) contra el servicio del POS de verdad.
     */
    @Test
    fun `acuerdo de versiones y ticket con mas de 200 renglones se entienden con el POS`() = runBlocking {
        assumeTrue("Sin POS_URL no corre", url != null)
        val cliente = ClienteCaja()
        val direccion = cliente.cifradaDe(RedLocal.direccionDe(url!!)!!)
        cliente.estado(direccion)
        assertFalse("El POS al día anuncia protocolo >= 2", cliente.posDesactualizado.value)

        // Una app con versión/protocolo anterior recibe 426 «actualiza-app».
        val clienteViejo = ClienteCaja(appVersion = "0.5.11", protocoloApp = 1)
        try {
            clienteViejo.estado(direccion)
            fail("Una app vieja debió recibir 426 actualiza-app")
        } catch (e: ErrorDelPos) {
            assertEquals(426, e.http)
            assertTrue(e.actualizaApp)
        }

        // Un ticket con 250 renglones (> 200) se cotiza y se cobra en una sola llamada.
        val sucursal = cliente.opcionesDeAlta(direccion, usuario, pin)[0]
        val alta = cliente.darDeAlta(direccion, SolicitudAltaCaja(usuario, pin, sucursal.id, null, "Celular 250", Conexion.seriePropuesta(sucursal.cajas), "Prueba JVM"))
        val celular = alta.caja.id
        val copia = Copia.dePaquete(cliente.paquete(direccion, alta.llave, celular), System.currentTimeMillis())
        val productos = ProductosDeLaCopia.armar(copia)
        val producto = productos.productos.first { it.cobro != null && it.base == null && it.precio in 100..50_000 && it.promocion == null }
        var ticket = ListaLecturas().agregarDelCatalogo(producto.clave, 1L, cantidad = 1)
        repeat(249) { i -> ticket = ticket.agregarComun(100L + i, 2L + i) }
        val renglones = renglonesParaMandar(ticket, productos)
        assertEquals(250, renglones.size)

        val cotizacion = cliente.cotizar(direccion, alta.llave, celular, SolicitudCotizar(renglones))
        assertEquals(250, cotizacion.lineas.size)

        val conTurno = cliente.paraMandar(direccion, alta.llave, celular).filter { it.turnoAbierto }
        assumeTrue("Sin una caja con turno abierto no se puede cobrar", conTurno.isNotEmpty())
        val venta = cliente.cobrar(
            direccion,
            alta.llave,
            celular,
            SolicitudCobrar(UUID.randomUUID().toString(), renglones, listOf(CobroPedido(0, cotizacion.efectivoCentavos)), caja = conTurno[0].id, totalVisto = cotizacion.totalCentavos, imprimir = false),
        )
        assertEquals(cotizacion.totalCentavos, venta.totalCentavos)
        assertEquals(250, venta.renglones)

        // A5-11 & A5-06: el estado anuncia el formato actual, pilotoEleventa y existencias actualizadas tras cobrar.
        val estadoActual = cliente.estado(direccion, alta.llave, celular)
        assertTrue("La versión de existencias refleja la venta o mayor", (estadoActual.versionExistencias ?: 0L) >= copia.versionExistencias)
        val estadoPublico = cliente.estado(direccion)
        assertEquals(estadoPublico.pilotoEleventa, estadoActual.pilotoEleventa)
        val cambiosPost = cliente.cambios(direccion, alta.llave, copia)
        if (cambiosPost.paqueteCompleto == null) {
            val aplicado = copia.aplicarClasificado(cambiosPost, System.currentTimeMillis())
            assertTrue(aplicado is Copia.ResultadoCambios.SinCambios || aplicado is Copia.ResultadoCambios.SoloExistencias || aplicado is Copia.ResultadoCambios.Catalogo)
        }

        // Un 401 con llave falsa siempre responde «caja-sin-alta».
        val noAutorizada = runCatching { cliente.paquete(direccion, "llave-falsa", celular) }.exceptionOrNull() as ErrorDelPos
        assertEquals(401, noAutorizada.http)
        assertEquals(ErrorDelPos.CAJA_SIN_ALTA, noAutorizada.codigo)
    }
}
