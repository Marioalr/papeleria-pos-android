package mx.papeleriapos.android.caja

import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * La prueba de que un servicio encontrado en la red es la caja principal que dio de alta a este celular
 * (docs/celular-como-caja.md, «Si la caja principal cambia de IP»; `Descubrimiento.cs` del POS). Antes de mandarle la
 * llave a una dirección nueva se le manda un reto y se revisan dos cosas de lo que contesta:
 *
 * 1. La prueba: HMAC-SHA256 sobre «papeleria-pos/identidad/1», el id de la caja, el reto y la dirección, con la huella de
 *    la llave de la caja (SHA-256 de la llave, en hexadecimal y mayúsculas) como llave del HMAC. Solo la tiene el servicio
 *    que dio de alta a esta caja; la llave nunca viaja. La dirección evita que otro equipo pase la pregunta y se quede en
 *    medio; el reto nuevo evita repetir una respuesta vieja.
 * 2. La firma: ECDSA P-256 con SHA-256 (64 bytes, formato IEEE P1363) de lo mismo más la prueba, con la llave pública del
 *    servicio que se guardó en el alta. Una copia de la base en otra PC sabe la huella, pero no firma como el servicio.
 *
 * Esa es la versión 1, por HTTP: con la red cifrada (auditoría 2, A6-12; docs/propuestas/sesion-y-tls.md del POS, decisión 1)
 * solo la contesta una caja principal que todavía no habla TLS, y solo para una llave de antes. Un celular que ya habla
 * cifrado pregunta la versión 2 ([revisarDos]), por TLS: la prueba cubre también la llave del certificado que vio en el saludo
 * y el puerto TLS, y su llave del HMAC es la huella de la forma nueva ([LlaveCaja.huellaSinTipo]). Cada uso de la firma lleva su
 * propio prefijo: una firma de la identidad no sirve como cambio de llave, ni la de la versión 1 como la de la 2.
 */
object Identidad {
    private const val VERSION = "papeleria-pos/identidad/1"
    private const val VERSION_DE_LA_FIRMA = "papeleria-pos/identidad-del-servicio/1"
    private const val VERSION_DOS = "papeleria-pos/identidad/2"
    private const val VERSION_DE_LA_FIRMA_DOS = "papeleria-pos/identidad-del-servicio/2"
    private const val VERSION_DEL_CAMBIO_DE_LLAVE = "papeleria-pos/cambio-de-llave-del-servicio/1"

    /** Un reto nuevo, al azar: 32 bytes en base64 para URL, sin «=». */
    fun nuevoReto(aleatorio: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(32).also { aleatorio.nextBytes(it) }
        // Okio (viene con OkHttp): java.util.Base64 es de la API 26 y la app corre desde la 24.
        return bytes.toByteString().base64Url().trimEnd('=')
    }

    /** La huella de la llave de la caja, lo único que el servicio guarda de ella. */
    fun huellaDeLaLlave(llave: String): String =
        MessageDigest.getInstance("SHA-256").digest(llave.toByteArray(Charsets.UTF_8)).joinToString("") { "%02X".format(it) }

    /** La prueba que debe contestar el servicio de verdad. */
    fun pruebaEsperada(llave: String, cajaId: String, reto: String, direccion: Direccion): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(huellaDeLaLlave(llave).toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val mensaje = "$VERSION\n${cajaId.lowercase()}\n$reto\n${direccion.firmable}"
        return mac.doFinal(mensaje.toByteArray(Charsets.UTF_8)).joinToString("") { "%02X".format(it) }
    }

    /**
     * Si lo que contestó el servicio en [direccion] prueba que es la caja principal de esta caja: la prueba coincide (sin
     * importar mayúsculas, comparada en tiempo constante) y la firma es de [llaveDelServicio] (la del alta, en base64 de
     * SubjectPublicKeyInfo). Sin llave del servicio guardada (un alta de antes) basta la prueba.
     */
    fun esLaCajaPrincipal(
        respuesta: IdentidadServicioDto,
        llave: String,
        llaveDelServicio: String?,
        cajaId: String,
        reto: String,
        direccion: Direccion,
    ): Boolean {
        val esperada = pruebaEsperada(llave, cajaId, reto, direccion)
        val contesto = respuesta.prueba.uppercase()
        if (!MessageDigest.isEqual(contesto.toByteArray(Charsets.US_ASCII), esperada.toByteArray(Charsets.US_ASCII))) return false
        if (llaveDelServicio.isNullOrEmpty()) return true
        val mensaje = "$VERSION_DE_LA_FIRMA\n${cajaId.lowercase()}\n$reto\n${direccion.firmable}\n$esperada"
        return firmaValida(llaveDelServicio, mensaje.toByteArray(Charsets.UTF_8), respuesta.firma)
    }

    /** Si [firma] (base64, P1363 de 64 bytes) es de esa llave pública sobre ese mensaje; cualquier cosa rara, no. */
    fun firmaValida(llavePublica: String, mensaje: ByteArray, firma: String?): Boolean {
        if (firma.isNullOrEmpty() || firma.length > 1024 || llavePublica.length > 1024) return false
        return try {
            val publica = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(llavePublica.decodeBase64()?.toByteArray() ?: return false))
            val bytes = firma.decodeBase64()?.toByteArray() ?: return false
            if (bytes.size != 64) return false
            val verificador = Signature.getInstance("SHA256withECDSA")
            verificador.initVerify(publica)
            verificador.update(mensaje)
            verificador.verify(p1363ADer(bytes))
        } catch (e: Exception) {
            // IllegalArgumentException del base64, InvalidKeySpecException, SignatureException…
            false
        }
    }

    // ---- La versión 2, por TLS ----

    /**
     * La prueba de la versión 2 (`Descubrimiento.PruebaDos` del POS): HMAC-SHA256 de la versión, el id de la caja, el reto, la
     * dirección TLS («ip:puerto», la IP a la que se conectó el celular y el puerto cifrado), la llave pública del certificado que
     * se vio en el saludo y el puerto TLS, con [huellaSinTipo] como llave. En hexadecimal y mayúsculas.
     */
    fun pruebaDos(huellaSinTipo: String, cajaId: String, reto: String, direccion: String, llaveDelCertificado: String, puertoCifrado: Int): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(huellaSinTipo.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val mensaje = "$VERSION_DOS\n${cajaId.lowercase()}\n$reto\n$direccion\n$llaveDelCertificado\n$puertoCifrado"
        return mac.doFinal(mensaje.toByteArray(Charsets.UTF_8)).joinToString("") { "%02X".format(it) }
    }

    /** Lo que firma el servicio en la versión 2 (`Descubrimiento.MensajeFirmadoDos`): lo mismo de [pruebaDos] y la prueba. */
    fun mensajeFirmadoDos(cajaId: String, reto: String, direccion: String, llaveDelCertificado: String, puertoCifrado: Int, prueba: String): ByteArray =
        "$VERSION_DE_LA_FIRMA_DOS\n${cajaId.lowercase()}\n$reto\n$direccion\n$llaveDelCertificado\n$puertoCifrado\n$prueba".toByteArray(Charsets.UTF_8)

    /** Lo que firma la llave de antes del servicio al cambiarla (`Descubrimiento.MensajeDelCambioDeLlave`): las dos llaves públicas. */
    fun mensajeDelCambioDeLlave(anterior: String, nueva: String): ByteArray =
        "$VERSION_DEL_CAMBIO_DE_LLAVE\n$anterior\n$nueva".toByteArray(Charsets.UTF_8)

    /**
     * Si [nueva] es la llave del servicio que sigue a [anterior]: firmada con la de antes (decisión 1, «un cambio de llave
     * firmado por la anterior»). La misma llave no es un cambio.
     */
    fun cambioDeLlaveValido(anterior: String, nueva: String, firma: String?): Boolean =
        anterior != nueva && firmaValida(anterior, mensajeDelCambioDeLlave(anterior, nueva), firma)

    /** Lo que dice la identidad versión 2 de un servicio ([revisarDos]). */
    sealed interface ResultadoDos {
        /** Es la caja principal de esta caja, con la llave del servicio guardada (o, sin guardada, con la que se vio). */
        data class Probo(val llaveDelServicio: String) : ResultadoDos

        /** Es la misma caja principal, que cambió su llave: [nueva] viene firmada con la guardada. Desde ahora solo la nueva. */
        data class CambioDeLlave(val nueva: String) : ResultadoDos

        /** Sabe la huella de la llave de esta caja, pero firma con otra llave sin un cambio firmado: otra caja principal. */
        data object OtraLlave : ResultadoDos

        /** La prueba o la firma no cuadran: no es la caja principal de esta caja. */
        data object NoProbo : ResultadoDos
    }

    /**
     * Lo que contestó `GET api/identidad/2` por TLS en [direccion] (la IP y el puerto TLS a los que se conectó), como
     * `ReencuentroDeLaPrincipal.RevisarDosAsync` de la caja de Windows. [vista] es la llave pública del certificado de esa
     * conexión: la prueba se calcula con ella, así que alguien en medio con otro certificado que le pase la pregunta al
     * servicio de verdad no cuadra, y no puede calcular la buena sin la huella de la llave de esta caja. Con otra llave que la
     * guardada, solo es la misma caja principal si la nueva viene firmada con la guardada ([cambioDeLlaveValido]).
     */
    fun revisarDos(
        respuesta: IdentidadServicioDosDto,
        vista: String,
        llave: String,
        llaveDelServicio: String?,
        cajaId: String,
        reto: String,
        direccion: Direccion,
    ): ResultadoDos {
        val esperada = pruebaDos(LlaveCaja.huellaSinTipo(llave), cajaId, reto, direccion.firmable, vista, direccion.puerto)
        val contesto = respuesta.prueba.uppercase()
        if (respuesta.puertoCifrado != direccion.puerto || respuesta.llaveDelServicio != vista ||
            !MessageDigest.isEqual(contesto.toByteArray(Charsets.US_ASCII), esperada.toByteArray(Charsets.US_ASCII)) ||
            !firmaValida(vista, mensajeFirmadoDos(cajaId, reto, direccion.firmable, vista, direccion.puerto, respuesta.prueba), respuesta.firma)
        ) {
            return ResultadoDos.NoProbo
        }
        if (llaveDelServicio == null || vista == llaveDelServicio) return ResultadoDos.Probo(vista)
        return if (respuesta.llaveAnterior == llaveDelServicio && cambioDeLlaveValido(llaveDelServicio, vista, respuesta.firmaDelCambio)) {
            ResultadoDos.CambioDeLlave(vista)
        } else {
            ResultadoDos.OtraLlave
        }
    }

    /**
     * Unas letras para reconocer la llave de un servicio en el registro («a1b2c3d4»), sin escribirla entera
     * (`Descubrimiento.HuellaDeLaLlave` del POS). No sirve para compararla al dar de alta: para eso, [HuellaLarga].
     */
    fun huellaCorta(llavePublica: String?): String =
        if (llavePublica == null) "ninguna"
        else MessageDigest.getInstance("SHA-256").digest(llavePublica.toByteArray(Charsets.US_ASCII)).take(4).joinToString("") { "%02x".format(it) }

    /** La firma de 64 bytes (r ‖ s) como la secuencia DER que entiende `Signature` de Java. */
    internal fun p1363ADer(rs: ByteArray): ByteArray {
        fun entero(bytes: ByteArray): ByteArray {
            var inicio = 0
            while (inicio < bytes.size - 1 && bytes[inicio] == 0.toByte()) inicio++
            val sinCeros = bytes.copyOfRange(inicio, bytes.size)
            val conSigno = if (sinCeros[0] < 0) byteArrayOf(0) + sinCeros else sinCeros
            return byteArrayOf(0x02, conSigno.size.toByte()) + conSigno
        }
        val r = entero(rs.copyOfRange(0, 32))
        val s = entero(rs.copyOfRange(32, 64))
        return byteArrayOf(0x30, (r.size + s.size).toByte()) + r + s
    }
}

/**
 * La llave de esta caja (el celular dado de alta como caja) como la ve el servicio (`LlaveCaja` del POS, en `Turno.cs`). El
 * servicio guarda solo su huella, de una de dos formas: la de antes ([huellaDeAntes], SHA-256 en hexadecimal) es de una llave
 * que pudo verse en el Wi-Fi cuando todo viajaba en claro; la nueva lleva el tipo de equipo y otra codificación con su propio
 * contexto, y es de una llave que nació o se estrenó por TLS. [huellaSinTipo] es la nueva sin el tipo: la llave del HMAC de la
 * identidad versión 2 y lo que se manda al estrenar una llave. La calculan igual el servicio, la caja y la app, con los mismos
 * casos de prueba en los dos repositorios.
 */
object LlaveCaja {
    private const val CONTEXTO = "papeleria-pos/llave-de-caja/2\n"

    /** Una llave nueva, al azar: 32 bytes en base64 para URL, sin «=» (como `LlaveCaja.Nueva`). */
    fun nueva(aleatorio: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(32).also { aleatorio.nextBytes(it) }
        return bytes.toByteString().base64Url().trimEnd('=')
    }

    /** La forma nueva sin el tipo: SHA-256 del contexto y la llave, en base64 para URL sin «=» (43 letras). */
    fun huellaSinTipo(llave: String): String = (CONTEXTO + llave).toByteArray(Charsets.UTF_8).toByteString().sha256().base64Url().trimEnd('=')

    /** La forma de antes: la misma que [Identidad.huellaDeLaLlave]. */
    fun huellaDeAntes(llave: String): String = Identidad.huellaDeLaLlave(llave)
}

/**
 * La huella larga de la llave del servicio (`HuellaLarga` del POS): la que compara el dueño al dar de alta el celular, entre
 * lo que enseña la app (la llave del certificado de su conexión TLS) y Configuración › Cajas de la caja principal; y la que
 * enseña Ajustes › La conexión de la llave guardada, para compararla en la visita (decisión 2, c). 20 caracteres en grupos de
 * 4 (100 bits), del alfabeto base32 sin las letras que se confunden (I, L, O, U). La de 8 letras de la bitácora del POS no
 * sirve para esto.
 */
object HuellaLarga {
    private const val CONTEXTO = "papeleria-pos/huella-del-servicio/1\n"
    private const val ALFABETO = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** De la llave pública del servicio (SubjectPublicKeyInfo en base64, como se guarda); null si no se lee o está vacía. */
    fun de(llavePublica: String?): String? {
        val llave = base64Estricto(llavePublica)?.takeIf { it.isNotEmpty() } ?: return null
        val hash = MessageDigest.getInstance("SHA-256").digest(CONTEXTO.toByteArray(Charsets.US_ASCII) + llave)
        val texto = StringBuilder(24)
        for (i in 0 until 20) {
            if (i > 0 && i % 4 == 0) texto.append('-')
            val bit = i * 5
            val dos = ((hash[bit / 8].toInt() and 0xFF) shl 8) or (hash[bit / 8 + 1].toInt() and 0xFF)
            texto.append(ALFABETO[(dos shr (11 - bit % 8)) and 0x1F])
        }
        return texto.toString()
    }
}

/**
 * Base64 como lo lee .NET (`Convert.FromBase64String`): sin contar los espacios, de 4 en 4, solo el alfabeto normal y el «=»
 * al final. Okio es más laxo (acepta el de URL y un último grupo incompleto): para la huella larga tiene que dar lo mismo que
 * el POS con lo que no es base64. null si no lo es.
 */
internal fun base64Estricto(texto: String?): ByteArray? {
    val limpio = texto?.filterNot { it == ' ' || it == '\t' || it == '\r' || it == '\n' } ?: return null
    if (limpio.length % 4 != 0) return null
    val sinRelleno = limpio.trimEnd('=')
    if (limpio.length - sinRelleno.length > 2) return null
    if (!sinRelleno.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' }) return null
    return limpio.decodeBase64()?.toByteArray()
}
