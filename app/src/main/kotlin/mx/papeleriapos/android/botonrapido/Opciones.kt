package mx.papeleriapos.android.botonrapido

import mx.papeleriapos.android.principal.ModoApp

/*
 * Qué ofrece el botón rápido (docs/propuesta-interfaz.md, «Qué lleva cada modo»; 0.5). Cada dirección quiere decir
 * siempre lo mismo: ← busca; ↑ enseña lo que se tiene; ↖ es lo propio de la venta. Lo que un modo no tiene deja su lugar
 * vacío (se porta como cancelar) y lo apagado se queda en su lugar con su razón. Cobrar ya no va aquí: es el botón grande
 * de abajo.
 */

/** Lo que hace cada opción. */
enum class Accion { IMPRESIONES, BUSCAR, ENSENAR }

/** Una opción: en su [lugar], con su [nombre] y, si está apagada, [razonApagada] (lo que se dice al soltar en ella). */
data class OpcionRapida(val lugar: Lugar, val accion: Accion, val nombre: String, val razonApagada: String? = null) {
    val encendida: Boolean get() = razonApagada == null
}

/** Lo que se sabe del modo para decidir qué está encendido. */
data class EstadoOpciones(
    /** En la venta: la tarjeta tiene un producto, que es lo que enseña ↑. */
    val hayProducto: Boolean = false,
    /** Este celular tiene alta: ↖ «Impresiones» las pide a la caja principal. */
    val conAlta: Boolean = false,
    /** Cuántas faltan cobrar, si se sabe: «Impresiones · 4». */
    val impresiones: Int? = null,
)

/**
 * Lo que tiene el botón en [modo]. En la venta: ↑ «Enseñar al cliente» (el producto de la tarjeta, en grande),
 * ↖ «Impresiones» (sin alta, apagada en su lugar, para que el gesto se aprenda igual) y ← «Buscar». En Conteo, solo ← «Buscar».
 */
fun opcionesDe(modo: ModoApp, estado: EstadoOpciones): List<OpcionRapida> = when (modo) {
    ModoApp.VENTA -> listOf(
        OpcionRapida(
            Lugar.ARRIBA, Accion.ENSENAR, "Enseñar al cliente",
            if (estado.hayProducto) null else "Escanea un producto para enseñarlo.",
        ),
        OpcionRapida(
            Lugar.DIAGONAL, Accion.IMPRESIONES,
            estado.impresiones?.takeIf { it > 0 && estado.conAlta }?.let { "Impresiones · $it" } ?: "Impresiones",
            if (estado.conAlta) null else SIN_CONEXION_IMPRESIONES,
        ),
        OpcionRapida(Lugar.LADO, Accion.BUSCAR, "Buscar"),
    )
    ModoApp.CONTEO -> listOf(OpcionRapida(Lugar.LADO, Accion.BUSCAR, "Buscar"))
}

/** Mandar el ticket a una caja necesita el alta de este celular. */
const val SIN_CONEXION_MANDAR = "Mandarlo a una caja pide el alta del celular (Ajustes › La conexión)."

/** Las impresiones por cobrar viven en la caja principal: se piden con el alta del celular. */
const val SIN_CONEXION_IMPRESIONES = "Las impresiones piden el alta del celular (Ajustes › La conexión). Mientras, la caja las agrega con F2."

/** La flecha de cada lugar; en zurdo, en espejo (↗ y →). */
fun flecha(lugar: Lugar, zurdo: Boolean): String = when (lugar) {
    Lugar.ARRIBA -> "↑"
    Lugar.DIAGONAL -> if (zurdo) "↗" else "↖"
    Lugar.LADO -> if (zurdo) "→" else "←"
}

/** La etiqueta de una opción, con su flecha: la animación y la flecha enseñan la dirección del gesto. */
fun etiqueta(opcion: OpcionRapida, zurdo: Boolean): String = "${flecha(opcion.lugar, zurdo)} ${opcion.nombre}"

/** Lo que dice TalkBack del botón: «Opciones del ticket». */
fun nombreDelBoton(modo: ModoApp): String = when (modo) {
    ModoApp.VENTA -> "Opciones del ticket"
    ModoApp.CONTEO -> "Opciones del conteo"
}

/**
 * La burbuja de la primera vez en cada modo, sobre el botón: sus direcciones con lo que hace cada una. Se va al abrir el
 * menú en ese modo. null: el modo no tiene botón.
 */
fun pistaDe(modo: ModoApp, zurdo: Boolean): String? {
    val partes = opcionesDe(modo, EstadoOpciones()).map { "${flecha(it.lugar, zurdo)} ${corto(it.accion)}" }
    return if (partes.isEmpty()) null else "Pulsa y desliza: " + partes.joinToString(" · ")
}

private fun corto(accion: Accion): String = when (accion) {
    Accion.IMPRESIONES -> "impresiones"
    Accion.BUSCAR -> "buscar"
    Accion.ENSENAR -> "enseñar"
}

/** Mientras se abra con toques, arriba del menú, hasta que la persona elija [VECES_PARA_APRENDER] veces deslizando. */
const val PISTA_DESLIZAR = "Pulsa y desliza sin soltar"

/** Las veces que hay que elegir deslizando para que deje de salir [PISTA_DESLIZAR]. */
const val VECES_PARA_APRENDER = 3
