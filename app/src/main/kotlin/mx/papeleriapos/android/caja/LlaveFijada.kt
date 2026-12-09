package mx.papeleriapos.android.caja

import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okio.ByteString.Companion.toByteString
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * TLS con la caja principal, con la llave del servicio fijada (auditoría 2, A6-12; docs/propuestas/sesion-y-tls.md del POS,
 * decisión 1; `LlaveFijada.cs` y `RedCaja.cs` de la caja de Windows). El certificado de la caja principal es suyo, firmado por
 * sí mismo con la llave de `pos.llave`: se acepta solo si su llave pública (SubjectPublicKeyInfo) es la que este celular guarda
 * desde el alta, comparada en tiempo constante. El nombre, las fechas y la cadena no cuentan: la IP de la caja principal
 * cambia, la PC puede no tener la hora bien y no hay ninguna autoridad de por medio.
 *
 * Solo el cliente de la caja principal ([ClienteCaja]) usa esto: el de GitHub (`actualizar/ClienteGithub.kt`) sigue con la
 * validación normal de Android. Nada aquí «acepta cualquier certificado», salvo [primerContacto], que solo anota la llave que
 * vio para el alta y para la identidad versión 2, y cuyas conexiones nunca sirven para lo demás.
 */
object LlaveFijada {
    /**
     * Lo más que se espera el saludo TLS de una conexión nueva (docs/propuestas/sesion-y-tls.md del POS, «El costo de la primera
     * conexión TLS»): la primera de la caja principal puede tardar varios segundos mientras Windows prepara lo suyo. Va aparte de
     * conectar (TCP, [ClienteCaja.MS_CONEXION]): una caja principal apagada se nota en lo que tarda conectar, como antes, y un
     * saludo lento no se confunde con «sin conexión».
     */
    const val MS_SALUDO = 15_000L

    /** La llave pública de un certificado como la guarda el celular: SubjectPublicKeyInfo en base64 (con «=»). null si no se lee. */
    fun llaveDe(certificado: Certificate?): String? = try {
        certificado?.publicKey?.encoded?.takeIf { it.isNotEmpty() }?.toByteString()?.base64()
    } catch (e: RuntimeException) {
        null
    }

    /**
     * Si el certificado trae esa llave pública (la guardada, en base64), comparada en tiempo constante. Sin certificado, sin
     * llave guardada o con una que no se lee: no.
     */
    fun esLaLlave(certificado: Certificate?, llaveDelServicio: String?): Boolean {
        val esperada = base64Estricto(llaveDelServicio)?.takeIf { it.isNotEmpty() } ?: return false
        val vista = try {
            certificado?.publicKey?.encoded
        } catch (e: RuntimeException) {
            null
        } ?: return false
        return MessageDigest.isEqual(vista, esperada)
    }

    /** El certificado no trae la llave guardada: no es la caja principal de este celular (o alguien se metió en medio). */
    class OtraLlave : CertificateException("El certificado no trae la llave de la caja principal de este celular.")

    /** Si [falla] es (o la causó) un certificado con otra llave ([OtraLlave]): no es un «no contesta». */
    fun esOtraLlave(falla: Throwable?): Boolean {
        var f = falla
        var vueltas = 0
        while (f != null && vueltas++ < 10) {
            if (f is OtraLlave) return true
            f = f.cause
        }
        return false
    }

    /**
     * El cliente de la caja principal por TLS, solo con [llaveDelServicio]: sobre [base] (sus plazos y su despachador), pero con
     * sus propias conexiones, que no se mezclan con las del HTTP ni con las de otra llave. Sin proxy, sin redirecciones, TLS 1.2
     * o 1.3 y HTTP/1.1 (como el `HttpClient` de la caja de Windows).
     */
    fun cliente(base: OkHttpClient, llaveDelServicio: String, msSaludo: Long = MS_SALUDO): OkHttpClient {
        val administrador = Fijado(llaveDelServicio)
        return conTls(base, administrador, msSaludo, Nombre(llaveDelServicio)).build()
    }

    /**
     * El primer contacto: sin llave guardada con qué compararla, se confía en la primera y se anota ([Vista.llave]). Solo para
     * leer la llave en el alta (`api/estado`, antes del PIN: el dueño compara su huella larga) y para la identidad versión 2
     * (`api/identidad/2`, que no lleva nada secreto y prueba con la llave que se vio). Cada uno con sus propias conexiones, que
     * se cierran al terminar ([PrimerContacto.cerrar]): nunca llevan la llave de este celular ni el PIN.
     */
    fun primerContacto(base: OkHttpClient, msSaludo: Long = MS_SALUDO): PrimerContacto {
        val vista = Vista()
        return PrimerContacto(conTls(base, vista, msSaludo, Nombre(null)).build(), vista)
    }

    /** Un cliente de primer contacto y la llave que vio su saludo. */
    class PrimerContacto internal constructor(val cliente: OkHttpClient, private val vista: Vista) {
        /** La llave del certificado del último saludo; null si todavía no saludó. */
        val llave: String? get() = vista.llave

        /** Cierra sus conexiones: no se reúsan para nada. */
        fun cerrar() = cliente.connectionPool.evictAll()
    }

    private fun conTls(base: OkHttpClient, administrador: X509TrustManager, msSaludo: Long, nombre: HostnameVerifier): OkHttpClient.Builder {
        val contexto = SSLContext.getInstance("TLS").apply { init(null, arrayOf(administrador), null) }
        return base.newBuilder()
            .connectionPool(ConnectionPool())
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .protocols(listOf(Protocol.HTTP_1_1))
            .sslSocketFactory(SaludoConPlazo(contexto.socketFactory, msSaludo.toInt()), administrador)
            .hostnameVerifier(nombre)
    }

    /** Acepta solo el certificado con la llave guardada. Nunca autentica clientes. */
    private class Fijado(private val llave: String) : X509TrustManager {
        override fun checkServerTrusted(cadena: Array<out X509Certificate>?, tipo: String?) {
            if (!esLaLlave(cadena?.firstOrNull(), llave)) throw OtraLlave()
        }

        override fun checkClientTrusted(cadena: Array<out X509Certificate>?, tipo: String?) =
            throw CertificateException("La app no recibe conexiones.")

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /** El primer contacto: anota la llave del certificado si se lee; uno sin llave legible, no. */
    internal class Vista : X509TrustManager {
        @Volatile var llave: String? = null
            private set

        override fun checkServerTrusted(cadena: Array<out X509Certificate>?, tipo: String?) {
            val leida = llaveDe(cadena?.firstOrNull())?.takeIf { HuellaLarga.de(it) != null }
                ?: throw CertificateException("El certificado no trae una llave que se lea.")
            llave = leida
        }

        override fun checkClientTrusted(cadena: Array<out X509Certificate>?, tipo: String?) =
            throw CertificateException("La app no recibe conexiones.")

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /**
     * La revisión del nombre, propia (el certificado dice «Papelería POS», no la IP): solo una IP de la red de la tienda, escrita
     * con números (la app nunca le habla a la caja principal por nombre) y, con [llave], que el certificado de esa sesión la traiga
     * otra vez.
     */
    private class Nombre(private val llave: String?) : HostnameVerifier {
        override fun verify(anfitrion: String?, sesion: SSLSession?): Boolean {
            if (anfitrion == null || !RedLocal.esIpPrivada(anfitrion)) return false
            if (llave == null) return true
            return try {
                esLaLlave(sesion?.peerCertificates?.firstOrNull(), llave)
            } catch (e: SSLPeerUnverifiedException) {
                false
            }
        }
    }

    /**
     * El plazo del saludo de cada conexión nueva, aparte de conectar: OkHttp conecta el TCP con su plazo (el de siempre) y luego
     * pide aquí el socket TLS sobre él; antes del saludo se le pone [ms] como plazo de cada lectura. Terminado el saludo, OkHttp
     * le vuelve a poner el plazo de lectura de cada llamada.
     */
    private class SaludoConPlazo(private val fabrica: SSLSocketFactory, private val ms: Int) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = fabrica.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = fabrica.supportedCipherSuites
        override fun createSocket(s: Socket?, anfitrion: String?, puerto: Int, cerrarConEl: Boolean): Socket =
            conPlazo(fabrica.createSocket(s, anfitrion, puerto, cerrarConEl))

        override fun createSocket(): Socket = conPlazo(fabrica.createSocket())
        override fun createSocket(anfitrion: String?, puerto: Int): Socket = conPlazo(fabrica.createSocket(anfitrion, puerto))
        override fun createSocket(anfitrion: String?, puerto: Int, local: InetAddress?, puertoLocal: Int): Socket =
            conPlazo(fabrica.createSocket(anfitrion, puerto, local, puertoLocal))

        override fun createSocket(direccion: InetAddress?, puerto: Int): Socket = conPlazo(fabrica.createSocket(direccion, puerto))
        override fun createSocket(direccion: InetAddress?, puerto: Int, local: InetAddress?, puertoLocal: Int): Socket =
            conPlazo(fabrica.createSocket(direccion, puerto, local, puertoLocal))

        private fun conPlazo(socket: Socket): Socket = socket.apply { soTimeout = ms }
    }
}
