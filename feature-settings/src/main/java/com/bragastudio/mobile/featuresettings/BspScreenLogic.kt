package com.bragastudio.mobile.featuresettings

import com.bragastudio.mobile.core.domain.BSP_BITRATE_AUTO
import com.bragastudio.mobile.core.domain.BSP_BITRATE_OPTIONS_MBPS
import com.bragastudio.mobile.core.domain.BSP_CODEC_H264
import com.bragastudio.mobile.core.domain.BSP_CODEC_HEVC
import com.bragastudio.mobile.core.domain.DeviceNaming
import com.bragastudio.mobile.coremedia.domain.BspStats

/** Estado da tela BSP: um círculo, um rótulo e um botão (mesma ideia da tela NDI). */
enum class BspScreenPhase {
    /** Desligado. */
    OFF,

    /** Ligado, mas a fonte ainda não subiu (anúncio e controle abrindo). */
    STARTING,

    /** No ar na rede, sem nenhum receptor recebendo. */
    WAITING_RECEIVER,

    /** Há receptor conectado, mas o Monitor está fechado: não há quadros (o BSP não segura a câmera). */
    WAITING_MONITOR,

    /** Enviando vídeo e áudio. */
    STREAMING,

    /** Erro ao iniciar. */
    ERROR,
}

/** Regras puras da tela BSP (testáveis sem Android). */
object BspScreenLogic {
    /** Tempo que a fonte pode levar para subir antes de a tela oferecer "Tentar novamente". */
    const val START_TIMEOUT_MS = 8_000L

    /**
     * [enabled] = o usuário ligou; [active] = a fonte BSP está no ar; [failed] = o motor reportou erro ou
     * estourou o tempo de início; [receiversStreaming] = receptores com READY e sem pausa;
     * [captureFlowing] = há quadros da câmera (Monitor aberto).
     */
    fun phase(enabled: Boolean, active: Boolean, failed: Boolean, receiversStreaming: Int, captureFlowing: Boolean): BspScreenPhase = when {
        !enabled -> BspScreenPhase.OFF
        active && receiversStreaming <= 0 -> BspScreenPhase.WAITING_RECEIVER
        active && !captureFlowing -> BspScreenPhase.WAITING_MONITOR
        active -> BspScreenPhase.STREAMING
        failed -> BspScreenPhase.ERROR
        else -> BspScreenPhase.STARTING
    }

    /** Taxa para a tela: uma casa decimal, ou "--" sem dado. */
    fun formatBitrate(mbps: Float): String = if (mbps <= 0f) "--" else "%.1f Mbps".format(java.util.Locale.US, mbps)

    fun formatRtt(ms: Long): String = if (ms <= 0L) "--" else "$ms ms"

    fun formatLoss(percent: Float): String = "%.1f%%".format(java.util.Locale.US, percent)

    fun formatFps(fps: Int): String = if (fps <= 0) "--" else "$fps fps"

    /** Bitrate atual do codificador (controlador adaptativo): "8.5 Mbps", "900 kbps" ou "--" sem dado. */
    fun formatKbps(kbps: Int): String = when {
        kbps <= 0 -> "--"
        kbps < 1000 -> "$kbps kbps"
        else -> "%.1f Mbps".format(java.util.Locale.US, kbps / 1000f)
    }

    /** O FEC está ligado para algum receptor agora? (liga sozinho com perda; ver spec 0.2). */
    fun fecActive(stats: BspStats): Boolean = stats.fecSessions > 0

    /** As métricas da transmissão (bitrate, NACKs, FEC) só fazem sentido com vídeo saindo. */
    fun showsLiveMetrics(phase: BspScreenPhase): Boolean = phase == BspScreenPhase.STREAMING

    /** O nome digitado muda o nome da fonte? Compara já saneado (vazio = nome do aparelho), como o repositório grava. */
    fun nameChanged(typed: String, current: String, deviceName: String): Boolean = DeviceNaming.sourceName(typed, deviceName) != current

    /** Opções do seletor de qualidade: automático primeiro, depois os máximos em Mbps. */
    val bitrateOptions: List<Int> = listOf(BSP_BITRATE_AUTO) + BSP_BITRATE_OPTIONS_MBPS

    /** Opções do seletor de codec, a preferida (HEVC) primeiro. */
    val codecOptions: List<String> = listOf(BSP_CODEC_HEVC, BSP_CODEC_H264)

    /** Codec que vai de fato ao ar: HEVC só com suporte de hardware no aparelho. */
    fun effectiveCodec(preferred: String, hevcSupported: Boolean): String = if (preferred == BSP_CODEC_HEVC && hevcSupported) BSP_CODEC_HEVC else BSP_CODEC_H264

    /** HEVC escolhido, mas o aparelho não tem: a tela avisa que vai H.264. */
    fun codecFallsBack(preferred: String, hevcSupported: Boolean): Boolean = preferred == BSP_CODEC_HEVC && !hevcSupported

    /** Mensagem de erro curta e legível (corta textos técnicos longos). */
    fun readableError(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }?.let { if (it.length > MAX_ERROR_CHARS) it.take(MAX_ERROR_CHARS - 1) + "…" else it }

    private const val MAX_ERROR_CHARS = 140
}
