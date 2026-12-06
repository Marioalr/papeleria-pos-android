package mx.papeleriapos.android.fotos

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mx.papeleriapos.android.ajustes.PreferenciasEscaner
import mx.papeleriapos.android.caja.Conexion
import mx.papeleriapos.android.catalogo.CatalogoDeProductos
import mx.papeleriapos.android.catalogo.FuenteDeProductos
import mx.papeleriapos.android.copia.Copia
import mx.papeleriapos.android.fabrica.crearControlador
import mx.papeleriapos.android.principal.ModoApp
import mx.papeleriapos.android.sinRepetirALaVista
import mx.papeleriapos.escaner.ConfigEscaner
import mx.papeleriapos.escaner.ControladorEscaner
import mx.papeleriapos.escaner.camara.ControladorCamara

/** Un código leído en Fotos y lo que hace; [numero] distingue dos lecturas seguidas del mismo código. */
data class LecturaEnFotos(val numero: Int, val destino: DestinoDeLectura)

/**
 * El escáner de «Fotos de productos» (docs/propuesta-fotos-escanear.md, C1): con su controlador propio, como el escaneo
 * rápido, y no el de la venta. Así lo leído aquí va solo a Fotos (nunca al ticket, al conteo, a la sesión de prueba ni a
 * aperturas.csv) sin un destino que cambiar y devolver, y su visor guarda su proporción aparte
 * ([ControladorCamara.PANTALLA_FOTOS]): no pisa la de la principal, con la que la app se enlaza temprano.
 *
 * Nada de su escáner existe hasta que se abre Fotos (revisión R1): [encender] crea el controlador con los ajustes de ese
 * momento (el sonido y la vibración que haya en Ajustes) y [soltar], al salir, lo cierra y lo olvida. Así abrir la app no
 * calienta un segundo motor ni lo deja en memoria. Mientras la ficha está abierta el visor sale de la pantalla y la cámara
 * se apaga sola (su ciclo de vida); [SinReabrir] evita que al volver se abra otra vez la ficha recién cerrada.
 */
class FotosViewModel(
    app: Application,
    private val fabrica: (Context, ConfigEscaner, String) -> ControladorEscaner,
    /** Los productos de ahora, con la regla de los códigos de la venta; se piden en cada lectura (R2). */
    private val leerProductos: suspend () -> CatalogoDeProductos = { FuenteDeProductos.listo(app) },
    /** La copia del catálogo (la lista de Fotos); las pruebas dan la suya. */
    private val copia: StateFlow<Copia?> = Conexion.del(app).copia,
    private val reloj: () -> Long = SystemClock::elapsedRealtime,
) : AndroidViewModel(app) {
    constructor(app: Application) : this(app, ::crearControlador)

    private val prefs = app.getSharedPreferences(PreferenciasEscaner.ARCHIVO, Context.MODE_PRIVATE)

    private var controlador: ControladorEscaner? = null
    private var escuchas: List<Job> = emptyList()

    private val _lectura = MutableStateFlow<LecturaEnFotos?>(null)

    /** La lectura que espera a la pantalla; la pantalla la atiende y la consume con [atendida] (R4). */
    val lectura: StateFlow<LecturaEnFotos?> = _lectura.asStateFlow()
    private var lecturas = 0

    private val sinReabrir = SinReabrir()

    /**
     * Se abrió Fotos: el controlador, con los ajustes guardados de ahora (vibración, sonido, motor) en el modo de la venta,
     * para que lo leído se confirme igual que ahí. Llamarlo otra vez sin [soltar] da el mismo.
     */
    @MainThread
    fun encender(): ControladorEscaner {
        controlador?.let { return it }
        val config = PreferenciasEscaner(prefs).leer().copy(modo = ModoApp.VENTA.delNucleo).sinRepetirALaVista()
        val c = fabrica(getApplication(), config, ControladorCamara.PANTALLA_FOTOS)
        controlador = c
        escuchas = listOf(
            viewModelScope.launch { c.estado.map { it.fase }.distinctUntilChanged().collect { sinReabrir.fase(it, reloj()) } },
            viewModelScope.launch {
                c.eventos.collect { e ->
                    val codigo = e.aceptada.codigo
                    if (!sinReabrir.deja(codigo.normalizado, reloj())) return@collect
                    // Los productos de ahora: con otra copia o con otra sucursal en uso, los suyos (R2). Ya armados, no esperan.
                    val catalogo = leerProductos()
                    val lista = copia.value ?: return@collect
                    _lectura.value = LecturaEnFotos(++lecturas, destinoDeLectura(catalogo, lista, codigo.normalizado, codigo.simbologia))
                }
            },
        )
        return c
    }

    /** La pantalla ya atendió [l]: no se vuelve a atender (ni tras recrearse la pantalla). */
    fun atendida(l: LecturaEnFotos) {
        _lectura.compareAndSet(l, null)
    }

    /** Se cerró la ficha que abrió [codigo] al escanearlo: no se vuelve a abrir sola al regresar. */
    fun fichaCerrada(codigo: String) = sinReabrir.fichaCerrada(codigo)

    /**
     * Salió de Fotos: suelta la cámara y el motor, y olvida el controlador (el siguiente [encender] crea otro) y la ficha
     * recién cerrada: al volver a Fotos, el producto a la vista abre su ficha.
     */
    @MainThread
    fun soltar() {
        escuchas.forEach { it.cancel() }
        escuchas = emptyList()
        _lectura.value = null
        sinReabrir.olvidar()
        controlador?.cerrar()
        controlador = null
    }

    override fun onCleared() {
        soltar()
    }
}
