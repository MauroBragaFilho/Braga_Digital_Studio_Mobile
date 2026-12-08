package com.bragastudio.mobile.coremedia.bsp

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "BspVideoEncoder"

/**
 * Codificador de vídeo do BSP (H.264 ou HEVC): `MediaCodec` de HARDWARE com entrada por `Surface`
 * (câmera -> GL -> Surface, sem cópia pela CPU), CBR, sem B-frames, `KEY_LATENCY=0`, prioridade de
 * tempo real, perfil e nível de [BspEncoderPlanner] (H.264 High > Main; HEVC Main). Modo assíncrono
 * (callbacks numa `HandlerThread`): quando nenhum quadro chega (Monitor fechado) a thread dorme, sem
 * nenhum sondador. Cada quadro codificado é copiado para um buffer reaproveitado e entregue a
 * [Listener] na própria thread do encoder.
 *
 * Fase 2: o bitrate muda em tempo real ([setBitrate], `PARAMETER_KEY_VIDEO_BITRATE`) pelo
 * controlador adaptativo ([BspBitrateController]); o valor do [start] é o teto.
 */
class BspVideoEncoder(private val listener: Listener) {
    interface Listener {
        /** VPS (só HEVC), SPS e PPS crus (sem start code) vindos do CODEC_CONFIG do encoder. */
        fun onCodecConfig(params: BspParameterSets)

        /** Um access unit Annex-B em `data[0 until length]` (buffer reaproveitado: copie se precisar guardar). */
        fun onFrame(data: ByteArray, length: Int, presentationTimeUs: Long, keyFrame: Boolean)

        fun onError(message: String)
    }

    @Volatile private var codec: MediaCodec? = null

    @Volatile private var surface: Surface? = null
    private var thread: HandlerThread? = null

    @Volatile private var stopped = true
    private var frameBuffer = ByteArray(256 * 1024)
    private val frames = AtomicLong(0)

    /** Quadros codificados desde o início (o gerente deriva o fps real). */
    val framesEncoded: Long get() = frames.get()

    /** Codec do encoder em uso (vale depois do [start]). */
    @Volatile var activeCodec: BspVideoCodec = BspVideoCodec.H264
        private set

    /** Descrição do perfil configurado (log e tela), ex.: "High 4.2 CBR". */
    @Volatile var profileLabel: String = ""
        private set

    /**
     * Cria e inicia o encoder de [videoCodec]; devolve a Surface de entrada. Percorre as tentativas de
     * [BspEncoderPlanner] (perfil, nível, CBR/VBR), recriando o codec a cada recusa do `configure`.
     * Lança se nenhuma servir (o chamador libera com [stop] e pode tentar outro codec).
     */
    @Synchronized
    fun start(videoCodec: BspVideoCodec, width: Int, height: Int, fps: Int, bitrateBps: Int, keyframeIntervalSec: Int): Surface {
        check(stopped) { "encoder BSP já iniciado" }
        activeCodec = videoCodec
        val t = HandlerThread("bsp-venc").also { it.start() }
        thread = t
        try {
            val info = BspCodecSupport.hardwareEncoder(videoCodec, width, height, fps)
            val attempts = BspEncoderPlanner.attempts(videoCodec, info?.let { BspCodecSupport.profileLevels(it, videoCodec) }, width, height, fps, bitrateBps)
            var configured: MediaCodec? = null
            var lastError: Exception? = null
            for (attempt in attempts) {
                val c = if (info != null) MediaCodec.createByCodecName(info.name) else MediaCodec.createEncoderByType(videoCodec.mime)
                try {
                    c.setCallback(callback, Handler(t.looper))
                    c.configure(buildFormat(attempt, width, height, fps, bitrateBps, keyframeIntervalSec), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    configured = c
                    profileLabel = BspEncoderPlanner.describe(attempt)
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "${videoCodec.wire} ${BspEncoderPlanner.describe(attempt)} recusado (${e.javaClass.simpleName})")
                    lastError = e
                    try {
                        c.release()
                    } catch (_: Exception) {
                        // já liberado
                    }
                }
            }
            val c2 = configured ?: throw (lastError ?: IllegalStateException("encoder ${videoCodec.wire} indisponível"))
            codec = c2
            val s = c2.createInputSurface()
            surface = s
            stopped = false
            c2.start()
            Log.i(TAG, "Encoder ${videoCodec.wire} (${c2.name}, $profileLabel) iniciado: ${width}x$height@$fps, ${bitrateBps / 1000} kbps")
            return s
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    private fun buildFormat(attempt: BspEncoderAttempt, width: Int, height: Int, fps: Int, bitrateBps: Int, keyframeIntervalSec: Int): MediaFormat = MediaFormat.createVideoFormat(attempt.codec.mime, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyframeIntervalSec)
        attempt.profile?.let { setInteger(MediaFormat.KEY_PROFILE, it) }
        attempt.level?.let { setInteger(MediaFormat.KEY_LEVEL, it) }
        setInteger(MediaFormat.KEY_PRIORITY, 0) // tempo real
        setInteger(MediaFormat.KEY_LATENCY, 0) // sem bufferização interna
        setInteger(
            MediaFormat.KEY_BITRATE_MODE,
            if (attempt.cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
        )
        setInteger("max-bframes", 0) // sem B-frames: nada de reordenar no receptor
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // (VPS/)SPS/PPS na frente de cada quadro-chave; abaixo disso o empacotador os repete (STAP-A/AP, 5.2)
            setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
        }
    }

    /** Pede um IDR no próximo quadro (PLI do receptor, receptor novo). Barato e seguro entre threads. */
    fun requestKeyframe() {
        val c = codec ?: return
        try {
            c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (e: Exception) {
            Log.w(TAG, "Pedido de IDR falhou: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Muda o bitrate do codificador em tempo real (seção 7). Seguro entre threads e com o codec já
     * parado: sem codec não faz nada, e a corrida com o [stop] (codec liberado entre a leitura e a
     * chamada) só gera um `IllegalStateException`, engolido aqui.
     */
    fun setBitrate(bitrateBps: Int) {
        if (stopped) return
        val c = codec ?: return
        try {
            c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrateBps) })
        } catch (e: Exception) {
            Log.w(TAG, "Mudança de bitrate falhou: ${e.javaClass.simpleName}")
        }
    }

    @Synchronized
    fun stop() {
        stopped = true
        val c = codec
        codec = null
        if (c != null) {
            try {
                c.stop()
            } catch (_: Exception) {
                // nunca iniciou ou já parado
            }
            try {
                c.release()
            } catch (e: Exception) {
                Log.w(TAG, "Ao liberar o encoder: ${e.javaClass.simpleName}")
            }
        }
        try {
            surface?.release()
        } catch (_: Exception) {
            // ignora
        }
        surface = null
        thread?.quitSafely()
        thread = null
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit // entrada por Surface

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                if (stopped) return
                val out = codec.getOutputBuffer(index)
                if (out != null && info.size > 0) {
                    if (frameBuffer.size < info.size) frameBuffer = ByteArray(info.size * 2)
                    out.position(info.offset)
                    out.limit(info.offset + info.size)
                    out.get(frameBuffer, 0, info.size)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        listener.onCodecConfig(AnnexB.parameterSets(activeCodec, frameBuffer, 0, info.size))
                    } else {
                        frames.incrementAndGet()
                        listener.onFrame(frameBuffer, info.size, info.presentationTimeUs, (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao tratar quadro codificado: ${e.javaClass.simpleName}")
            } finally {
                try {
                    codec.releaseOutputBuffer(index, false)
                } catch (_: Exception) {
                    // codec já parado
                }
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            // Annex-B: no H.264, csd-0 = SPS e csd-1 = PPS; no HEVC, csd-0 traz VPS+SPS+PPS. É o jeito
            // mais cedo de conhecê-los (antes do 1º quadro).
            val csd0 = format.getByteBuffer("csd-0")?.let { bufferBytes(it) }
            val csd1 = format.getByteBuffer("csd-1")?.let { bufferBytes(it) }
            if (csd0 != null || csd1 != null) {
                listener.onCodecConfig(AnnexB.parameterSets(activeCodec, (csd0 ?: ByteArray(0)) + (csd1 ?: ByteArray(0))))
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            if (!stopped) listener.onError("Erro no encoder de vídeo BSP: ${e.diagnosticInfo.take(80)}")
        }
    }

    private fun bufferBytes(buffer: java.nio.ByteBuffer): ByteArray {
        val dup = buffer.duplicate()
        val out = ByteArray(dup.remaining())
        dup.get(out)
        return out
    }
}
