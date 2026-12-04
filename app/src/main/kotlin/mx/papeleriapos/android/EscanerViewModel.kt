package mx.papeleriapos.android

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import kotlinx.coroutines.withContext
import mx.papeleriapos.android.ajustes.PreferenciasEscaner
import mx.papeleriapos.android.camara.FichaCamara
import mx.papeleriapos.android.camara.FichaLente
import mx.papeleriapos.android.catalogo.CatalogoDeProductos
import mx.papeleriapos.android.catalogo.CatalogoPrueba
import mx.papeleriapos.android.catalogo.EstadoCatalogo
import mx.papeleriapos.android.catalogo.FuenteDeProductos
import mx.papeleriapos.android.entrada.Entrada
import mx.papeleriapos.android.fabrica.crearControlador
import mx.papeleriapos.android.lista.ListaLecturas
import mx.papeleriapos.android.lista.ListasCompartidas
import mx.papeleriapos.android.medicion.MonitorDeSesion
import mx.papeleriapos.android.impresiones.ElegirImpresiones
import mx.papeleriapos.android.principal.ModoApp
import mx.papeleriapos.android.principal.Piso
import mx.papeleriapos.android.principal.CambioDeSucursal
import mx.papeleriapos.android.principal.Cobrador
import mx.papeleriapos.android.cobros.RegistroDeCobros
import mx.papeleriapos.android.principal.Contador
import mx.papeleriapos.android.principal.Contenido
import mx.papeleriapos.android.principal.IdDeConteo
import mx.papeleriapos.android.principal.IdsDeTicket
import mx.papeleriapos.android.principal.Mandador
import mx.papeleriapos.android.caja.Conexion
import mx.papeleriapos.android.principal.PreferenciasPiso
import mx.papeleriapos.android.sesion.AlmacenSesion
import mx.papeleriapos.android.sesion.AnotacionesSesion
import mx.papeleriapos.android.sesion.Antirrebote
import mx.papeleriapos.android.sesion.AperturaPorIntento
import mx.papeleriapos.android.sesion.Contexto
import mx.papeleriapos.android.sesion.CsvAperturas
import mx.papeleriapos.android.sesion.EditorAnotaciones
import mx.papeleriapos.android.sesion.MedidorAndroid
import mx.papeleriapos.android.sesion.RegistroAperturas
import mx.papeleriapos.android.sesion.ResultadoIntento
import mx.papeleriapos.android.sesion.SesionPrueba
import mx.papeleriapos.android.sesion.aperturaMasReciente
import mx.papeleriapos.escaner.Apertura
import mx.papeleriapos.escaner.ConfigEscaner
import mx.papeleriapos.escaner.ControladorEscaner
import mx.papeleriapos.escaner.EventoLectura
import mx.papeleriapos.escaner.MarcasApertura
import mx.papeleriapos.escaner.PasoApertura
import mx.papeleriapos.escaner.camara.ControladorCamara
import mx.papeleriapos.escaner.camara.Proporcion
import mx.papeleriapos.escaner.camara.proporcionInicial
import mx.papeleriapos.escaner.nucleo.Modo
import mx.papeleriapos.escaner.rangoFpsPedido
import kotlin.math.roundToInt

/**
 * El estado de la app: el controlador del escáner (este ViewModel es su dueño: lo cierra en [onCleared]), los ajustes, la
 * pantalla principal ([piso]: los tres modos, el ticket y el conteo, guardados en disco por [ListasCompartidas]) y la
 * sesión de prueba. Cada lectura aceptada va al modo actual y, si hay sesión, queda como intento con lo que encontró en
 * el catálogo de prueba ([CatalogoPrueba]).
 *
 * @param productos Los productos de Precio, Buscar y el ticket: los de la copia del catálogo de la caja (o los de prueba,
 * con la herramienta) por [FuenteDeProductos]; las pruebas pasan los suyos. Cada vez que emite (otra copia), la pantalla
 * los toma.
 */
class EscanerViewModel(
    app: Application,
    fabrica: (Context, ConfigEscaner) -> ControladorEscaner,
    private val listas: ListasCompartidas = ListasCompartidas(),
    productos: kotlinx.coroutines.flow.Flow<CatalogoDeProductos?>? = null,
) : AndroidViewModel(app) {
    /** El que usa la app (con las listas del proceso); las pruebas pasan un controlador de muestra. */
    constructor(app: Application) : this(app, ::crearControlador, ListasCompartidas.delProceso(app), FuenteDeProductos.catalogo)

    private val prefs = app.getSharedPreferences(PreferenciasEscaner.ARCHIVO, Context.MODE_PRIVATE)
    private val preferencias = PreferenciasEscaner(prefs)
    private val _config = MutableStateFlow(preferencias.leer())
    val config: StateFlow<ConfigEscaner> = _config.asStateFlow()

    val controlador: ControladorEscaner = fabrica(app, _config.value.sinRepetirALaVista())

    /**
     * La pantalla principal: abre en el último modo usado; una app que viene de la 0.1 abre en el modo de antes (venta
     * era el ticket).
     */
    val piso = Piso(listas.venta, listas.conteo, PreferenciasPiso(prefs), ModoApp.deNucleo(_config.value.modo))

    /**
     * El Id de cada ticket, el mismo al mandarlo y al cobrarlo: uno que se mandó y luego se cobra aquí es la misma venta. Se
     * guarda en el disco con lo que salió sin respuesta (auditoría 2, A5-01): si Android cierra la app, el ticket sigue con
     * su Id y el cobro de antes, en duda.
     */
    private val idsDeTicket = app.getSharedPreferences(ARCHIVO_MANDAR, Context.MODE_PRIVATE).let { p ->
        IdsDeTicket(
            leer = { p.getString(IDS_DEL_TICKET, null) },
            guardar = { texto ->
                // Sin disco (lleno, o un error de Android) queda en el registro, y lo que iba a salir a cobrar o a mandar no
                // sale (IdsDeTicket.salio): si la app se cerrara, no quedaría en duda.
                p.edit().putString(IDS_DEL_TICKET, texto).commit().also { quedo ->
                    if (!quedo) Log.w(ETIQUETA_IDS, "No se pudo guardar el Id del ticket en el disco.")
                }
            },
            caja = { Conexion.del(app).estado.value.alta?.caja?.id },
            alFallar = { Log.w(ETIQUETA_IDS, it) },
        )
    }

    init {
        // En cuanto se lee el ticket del disco y antes de tocarlo: si trae tal cual lo que salió en duda, sigue siendo ese
        // ticket aunque luego se toque (IdsDeTicket.ligarAlAbrir). Así lo ya cobrado que no alcanzó a guardarse fuera del
        // ticket sale al preguntar por su Id, y no se cobra otra vez.
        viewModelScope.launch {
            listas.esperarCarga()
            idsDeTicket.ligarAlAbrir(Contenido.de(listas.venta.value))
        }
    }

    /** «¿A qué caja?»: manda el ticket con la llave del alta; recuerda la última caja usada. */
    val mandador: Mandador by lazy {
        val ultima = app.getSharedPreferences(ARCHIVO_MANDAR, Context.MODE_PRIVATE)
        val conexion = Conexion.del(app)
        Mandador(
            conexion, viewModelScope,
            ultima = { ultima.getString(deLaSucursal(ULTIMA_CAJA, conexion), null) ?: ultima.getString(ULTIMA_CAJA, null) },
            guardarUltima = { ultima.edit().putString(deLaSucursal(ULTIMA_CAJA, conexion), it).apply() },
            ids = idsDeTicket,
            ticketEnDisco = { listas.guardarYa(Modo.VENTA) },
        )
    }

    /**
     * «¿A qué caja va el conteo?»: manda lo contado con la llave del alta; recuerda la última caja por sucursal y el id de
     * la lista que se está mandando (en el disco, para no duplicarla si la respuesta se perdió).
     */
    val contador: Contador by lazy {
        val ultima = app.getSharedPreferences(ARCHIVO_MANDAR, Context.MODE_PRIVATE)
        val conexion = Conexion.del(app)
        Contador(
            conexion, viewModelScope,
            ultima = { ultima.getString(deLaSucursal(ULTIMA_CAJA_CONTEO, conexion), null) },
            guardarUltima = { ultima.edit().putString(deLaSucursal(ULTIMA_CAJA_CONTEO, conexion), it).apply() },
            ids = IdDeConteo(
                leer = {
                    val id = ultima.getString(ID_CONTEO, null)
                    val firma = ultima.getString(FIRMA_CONTEO, null)
                    if (id != null && firma != null) id to firma else null
                },
                guardar = { id, firma -> ultima.edit().putString(ID_CONTEO, id).putString(FIRMA_CONTEO, firma).commit() },
                borrar = { ultima.edit().remove(ID_CONTEO).remove(FIRMA_CONTEO).apply() },
            ),
        )
    }

    /** ↖ «Impresiones»: las que faltan cobrar en la sucursal en uso, para llevarlas en el ticket. */
    val elegirImpresiones: ElegirImpresiones by lazy {
        val conexion = Conexion.del(app)
        ElegirImpresiones(conexion, viewModelScope, cajaId = { conexion.estado.value.alta?.caja?.id })
    }

    /** «Lo que cobré»: lo que cobró este celular, por sucursal (el servicio no marca la venta con el celular). */
    val registroDeCobros: RegistroDeCobros by lazy { RegistroDeCobros(File(app.filesDir, RegistroDeCobros.CARPETA)) }

    /** «¿Estás en Sucursal 2? Cambiar», en Cobrar y en «¿A qué caja?». */
    val cambioDeSucursal: CambioDeSucursal by lazy { CambioDeSucursal(Conexion.del(app), viewModelScope) }

    /** «Cobrar»: cotiza y cobra con la llave del alta; recuerda en el turno de qué caja entró el último cobro. */
    val cobrador: Cobrador by lazy {
        val ultima = app.getSharedPreferences(ARCHIVO_MANDAR, Context.MODE_PRIVATE)
        val conexion = Conexion.del(app)
        Cobrador(
            conexion, viewModelScope,
            ultima = { ultima.getString(deLaSucursal(ULTIMA_CAJA_COBRO, conexion), null) ?: ultima.getString(ULTIMA_CAJA_COBRO, null) },
            guardarUltima = { ultima.edit().putString(deLaSucursal(ULTIMA_CAJA_COBRO, conexion), it).apply() },
            ids = idsDeTicket,
            imprimirDeFabrica = { piso.imprimirTicket.value },
            ajustarImpresiones = piso::impresionesAjustadas,
            alCobrarse = piso::cobrado,
            ticketEnDisco = { listas.guardarYa(Modo.VENTA) },
            anotar = { venta ->
                // En la sucursal en que se cobró (la caja de este celular en ella), fuera del hilo principal.
                conexion.estado.value.alta?.caja?.id?.let { caja -> viewModelScope.launch(Dispatchers.IO) { registroDeCobros.anotar(caja, venta) } }
            },
        )
    }

    /**
     * Los productos: los de la fuente ([FuenteDeProductos], que se arma después de la apertura o con la primera lectura
     * que los necesite) o, en las pruebas sin fuente, los de prueba de assets, en su hilo y una vez.
     */
    private val fuente: kotlinx.coroutines.flow.Flow<CatalogoDeProductos?>? = productos
    private val productosDePrueba = viewModelScope.async(Dispatchers.IO, start = CoroutineStart.LAZY) { FuenteDeProductos.dePrueba(app) }

    private val _venta = listas.venta
    val venta: StateFlow<ListaLecturas> = _venta.asStateFlow()
    private val _conteo = listas.conteo
    val conteo: StateFlow<ListaLecturas> = _conteo.asStateFlow()

    private val _sesion = MutableStateFlow<SesionPrueba?>(null)
    val sesion: StateFlow<SesionPrueba?> = _sesion.asStateFlow()

    val equipo = MedidorAndroid.equipo()
    private val medidor = MedidorAndroid(app)
    private val almacen = AlmacenSesion(app)
    private val aperturas = AperturaPorIntento()
    private val antirreboteFallo = Antirrebote()

    init {
        viewModelScope.launch {
            val recuperada = withContext(Dispatchers.IO) { almacen.recuperar() }
            // Una sesión que sigue tras cerrar la app: su CPU cuenta desde aquí, no desde que se creó la pantalla.
            if (recuperada != null && _sesion.value == null) medidor.reiniciarVentana()
            _sesion.update { it ?: recuperada }
            RegistroAperturas.sesionActiva(_sesion.value?.inicio)
            // Desde aquí cada cambio se respalda; si llegan varios juntos basta con el último.
            _sesion.drop(1).conflate().collect { s -> withContext(Dispatchers.IO) { almacen.guardar(s, equipo) } }
        }
        viewModelScope.launch { controlador.eventos.collect { alLeer(it) } }
        viewModelScope.launch {
            // La ficha de la cámara, una vez por proceso y fuera de la apertura: cuando ya se analizó el primer cuadro.
            controlador.estado.first { it.apertura.marcas.containsKey(PasoApertura.PRIMER_ANALISIS) }
            FichaCamara.asegurar(getApplication())
            prepararProductos()
        }
        // El modo del escáner sigue al de la pantalla (Precio y Ticket escanean como venta).
        if (_config.value.modo != piso.modo.value.delNucleo) cambiarModo(piso.modo.value.delNucleo)
        // Mientras una hoja o el precio en grande tapan el visor, el escáner no vibra ni suena: lo leído no cuenta.
        viewModelScope.launch { piso.hoja.drop(1).collect { configurarControlador() } }
        // Tampoco mientras la app está bloqueada hasta entrar con la huella.
        viewModelScope.launch {
            Entrada.bloqueada.collect {
                piso.bloqueada = it
                configurarControlador()
            }
        }
        // El ticket que se vacía (sin cobrarse: «Empezar otro ticket», o quitando todo) es otro: el siguiente lleva otro Id. Lo
        // avisa la pantalla en cada cambio que lo deja vacío (al abrir, la lista llega vacía antes de leerse del disco: eso no).
        piso.alVaciarse = idsDeTicket::vaciado
        // Cada copia nueva del catálogo (o la herramienta de productos de prueba) llega a la pantalla.
        if (fuente != null) viewModelScope.launch { fuente.filterNotNull().collect { piso.cargarCatalogo(it) } }
        // En otra sucursal, las impresiones de la de antes salen del ticket (allá no se cobran).
        if (fuente != null) viewModelScope.launch {
            Conexion.del(getApplication()).estado.map { it.alta?.caja?.id }.distinctUntilChanged().collect { piso.alCambiarDeSucursal(it) }
        }
    }

    /** Los productos, si todavía no están: para Buscar y Precio antes de la primera lectura. */
    fun prepararProductos() {
        if (piso.catalogo.value != null) return
        if (fuente != null) FuenteDeProductos.iniciar(getApplication()) else viewModelScope.launch { piso.cargarCatalogo(productosDePrueba.await()) }
    }

    /** Los productos, esperándolos si todavía no están (solo la primera vez, en su hilo). */
    private suspend fun productos(): CatalogoDeProductos =
        if (fuente != null) FuenteDeProductos.listo(getApplication()) else productosDePrueba.await()

    /** El modo de la pantalla principal (y el del escáner que le toca). */
    fun cambiarModoApp(modo: ModoApp) {
        piso.cambiarModo(modo)
        cambiarModo(modo.delNucleo)
    }

    /**
     * «Abrir la app» desde el escaneo rápido con [producto] (su clave o, si no estaba en el catálogo, su código): la
     * venta, con ese producto en el ticket y en la tarjeta ([Piso.ensenarDeFuera]). No pasa por el escáner: no vibra y la
     * sesión de prueba no lo anota. Si los productos todavía no están (la app se acaba de abrir), la tarjeta lo enseña en
     * cuanto lleguen; los pide la pantalla al dibujarse completa, como siempre, fuera de la apertura de la cámara.
     */
    fun ensenarDeFuera(producto: String) {
        cambiarModoApp(ModoApp.VENTA)
        piso.ensenarDeFuera(producto)
    }

    private suspend fun alLeer(e: EventoLectura) {
        val hora = System.currentTimeMillis()
        val codigo = e.aceptada.codigo
        // La primera lectura no espera a la apertura: si los productos no están, se cargan ahora, en su hilo.
        if (piso.catalogo.value == null) piso.cargarCatalogo(productos())
        val conto = piso.alLeer(codigo.normalizado, codigo.simbologia, hora)
        val apertura = aperturaActual()
        // Lo del celular, en el momento de la lectura. Con una hoja o el precio en grande encima la lectura no contó: la
        // sesión de prueba no la anota (el operador no la vio, no vibró y su barra queda bajo la hoja: no la podría
        // marcar) y las columnas de la apertura pasan al siguiente intento que sí cuente.
        val c = if (_sesion.value != null && conto) contexto(hora, apertura) else null
        // La apertura ya está completa (sacar del bolsillo → primera lectura): a aperturas.csv si hay sesión.
        if (apertura.marcas.containsKey(PasoApertura.PRIMERA_LECTURA)) {
            RegistroAperturas.registrar(getApplication(), CsvAperturas.ORIGEN_APP, apertura)
        }
        if (c == null) {
            // Sin sesión basta la marca del panel: que el catálogo se cargue, sin esperarlo.
            CatalogoPrueba.precargar(getApplication())
            return
        }
        // El catálogo se carga con la primera lectura (fuera de la apertura): solo esa vez se espera, en su hilo.
        val catalogo = CatalogoPrueba.listo(getApplication())
        _sesion.update { it?.registrarLectura(e, c.copy(catalogo = catalogo)) }
    }

    /** La apertura de este escáner, con las marcas más recientes (la primera lectura llega justo después del evento). */
    private fun aperturaActual(): Apertura = aperturaMasReciente(controlador.estado.value.apertura, MarcasApertura.apertura)

    /** La app pasó a segundo plano: la apertura en curso se registra aunque no haya leído nada. */
    fun alDetenerse() {
        RegistroAperturas.registrar(getApplication(), CsvAperturas.ORIGEN_APP, aperturaActual())
    }

    private fun contexto(hora: Long, apertura: Apertura = aperturaActual()): Contexto {
        val estado = controlador.estado.value
        val c = _config.value
        return Contexto(
            hora = hora,
            modo = c.modo,
            motor = c.motor,
            // El rango que de verdad eligió la cámara; si todavía no lo dice, el que se pidió.
            rangoFps = estado.diagnostico.rangoFps.ifEmpty { c.rangoFpsPedido },
            // Las columnas de la apertura solo en el primer intento de cada apertura.
            medicion = medidor.medir(aperturas.medidas(apertura)),
            zoom = estado.zoom,
            linterna = estado.linterna,
            lente = c.lente.name,
            camaraFisica = estado.diagnostico.camaraFisica,
            resolucion = estado.diagnostico.resolucion,
            msCuadro = estado.diagnostico.msCuadro,
        )
    }

    // Ajustes

    fun cambiarConfig(nueva: ConfigEscaner) {
        if (nueva == _config.value) return
        _config.value = nueva
        preferencias.guardar(nueva)
        configurarControlador()
    }

    /**
     * Lo guardado, salvo la vibración y el bip mientras algo tapa el visor o la app está bloqueada hasta entrar
     * (docs/propuesta-interfaz.md, «Cómo se usa»: no vibrar «leído» por lo que no cuenta). Cambiar solo eso no rehace el
     * motor ni el Confirmador.
     */
    private fun configurarControlador() {
        val c = _config.value.sinRepetirALaVista()
        controlador.configurar(if (piso.hoja.value != null || piso.bloqueada) c.copy(vibracion = false, sonido = false) else c)
    }

    fun cambiarModo(modo: Modo) = cambiarConfig(_config.value.copy(modo = modo))

    /**
     * Enlaza la cámara desde el `onCreate` de [actividad], antes de que haya interfaz (ver
     * [ControladorCamara.enlazarTemprano]). [descuentoAbajoDp]: lo que la pantalla pone debajo del visor (la barra de
     * pestañas), para estimar la proporción la primera vez; después se usa la que midió Compose.
     */
    fun enlazarTemprano(actividad: ComponentActivity, pantalla: String, descuentoAbajoDp: Int, pantallaCompleta: Boolean = false) {
        val c = controlador as? ControladorCamara ?: return
        c.enlazarTemprano(actividad, pantalla) { estimarVisor(actividad, descuentoAbajoDp, pantallaCompleta) }
    }

    /** Las herramientas de medición vuelven a lo de fábrica; lo personal (bip, vibración, linterna) se queda. */
    fun restablecerAjustes() {
        val c = _config.value
        cambiarConfig(ConfigEscaner().copy(modo = c.modo, sonido = c.sonido, vibracion = c.vibracion, linternaAutomatica = c.linternaAutomatica))
    }

    // Catálogo de prueba (docs/escaner.md, «Búsqueda en el catálogo»)

    /** null mientras no se ha cargado: se carga con la primera lectura o con [prepararCatalogo]. */
    val catalogo: StateFlow<EstadoCatalogo?> get() = CatalogoPrueba.estado

    /** Para Ajustes: carga el catálogo si todavía no está, en segundo plano. */
    fun prepararCatalogo() = CatalogoPrueba.precargar(getApplication())

    /** El archivo que eligió el dueño con el selector del sistema: se copia a la memoria de la app. */
    fun cargarCatalogo(uri: Uri) = CatalogoPrueba.cargarArchivo(getApplication(), uri)

    fun usarCatalogoDeEjemplo() = CatalogoPrueba.usarEjemplo(getApplication())

    // Ficha de la cámara (docs/escaner.md, «Ficha de la cámara»)

    /** null mientras no se ha leído: se arma con el primer cuadro analizado o con [prepararFicha]. */
    val ficha: StateFlow<List<FichaLente>?> get() = FichaCamara.estado

    /** Para Ajustes: la arma si todavía no está, en segundo plano (sin abrir la cámara ni pedir su permiso). */
    fun prepararFicha() {
        viewModelScope.launch { FichaCamara.asegurar(getApplication()) }
    }

    // Sesión de prueba

    fun iniciarSesion(nombre: String) {
        if (_sesion.value != null) return
        val app = getApplication<Application>()
        // La CPU del primer intento cuenta desde aquí; su apertura va en él; aperturas.csv empieza vacío.
        medidor.reiniciarVentana()
        aperturas.olvidar()
        RegistroAperturas.borrar(app)
        _sesion.value = SesionPrueba(nombre.trim().ifEmpty { equipo.dispositivo }, System.currentTimeMillis())
        RegistroAperturas.sesionActiva(_sesion.value?.inicio)
    }

    /** Termina la sesión: sus archivos (intentos, recursos y aperturas) se borran; ya se exportaron o se descartaron. */
    fun terminarSesion() {
        val s = _sesion.value ?: return
        val app = getApplication<Application>()
        _sesion.value = null
        RegistroAperturas.sesionActiva(null)
        MonitorDeSesion.terminar(s.inicio)
        RegistroAperturas.borrar(app)
        viewModelScope.launch(Dispatchers.IO) { MonitorDeSesion.borrar(app, s.inicio) }
    }

    fun cambiarEsperado(codigo: String) = _sesion.update { it?.conEsperado(codigo) }

    fun marcarUltimo(resultado: ResultadoIntento) = _sesion.update { it?.marcarUltimo(resultado) }

    /** Un intento que no leyó o se canceló; un segundo toque a menos de 1 s del anterior se ignora (doble toque). */
    fun registrarFallo(resultado: ResultadoIntento) {
        if (_sesion.value == null || !antirreboteFallo.permite(SystemClock.elapsedRealtime())) return
        val hora = System.currentTimeMillis()
        _sesion.update { it?.registrarFallo(resultado, contexto(hora)) }
    }

    /** Deshace el último intento si fue un fallo registrado a mano (con su nota, si tenía). */
    fun deshacerFallo() {
        val s = _sesion.value ?: return
        val u = s.ultimo ?: return
        if (!s.puedeDeshacerFallo) return
        _sesion.value = s.quitarUltimoFallo()
        // Si llevaba las columnas de la apertura, las lleva el siguiente; su nota no pasa al que tome su número.
        if (u.medicion.apertura.tipo.isNotEmpty()) aperturas.olvidar()
        AnotacionesSesion.cambiar(s) { it.alQuitarIntento(u.n) }
        EditorAnotaciones.guardar(getApplication())
        antirreboteFallo.olvidar()
    }

    override fun onCleared() {
        controlador.cerrar()
    }
}

/**
 * La proporción del visor antes del primer layout: la ventana menos las barras del sistema y [descuentoAbajoDp]; con
 * [pantallaCompleta], la ventana entera (el visor va detrás de las barras).
 */
internal fun estimarVisor(actividad: Activity, descuentoAbajoDp: Int, pantallaCompleta: Boolean): Proporcion? {
    val densidad = actividad.resources.displayMetrics.density
    val descuento = (descuentoAbajoDp * densidad).roundToInt()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val m = actividad.windowManager.currentWindowMetrics
        val ancho = m.bounds.width()
        val alto = m.bounds.height()
        if (pantallaCompleta) return proporcionInicial(null, ancho, alto, 0, 0)
        val barras = m.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
        return proporcionInicial(null, ancho, alto, barras.top, barras.bottom, descuento)
    }
    // API 24–29: el tamaño real de la pantalla y las barras de los recursos del sistema.
    val tamano = android.graphics.Point()
    @Suppress("DEPRECATION")
    actividad.windowManager.defaultDisplay.getRealSize(tamano)
    if (pantallaCompleta) return proporcionInicial(null, tamano.x, tamano.y, 0, 0)
    return proporcionInicial(
        null, tamano.x, tamano.y, dimensionDelSistema(actividad, "status_bar_height"),
        dimensionDelSistema(actividad, "navigation_bar_height"), descuento,
    )
}

@android.annotation.SuppressLint("DiscouragedApi", "InternalInsetResource")
private fun dimensionDelSistema(actividad: Activity, nombre: String): Int {
    val id = actividad.resources.getIdentifier(nombre, "dimen", "android")
    return if (id > 0) actividad.resources.getDimensionPixelSize(id) else 0
}

/**
 * El mismo código solo vuelve a contar si se retiró de la mira (0.5, lo pidió el dueño): sostener el producto mientras el
 * cliente ve el precio ya no suma de más. Las demás piezas se suman con un toque en la tarjeta. Es un valor de las reglas
 * del núcleo, que no cambia: 0 es «nunca mientras siga a la vista».
 */
internal fun ConfigEscaner.sinRepetirALaVista(): ConfigEscaner = if (msParaRepetirAVista == 0L) this else copy(msParaRepetirAVista = 0)

/** Dónde se recuerda la última caja a la que se mandó un ticket (sin nada de la caja más que su id). */
private const val ARCHIVO_MANDAR = "mandar"

/**
 * La última caja se recuerda por sucursal enlazada: las cajas de una sucursal no existen en la otra. La de antes de la
 * 0.5.5 (sin sucursal) se sigue leyendo si la de la sucursal no está: en otra sucursal no coincide con ninguna caja y no
 * se elige.
 */
private fun deLaSucursal(llave: String, conexion: Conexion): String =
    conexion.estado.value.alta?.caja?.id?.lowercase()?.let { "$llave@$it" } ?: llave
private const val ULTIMA_CAJA = "ultima-caja"
private const val ULTIMA_CAJA_COBRO = "ultima-caja-cobro"
private const val ULTIMA_CAJA_CONTEO = "ultima-caja-conteo"

/** El Id del ticket y lo que salió sin respuesta ([IdsDeTicket]), en JSON. */
private const val IDS_DEL_TICKET = "ticket-ids"

/** La etiqueta del registro de lo que no se pudo leer o guardar del Id del ticket: `adb logcat -s IdsDeTicket`. */
private const val ETIQUETA_IDS = "IdsDeTicket"

/** El id de la lista de conteo que se está mandando y la firma de esa lista ([IdDeConteo]). */
private const val ID_CONTEO = "conteo-id"
private const val FIRMA_CONTEO = "conteo-firma"
