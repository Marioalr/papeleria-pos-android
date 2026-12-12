package mx.papeleriapos.android.caja

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * Un servicio de mentira para las pruebas: su llave ECDSA P-256, su certificado TLS hecho con ella (como el POS, con la de
 * `pos.llave`) y cómo contesta la identidad, versión 1 y 2, como `Descubrimiento.cs`.
 */
class ServicioDePrueba(val llaveDeLaCaja: String = "llave-de-prueba-" + "x".repeat(40), val llaves: KeyPair = nuevasLlaves()) {
    /** La llave pública en base64 de SubjectPublicKeyInfo, como la manda el alta. */
    val llavePublica: String = Base64.getEncoder().encodeToString(llaves.public.encoded)

    /** El certificado del servicio: firmado por sí mismo, con un nombre neutro, como el que hace el POS al arrancar. */
    val certificado: HeldCertificate by lazy { HeldCertificate.Builder().keyPair(llaves).commonName("Papelería POS").build() }

    /** Que [servidor] hable TLS con el certificado de este servicio. */
    fun usarTls(servidor: MockWebServer) {
        servidor.useHttps(HandshakeCertificates.Builder().heldCertificate(certificado).build().sslSocketFactory(), false)
    }

    /** Lo que contestaría `GET /api/identidad` desde [direccion] a [reto] para [cajaId]; con [otraLlave], firmado por otro servicio. */
    fun identidad(cajaId: String, reto: String, direccion: Direccion, otraLlave: KeyPair? = null, pruebaMal: Boolean = false): IdentidadServicioDto {
        val prueba = Identidad.pruebaEsperada(llaveDeLaCaja, cajaId, reto, direccion).let { if (pruebaMal) it.reversed() else it }
        val mensaje = "papeleria-pos/identidad-del-servicio/1\n${cajaId.lowercase()}\n$reto\n${direccion.firmable}\n$prueba".toByteArray()
        return IdentidadServicioDto(prueba.lowercase(), llavePublica, firmar(mensaje, otraLlave ?: llaves))
    }

    /**
     * Lo que contestaría `GET /api/identidad/2` por TLS en [direccion] (su IP y el puerto TLS) a [reto] para [cajaId], con la
     * llave [llaveDeEsta] de la caja (la de la forma nueva). Con [anterior], después de un cambio de llave: la de antes y su firma
     * de esta ([firmaDelCambio], o la buena si no se da).
     */
    fun identidadDos(
        cajaId: String,
        reto: String,
        direccion: Direccion,
        llaveDeEsta: String = llaveDeLaCaja,
        anterior: ServicioDePrueba? = null,
        firmaDelCambio: String? = anterior?.firmarCambioA(this),
    ): IdentidadServicioDosDto {
        val prueba = Identidad.pruebaDos(LlaveCaja.huellaSinTipo(llaveDeEsta), cajaId, reto, direccion.firmable, llavePublica, direccion.puerto)
        val firma = firmar(Identidad.mensajeFirmadoDos(cajaId, reto, direccion.firmable, llavePublica, direccion.puerto, prueba))
        return IdentidadServicioDosDto(prueba, llavePublica, direccion.puerto, firma, anterior?.llavePublica, firmaDelCambio)
    }

    /** La firma, con la llave de este servicio, de que [nueva] es la que sigue a la suya (un cambio de llave planeado). */
    fun firmarCambioA(nueva: ServicioDePrueba): String = firmar(Identidad.mensajeDelCambioDeLlave(llavePublica, nueva.llavePublica))

    /** Firma [mensaje] como .NET: ECDSA P-256 con SHA-256, los 64 bytes r ‖ s en base64. */
    fun firmar(mensaje: ByteArray, con: KeyPair = llaves): String {
        val firmante = Signature.getInstance("SHA256withECDSA")
        firmante.initSign(con.private)
        firmante.update(mensaje)
        return Base64.getEncoder().encodeToString(derAP1363(firmante.sign()))
    }

    /**
     * La respuesta de la identidad para [ruta], la versión 1 (por HTTP) o la 2 (por TLS), como si [direccion] fuera la IP y el
     * puerto en que este servidor recibió la pregunta.
     */
    fun contestarIdentidad(ruta: String, cajaId: String, direccion: Direccion, llaveDeEsta: String = llaveDeLaCaja): MockResponse {
        val reto = ruta.substringAfter("reto=").substringBefore('&')
        return if (ruta.startsWith("/api/identidad/2")) {
            MockResponse().setBody(JsonDelPos.encodeToString(IdentidadServicioDosDto.serializer(), identidadDos(cajaId, reto, direccion, llaveDeEsta)))
        } else {
            MockResponse().setBody(JsonDelPos.encodeToString(IdentidadServicioDto.serializer(), identidad(cajaId, reto, direccion)))
        }
    }

    companion object {
        fun nuevasLlaves(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

        /** La firma DER de Java como los 64 bytes r ‖ s (IEEE P1363) que manda .NET. */
        fun derAP1363(der: ByteArray): ByteArray {
            var i = 2
            fun entero(): ByteArray {
                require(der[i] == 0x02.toByte())
                val largo = der[i + 1].toInt()
                val bytes = der.copyOfRange(i + 2, i + 2 + largo)
                i += 2 + largo
                val sinCeros = bytes.dropWhile { it == 0.toByte() }.toByteArray()
                return ByteArray(32 - sinCeros.size) + sinCeros
            }
            val r = entero()
            val s = entero()
            return r + s
        }
    }
}

/**
 * Otra «PC» de la red de la tienda: 127.0.0.[n]. Cada caja principal de mentira en su propia IP de la interfaz local (Linux las
 * contesta todas) y en el mismo puerto TLS, como en la tienda: así «cambiar de IP» es otra IP con el mismo puerto.
 */
fun maquina(n: Int): InetAddress = InetAddress.getByName("127.0.0.$n")

/** Arranca [servidor] en la «PC» [n] y en [puerto] (0: uno libre); su dirección, sin llave. */
fun arrancarEn(servidor: MockWebServer, n: Int, puerto: Int = 0): Direccion {
    servidor.start(maquina(n), puerto)
    return Direccion("127.0.0.$n", servidor.port)
}

/**
 * Contra un POS de verdad (las pruebas que solo corren con `POS_URL`): su puerto TLS, el de la variable [variable] o, sin ella,
 * el HTTP más 2 (5080 → 5082, el de siempre).
 */
fun puertoCifradoDe(direccion: Direccion, variable: String = "POS_PUERTO_CIFRADO"): Int =
    System.getenv(variable)?.toIntOrNull() ?: (direccion.puerto + 2)

/** La red cifrada de un POS de verdad, con la llave del certificado que se vio (como al dar de alta). */
suspend fun ClienteCaja.cifradaDe(direccion: Direccion, puerto: Int = puertoCifradoDe(direccion)): Direccion =
    direccion.cifrada(puerto, abrirAlta(direccion.ip, puerto).llaveVista)
