package mx.papeleriapos.android.caja

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Falla pasajera del Android Keystore (servicio ocupado, TEE reiniciando tras actualización, IPC temporal): no indica
 * que la llave se haya perdido ni autoriza borrar el alta (auditoría 2, A5-07).
 */
class FallaPasajeraKeystore(mensaje: String, causa: Throwable? = null) : RuntimeException(mensaje, causa)

/** Cifra y descifra la llave de la caja antes de guardarla; las pruebas usan uno transparente. */
interface Cifrador {
    fun cifrar(texto: String): String

    /**
     * null si no se puede descifrar de forma definitiva (no existe llave en Keystore, otra llave AES, texto roto):
     * el celular tiene que darse de alta otra vez. Lanza [FallaPasajeraKeystore] ante una falla pasajera del Keystore.
     */
    fun descifrar(texto: String): String?

    /** Para las pruebas: guarda tal cual. */
    object Transparente : Cifrador {
        override fun cifrar(texto: String) = texto
        override fun descifrar(texto: String) = texto
    }
}

/**
 * La llave de la caja cifrada con una llave AES-256 (GCM) del Android Keystore (docs/propuesta-interfaz.md, «Dar de
 * alta el celular»: «guardar la llave que da el servicio, cifrada con el Android Keystore»). La llave AES no sale del
 * hardware (o del TEE) y es de esta app en este celular: un respaldo o una copia de los archivos de la app no sirve en
 * otro. Lo guardado es «iv:cifrado», en base64. No pide la huella para usarla (nunca se creó con
 * `setUserAuthenticationRequired`): así se lee al abrir sin pedir nada, y «Pedir huella al abrir» (Ajustes, apagado de
 * fábrica desde la 0.4.4) es solo de la app. No la cambies a una que pida la huella sin migrar las altas que ya están.
 *
 * Ante fallas pasajeras del Keystore reintenta antes de rendirse, nunca genera otra llave al descifrar y si la falla
 * persiste lanza [FallaPasajeraKeystore] para no borrar el alta del disco (auditoría 2, A5-07).
 */
class CifradorKeystore internal constructor(
    private val alias: String = ALIAS,
    private val reintentos: Int = REINTENTOS_POR_OMISION,
    private val esperar: (Long) -> Unit = { ms -> Thread.sleep(ms) },
    private val puerta: PuertaKeystore = PuertaAndroidKeystore(),
) : Cifrador {
    constructor(alias: String = ALIAS) : this(alias, REINTENTOS_POR_OMISION, { ms -> Thread.sleep(ms) }, PuertaAndroidKeystore())

    internal interface PuertaKeystore {
        fun buscar(alias: String): SecretKey?
        fun generar(alias: String): SecretKey
        fun cifrar(llave: SecretKey, claros: ByteArray): Pair<ByteArray, ByteArray>
        fun descifrar(llave: SecretKey, iv: ByteArray, cifrados: ByteArray): ByteArray
        fun borrar(alias: String)
    }

    private class PuertaAndroidKeystore : PuertaKeystore {
        override fun buscar(alias: String): SecretKey? {
            val almacen = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            return (almacen.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey
        }

        override fun generar(alias: String): SecretKey {
            val generador = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            generador.init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            return generador.generateKey()
        }

        override fun cifrar(llave: SecretKey, claros: ByteArray): Pair<ByteArray, ByteArray> {
            val cifrador = Cipher.getInstance(TRANSFORMACION)
            cifrador.init(Cipher.ENCRYPT_MODE, llave)
            return cifrador.iv to cifrador.doFinal(claros)
        }

        override fun descifrar(llave: SecretKey, iv: ByteArray, cifrados: ByteArray): ByteArray {
            val cifrador = Cipher.getInstance(TRANSFORMACION)
            cifrador.init(Cipher.DECRYPT_MODE, llave, GCMParameterSpec(128, iv))
            return cifrador.doFinal(cifrados)
        }

        override fun borrar(alias: String) {
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.deleteEntry(alias)
        }
    }

    private fun <T> conReintento(que: String, bloque: () -> T): T {
        var ultima: Throwable? = null
        for (intento in 0 until reintentos.coerceAtLeast(1)) {
            try {
                return bloque()
            } catch (e: Throwable) {
                if (esDefinitiva(e)) throw e
                ultima = e
                if (intento + 1 < reintentos) esperar(ESPERAS_MS.getOrElse(intento) { ESPERAS_MS.last() })
            }
        }
        throw FallaPasajeraKeystore("El Android Keystore falló al $que tras $reintentos intentos.", ultima)
    }

    private fun esDefinitiva(e: Throwable): Boolean =
        e is AEADBadTagException ||
            e is BadPaddingException ||
            e is IllegalBlockSizeException ||
            e is IllegalArgumentException

    private fun llaveParaCifrar(): SecretKey = conReintento("obtener o crear la llave") {
        puerta.buscar(alias) ?: puerta.generar(alias)
    }

    override fun cifrar(texto: String): String = conReintento("cifrar") {
        val (iv, cifrado) = puerta.cifrar(llaveParaCifrar(), texto.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(cifrado, Base64.NO_WRAP)
    }

    override fun descifrar(texto: String): String? {
        val partes = texto.split(':')
        if (partes.size != 2) return null
        val iv = try {
            Base64.decode(partes[0], Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val cifrados = try {
            Base64.decode(partes[1], Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            return null
        }
        // Nunca genera una llave nueva al descifrar: si no existe después de reintentar, el alta ya no es recuperable.
        val llave = conReintento("leer la llave") { puerta.buscar(alias) } ?: return null
        return try {
            val claros = conReintento("descifrar") { puerta.descifrar(llave, iv, cifrados) }
            String(claros, Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            // AEADBadTagException, BadPaddingException, IllegalBlockSizeException: otra llave del Keystore o texto dañado.
            null
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: ProviderException) {
            throw FallaPasajeraKeystore("El Android Keystore falló al descifrar.", e)
        }
    }

    /** Olvida la llave AES: lo cifrado con ella ya no se puede leer. */
    fun borrar() {
        try {
            puerta.borrar(alias)
        } catch (_: Exception) {
            // Si no estaba, no hay nada que borrar.
        }
    }

    companion object {
        const val ALIAS = "caja-llave"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMACION = "AES/GCM/NoPadding"
        internal const val REINTENTOS_POR_OMISION = 3
        private val ESPERAS_MS = longArrayOf(60L, 180L)
    }
}
