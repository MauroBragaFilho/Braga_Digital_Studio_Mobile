package com.bragastudio.mobile.coremedia.bsp

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.Log

/**
 * Encoders de vídeo do aparelho para o BSP. Só conta encoder de HARDWARE: o HEVC por software
 * (`c2.android.hevc.encoder`) não dá conta de 1080p60 em tempo real e esquentaria o aparelho.
 * Consulta o `MediaCodecList` (barato, mas fora do caminho quente).
 */
object BspCodecSupport {
    private const val TAG = "BspCodecSupport"

    /** Prefixos dos encoders de software do Android (antes da API 29 não há `isHardwareAccelerated`). */
    private val SOFTWARE_PREFIXES = listOf("OMX.google.", "c2.android.", "OMX.ffmpeg.", "c2.ffmpeg.")

    /**
     * Primeiro encoder de hardware de [codec] que aceita `width x height` (nos dois sentidos: retrato e
     * paisagem). No HEVC exige também o fps; no H.264 aceita só o tamanho (o padrão é cair nele).
     */
    fun hardwareEncoder(codec: BspVideoCodec, width: Int, height: Int, fps: Int): MediaCodecInfo? = try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
            info.isEncoder && isHardware(info) && info.supportedTypes.any { it.equals(codec.mime, ignoreCase = true) } && fits(info, codec, width, height, fps)
        }
    } catch (e: Exception) {
        Log.w(TAG, "MediaCodecList indisponível: ${e.javaClass.simpleName}")
        null
    }

    /** O aparelho tem HEVC por hardware para este modo? Decide o `vc` do TXT e o codec padrão. */
    fun hevcAvailable(width: Int, height: Int, fps: Int): Boolean = hardwareEncoder(BspVideoCodec.HEVC, width, height, fps) != null

    /** Maior bitrate (bps) que o encoder declara para [codec] (`bitrateRange.upper`); null se não informar. */
    fun maxBitrateBps(info: MediaCodecInfo, codec: BspVideoCodec): Int? = try {
        info.getCapabilitiesForType(codec.mime).videoCapabilities?.bitrateRange?.upper?.takeIf { it > 0 }
    } catch (_: Exception) {
        null
    }

    /** Perfis e níveis que o encoder declara para o [codec] (vazio se não declarar nada: null = desconhecido). */
    fun profileLevels(info: MediaCodecInfo, codec: BspVideoCodec): List<BspProfileLevel>? = try {
        info.getCapabilitiesForType(codec.mime).profileLevels.map { BspProfileLevel(it.profile, it.level) }.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    private fun isHardware(info: MediaCodecInfo): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        info.isHardwareAccelerated && !info.isAlias
    } else {
        SOFTWARE_PREFIXES.none { info.name.startsWith(it, ignoreCase = true) }
    }

    private fun fits(info: MediaCodecInfo, codec: BspVideoCodec, width: Int, height: Int, fps: Int): Boolean = try {
        val video = info.getCapabilitiesForType(codec.mime).videoCapabilities
        when {
            video == null -> codec == BspVideoCodec.H264

            codec == BspVideoCodec.HEVC ->
                video.areSizeAndRateSupported(width, height, fps.toDouble()) || video.areSizeAndRateSupported(height, width, fps.toDouble())

            else -> video.isSizeSupported(width, height) || video.isSizeSupported(height, width)
        }
    } catch (_: Exception) {
        false
    }
}
