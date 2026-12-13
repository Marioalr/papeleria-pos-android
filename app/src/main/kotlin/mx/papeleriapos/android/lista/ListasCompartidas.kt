package mx.papeleriapos.android.lista

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mx.papeleriapos.android.archivo.escribirAtomico
import mx.papeleriapos.escaner.nucleo.Modo
import java.io.File
import java.io.IOException

/**
 * Las listas de venta y conteo. Las de la app ([delProceso]) se guardan en disco: lo leído se queda hasta que el empleado
 * toca «Nueva venta» (o «Nuevo conteo»), aunque cierre la app, la abra con un atajo (que recrea la tarea), use el escaneo
 * rápido o Android mate el proceso. Así el comportamiento es uno solo, no «a veces reaparece».
 *
 * Se lee en segundo plano al crearse (la apertura no espera al disco); lo que se escanee antes de que termine queda
 * arriba de lo guardado ([ListaLecturas.unir]). Cada cambio se escribe en un hilo propio, y si llegan varios seguidos
 * basta con el último. Si no se pudo escribir (sin espacio, un error del disco), se vuelve a intentar cada [reintentoMs]
 * hasta que quede o llegue otro cambio.
 */
class ListasCompartidas internal constructor(
    private val almacen: AlmacenListas?,
    private val reintentoMs: Long = REINTENTO_MS,
) {
    /** Sin disco (las pruebas). */
    constructor() : this(null)

    val venta = MutableStateFlow(ListaLecturas())
    val conteo = MutableStateFlow(ListaLecturas())

    /** Ya se juntó lo guardado en disco con lo de este proceso (para las pruebas). */
    @Volatile var cargadas: Boolean = almacen == null
        private set

    private val carga = CompletableDeferred<Unit>().apply { if (almacen == null) complete(Unit) }

    @Volatile private var ventaLeidaDelDisco: ListaLecturas? = null
    private val candadoAlAbrir = Any()
    private var alLeerVenta: ((ListaLecturas) -> Unit)? = null

    /** Espera a que se junte lo guardado en disco con lo de este proceso ([cargadas]). */
    suspend fun esperarCarga() = carga.await()

    /**
     * Corre [accion] con la lista de venta leída del disco, síncrono antes de mezclarla con las lecturas nuevas del arranque
     * (revisión de #44, R2): así no queda ninguna ventana entre `flujo.update` y `ligarAlAbrir`.
     */
    fun alAbrirVenta(accion: (ListaLecturas) -> Unit) {
        if (almacen == null) {
            accion(venta.value)
            return
        }
        val ya = synchronized(candadoAlAbrir) {
            val v = ventaLeidaDelDisco
            if (v == null) alLeerVenta = accion
            v
        }
        if (ya != null) accion(ya)
    }

    fun de(modo: Modo): MutableStateFlow<ListaLecturas> = if (modo == Modo.VENTA) venta else conteo

    /**
     * Escribe ya en el disco la lista de [modo] como está, espera a que quede y dice si quedó. Lo usa el cobro (auditoría 2,
     * A5-01): el Id del ticket se cierra solo después de que el ticket sin lo cobrado está en el disco; si no quedó, el Id
     * sigue en duda. Va en el mismo hilo que las demás escrituras, así que ninguna de antes queda encima. Si todavía no se
     * leía lo del disco, no quedó (al juntarse, lo de antes regresaría). Sin disco (las pruebas), true.
     */
    suspend fun guardarYa(modo: Modo): Boolean {
        val a = almacen ?: return true
        return withContext(disco) { cargadas && a.guardar(modo, de(modo).value) }
    }

    private fun empezar() {
        val a = almacen ?: return
        alcance.launch {
            for ((i, modo) in Modo.entries.withIndex()) {
                val flujo = de(modo)
                val guardada = a.leer(modo)
                if (modo == Modo.VENTA) {
                    val hook = synchronized(candadoAlAbrir) {
                        ventaLeidaDelDisco = guardada
                        alLeerVenta.also { alLeerVenta = null }
                    }
                    hook?.invoke(guardada)
                }
                flujo.update { actual -> ListaLecturas.unir(guardada, actual) }
                // Desde aquí cada cambio se guarda; lo que ya está en disco no se vuelve a escribir.
                var escrita: ListaLecturas? = guardada.takeIf { flujo.value === it }
                launch {
                    // Si no quedó, se vuelve a intentar con la misma lista; un cambio nuevo corta la espera y escribe el nuevo.
                    flujo.collectLatest { l ->
                        while (l !== escrita && !a.guardar(modo, l)) delay(reintentoMs)
                        escrita = l
                    }
                }
                if (i == Modo.entries.lastIndex) {
                    cargadas = true
                    carga.complete(Unit)
                }
            }
        }
    }

    companion object {
        /** Cada cuánto se vuelve a intentar escribir una lista que no quedó en el disco. */
        const val REINTENTO_MS = 5_000L

        /** Un solo hilo para leer y escribir las listas: las escrituras van en orden. */
        @OptIn(ExperimentalCoroutinesApi::class)
        private val disco = Dispatchers.IO.limitedParallelism(1)
        private val alcance = CoroutineScope(SupervisorJob() + disco)

        @Volatile private var proceso: ListasCompartidas? = null

        /** Las de la app: una por proceso, guardadas en `files/listas`. */
        fun delProceso(contexto: Context): ListasCompartidas = proceso ?: synchronized(this) {
            // La carpeta se pide ya en el hilo del disco (filesDir revisa que exista).
            val app = contexto.applicationContext
            proceso ?: ListasCompartidas(AlmacenListas { File(app.filesDir, "listas") })
                .also {
                    proceso = it
                    it.empezar()
                }
        }

        /**
         * Unas guardadas en [carpeta], como las de la app: para las pruebas que leen otra vez del disco. [registrar] recibe lo
         * que no se pudo leer o escribir (de fábrica, el registro de Android, que en la JVM lanza: así no se esconde).
         */
        internal fun enCarpeta(
            carpeta: File,
            reintentoMs: Long = REINTENTO_MS,
            registrar: (String, Throwable) -> Unit = ::alRegistro,
        ): ListasCompartidas = ListasCompartidas(AlmacenListas(registrar) { carpeta }, reintentoMs).also { it.empezar() }
    }
}

/**
 * Una lista por modo en `venta.csv` y `conteo.csv`, escritas con renombre atómico. Fuera del hilo principal. Lo que no se
 * pudo leer o escribir va a [registrar].
 */
internal class AlmacenListas(
    private val registrar: (String, Throwable) -> Unit = ::alRegistro,
    obtenerCarpeta: () -> File,
) {
    private val carpeta: File by lazy(obtenerCarpeta)

    fun leer(modo: Modo): ListaLecturas = try {
        val f = archivo(modo)
        if (f.exists()) ListaLecturas.deTexto(f.readText()) else ListaLecturas()
    } catch (e: IOException) {
        registrar("No se pudo leer la lista de ${modo.name}", e)
        ListaLecturas()
    }

    /** Escribe [lista]; false si no quedó en el disco (sin espacio, un error de Android). */
    fun guardar(modo: Modo, lista: ListaLecturas): Boolean = try {
        carpeta.mkdirs()
        archivo(modo).escribirAtomico(lista.aTexto())
        true
    } catch (e: IOException) {
        registrar("No se pudo guardar la lista de ${modo.name}", e)
        false
    }

    private fun archivo(modo: Modo) = File(carpeta, if (modo == Modo.VENTA) "venta.csv" else "conteo.csv")
}

/** Lo que no se pudo leer o escribir de las listas, al registro de Android. */
private fun alRegistro(texto: String, e: Throwable) {
    Log.w("Listas", texto, e)
}
