package mx.papeleriapos.android.caja

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.withTimeout
import mx.papeleriapos.android.catalogo.CatalogoDeProductos
import mx.papeleriapos.android.copia.AlmacenCopia
import mx.papeleriapos.android.impresiones.Impresiones
import mx.papeleriapos.android.impresiones.ImpresionesDelTicket
import mx.papeleriapos.android.lista.ListaLecturas
import mx.papeleriapos.android.principal.Cobrador
import mx.papeleriapos.android.principal.EstadoCobro
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Las impresiones por cobrar contra un servicio del POS de verdad (paso 13) con la base de `preparar-prueba`, nunca contra la
 * tienda. Solo corre con `POS_URL`, `POS_USUARIO` y `POS_PIN` (quien da de alta el celular, como en `ContraElPosTest`) y una
 * caja con turno abierto:
 *
 * `POS_URL=http://127.0.0.1:5180 POS_USUARIO=… POS_PIN=… ./gradlew :app:testDebugUnitTest --tests '*ImpresionesContraElPos*'`
 */
@RunWith(AndroidJUnit4::class)
class ImpresionesContraElPosTest {
    private val url = System.getenv("POS_URL")
    private val usuario = System.getenv("POS_USUARIO")
    private val pin = System.getenv("POS_PIN")

    @Test
    fun `se leen sin costos, se cotizan y se cobran, y la misma en otro ticket da 409 y sale del ticket`() = runBlocking {
        assumeTrue("Sin POS_URL, POS_USUARIO y POS_PIN no corre", url != null && usuario != null && pin != null)
        val d = RedLocal.direccionDe(url!!)!!
        val app: Context = ApplicationProvider.getApplicationContext()
        val prefs = app.getSharedPreferences("conexion-impresiones-${System.nanoTime()}", Context.MODE_PRIVATE)
        val c = Conexion(AlmacenAlta(prefs, Cifrador.Transparente), AlmacenCopia(File(app.cacheDir, "copia-imp-${System.nanoTime()}")), ClienteCaja(), "Prueba JVM", hilo = Dispatchers.Unconfined)
        val abierta = c.abrirAlta(d, puertoCifradoDe(d))
        val s = c.opcionesDeAlta(abierta, usuario!!, pin!!)[0]
        val alta = c.darDeAlta(abierta, usuario, pin, s.id, "Celular de prueba", Conexion.seriePropuesta(s.cajas))

        // Leer: sin costos, con su firma; con la misma firma, 204.
        val lista = c.impresionesPorCobrar()!!
        println("Impresiones: firma ${lista.firma}, ${lista.deLaSucursal.size} del módulo, Control Print ${lista.controlPrint?.configurado}")
        val tarjetas = Impresiones.tarjetas(lista)
        for (t in tarjetas) println("  ${t.clave} ${t.titulo} · ${t.detalle} · ${t.pc} · ${t.precioCentavos} ${t.porQueNo ?: ""}${t.aviso ?: ""}")
        assertTrue("La base de prueba trae impresiones por cobrar", tarjetas.size >= 2)
        assertNull("Sin cambios: 204", c.impresionesPorCobrar(lista.firma))
        val primera = tarjetas.first { it.seElige && it.delModulo != null }
        val segunda = tarjetas.first { it.seElige && it.delModulo != null && it.clave != primera.clave }

        val alcance = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            // Cobrar en el celular la primera, con el Cobrador de la app.
            val nuestras = ImpresionesDelTicket(alta.caja.id, listOf(primera.enTicket()))
            val cobrador = Cobrador(c, alcance, { null }, {})
            cobrador.abrir(ListaLecturas(), CatalogoDeProductos(emptyList()), nuestras)
            val listo = withTimeout(15_000) { cobrador.estado.first { it.cotizacion != null || it.error != null } }
            assertNull(listo.error)
            val cot = listo.cotizacion!!
            println("Cotizada: total ${cot.totalCentavos}, efectivo ${cot.efectivoCentavos}, impresiones ${cot.impresionesCentavos}; líneas ${cot.lineas.map { "${it.descripcion}=${it.importeCentavos} imp=${it.impresiones}" }}")
            assertEquals(primera.precioCentavos, cot.impresionesCentavos)
            assertTrue(cot.lineas.any { it.impresiones })
            // F2 (y el celular) la ven «en el ticket de» este celular.
            val marcada = Impresiones.tarjetas(c.impresionesPorCobrar()!!).first { it.clave == primera.clave }
            println("Marca: ${marcada.enTicketDe}")
            assertNotNull(marcada.enTicketDe)
            var cobrada = false
            cobrador.cobrar { cobrada = true }
            val fin = withTimeout(30_000) { cobrador.estado.first { !it.cobrando && (it.cobrada != null || it.error != null) } }
            assertNull(fin.error)
            assertTrue(cobrada)
            println("Cobrada: folio ${fin.cobrada!!.folio}, ${fin.cobrada!!.cobradoCentavos}")
            assertTrue("Ya no está por cobrar", Impresiones.tarjetas(c.impresionesPorCobrar()!!).none { it.clave == primera.clave })

            // Otro ticket con la misma (otro celular la tenía) y una más: sale la cobrada, se cotiza sin ella y se cobra.
            var ajustadas: ImpresionesDelTicket? = null
            val otro = Cobrador(c, alcance, { null }, {}, ajustarImpresiones = { ajustadas = it })
            otro.abrir(ListaLecturas(), CatalogoDeProductos(emptyList()), ImpresionesDelTicket(alta.caja.id, listOf(primera.enTicket(), segunda.enTicket())))
            val e2: EstadoCobro = withTimeout(15_000) { otro.estado.first { it.cotizacion != null || (it.error != null && it.cajas == null) } }
            println("Segunda cotización: ${e2.cotizacion?.totalCentavos} · ${e2.error ?: ""}")
            assertEquals(listOf(segunda.clave), ajustadas?.lista?.map { it.clave })
            assertEquals(segunda.precioCentavos, e2.cotizacion?.impresionesCentavos)
            assertTrue(e2.puedeCobrar)
            otro.cobrar { }
            val e3 = withTimeout(30_000) { otro.estado.first { !it.cobrando && (it.cobrada != null || it.error != e2.error) } }
            println("Con la que quedó: folio ${e3.cobrada?.folio} ${e3.error ?: ""}")
            assertNotNull(e3.cobrada)

            // El estado de las dos: cobradas, con su folio.
            println("Estado: " + ClienteCajaCrudo.estado(url, prefs, alta.caja.id, listOf(primera.delModulo!!, segunda.delModulo!!)))
        } finally {
            alcance.cancel()
        }
        Unit
    }
    /**
     * «Mandar a una caja» con impresiones: la prueba hace de la pantalla de venta de la caja ([cajaQueRecibe], con su llave
     * [llaveDeLaCaja]): pregunta por sus tickets cada medio segundo y confirma lo que recoge. Necesita además `POS_CAJA` y
     * `POS_LLAVE_CAJA`.
     */
    @Test
    fun `se manda a una caja con sus impresiones y F2 las marca`() = runBlocking {
        val cajaQueRecibe = System.getenv("POS_CAJA")
        val llaveDeLaCaja = System.getenv("POS_LLAVE_CAJA")
        assumeTrue(
            "Sin POS_URL, POS_USUARIO, POS_PIN, POS_CAJA y POS_LLAVE_CAJA no corre",
            url != null && usuario != null && pin != null && cajaQueRecibe != null && llaveDeLaCaja != null,
        )
        val d = RedLocal.direccionDe(url!!)!!
        val app: Context = ApplicationProvider.getApplicationContext()
        val prefs = app.getSharedPreferences("conexion-mandar-imp-${System.nanoTime()}", Context.MODE_PRIVATE)
        val c = Conexion(AlmacenAlta(prefs, Cifrador.Transparente), AlmacenCopia(File(app.cacheDir, "copia-mandar-${System.nanoTime()}")), ClienteCaja(), "Prueba JVM", hilo = Dispatchers.Unconfined)
        val abierta = c.abrirAlta(d, puertoCifradoDe(d))
        val s = c.opcionesDeAlta(abierta, usuario!!, pin!!)[0]
        val alta = c.darDeAlta(abierta, usuario, pin, s.id, "Celular que manda", Conexion.seriePropuesta(s.cajas))
        val tarjeta = Impresiones.tarjetas(c.impresionesPorCobrar()!!).firstOrNull { it.seElige && it.delModulo != null }
        assumeTrue("Ya no quedan impresiones por cobrar en esa base", tarjeta != null)
        tarjeta!!

        // La caja con la venta abierta: recoge lo suyo y confirma.
        val recogidos = java.util.concurrent.CopyOnWriteArrayList<kotlinx.serialization.json.JsonObject>()
        val http = okhttp3.OkHttpClient()
        val base = url.trimEnd('/') + "/api/cajas/$cajaQueRecibe/recibidos"
        val caja = kotlinx.coroutines.GlobalScope.launch(Dispatchers.IO) {
            while (true) {
                val texto = http.newCall(okhttp3.Request.Builder().url(base).header(ClienteCaja.ENCABEZADO_LLAVE, llaveDeLaCaja!!).build()).execute().use { it.body?.string().orEmpty() }
                val tickets = JsonDelPos.parseToJsonElement(texto) as kotlinx.serialization.json.JsonArray
                if (tickets.isNotEmpty()) {
                    val ids = tickets.map { (it as kotlinx.serialization.json.JsonObject)["id"].toString() }
                    recogidos.addAll(tickets.map { it as kotlinx.serialization.json.JsonObject })
                    val cuerpo = """{"ids":[${ids.joinToString(",")}]}""".toRequestBody("application/json".toMediaType())
                    http.newCall(okhttp3.Request.Builder().url(base).header(ClienteCaja.ENCABEZADO_LLAVE, llaveDeLaCaja).post(cuerpo).build()).execute().close()
                }
                kotlinx.coroutines.delay(500)
            }
        }
        val alcance = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            kotlinx.coroutines.delay(1_200) // Que la caja ya esté escuchando.
            val mandador = mx.papeleriapos.android.principal.Mandador(c, alcance, { null }, {})
            mandador.cargar()
            val cargado = withTimeout(10_000) { mandador.estado.first { it.cajas != null } }
            println("Cajas: " + cargado.cajas!!.joinToString { "${it.nombre} recibe=${it.recibe}" })
            mandador.elegir(cajaQueRecibe!!)
            var texto: String? = null
            mandador.mandar(ListaLecturas(), CatalogoDeProductos(emptyList()), ImpresionesDelTicket(alta.caja.id, listOf(tarjeta.enTicket()))) { t, _ -> texto = t }
            // alMandar llega justo después de que «mandando» se apaga: se espera el texto, no otro estado.
            withTimeout(20_000) { while (texto == null && mandador.estado.value.error == null) kotlinx.coroutines.delay(100) }
            val fin = mandador.estado.value
            println("Mandado: $texto ${fin.error ?: ""}")
            assertNull(fin.error)
            val recibido = recogidos.single()
            println("La caja recibió: $recibido")
            assertTrue(recibido["impresiones"].toString().contains(tarjeta.delModulo!!, ignoreCase = true))
            assertTrue(texto!!.contains(mx.papeleriapos.android.catalogo.pesos(tarjeta.precioCentavos)))
            val marcada = Impresiones.tarjetas(c.impresionesPorCobrar()!!).first { it.clave == tarjeta.clave }
            assertEquals("Celular que manda", marcada.enTicketDe)
        } finally {
            caja.cancel()
            alcance.cancel()
        }
        Unit
    }
}

/** `GET …/impresiones/estado`, solo para verlo en la prueba (la app todavía no lo usa). */
private object ClienteCajaCrudo {
    fun estado(url: String, prefs: android.content.SharedPreferences, cajaId: String, ids: List<String>): String {
        val llave = AlmacenAlta(prefs, Cifrador.Transparente).leer()?.llave ?: return "(sin llave)"
        val r = okhttp3.Request.Builder().url("${url.trimEnd('/')}/api/cajas/$cajaId/impresiones/estado?ids=${ids.joinToString(",")}")
            .header(ClienteCaja.ENCABEZADO_LLAVE, llave).build()
        return okhttp3.OkHttpClient().newCall(r).execute().use { it.body?.string().orEmpty() }
    }
}
