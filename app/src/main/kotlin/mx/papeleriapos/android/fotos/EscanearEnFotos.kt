package mx.papeleriapos.android.fotos

import mx.papeleriapos.android.catalogo.CatalogoDeProductos
import mx.papeleriapos.android.copia.Copia
import mx.papeleriapos.escaner.Fase
import mx.papeleriapos.escaner.nucleo.Simbologia

/*
 * Escanear dentro de «Fotos de productos» (0.5.12, docs/propuesta-fotos-escanear.md): el código que se lee en el visor de
 * arriba abre la ficha de su producto. Aquí lo que no depende de la cámara ni de la pantalla, para probarlo en la JVM.
 */

/** Lo que hace en Fotos un código leído. */
sealed interface DestinoDeLectura {
    val codigo: String

    /** Abre la ficha de esa variante (la de un paquete es la de su producto). */
    data class Ficha(override val codigo: String, val varianteId: String) : DestinoDeLectura

    /** El código es de varios productos: la lista enseña solo esos, para elegir uno. */
    data class Varios(override val codigo: String, val varianteIds: Set<String>) : DestinoDeLectura

    /** No está en la copia (o su variante no está en la lista de Fotos): se dice y no se abre nada. */
    data class NoEsta(override val codigo: String) : DestinoDeLectura
}

/**
 * Lo que hace [normalizado] en Fotos, con la misma regla de los códigos que la venta ([CatalogoDeProductos.productosDe]:
 * GTIN, UPC con su cero, presentaciones). Cada producto da su variante (`cobro.presentacion.varianteId`) y solo cuentan las
 * que están en la lista de Fotos ([Copia.productos]); varias presentaciones de la misma variante abren una sola ficha. No
 * mira «Solo los que no tienen foto»: un producto con foto también se abre, para cambiarla.
 */
fun destinoDeLectura(catalogo: CatalogoDeProductos, copia: Copia, normalizado: String, simbologia: Simbologia): DestinoDeLectura {
    val enLaLista = copia.productos.mapTo(HashSet()) { it.varianteId.lowercase() }
    val ids = catalogo.productosDe(normalizado, simbologia)
        .mapNotNull { it.cobro?.presentacion?.varianteId?.lowercase() }
        .filterTo(LinkedHashSet()) { it in enLaLista }
    return when (ids.size) {
        0 -> DestinoDeLectura.NoEsta(normalizado)
        1 -> DestinoDeLectura.Ficha(normalizado, ids.first())
        else -> DestinoDeLectura.Varios(normalizado, ids)
    }
}

/**
 * Que la ficha recién cerrada no se vuelva a abrir sola. Mientras la ficha está abierta el visor sale de la pantalla y la
 * cámara se apaga; al regresar vuelve a empezar y el analizador ya no recuerda «Ya leído: retíralo», así que el código que
 * sigue a la vista se leería otra vez. Ese código se ignora hasta que se lee otro o sale de la vista: un tramo de cuadros
 * sin código ([Fase.ESCANEANDO]) de [ausenciaMs], como la regla de siempre para volver a leer.
 *
 * El primer tramo al volver de la ficha tolera más ([primerTramoMs], revisión R3): ESCANEANDO también es «el código está a
 * la vista y la cámara todavía no lo encuentra», y recién encendida, mientras enfoca y ajusta la luz, puede tardar más de
 * medio segundo. Solo ese primero: después, la regla de siempre.
 */
class SinReabrir(
    private val ausenciaMs: Long = AUSENCIA_MS,
    private val primerTramoMs: Long = PRIMER_TRAMO_MS,
) {
    private var ignorado: String? = null
    /** Desde cuándo llegan cuadros sin código (null: hay código a la vista, o todavía no llegan cuadros). */
    private var sinCodigoDesde: Long? = null
    /** Todavía no termina el primer tramo sin código desde que se cerró la ficha. */
    private var primero = false

    private val exigido: Long get() = if (primero) primerTramoMs else ausenciaMs

    /** Se cerró la ficha que abrió [codigo]. */
    @Synchronized
    fun fichaCerrada(codigo: String) {
        ignorado = codigo
        sinCodigoDesde = null
        primero = true
    }

    /** Se salió de Fotos: al volver, lo que se vea cuenta otra vez (abrir Fotos de nuevo es querer esa ficha). */
    @Synchronized
    fun olvidar() {
        ignorado = null
        sinCodigoDesde = null
        primero = false
    }

    /** Cada cambio de fase del escáner, con la hora (ms, del mismo reloj que [deja]). */
    @Synchronized
    fun fase(fase: Fase, ahora: Long) {
        if (ignorado == null) return
        if (fase == Fase.ESCANEANDO) {
            if (sinCodigoDesde == null) sinCodigoDesde = ahora
            return
        }
        // Salió de «sin código»: si lo fue el tiempo suficiente, el código ya salió de la vista.
        val desde = sinCodigoDesde ?: return
        if (ahora - desde >= exigido) ignorado = null
        sinCodigoDesde = null
        primero = false
    }

    /** Si la lectura de [codigo] cuenta. Otro código deja de ignorar al de la ficha cerrada. */
    @Synchronized
    fun deja(codigo: String, ahora: Long): Boolean {
        val i = ignorado ?: return true
        val desde = sinCodigoDesde
        if (codigo != i || (desde != null && ahora - desde >= exigido)) {
            ignorado = null
            return true
        }
        return false
    }

    companion object {
        /** La misma ausencia que pide el escáner para volver a leer un código (`msAusenciaParaRepetir`). */
        const val AUSENCIA_MS = 500L

        /** El primer tramo al volver de la ficha: la cámara recién encendida enfoca y ajusta la luz. */
        const val PRIMER_TRAMO_MS = 2_000L
    }
}
