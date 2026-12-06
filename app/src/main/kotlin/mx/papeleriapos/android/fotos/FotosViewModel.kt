package mx.papeleriapos.android.fotos

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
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

/** Un código leído en Fotos y lo que hace; [numero] sube con cada una (también con el mismo código otra vez). */
data class LecturaEnFotos(val numero: Int, val destino: DestinoDeLectura)

/**
 * El escáner de «Fotos de productos» (docs/propuesta-fotos-escanear.md, C1): con su controlador propio, como el escaneo
 * rápido, y no el de la venta. Así lo leído aquí va solo a Fotos (nunca al ticket, al conteo, a la sesión de prueba ni a
 * aperturas.csv) sin un destino que cambiar y devolver, y su visor guarda su proporción aparte
 * ([ControladorCamara.PANTALLA_FOTOS]): no pisa la de la principal, con la que la app se enlaza temprano.
 *
 * La pantalla llama a [soltar] al salir de Fotos: el controlador suelta la cámara y el motor, y el siguiente `abrir` lo
 * revive. Mientras la ficha está abierta el visor sale de la pantalla y la cámara se apaga sola (su ciclo de vida);
 * [SinReabrir] evita que al volver se abra otra vez la ficha recién cerrada.
 */
class FotosViewModel(
    app: Application,
    fabrica: (Context, ConfigEscaner, String) -> ControladorEscaner,
    /** Los productos, con la regla de los códigos de la venta; las pruebas dan los suyos. */
    private val leerProductos: suspend () -> CatalogoDeProductos = { FuenteDeProductos.listo(app) },
    /** La copia del catálogo (la lista de Fotos); las pruebas dan la suya. */
    private val copia: StateFlow<Copia?> = Conexion.del(app).copia,
    private val reloj: () -> Long = SystemClock::elapsedRealtime,
) : AndroidViewModel(app) {
    constructor(app: Application) : this(app, ::crearControlador)

    private val prefs = app.getSharedPreferences(PreferenciasEscaner.ARCHIVO, Context.MODE_PRIVATE)

    /** Los ajustes guardados (vibración, sonido, motor), en el modo de la venta: lo leído se confirma igual que ahí. */
    private val config = PreferenciasEscaner(prefs).leer().copy(modo = ModoApp.VENTA.delNucleo).sinRepetirALaVista()
    val controlador: ControladorEscaner = fabrica(app, config, ControladorCamara.PANTALLA_FOTOS)

    private val _lectura = MutableStateFlow<LecturaEnFotos?>(null)

    /** Lo último leído que contó; la pantalla lo atiende una vez por [LecturaEnFotos.numero]. */
    val lectura: StateFlow<LecturaEnFotos?> = _lectura.asStateFlow()
    private var lecturas = 0

    private val sinReabrir = SinReabrir()
    private var catalogo: CatalogoDeProductos? = null

    init {
        viewModelScope.launch {
            controlador.estado.map { it.fase }.distinctUntilChanged().collect { sinReabrir.fase(it, reloj()) }
        }
        viewModelScope.launch {
            controlador.eventos.collect { e ->
                val codigo = e.aceptada.codigo
                if (!sinReabrir.deja(codigo.normalizado, reloj())) return@collect
                // Los productos se arman con la primera lectura, en su hilo (no en la apertura de la cámara).
                val c = catalogo ?: leerProductos().also { catalogo = it }
                val lista = copia.value ?: return@collect
                _lectura.value = LecturaEnFotos(++lecturas, destinoDeLectura(c, lista, codigo.normalizado, codigo.simbologia))
            }
        }
    }

    /** Se cerró la ficha que abrió [codigo] al escanearlo: no se vuelve a abrir sola al regresar. */
    fun fichaCerrada(codigo: String) = sinReabrir.fichaCerrada(codigo)

    /** Salió de Fotos: suelta la cámara y el motor (el siguiente `abrir` lo revive). */
    fun soltar() {
        _lectura.value = null
        controlador.cerrar()
    }

    override fun onCleared() {
        controlador.cerrar()
    }
}
