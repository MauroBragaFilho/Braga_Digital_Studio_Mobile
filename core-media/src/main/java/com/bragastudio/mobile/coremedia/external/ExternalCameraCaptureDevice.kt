package com.bragastudio.mobile.coremedia.external

import android.util.Log
import android.view.Surface
import com.bragastudio.mobile.camera.api.DriverState
import com.bragastudio.mobile.camera.api.LiveViewSink
import com.bragastudio.mobile.camera.api.LiveViewSource
import com.bragastudio.mobile.camera.usb.mjpeg.FrameRateMeter
import com.bragastudio.mobile.camera.usb.mjpeg.MjpegSurfaceWriter
import com.bragastudio.mobile.corecapture.domain.CameraInfoModel
import com.bragastudio.mobile.corecapture.domain.CaptureDevice
import com.bragastudio.mobile.corecapture.domain.CaptureState
import com.bragastudio.mobile.corecapture.domain.LensType
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Cria o "pintor" que leva os quadros do live view até a Surface de entrada do GL. */
fun interface LiveViewSinkFactory {
    fun create(surface: Surface, onFrameDrawn: MjpegSurfaceWriter.Listener): ClosableSink

    /** [LiveViewSink] que precisa ser fechado. */
    interface ClosableSink :
        LiveViewSink,
        AutoCloseable

    companion object {
        /** Padrão: JPEG decodificado e desenhado com canvas ([MjpegSurfaceWriter]). */
        val Mjpeg = LiveViewSinkFactory { surface, listener ->
            val writer = MjpegSurfaceWriter(surface, listener)
            object : ClosableSink {
                override fun onFrame(frame: com.bragastudio.mobile.camera.api.LiveViewFrame) = writer.onFrame(frame)
                override fun close() = writer.close()
            }
        }
    }
}

/**
 * Fps publicado a partir do medido, sem ficar pulando: perto do configurado (±[snapTolerance]) vale o
 * configurado; fora disso, o medido arredondado, trocando só quando muda [hysteresis] ou mais. Assim o
 * BSP/NDI não reinicia o encoder por oscilação de 1 quadro.
 */
class LiveFpsEstimator(
    private val snapTolerance: Double = 2.0,
    private val hysteresis: Int = 2,
) {
    var published: Int = 0
        private set

    /** Novo valor publicado (ou o mesmo) para o fps [measured] e o [configured]. */
    fun update(measured: Double, configured: Int): Int {
        if (measured <= 0.0) {
            published = 0
            return published
        }
        val candidate = if (configured > 0 && abs(measured - configured) <= snapTolerance) configured else measured.roundToInt().coerceAtLeast(1)
        if (published == 0 || candidate == configured || abs(candidate - published) >= hysteresis) published = candidate
        return published
    }

    fun reset() {
        published = 0
    }
}

/**
 * Medição do live view para o diagnóstico: fps medido (quadros desenhados por segundo, sem arredondar),
 * o fps publicado ao grafo e os quadros desenhados desde que o live view abriu.
 */
data class LiveViewStats(val measuredFps: Double = 0.0, val publishedFps: Int = 0, val framesDrawn: Long = 0)

/** Regras puras do tamanho da Surface de entrada (o canvas desenha nela a cada quadro). */
object ExternalSourceSize {
    private const val MAX_WIDTH = 1920

    /** O pedido, limitado a [MAX_WIDTH] de largura (o live view tem bem menos; acima disso só custa). */
    fun bestFor(targetWidth: Int, targetHeight: Int): Pair<Int, Int> {
        if (targetWidth <= 0 || targetHeight <= 0) return 1920 to 1080
        if (targetWidth <= MAX_WIDTH) return targetWidth to targetHeight
        val height = (targetHeight.toLong() * MAX_WIDTH / targetWidth).toInt()
        return MAX_WIDTH to (height + (height and 1))
    }
}

/**
 * Adapta uma câmera externa (qualquer [com.bragastudio.mobile.camera.api.CameraControlDriver]) ao
 * [CaptureDevice] do grafo: `start` conecta pelo [ExternalCameraConnector], liga o live view a um
 * [LiveViewSinkFactory] que desenha na Surface do GL e publica o fps medido; `stop` desliga tudo.
 *
 * Os controles Camera2 (ISO, obturador, foco...) não se aplicam aqui: a câmera tem os seus, no painel
 * da câmera externa. Por desenhar com canvas, a Surface de entrada fica presa a este produtor depois do
 * `stop` ([holdsInputSurfaceAfterStop]).
 */
class ExternalCameraCaptureDevice(
    private val connector: ExternalCameraConnector,
    private val sinkFactory: LiveViewSinkFactory = LiveViewSinkFactory.Mjpeg,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clockNs: () -> Long = System::nanoTime,
) : CaptureDevice {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lifecycle = Mutex()
    private var job: Job? = null
    private var liveView: LiveViewSource? = null
    private var sink: LiveViewSinkFactory.ClosableSink? = null
    private var started = false

    private val meter = FrameRateMeter()
    private val estimator = LiveFpsEstimator()

    @Volatile private var configuredFps = 30

    override val deviceId: String = DEVICE_ID
    override val deviceName: String get() = connector.activeDriver.value?.identity?.displayName ?: "Câmera USB (PTP)"

    private val _state = MutableStateFlow(CaptureState.IDLE)
    override val state: StateFlow<CaptureState> = _state.asStateFlow()

    override val sensorOrientation: Int = 0

    private val _availableLenses = MutableStateFlow(listOf(lens("Câmera externa")))
    override val availableLenses: StateFlow<List<CameraInfoModel>> = _availableLenses.asStateFlow()

    private val _effectiveFps = MutableStateFlow(0)
    override val effectiveFps: StateFlow<Int> = _effectiveFps.asStateFlow()

    override val holdsInputSurfaceAfterStop: Boolean = true

    /** Quadros desenhados desde o último start (diagnóstico). */
    @Volatile var framesDrawn: Long = 0
        private set

    private val _liveViewStats = MutableStateFlow(LiveViewStats())

    /** Fps medido e quadros desenhados, atualizados a cada segundo enquanto o live view roda. */
    val liveViewStats: StateFlow<LiveViewStats> = _liveViewStats.asStateFlow()

    override suspend fun start(vararg surfaces: Surface) {
        val surface = surfaces.firstOrNull() ?: return
        lifecycle.withLock {
            stopLocked()
            started = true
            _state.value = CaptureState.INITIALIZING
            job = scope.launch { connectAndStream(surface) }
        }
    }

    /**
     * Conecta e transmite; se a câmera se perder (cabo, bateria, modo USB), fica em ERROR (o REC em
     * andamento é finalizado pelo grafo) e volta a conectar sozinha quando ela reaparecer.
     */
    private suspend fun connectAndStream(surface: Surface) {
        while (currentCoroutineContext().isActive) {
            try {
                val driver = connector.connect()
                _availableLenses.value = listOf(lens(driver.identity.displayName))
                val source = driver.liveView() ?: throw IllegalStateException("${driver.identity.displayName} não tem live view por USB")
                val writer = sinkFactory.create(surface) { _, _, _ -> onFrameDrawn() }
                sink = writer
                liveView = source
                source.start(writer)
                _state.value = CaptureState.READY
                coroutineScope {
                    val ticker = launch { publishFps() }
                    driver.state.first { it is DriverState.Lost }
                    ticker.cancel()
                }
                Log.w(TAG, "Câmera externa perdida: ${driver.state.value}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Câmera externa não iniciou", e)
            }
            _state.value = CaptureState.ERROR
            releaseStream()
            delay(RECONNECT_DELAY_MS)
        }
    }

    private suspend fun releaseStream() {
        withContext(NonCancellable) {
            runCatching { liveView?.stop() }
            liveView = null
            sink?.let { runCatching { it.close() } }
            sink = null
        }
        synchronized(meter) { meter.reset() }
        estimator.reset()
        _effectiveFps.value = 0
        _liveViewStats.value = LiveViewStats(framesDrawn = framesDrawn)
    }

    private suspend fun publishFps() {
        while (currentCoroutineContext().isActive) {
            delay(FPS_TICK_MS)
            val measured = synchronized(meter) { meter.fps(clockNs()) }
            val published = estimator.update(measured, configuredFps)
            _effectiveFps.value = published
            _liveViewStats.value = LiveViewStats(measured, published, framesDrawn)
        }
    }

    private fun onFrameDrawn() {
        framesDrawn++
        synchronized(meter) { meter.onFrame(clockNs()) }
    }

    override suspend fun stop() {
        lifecycle.withLock { stopLocked() }
    }

    private suspend fun stopLocked() {
        if (!started) return
        started = false
        job?.cancelAndJoin()
        job = null
        releaseStream()
        withContext(NonCancellable) { connector.disconnect() }
        framesDrawn = 0
        _liveViewStats.value = LiveViewStats()
        _state.value = CaptureState.IDLE
    }

    override fun configure(resolution: String, fps: Int) {
        if (fps > 0) configuredFps = fps
    }

    override suspend fun switchCamera(cameraId: String) = Unit

    override fun setIso(iso: Int?) = Unit

    override fun setShutterSpeed(nanoseconds: Long?) = Unit

    override fun setWhiteBalance(mode: Int?) = Unit

    override fun setFocusDistance(diopters: Float?) = Unit

    override fun getBestSupportedSize(targetWidth: Int, targetHeight: Int): Pair<Int, Int> = ExternalSourceSize.bestFor(targetWidth, targetHeight)

    private fun lens(name: String) = CameraInfoModel(
        id = "external_usb",
        name = name,
        facing = LENS_FACING_EXTERNAL,
        hardwareLevel = HARDWARE_LEVEL_EXTERNAL,
        focalLengths = floatArrayOf(),
        sensorSize = android.util.Size(0, 0),
        hasFlash = false,
        stabilization = false,
        capabilities = intArrayOf(),
        resolutions = emptyList(),
        lensType = LensType.EXTERNAL,
    )

    companion object {
        const val DEVICE_ID = "EXTERNAL_USB"
        private const val TAG = "ExternalCamera"
        private const val FPS_TICK_MS = 1_000L
        private const val RECONNECT_DELAY_MS = 1_000L

        // CameraMetadata.LENS_FACING_EXTERNAL / INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL (constantes da API)
        private const val LENS_FACING_EXTERNAL = 2
        private const val HARDWARE_LEVEL_EXTERNAL = 4
    }
}
