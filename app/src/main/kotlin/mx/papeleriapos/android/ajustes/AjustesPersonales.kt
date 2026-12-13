package mx.papeleriapos.android.ajustes

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import mx.papeleriapos.android.BuildConfig
import mx.papeleriapos.android.EscanerViewModel
import mx.papeleriapos.android.caja.Conexion
import mx.papeleriapos.android.caja.EstadoConexion
import mx.papeleriapos.android.caja.Red
import mx.papeleriapos.android.catalogo.CatalogoDeProductos
import mx.papeleriapos.android.catalogo.FuenteDeProductos
import mx.papeleriapos.android.entrada.Entrada
import mx.papeleriapos.android.principal.ContadoresRapido
import mx.papeleriapos.android.rapido.COMO_AGREGAR_MOSAICO_A_MANO
import mx.papeleriapos.android.ui.ALTO_TOCABLE
import mx.papeleriapos.android.ui.Destino
import mx.papeleriapos.android.ui.FilaDato
import mx.papeleriapos.android.ui.FilaInterruptor
import mx.papeleriapos.android.ui.FilaNavegacion
import mx.papeleriapos.android.ui.TituloSeccion
import mx.papeleriapos.escaner.ConfigEscaner

/**
 * Ajustes (docs/propuesta-interfaz.md, «Ajustes y herramientas de medición»): arriba lo de quien usa el celular (vibración
 * y bip, linterna automática, el botón rápido a la izquierda y las pistas), el mosaico para abrir rápido, la conexión con
 * la caja principal (la copia del catálogo) y, al final, las herramientas de medición, que se quedan porque se sigue
 * midiendo en la tienda.
 */
@Composable
fun PantallaAjustes(vm: EscanerViewModel, alAbrir: (Destino) -> Unit) {
    val config by vm.config.collectAsStateWithLifecycle()
    val zurdo by vm.piso.zurdo.collectAsStateWithLifecycle()
    val imprimirTicket by vm.piso.imprimirTicket.collectAsStateWithLifecycle()
    val contadores by vm.piso.contadores.collectAsStateWithLifecycle()
    val productos by vm.piso.catalogo.collectAsStateWithLifecycle()
    val conexion by Conexion.del(LocalContext.current).estado.collectAsStateWithLifecycle()
    val dePrueba by FuenteDeProductos.dePrueba.collectAsStateWithLifecycle()
    val contexto = LocalContext.current
    // Lee una sola vez «Pedir huella al abrir» (leerAjuste no hace nada si ya se leyó). En un efecto y no en remember: Lint
    // no deja que remember regrese Unit (RememberReturnType).
    LaunchedEffect(contexto) { Entrada.leerAjuste(contexto) }
    val pedirHuella by Entrada.pedirAlAbrir.collectAsStateWithLifecycle()
    var mensajeMosaico by remember { mutableStateOf<String?>(null) }
    var pistasDeNuevo by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.prepararProductos() }
    ContenidoAjustesPersonales(
        config = config,
        alCambiar = vm::cambiarConfig,
        zurdo = zurdo,
        alCambiarZurdo = vm.piso::cambiarZurdo,
        imprimirTicket = imprimirTicket,
        alCambiarImprimirTicket = vm.piso::cambiarImprimirTicket,
        alVolverAVerPistas = {
            vm.piso.volverAVerPistas()
            pistasDeNuevo = true
        },
        pistasDeNuevo = pistasDeNuevo,
        alAgregarMosaico = rememberAgregarMosaico { mensajeMosaico = it },
        mensajeMosaico = mensajeMosaico,
        productos = productos,
        conexion = conexion,
        productosDePrueba = dePrueba,
        contadores = contadores,
        alAbrir = alAbrir,
        pedirHuella = pedirHuella,
        hayBloqueo = Entrada.hayBloqueoSeguro(contexto),
        alCambiarPedirHuella = { Entrada.cambiarPedirAlAbrir(contexto, it) },
    )
}

@Composable
fun ContenidoAjustesPersonales(
    config: ConfigEscaner,
    alCambiar: (ConfigEscaner) -> Unit,
    zurdo: Boolean,
    alCambiarZurdo: (Boolean) -> Unit,
    /** «Imprimir ticket»: cómo sale la casilla del cobro. */
    imprimirTicket: Boolean = true,
    alCambiarImprimirTicket: (Boolean) -> Unit = {},
    alVolverAVerPistas: () -> Unit,
    /** Ya se pidieron otra vez: el botón lo dice. */
    pistasDeNuevo: Boolean,
    /** null = el celular no deja pedirlo desde la app (antes de Android 13): se explica cómo agregarlo a mano. */
    alAgregarMosaico: (() -> Unit)?,
    /** Lo que contestó el sistema la última vez que se pidió. */
    mensajeMosaico: String?,
    /** Los productos que usan Precio, Buscar y el ticket; null mientras se arman. */
    productos: CatalogoDeProductos?,
    /** La conexión con la caja principal (su alta y su copia). */
    conexion: EstadoConexion = EstadoConexion(leida = true),
    /** La herramienta «Productos de prueba» está encendida: los productos son los ficticios, no la copia. */
    productosDePrueba: Boolean = false,
    contadores: ContadoresRapido,
    alAbrir: (Destino) -> Unit,
    /** «Pedir huella al abrir» (apagado de fábrica). */
    pedirHuella: Boolean = false,
    /** Si el celular tiene bloqueo de pantalla: sin él no hay huella ni PIN que pedir. */
    hayBloqueo: Boolean = true,
    alCambiarPedirHuella: (Boolean) -> Unit = {},
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("pantalla-ajustes"),
    ) {
        TituloSeccion("Al escanear")
        FilaInterruptor(
            "Vibración", config.vibracion, { alCambiar(config.copy(vibracion = it)) },
            descripcion = "Vibra al leer. Si el celular tiene apagada la respuesta táctil, no vibra.",
        )
        FilaInterruptor(
            "Bip", config.sonido, { alCambiar(config.copy(sonido = it)) }, Modifier.testTag("ajuste-sonido"),
            descripcion = "Suena al leer.",
        )
        FilaInterruptor(
            "Linterna automática", config.linternaAutomatica, { alCambiar(config.copy(linternaAutomatica = it)) },
            descripcion = "La enciende sola si hay poca luz.",
        )

        TituloSeccion("Al cobrar")
        FilaInterruptor(
            "Imprimir ticket", imprimirTicket, alCambiarImprimirTicket, Modifier.testTag("ajuste-imprimir-ticket"),
            descripcion = if (imprimirTicket) "La casilla del cobro sale marcada; en cada venta se puede quitar. Lo imprime la caja principal."
            else "La casilla del cobro sale sin marcar; en cada venta se puede marcar.",
        )

        TituloSeccion("El botón rápido")
        FilaInterruptor(
            "Botón rápido a la izquierda", zurdo, alCambiarZurdo, Modifier.testTag("ajuste-zurdo"),
            descripcion = "Para usarlo con la mano izquierda: va al principio de la barra y las opciones salen en espejo.",
        )
        OutlinedButton(
            onClick = alVolverAVerPistas,
            enabled = !pistasDeNuevo,
            modifier = Modifier.fillMaxWidth().heightIn(min = ALTO_TOCABLE).testTag("volver-a-ver-pistas"),
        ) { Text(if (pistasDeNuevo) "Las pistas saldrán otra vez" else "Volver a ver las pistas") }

        TituloSeccion("Al abrir")
        FilaInterruptor(
            "Pedir huella al abrir", pedirHuella && hayBloqueo, alCambiarPedirHuella, Modifier.testTag("ajuste-pedir-huella"),
            descripcion = when {
                !hayBloqueo -> "Este celular no tiene bloqueo de pantalla: ponle uno para poder pedirla."
                pedirHuella -> "Al abrir la app, y al volver después de 10 minutos, pide la huella o el bloqueo del celular."
                else -> "Apagado: la app abre directo a trabajar. El bloqueo del celular sigue cuidándola."
            },
            habilitado = hayBloqueo,
        )

        TituloSeccion("Abrir rápido")
        Nota(
            "El mosaico «Precio» de Ajustes rápidos enseña un precio con un toque, aun con el celular bloqueado: desliza " +
                "desde arriba y tócalo.",
        )
        if (alAgregarMosaico != null) {
            OutlinedButton(
                onClick = alAgregarMosaico,
                modifier = Modifier.fillMaxWidth().heightIn(min = ALTO_TOCABLE).testTag("agregar-mosaico"),
            ) { Text("Agregar a Ajustes rápidos") }
        } else {
            Nota("Este celular no deja agregarlo desde la app. $COMO_AGREGAR_MOSAICO_A_MANO")
        }
        mensajeMosaico?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 4.dp).testTag("mensaje-mosaico"))
        }

        TituloSeccion("La conexión")
        FilaNavegacion(
            if (conexion.alta != null) "Conectado con la caja principal" else "Conectar con la caja principal",
            { alAbrir(Destino.CONEXION) },
            descripcion = textoConexion(conexion, productos, productosDePrueba),
            modifier = Modifier.testTag("abrir-conexion"),
        )
        if (productosDePrueba) {
            Nota("Precio, Buscar y el ticket están usando los productos de prueba (Herramientas de medición › El escáner), no la copia.")
        }

        TituloSeccion("Herramientas de medición")
        Nota("Para medir el escáner en la tienda: la sesión de prueba, el banco y las pruebas de estrés.")
        FilaNavegacion(
            "El escáner", { alAbrir(Destino.ESCANER) },
            descripcion = "Motor, franja, cámara, catálogo de prueba y diagnóstico",
            modifier = Modifier.testTag("abrir-escaner"),
        )
        FilaNavegacion("Sesión de prueba", { alAbrir(Destino.SESION) }, Modifier.testTag("abrir-sesion"))
        FilaNavegacion("Banco de pruebas", { alAbrir(Destino.BANCO) }, Modifier.testTag("abrir-banco"))
        FilaNavegacion("Pruebas de estrés", { alAbrir(Destino.ESTRES) }, Modifier.testTag("abrir-estres"))
        Etiqueta("El botón rápido, en este celular")
        for ((que, cuantas) in contadores.renglones()) FilaDato(que, cuantas.toString())
        Nota(
            "Sin el nombre de nadie: sirven para mover las fronteras del gesto si ↖ junta los errores. Salen solo con la " +
                "medición de la sesión de prueba (contadores-rapido.csv).",
        )

        // Al final: también está en el menú «Este celular» de la pantalla principal, que es por donde se llega.
        TituloSeccion("Esta app")
        FilaNavegacion(
            "Actualizar la app", { alAbrir(Destino.ACTUALIZAR) },
            descripcion = "Instalada: ${BuildConfig.VERSION_NAME}. Busca la versión nueva en GitHub solo cuando lo pides",
            modifier = Modifier.testTag("abrir-actualizar"),
        )
        Nota("Versión ${BuildConfig.VERSION_NAME} · ${BuildConfig.COMMIT}")
    }
}

/** Lo que dice el renglón de la conexión: la caja y la copia, o que falta el alta. */
internal fun textoConexion(c: EstadoConexion, productos: CatalogoDeProductos?, dePrueba: Boolean): String {
    if (!c.leida) return "Leyendo…"
    if (c.alta == null && c.sinAcceso) return "La caja le quitó el acceso a este celular: sin copia del catálogo. Ábrelo para darlo de alta otra vez"
    val alta = c.alta ?: return "Este celular no está dado de alta: sin copia del catálogo" + if (dePrueba) "" else ", al escanear no encuentra nada"
    val red = when (c.red) {
        Red.SIN_PROBAR -> ""
        Red.BUENA -> " · red buena"
        Red.LENTA -> " · red lenta"
        Red.CAIDA -> " · sin conexión"
    }
    val copia = when {
        c.copia != null -> "${c.copia.variantes} productos en la copia"
        c.bajando -> "bajando la copia"
        else -> "sin copia todavía"
    }
    val version = c.avisoVersion?.let { " · $it" }.orEmpty()
    return "${alta.caja.nombre} · $copia$red$version"
}
