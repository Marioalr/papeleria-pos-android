package mx.papeleriapos.android.copia

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import mx.papeleriapos.android.archivo.escribirAtomico
import mx.papeleriapos.android.caja.JsonDelPos
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

@Serializable
private data class ExistenciasDelta(
    val version: Long,
    val versionExistencias: Long,
    val base: String? = null,
    val guardadaEn: Long,
    val existencias: Map<String, Double>,
)

/**
 * Las copias en la memoria privada de la app, una por sucursal enlazada (`files/copia/<id de la caja>/copia.json`), como
 * JSON propio: solo lo que [Copia] tiene, así que nunca hay usuarios ni clientes en el disco. Cada una se escribe entera y
 * atómica ([mx.papeleriapos.android.archivo.escribirAtomico]): si la app muere a la mitad queda la de antes. Bloquea: se
 * llama en el hilo de la conexión. Sin respaldo en la nube (`allowBackup="false"`).
 *
 * En hora pico, cuando solo cambian existencias (`existencias.json`), guarda únicamente el delta en lugar de reescribir
 * toda `copia.json` cada 30 s (auditoría 2, A5-11). La de antes de la 0.5.5 (`files/copia/copia.json`) se sigue leyendo
 * para su caja hasta que se guarda otra.
 */
class AlmacenCopia(private val carpeta: File) {
    private fun archivo(cajaId: String) = File(File(carpeta, limpio(cajaId)), ARCHIVO)
    private fun archivoExistencias(cajaId: String) = File(File(carpeta, limpio(cajaId)), ARCHIVO_EXISTENCIAS)
    private val deAntes get() = File(carpeta, ARCHIVO)

    /** La copia de esa caja; null si no hay o no se puede leer (entonces se vuelve a bajar completa). */
    fun leer(cajaId: String): Copia? {
        val base = leerDe(archivo(cajaId)) ?: leerDe(deAntes)?.takeIf { it.caja.id.equals(cajaId, ignoreCase = true) } ?: return null
        val delta = leerExistencias(cajaId) ?: return base
        if (delta.version != base.version || delta.base != base.base || delta.versionExistencias < base.versionExistencias) return base
        if (delta.existencias.isEmpty() && delta.versionExistencias == base.versionExistencias) return base
        val productos = base.productos.map { p ->
            val cant = delta.existencias[p.varianteId.lowercase()]
            if (cant != null && p.llevaInventario && p.existencia != cant) p.copy(existencia = cant) else p
        }
        return base.copy(versionExistencias = delta.versionExistencias, productos = productos, guardadaEn = maxOf(base.guardadaEn, delta.guardadaEn))
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun leerDe(f: File): Copia? {
        if (!f.isFile) return null
        return try {
            f.inputStream().buffered().use { JsonDelPos.decodeFromStream<Copia>(it) }
        } catch (e: Exception) {
            // IOException, o un JSON de otra versión de la app que ya no se entiende: se baja otra vez.
            null
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun leerExistencias(cajaId: String): ExistenciasDelta? {
        val f = archivoExistencias(cajaId)
        if (!f.isFile) return null
        return try {
            f.inputStream().buffered().use { JsonDelPos.decodeFromStream<ExistenciasDelta>(it) }
        } catch (_: Exception) {
            null
        }
    }

    /** Guarda la copia completa en la carpeta de su caja y limpia el delta de existencias. */
    @OptIn(ExperimentalSerializationApi::class)
    fun guardar(copia: Copia) {
        val f = archivo(copia.caja.id)
        f.parentFile?.mkdirs()
        val bytes = ByteArrayOutputStream(1 shl 20).also { JsonDelPos.encodeToStream(copia, it) }.toByteArray()
        try {
            f.escribirAtomico(bytes)
            archivoExistencias(copia.caja.id).delete()
            File(f.parentFile, "$ARCHIVO_EXISTENCIAS.tmp").delete()
            // La de antes ya no hace falta: la de su caja está en su carpeta.
            if (deAntes.isFile && leerDe(deAntes)?.caja?.id.equals(copia.caja.id, ignoreCase = true)) borrarDeAntes()
        } catch (e: IOException) {
            // Sin disco: la copia sigue en memoria y se vuelve a intentar con el siguiente cambio.
        }
    }

    /**
     * Guarda solo las existencias que cambiaron (`existencias.json`), sin reescribir `copia.json` entero cada 30 s
     * (auditoría 2, A5-11). Si no hay copia base en disco o el delta acumuló demasiadas entradas, compacta con [guardar].
     */
    @OptIn(ExperimentalSerializationApi::class)
    fun guardarExistencias(copia: Copia, cambiadas: Map<String, Double>) {
        if (!archivo(copia.caja.id).isFile) {
            guardar(copia)
            return
        }
        val previo = leerExistencias(copia.caja.id)?.takeIf {
            it.version == copia.version && it.base == copia.base && it.versionExistencias <= copia.versionExistencias
        }
        val combinadas = LinkedHashMap<String, Double>(previo?.existencias.orEmpty())
        combinadas.putAll(cambiadas)
        if (combinadas.size > MAX_DELTA_EXISTENCIAS) {
            guardar(copia)
            return
        }
        val delta = ExistenciasDelta(copia.version, copia.versionExistencias, copia.base, copia.guardadaEn, combinadas)
        val f = archivoExistencias(copia.caja.id)
        f.parentFile?.mkdirs()
        val bytes = ByteArrayOutputStream(1024).also { JsonDelPos.encodeToStream(delta, it) }.toByteArray()
        try {
            f.escribirAtomico(bytes)
        } catch (_: IOException) {
            // Sigue en memoria y se vuelve a intentar con el siguiente cambio.
        }
    }

    /** Borra la copia de esa caja (y la de antes, si era suya). */
    fun borrar(cajaId: String) {
        val f = archivo(cajaId)
        f.delete()
        File(f.parentFile, "$ARCHIVO.tmp").delete()
        archivoExistencias(cajaId).delete()
        File(f.parentFile, "$ARCHIVO_EXISTENCIAS.tmp").delete()
        f.parentFile?.delete()
        if (leerDe(deAntes)?.caja?.id.equals(cajaId, ignoreCase = true)) borrarDeAntes()
    }

    private fun borrarDeAntes() {
        deAntes.delete()
        File(carpeta, "$ARCHIVO.tmp").delete()
    }

    /** Solo letras, cifras y guiones: el id de la caja nunca arma otra ruta. */
    private fun limpio(cajaId: String) = cajaId.lowercase().filter { it.isLetterOrDigit() || it == '-' }.take(64).ifEmpty { "caja" }

    companion object {
        const val CARPETA = "copia"
        private const val ARCHIVO = "copia.json"
        private const val ARCHIVO_EXISTENCIAS = "existencias.json"
        private const val MAX_DELTA_EXISTENCIAS = 500
    }
}
