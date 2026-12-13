package mx.papeleriapos.escaner.camara

import android.graphics.ImageFormat
import android.graphics.Rect
import android.media.Image
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import mx.papeleriapos.escaner.ConfigEscaner
import mx.papeleriapos.escaner.CuadroY
import mx.papeleriapos.escaner.EstadoEscaner
import mx.papeleriapos.escaner.EventoLectura
import mx.papeleriapos.escaner.Motor
import mx.papeleriapos.escaner.MotorDeLectura
import mx.papeleriapos.escaner.nucleo.Lectura
import mx.papeleriapos.escaner.nucleo.ResultadoMotor
import mx.papeleriapos.escaner.nucleo.Simbologia
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class AnalizadorPausaTest {
    private val noOpAcciones = object : AccionesCamara {
        override fun aplicarZoom(zoom: Float) = Unit
        override fun enfocar(xBuffer: Float, yBuffer: Float) = Unit
        override fun medirLuzEn(xBuffer: Float, yBuffer: Float, lado: Float) = Unit
        override fun medirLuzEnTodo() = Unit
        override fun encenderLinterna(encender: Boolean) = Unit
        override fun apagarPorInactividad() = Unit
    }

    private fun cuadro(ancho: Int = 640, alto: Int = 480): ImageProxy {
        val bytes = ByteBuffer.allocate(ancho * alto)
        val plane = object : ImageProxy.PlaneProxy {
            override fun getRowStride(): Int = ancho
            override fun getPixelStride(): Int = 1
            override fun getBuffer(): ByteBuffer = bytes
        }
        val info = object : ImageInfo {
            override fun getTagBundle() = androidx.camera.core.impl.TagBundle.emptyBundle()
            override fun getTimestamp(): Long = 0L
            override fun getRotationDegrees(): Int = 0
            override fun populateExifData(exifBuilder: androidx.camera.core.impl.utils.ExifData.Builder) = Unit
        }
        return object : ImageProxy {
            private var recorte = Rect(0, 0, ancho, alto)
            override fun close() = Unit
            override fun getCropRect(): Rect = recorte
            override fun setCropRect(rect: Rect?) { recorte = rect ?: Rect(0, 0, ancho, alto) }
            override fun getFormat(): Int = ImageFormat.YUV_420_888
            override fun getHeight(): Int = alto
            override fun getWidth(): Int = ancho
            override fun getPlanes(): Array<ImageProxy.PlaneProxy> = arrayOf(plane)
            override fun getImageInfo(): ImageInfo = info
            @androidx.camera.core.ExperimentalGetImage
            override fun getImage(): Image? = null
        }
    }

    @Test
    fun `al salir y volver o pausar con el mismo codigo en la camara no lo vuelve a agregar`() {
        var relojNs = 1_000_000_000L
        var lecturasEnCuadro: List<Lectura> = emptyList()
        val flujoEventos = MutableSharedFlow<EventoLectura>(replay = 16, extraBufferCapacity = 32)
        val estado = MutableStateFlow(EstadoEscaner())
        val config = MutableStateFlow(ConfigEscaner(segundosParaPausar = 2, msParaRepetirAVista = 0))
        val motor = object : MotorDeLectura {
            override val motor: Motor = Motor.ZXING_CPP
            override fun leer(cuadro: CuadroY): ResultadoMotor = ResultadoMotor(lecturasEnCuadro, emptyList(), 1_000_000L)
            override fun close() = Unit
        }
        val analizador = Analizador(
            estado = estado,
            eventos = flujoEventos,
            config = config,
            senales = SenalesCamara(),
            acciones = noOpAcciones,
            relojNanos = { relojNs },
            fabricaMotor = { motor },
        )
        analizador.configurar(config.value)

        val codigoA = Lectura(
            "7509993456786",
            Simbologia.EAN_13,
            floatArrayOf(200f, 180f, 440f, 180f, 440f, 300f, 200f, 300f),
        )
        lecturasEnCuadro = listOf(codigoA)

        // Dos cuadros confirman la lectura A.
        analizador.analyze(cuadro())
        relojNs += 33_000_000L
        analizador.analyze(cuadro())
        assertEquals("Estado: ${estado.value}", 1, flujoEventos.replayCache.size)
        assertEquals("7509993456786", flujoEventos.replayCache[0].aceptada.codigo.normalizado)

        // La app se va a segundo plano y regresa (alDetenerse), con el mismo código aún frente a la cámara: NO re-agrega.
        analizador.alDetenerse()
        relojNs += 10_000_000_000L
        repeat(4) {
            analizador.analyze(cuadro())
            relojNs += 33_000_000L
        }
        assertEquals("Al regresar de segundo plano con el mismo código no se duplica", 1, flujoEventos.replayCache.size)
        assertTrue(estado.value.indicacion.name.isNotEmpty())

        // Quitamos el código >= 600 ms para validar que luego vuelve a contar al quitarlo y volverlo a poner:
        lecturasEnCuadro = emptyList()
        relojNs += 700_000_000L
        analizador.analyze(cuadro())
        relojNs += 700_000_000L
        analizador.analyze(cuadro())
        lecturasEnCuadro = listOf(codigoA)
        relojNs += 33_000_000L
        analizador.analyze(cuadro())
        relojNs += 33_000_000L
        analizador.analyze(cuadro())
        assertEquals(2, flujoEventos.replayCache.size)

        // Se pausa por inactividad y se reanuda con el mismo código aún frente a la cámara: NO debe volver a agregar.
        lecturasEnCuadro = emptyList()
        relojNs += 2_500_000_000L
        analizador.analyze(cuadro())
        analizador.reanudar()
        lecturasEnCuadro = listOf(codigoA)
        relojNs += 33_000_000L
        analizador.analyze(cuadro())
        relojNs += 33_000_000L
        analizador.analyze(cuadro())
        assertEquals("Al reanudar tras pausa con el código aún en la mira no se duplica", 2, flujoEventos.replayCache.size)
    }
}
