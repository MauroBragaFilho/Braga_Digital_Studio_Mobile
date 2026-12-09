package com.bragastudio.mobile.coremedia.domain

import android.content.Context
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.core.content.edit
import com.bragastudio.mobile.core.domain.DeviceNaming
import com.bragastudio.mobile.coremedia.bsp.AacConfig
import com.bragastudio.mobile.coremedia.bsp.BspAdvert
import com.bragastudio.mobile.coremedia.bsp.BspAudioParams
import com.bragastudio.mobile.coremedia.bsp.BspAuthority
import com.bragastudio.mobile.coremedia.bsp.BspBitrateController
import com.bragastudio.mobile.coremedia.bsp.BspCodecSupport
import com.bragastudio.mobile.coremedia.bsp.BspControlServer
import com.bragastudio.mobile.coremedia.bsp.BspDiscovery
import com.bragastudio.mobile.coremedia.bsp.BspFec
import com.bragastudio.mobile.coremedia.bsp.BspFeedbackListener
import com.bragastudio.mobile.coremedia.bsp.BspFeedbackMessage
import com.bragastudio.mobile.coremedia.bsp.BspFeedbackReceiver
import com.bragastudio.mobile.coremedia.bsp.BspMediaPipeline
import com.bragastudio.mobile.coremedia.bsp.BspMediaTarget
import com.bragastudio.mobile.coremedia.bsp.BspMeta
import com.bragastudio.mobile.coremedia.bsp.BspMetaSource
import com.bragastudio.mobile.coremedia.bsp.BspNetParams
import com.bragastudio.mobile.coremedia.bsp.BspNtp
import com.bragastudio.mobile.coremedia.bsp.BspProtocol
import com.bragastudio.mobile.coremedia.bsp.BspSession
import com.bragastudio.mobile.coremedia.bsp.BspSessionListener
import com.bragastudio.mobile.coremedia.bsp.BspSessionProvider
import com.bragastudio.mobile.coremedia.bsp.BspStreamParams
import com.bragastudio.mobile.coremedia.bsp.BspStreamSealer
import com.bragastudio.mobile.coremedia.bsp.BspTxt
import com.bragastudio.mobile.coremedia.bsp.BspVideoCodec
import com.bragastudio.mobile.coremedia.bsp.BspVideoParams
import com.bragastudio.mobile.coremedia.bsp.H264RtpPacketizer
import com.bragastudio.mobile.network.LinkServer
import com.bragastudio.mobile.network.LinkTelemetry
import com.bragastudio.mobile.network.auth.LinkAuthManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.InetAddress
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Receptor conectado, para a UI: SÓ o nome (nunca o IP), o RTT do heartbeat e se está recebendo mídia. */
data class BspReceiver(val name: String, val rttMs: Long, val streaming: Boolean)

/** Estatísticas de 1 s da transmissão BSP. */
data class BspStats(
    val bitrateMbps: Float = 0f,
    val fps: Int = 0,
    /** Perda de vídeo relatada pelo receptor (REPORT), em %; 0 sem relatório recente. */
    val lossPercent: Float = 0f,
    val jitterMs: Int = 0,
    /** Maior RTT entre as sessões prontas. */
    val rttMs: Long = 0L,
    /** Bitrate atual do codificador (controlador adaptativo), em kbps. */
    val videoBitrateKbps: Int = 0,
    /** NACKs recebidos desde o início da transmissão (todas as sessões). */
    val nacksReceived: Long = 0L,
    /** Pacotes reenviados por NACK. */
    val packetsRetransmitted: Long = 0L,
    /** NACKs ignorados pelo teto de 15% de retransmissão. */
    val nacksCapped: Long = 0L,
    /** Sessões com o FEC ligado agora. */
    val fecSessions: Int = 0,
    /** Codec e perfil do vídeo no ar, ex.: "H.265 (HEVC) · Main 4.1 CBR"; vazio parado. */
    val videoCodec: String = "",
)

/**
 * Fonte BSP v2 (`.docs/BSP_ESPECIFICACAO.md`): o celular é SERVIDOR descobrível. Enquanto o BSP está
 * habilitado: anuncia `_bsp._tcp` (mDNS), aceita receptores no canal de controle TCP (autenticados
 * pelo pareamento do BDSM Link), e, para cada receptor que confirma (READY), envia vídeo H.264 e
 * áudio AAC por UDP com AEAD. Ver [BspMediaPipeline] (mídia) e [BspControlServer] (controle).
 *
 * Regra de ciclo de vida inalterada: o BSP NÃO segura câmera nem microfone; só há quadros (e PCM)
 * com o Monitor visível ou durante o REC, como no NDI. [setCaptureFlowing] só informa os receptores
 * (START/STOP) e a UI; não abre nem fecha nada.
 *
 * [start]/[stop] são serializados pelo MediaGraph (mutex de ciclo de vida do BSP).
 */
@Singleton
class BspManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val linkAuth: LinkAuthManager,
    /** Publica no LinkState o nome da fonte BSP no ar (dock e tally do OBS sem depender do NDI). */
    private val linkTelemetry: LinkTelemetry,
) : StreamOutput {
    companion object {
        private const val TAG = "BspManager"
        private const val TICK_MS = 500L

        // Piso de atraso anunciado no WELCOME: o receptor usa max(preset, latencyMs). Com 80, o preset
        // "Baixa latência (40 ms)" do OBS ficava travado em 80; com 40, cada preset vale o próprio piso.
        private const val LATENCY_MS = 40

        private const val KEYFRAME_INTERVAL_MS = 2_000
        private const val PREFS = "bdsm_bsp"
        private const val KEY_DEVICE_ID = "device_id"
        private const val REPORT_STALE_MS = 3_000L
        private const val REASON_MONITOR_CLOSED = "monitor_closed"

        /** Teto absoluto do vídeo BSP (bps): o maior do seletor de qualidade (LAN 5 GHz/6E, 0.4). */
        internal const val MAX_BITRATE_BPS = 50_000_000

        /** Teto do bitrate AUTOMÁTICO (bps): não muda com as opções de 35 e 50 Mbps do seletor. */
        internal const val MAX_AUTO_BITRATE_BPS = 25_000_000

        /** A partir deste máximo escolhido (Mbps) o encoder usa o teto de QP (0.4); no automático, nunca. */
        internal const val QP_CAP_MIN_MBPS = 35

        /** Teto de QP com o máximo [maxBitrateMbps] (<= 0 = automático): só em 35 e 50 Mbps. */
        internal fun qpCapFor(maxBitrateMbps: Int): Boolean = maxBitrateMbps >= QP_CAP_MIN_MBPS

        /**
         * Até este teto (bps, o maior do seletor antes da 0.4) a troca de máximo ao vivo não reinicia
         * pelo nível do encoder, como antes; só as opções novas (35/50 Mbps) conferem o nível.
         */
        internal const val LIVE_LEVEL_FREE_BPS = 25_000_000

        /** Teto que a troca ao vivo para [ceilingBps] confere no nível do encoder; null = não confere. */
        internal fun levelCheckBps(ceilingBps: Int): Int? = ceilingBps.takeIf { it > LIVE_LEVEL_FREE_BPS }

        /** Máximo escolhido para log: "35 Mbps" ou "automático". */
        fun maxBitrateLabel(mbps: Int): String = if (mbps > 0) "$mbps Mbps" else "automático"
        private const val MIN_AUTO_BITRATE_BPS = 4_000_000L
        private const val BASE_1080P30_BPS = 12_000_000.0

        /** Dobrar o fps custa 1,5x o bitrate (quadros vizinhos se parecem mais: menos bits por quadro). */
        private const val FPS_DOUBLING_FACTOR = 1.5

        /**
         * Bitrate automático (bps) pela área e pelo fps: 12 Mbps em 1080p30, 18 Mbps em 1080p60,
         * ~10,5 Mbps em 1080p24; faixa de 4 a 25 Mbps.
         */
        internal fun bitrateBpsFor(width: Int, height: Int, fps: Int): Int {
            val area = width.toDouble() * height / (1920.0 * 1080.0)
            val fpsFactor = Math.pow(FPS_DOUBLING_FACTOR, log2(fps.coerceIn(1, 120) / 30.0))
            val bps = (BASE_1080P30_BPS * area * fpsFactor).toLong()
            return bps.coerceIn(MIN_AUTO_BITRATE_BPS, MAX_AUTO_BITRATE_BPS.toLong()).toInt()
        }

        /** Teto do controlador: o máximo escolhido na tela (Mbps, até 50) ou, no automático (<= 0), [bitrateBpsFor]. */
        internal fun ceilingBpsFor(width: Int, height: Int, fps: Int, maxBitrateMbps: Int): Int = if (maxBitrateMbps > 0) {
            (maxBitrateMbps.toLong() * 1_000_000L).coerceAtMost(MAX_BITRATE_BPS.toLong()).toInt()
        } else {
            bitrateBpsFor(width, height, fps)
        }

        private fun log2(x: Double): Double = Math.log(x) / Math.log(2.0)

        /** Nome do codec para a tela. */
        internal fun codecLabel(codec: BspVideoCodec, profile: String): String {
            val name = if (codec == BspVideoCodec.HEVC) "H.265 (HEVC)" else "H.264"
            return if (profile.isBlank()) name else "$name · $profile"
        }
    }

    private val _isBspActive = MutableStateFlow(false)
    val isBspActive: StateFlow<Boolean> = _isBspActive.asStateFlow()
    override val isActive: StateFlow<Boolean> get() = isBspActive

    private val _receivers = MutableStateFlow<List<BspReceiver>>(emptyList())

    /** Receptores conectados (nomes). */
    val receivers: StateFlow<List<BspReceiver>> = _receivers.asStateFlow()

    private val _stats = MutableStateFlow(BspStats())
    val stats: StateFlow<BspStats> = _stats.asStateFlow()

    private val _announcedName = MutableStateFlow("")

    /** Nome com que a fonte aparece na rede (`BDSM (nome)`); vazio com o BSP desligado. */
    val announcedName: StateFlow<String> = _announcedName.asStateFlow()

    private val _captureFlowing = MutableStateFlow(false)

    /** True quando há quadros fluindo da câmera (Monitor visível ou REC): sem isto o BSP não emite nada. */
    val captureFlowing: StateFlow<Boolean> = _captureFlowing.asStateFlow()

    private val _errorEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    override val errorEvents: SharedFlow<String> = _errorEvents

    private val _restartRequests = MutableSharedFlow<String>(extraBufferCapacity = 1)

    /**
     * Pedidos de reinício da fonte (motivo no texto): um receptor só aceita H.264 e o fluxo é HEVC. O
     * MediaGraph reinicia com [restartRequests] (a Surface do encoder muda).
     */
    val restartRequests: SharedFlow<String> = _restartRequests

    /** O aparelho tem HEVC por hardware (1080p30)? Para a tela; o modo real é conferido no [start]. */
    val hevcSupported: Boolean by lazy { BspCodecSupport.hevcAvailable(1920, 1080, 30) }

    /**
     * Fica true quando um receptor sem HEVC pediu H.264: as próximas partidas usam H.264 até
     * [clearCodecFallback] (BSP desligado ou codec trocado na tela).
     */
    @Volatile private var h264Latched = false

    /** Metadados da fonte (lente, REC, orientação) fornecidos pelo MediaGraph; bateria/térmico saem daqui. */
    @Volatile var metaSource: BspMetaSource = BspMetaSource { BspMeta() }

    /** Mídia sem criptografia (somente depuração; padrão false). Aplicado às próximas sessões. */
    @Volatile var allowPlainMedia: Boolean = false

    private val scope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() +
            CoroutineExceptionHandler { _, t -> Log.e(TAG, "Exceção não tratada no BspManager", t) },
    )

    private val discovery by lazy { BspDiscovery(context) }

    @Volatile private var pipeline: BspMediaPipeline? = null

    @Volatile private var server: BspControlServer? = null
    private var feedback: BspFeedbackReceiver? = null
    private var jobs = mutableListOf<Job>()

    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile private var sourceName = ""

    /** Nome da fonte com que o BSP está ativo (vazio parado); mudou o nome da fonte BSP: o MediaGraph reinicia. */
    val activeSourceName: String get() = if (_isBspActive.value) sourceName else ""
    private var frameWidth = 0
    private var frameHeight = 0
    private var frameFps = 30
    private var bitrateKbps = 0

    /** Codec no ar (pode ser H.264 com HEVC pedido: sem suporte, falha ou receptor sem HEVC). */
    @Volatile private var videoCodec = BspVideoCodec.H264

    /** Anuncia `vc=h264,hevc` no TXT (aparelho com HEVC para o modo atual). */
    @Volatile private var advertiseHevc = false

    /** fps com que o BSP está ativo (0 parado): o MediaGraph reinicia quando o fps da câmera muda. */
    val activeFps: Int get() = if (_isBspActive.value) frameFps else 0

    /** Codec PEDIDO na partida atual (não o efetivo): trocar o codec na tela reinicia a fonte. */
    @Volatile var requestedCodec: BspVideoCodec = BspVideoCodec.HEVC
        private set

    @Volatile private var maxBitrateMbps = 0

    /** Controlador de bitrate adaptativo (seção 7); existe enquanto o BSP está ativo. */
    @Volatile private var bitrateController: BspBitrateController? = null
    private val bitrateApplyLock = Any()
    private var appliedBitrateBps = 0

    @Volatile private var lastReport: BspFeedbackMessage.Report? = null

    @Volatile private var lastReportAtMs = 0L

    @Volatile private var advertisedLive = false

    private fun reportError(message: String, t: Throwable? = null) {
        Log.e(TAG, message, t)
        _errorEvents.tryEmit(message)
    }

    private val authority = object : BspAuthority {
        override fun clientKey(clientId: String): ByteArray? = linkAuth.clientKey(clientId)
        override fun clientName(clientId: String): String? = linkAuth.pairedClient(clientId)?.name
    }

    private val provider = object : BspSessionProvider {
        override val deviceName: String get() = sourceName
        override val allowPlainMedia: Boolean get() = this@BspManager.allowPlainMedia

        override fun streamParams(): BspStreamParams? {
            val p = pipeline?.takeIf { it.running } ?: return null
            val video = BspVideoParams(
                width = frameWidth,
                height = frameHeight,
                fps = frameFps,
                bitrateKbps = bitrateKbps,
                ssrc = p.videoSsrc,
                payloadType = 96,
                sps = p.sps,
                pps = p.pps,
                orientation = metaSource.current().orientation,
                codec = p.videoCodec.wire,
                vps = p.vps,
            )
            val audio = if (p.hasAudio) {
                BspAudioParams(AacConfig.SAMPLE_RATE, AacConfig.CHANNELS, p.audioSsrc, 97, AacConfig.audioSpecificConfig()!!)
            } else {
                null
            }
            // o que a FONTE suporta; o servidor cruza com o `caps` de cada HELLO (0.2 item 1)
            val net = BspNetParams(
                mtu = H264RtpPacketizer.MAX_RTP_PAYLOAD,
                latencyMs = LATENCY_MS,
                fecK = BspFec.DEFAULT_K,
                nack = true,
                feedbackPort = feedback?.port ?: 0,
                aead = true,
                fecSsrc = p.fecSsrc,
                fecPt = BspFec.PAYLOAD_TYPE,
            )
            return BspStreamParams(video, audio, net, KEYFRAME_INTERVAL_MS)
        }

        override fun onReceiverNeedsH264() {
            if (videoCodec != BspVideoCodec.HEVC || h264Latched) return
            h264Latched = true
            Log.w(TAG, "Receptor sem HEVC: a fonte BSP reinicia em H.264")
            _restartRequests.tryEmit("receptor sem HEVC")
        }
    }

    private val sessionListener = object : BspSessionListener {
        override fun onSessionReady(session: BspSession) {
            val p = pipeline ?: return
            val keys = session.keys
            val videoSealer = if (session.aead && keys != null) BspStreamSealer(keys.key, keys.nonceSalt, session.videoSsrc) else null
            val audioSealer = if (session.aead && keys != null && session.audioSsrc != null) {
                BspStreamSealer(keys.key, keys.nonceSalt, session.audioSsrc)
            } else {
                null
            }
            val fecSealer = if (session.fecK > 0 && session.aead && keys != null) BspStreamSealer(keys.key, keys.nonceSalt, p.fecSsrc) else null
            session.wipeKeys() // as chaves vivem só nos cifradores
            val target = BspMediaTarget(
                session.id,
                session.mediaTarget(),
                videoSealer,
                audioSealer,
                nack = session.nack,
                fec = session.fecK > 0,
                fecSealer = fecSealer,
            )
            target.paused = session.receiverPaused
            p.addTarget(target)
            acquireWifiLock()
            if (!_captureFlowing.value) session.send(BspProtocol.stop(REASON_MONITOR_CLOSED))
            session.send(BspProtocol.meta(currentMeta()))
        }

        override fun onSessionChanged(session: BspSession) {
            pipeline?.setTargetPaused(session.id, session.receiverPaused)
        }

        override fun onSessionClosed(session: BspSession) {
            pipeline?.removeTarget(session.id)
            bitrateController?.removeSession(session.id)
            if (server?.sessionList()?.none { it.ready } != false) releaseWifiLock()
        }
    }

    /**
     * Retorno UDP (thread `bsp-feedback`). A sessão é identificada pelo IP de origem, como no PLI; com
     * duas sessões do mesmo IP o pedido vale para as duas (limite: o retorno não carrega o `sessionId`).
     */
    private val feedbackListener = object : BspFeedbackListener {
        override fun onReport(from: InetAddress, report: BspFeedbackMessage.Report) {
            lastReport = report
            lastReportAtMs = System.currentTimeMillis()
            val p = pipeline ?: return
            // FEC sob demanda por sessão (0.2 item 5); relógio monotônico: um ajuste do relógio de parede
            // não pode encurtar nem esticar os 10 s de calma
            p.onLossReport(from, report.lossFracVideo, SystemClock.elapsedRealtime())
            // bitrate adaptativo (seção 7): um estado por sessão pronta desse IP
            val ctl = bitrateController ?: return
            val srv = server ?: return
            var changed = false
            for (s in srv.sessionList()) {
                if (s.ready && s.remoteAddress == from) changed = ctl.onReport(s.id, report) || changed
            }
            if (changed) applyBitrate()
            if (ctl.consumeKeyframeRequest()) p.requestKeyframeLimited()
        }

        override fun onPli(from: InetAddress, pli: BspFeedbackMessage.Pli) {
            pipeline?.requestKeyframeLimited()
        }

        override fun onNack(from: InetAddress, nack: BspFeedbackMessage.Nack) {
            // só enfileira e acorda a thread de envio; o anel é dela (0.2 item 4)
            pipeline?.onNack(from, nack)
        }
    }

    /**
     * Leva o bitrate atual do controlador ao encoder. Lê o valor DENTRO da trava: com o REPORT (retorno)
     * e o térmico (laço) mudando ao mesmo tempo, a última aplicação é sempre a do valor mais novo.
     */
    private fun applyBitrate() {
        val ctl = bitrateController ?: return
        val p = pipeline ?: return
        synchronized(bitrateApplyLock) {
            val bps = ctl.bitrateBps
            if (bps == appliedBitrateBps) return
            appliedBitrateBps = bps
            p.setVideoBitrate(bps)
            Log.i(TAG, "Bitrate de vídeo BSP: ${bps / 1000} kbps (teto ${ctl.ceilingBps / 1000} kbps, térmico ${ctl.thermalStatus})")
        }
    }

    /** Estado térmico novo para o controlador (teto × 0,7 em MODERATE, × 0,5 em SEVERE ou pior). */
    private fun applyThermal(status: Int) {
        val ctl = bitrateController ?: return
        if (ctl.onThermalStatus(status)) applyBitrate()
    }

    private fun currentMeta(thermal: Int = thermalStatus()): BspMeta {
        val base = metaSource.current()
        return base.copy(battery = batteryPercent(), thermal = thermal)
    }

    /** Percentual da bateria, ou -1 se desconhecido (falha ou valor fora de 0..100, ex.: Int.MIN_VALUE). */
    private fun batteryPercent(): Int = try {
        (context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            .takeIf { it in BspProtocol.BATTERY_RANGE } ?: -1
    } catch (_: Exception) {
        -1
    }

    private fun thermalStatus(): Int = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (context.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
        } else {
            0
        }
    } catch (_: Exception) {
        0
    }

    /** Informa se há quadros fluindo (Monitor visível ou REC): avisa os receptores; não muda o ciclo de vida. */
    fun setCaptureFlowing(flowing: Boolean) {
        if (_captureFlowing.value == flowing) return
        _captureFlowing.value = flowing
        val s = server ?: return
        s.broadcast(if (flowing) BspProtocol.start() else BspProtocol.stop(REASON_MONITOR_CLOSED))
        if (flowing) pipeline?.resync()
    }

    /**
     * Sobe a fonte BSP: encoders e caminho de mídia, servidor de controle, retorno UDP e anúncio mDNS.
     * Devolve a Surface do encoder para o MediaGraph passar ao renderer, ou null em falha (já reportada,
     * recursos liberados). [sourceName] é o nome da fonte (`BspSettings.cameraName`, sem o prefixo "BDSM").
     * [fps] é o da captura (24/30/60): vai ao encoder, ao pacing, ao WELCOME e ao TXT. [maxBitrateMbps]
     * <= 0 = automático. [codec] é o preferido: HEVC só com encoder de hardware para o modo (senão H.264).
     */
    fun start(sourceName: String, width: Int, height: Int, fps: Int, maxBitrateMbps: Int = 0, codec: BspVideoCodec = BspVideoCodec.HEVC): Surface? {
        if (_isBspActive.value) {
            Log.w(TAG, "start() com o BSP já ativo; ignorando")
            return null
        }
        this.sourceName = sourceName
        frameWidth = width
        frameHeight = height
        frameFps = fps.coerceIn(1, 120)
        this.maxBitrateMbps = maxBitrateMbps
        requestedCodec = codec
        advertiseHevc = BspCodecSupport.hevcAvailable(width, height, frameFps)
        val wanted = if (codec == BspVideoCodec.HEVC && advertiseHevc && !h264Latched) BspVideoCodec.HEVC else BspVideoCodec.H264
        val bitrateBps = ceilingBpsFor(width, height, frameFps, maxBitrateMbps)
        bitrateKbps = bitrateBps / 1000
        // o configurado é o teto; o controlador começa nele e desce/sobe pelos REPORTs (seção 7)
        bitrateController = BspBitrateController(
            bitrateBps,
            BspBitrateController.floorBpsFor(width, height),
            clockMs = SystemClock::elapsedRealtime, // monotônico: o limite de 1 mudança/s não trava se o relógio de parede voltar
        )
        synchronized(bitrateApplyLock) { appliedBitrateBps = bitrateBps }

        val p = BspMediaPipeline(errorSink = { reportError(it) })
        pipeline = p
        return try {
            val surface = p.start(wanted, width, height, frameFps, bitrateBps, qpCap = qpCapFor(maxBitrateMbps))
            videoCodec = p.videoCodec
            applyThermal(thermalStatus())

            val srv = BspControlServer(authority, provider, sessionListener)
            val fb = BspFeedbackReceiver(feedbackListener) { from -> srv.sessionList().any { it.ready && it.remoteAddress == from } }
            // o retorno abre ANTES do controle: o WELCOME informa a porta de retorno real
            fb.start()
            feedback = fb
            val port = srv.start()
            server = srv

            _announcedName.value = BspTxt.instanceName(DeviceNaming.MACHINE_NAME, sourceName)
            advertise(live = false)
            startJobs(srv)
            _isBspActive.value = true
            linkTelemetry.setBsp(sourceName)
            Log.i(TAG, "BSP iniciado: ${codecLabel(videoCodec, p.videoProfile)} ${width}x$height@$frameFps, teto $bitrateKbps kbps, controle na porta $port")
            surface
        } catch (e: Exception) {
            reportError("Falha ao iniciar a transmissão BSP: ${e.message}", e)
            teardown()
            null
        }
    }

    private fun startJobs(srv: BspControlServer) {
        jobs += scope.launch {
            // lista de receptores para a UI e anúncio `st=live|idle` conforme há receptor pronto
            srv.sessions.collect { sessions ->
                _receivers.value = sessions.map { BspReceiver(it.name, it.rttMs, it.ready && !it.paused) }
                val live = sessions.any { it.ready }
                if (live != advertisedLive) advertise(live)
            }
        }
        jobs += scope.launch {
            // pareamento revogado no Link derruba as sessões do cliente
            linkAuth.paired.collect { paired ->
                val ids = paired.map { it.clientId }.toSet()
                srv.closeSessionsWhere { it !in ids }
            }
        }
        jobs += scope.launch { tickLoop(srv) }
    }

    private fun advertise(live: Boolean) {
        val srv = server ?: return
        advertisedLive = live
        val txt = BspTxt.build(
            deviceId = deviceId(),
            displayName = _announcedName.value,
            width = frameWidth,
            height = frameHeight,
            fps = frameFps,
            linkPort = LinkServer.PORT,
            live = live,
            hasAudio = pipeline?.hasAudio == true,
            videoCodecs = if (advertiseHevc) listOf(BspVideoCodec.H264, BspVideoCodec.HEVC) else listOf(BspVideoCodec.H264),
        )
        discovery.advertise(BspAdvert(_announcedName.value, srv.port, txt))
    }

    private fun deviceId(): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also { prefs.edit { putString(KEY_DEVICE_ID, it) } }
    }

    /**
     * Uma corrotina só (11): a cada 500 ms confere META (no máximo 2 por segundo, só se mudou); a cada
     * 1 s calcula as estatísticas e envia o SR (NTP <-> RTP) aos receptores prontos. Sem receptores ela
     * desacelera para 1 s.
     */
    private suspend fun tickLoop(srv: BspControlServer) {
        var lastBytes = 0L
        var lastFrames = 0L
        var lastNs = System.nanoTime()
        var lastMeta: BspMeta? = null
        var tick = 0
        while (currentCoroutineContext().isActive) {
            val anyReady = srv.sessionList().any { it.ready }
            delay(if (anyReady) TICK_MS else 2 * TICK_MS)
            tick++
            val p = pipeline ?: continue
            if (anyReady && srv.sessionList().any { it.ready }) {
                // térmico lido uma vez por volta: vai ao controlador (teto) e ao META (`thermal`)
                val thermal = thermalStatus()
                applyThermal(thermal)
                val meta = currentMeta(thermal)
                if (meta != lastMeta) {
                    lastMeta = meta
                    srv.broadcast(BspProtocol.meta(meta))
                }
            }
            if (!anyReady || tick % 2 == 0) {
                val now = System.nanoTime()
                val seconds = ((now - lastNs) / 1_000_000_000.0).coerceAtLeast(0.001)
                lastNs = now
                val bytes = p.bytesSent
                val frames = p.framesEncoded
                val targets = srv.sessionList().count { it.ready && !it.receiverPaused }.coerceAtLeast(1)
                val mbps = ((bytes - lastBytes).coerceAtLeast(0) * 8 / seconds / 1_000_000.0 / targets).toFloat()
                val fps = ((frames - lastFrames).coerceAtLeast(0) / seconds).toInt()
                lastBytes = bytes
                lastFrames = frames
                val report = lastReport?.takeIf { System.currentTimeMillis() - lastReportAtMs < REPORT_STALE_MS }
                val rtt = srv.sessionList().filter { it.ready }.maxOfOrNull { it.rttMs } ?: 0L
                _stats.value = BspStats(
                    bitrateMbps = mbps,
                    fps = fps,
                    lossPercent = report?.videoLossPercent ?: 0f,
                    jitterMs = report?.jitterMs ?: 0,
                    rttMs = rtt,
                    videoBitrateKbps = (bitrateController?.bitrateBps ?: 0) / 1000,
                    nacksReceived = p.nacksReceived,
                    packetsRetransmitted = p.packetsRetransmitted,
                    nacksCapped = p.nacksCapped,
                    fecSessions = p.fecActiveSessions,
                    videoCodec = codecLabel(p.videoCodec, p.videoProfile),
                )
                if (anyReady) sendSenderReport(srv, p, now)
            }
        }
    }

    private fun sendSenderReport(srv: BspControlServer, p: BspMediaPipeline, nowNs: Long) {
        val reports = p.senderReports(nowNs) ?: return
        val wall = System.currentTimeMillis()
        srv.broadcast(BspProtocol.senderReport(BspNtp.seconds(wall), BspNtp.fraction(wall), reports.first, reports.second))
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "bdsm_bsp_wifi_lock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "WifiLock indisponível: ${e.javaClass.simpleName}")
        }
    }

    private fun releaseWifiLock() {
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Ao soltar o WifiLock: ${e.javaClass.simpleName}")
        }
        wifiLock = null
    }

    /**
     * Troca o bitrate máximo com a fonte no ar (seletor de qualidade), sem reiniciar: vale para o
     * controlador e o encoder na hora. [mbps] <= 0 = automático.
     */
    fun setMaxBitrate(mbps: Int) {
        if (!_isBspActive.value || mbps == maxBitrateMbps) return
        maxBitrateMbps = mbps
        val ceiling = ceilingBpsFor(frameWidth, frameHeight, frameFps, mbps)
        bitrateKbps = ceiling / 1000
        if (bitrateController?.setConfiguredBps(ceiling) == true) applyBitrate()
        Log.i(TAG, "Bitrate máximo do BSP: ${maxBitrateLabel(mbps)} (${ceiling / 1000} kbps)")
    }

    /**
     * Trocar o máximo para [mbps] ao vivo pede um encoder novo? Sim quando o teto de QP liga ou desliga
     * (atravessar os 35 Mbps, no Android 12+) ou quando um máximo de 35/50 Mbps passa do que o nível do
     * encoder, escolhido para o teto da partida, comporta (ex.: do automático para 50 Mbps no HEVC).
     * Então o [MediaGraph] reinicia a fonte em vez de chamar [setMaxBitrate]; de 10 a 25 Mbps vale na
     * hora, como antes.
     */
    fun maxBitrateNeedsRestart(mbps: Int): Boolean {
        if (!_isBspActive.value || mbps == maxBitrateMbps) return false
        val ceiling = ceilingBpsFor(frameWidth, frameHeight, frameFps, mbps)
        return pipeline?.videoNeedsReconfigure(levelCheckBps(ceiling), qpCapFor(mbps)) == true
    }

    /** Volta a respeitar o codec preferido (o BSP foi desligado ou o codec mudou na tela). */
    fun clearCodecFallback() {
        h264Latched = false
    }

    /** Força um IDR (uso manual/diagnóstico); o limite de 500 ms por pedido se aplica. */
    fun requestKeyframe() {
        pipeline?.requestKeyframeLimited()
    }

    /** PCM do AudioRecord (thread de leitura); só chega com a captura de áudio ativa pela política de ciclo de vida. */
    fun feedAudio(pcmData: ByteArray, numSamples: Int, numChannels: Int, sampleRate: Int) {
        pipeline?.feedAudio(pcmData, numSamples, numChannels, sampleRate)
    }

    /**
     * Para a fonte. Ordem: retira o anúncio, encerra as sessões (BYE) e o servidor, para o retorno,
     * cancela os jobs, e SÓ ENTÃO libera encoders e envio. Roda em NonCancellable.
     */
    override suspend fun stop() {
        withContext(NonCancellable) {
            _isBspActive.value = false
            teardown()
            Log.i(TAG, "BSP parado")
        }
    }

    private fun teardown() {
        _isBspActive.value = false
        discovery.advertise(null)
        advertisedLive = false
        server?.stop()
        server = null
        feedback?.stop()
        feedback = null
        jobs.forEach { it.cancel() }
        jobs.clear()
        pipeline?.stop()
        pipeline = null
        bitrateController = null
        releaseWifiLock()
        lastReport = null
        _receivers.value = emptyList()
        _stats.value = BspStats()
        _announcedName.value = ""
        linkTelemetry.setBsp(null)
    }
}
