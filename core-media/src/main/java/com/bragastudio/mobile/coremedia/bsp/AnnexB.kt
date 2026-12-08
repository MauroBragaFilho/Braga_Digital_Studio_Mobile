package com.bragastudio.mobile.coremedia.bsp

/** Conjuntos de parâmetros crus (sem start code). [vps] só existe no HEVC. */
class BspParameterSets(val vps: ByteArray?, val sps: ByteArray?, val pps: ByteArray?)

/** Utilidades do formato Annex-B (NALs separados por `00 00 01` ou `00 00 00 01`). Fora do caminho quente. */
object AnnexB {
    /** Tipos de NAL dos conjuntos de parâmetros HEVC (7.4.2.2). */
    const val HEVC_VPS = 32
    const val HEVC_SPS = 33
    const val HEVC_PPS = 34

    /** Separa [data] em NAL units cruas (sem start code e sem os zeros finais). Sem start code: um NAL com tudo. */
    fun split(data: ByteArray, offset: Int = 0, length: Int = data.size): List<ByteArray> {
        val end = offset + length
        val starts = ArrayList<Int>()
        var i = offset
        while (i + 2 < end) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                starts += i + 3
                i += 3
            } else {
                i++
            }
        }
        if (starts.isEmpty()) return if (length > 0) listOf(data.copyOfRange(offset, end)) else emptyList()
        val out = ArrayList<ByteArray>(starts.size)
        for (k in starts.indices) {
            val s = starts[k]
            var e = if (k + 1 < starts.size) starts[k + 1] - 3 else end
            while (e > s && data[e - 1] == 0.toByte()) e--
            if (e > s) out += data.copyOfRange(s, e)
        }
        return out
    }

    /** SPS (tipo 7) e PPS (tipo 8) crus (sem start code) de um buffer Annex-B, ou null para o que faltar. */
    fun parameterSets(data: ByteArray, offset: Int = 0, length: Int = data.size): Pair<ByteArray?, ByteArray?> {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (nal in split(data, offset, length)) {
            when (nal[0].toInt() and 0x1F) {
                7 -> if (sps == null) sps = nal
                8 -> if (pps == null) pps = nal
            }
        }
        return sps to pps
    }

    /** VPS (32), SPS (33) e PPS (34) crus de um buffer Annex-B HEVC, ou null para o que faltar. */
    fun hevcParameterSets(data: ByteArray, offset: Int = 0, length: Int = data.size): BspParameterSets {
        var vps: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (nal in split(data, offset, length)) {
            if (nal.size < 2) continue
            when (hevcNalType(nal[0])) {
                HEVC_VPS -> if (vps == null) vps = nal
                HEVC_SPS -> if (sps == null) sps = nal
                HEVC_PPS -> if (pps == null) pps = nal
            }
        }
        return BspParameterSets(vps, sps, pps)
    }

    /** Conjuntos de parâmetros do [codec] (no H.264, sem VPS). */
    fun parameterSets(codec: BspVideoCodec, data: ByteArray, offset: Int = 0, length: Int = data.size): BspParameterSets = when (codec) {
        BspVideoCodec.H264 -> parameterSets(data, offset, length).let { BspParameterSets(null, it.first, it.second) }
        BspVideoCodec.HEVC -> hevcParameterSets(data, offset, length)
    }

    /** Tipo do NAL HEVC: 6 bits do primeiro byte do cabeçalho de 2 bytes. */
    fun hevcNalType(firstByte: Byte): Int = (firstByte.toInt() ushr 1) and 0x3F
}

/**
 * Tabela reaproveitada das NAL units de um access unit Annex-B (caminho quente dos empacotadores):
 * [start] e [end] de cada NAL em [count] posições, sem o start code e sem os zeros finais. Cresce só
 * se um quadro tiver mais NALs que o já visto. Uso de UMA thread.
 */
internal class NalTable {
    var start = IntArray(32)
        private set
    var end = IntArray(32)
        private set
    var count = 0
        private set

    /** Preenche a tabela de `data[offset until offset+length]` (start code de 3 ou 4 bytes); sem start code vira um NAL só. */
    fun scan(data: ByteArray, offset: Int, length: Int) {
        count = 0
        val limit = offset + length
        var i = offset
        while (i + 2 < limit) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                if (count > 0) close(data, i)
                add(i + 3)
                i += 3
            } else {
                i++
            }
        }
        if (count == 0) {
            add(offset)
            end[0] = limit
            return
        }
        close(data, limit)
        // descarta NAL vazio (start codes consecutivos)
        var w = 0
        for (r in 0 until count) {
            if (end[r] > start[r]) {
                start[w] = start[r]
                end[w] = end[r]
                w++
            }
        }
        count = w
    }

    private fun add(pos: Int) {
        if (count == start.size) {
            start = start.copyOf(count * 2)
            end = end.copyOf(count * 2)
        }
        start[count] = pos
        end[count] = pos
        count++
    }

    /** Fecha o último NAL em [pos] tirando os zeros finais (parte do start code de 4 bytes). */
    private fun close(data: ByteArray, pos: Int) {
        var e = pos
        val s = start[count - 1]
        while (e > s && data[e - 1] == 0.toByte()) e--
        end[count - 1] = e
    }
}

/** Empacotador RTP de vídeo usado pelo pipeline (H.264 ou HEVC). Uso de UMA thread (a de saída do encoder). */
interface BspVideoPacketizer {
    val packetsSent: Long
    val bytesSent: Long

    /** Guarda os conjuntos de parâmetros para repetir antes de cada quadro-chave que chegar sem eles. */
    fun setParameterSets(params: BspParameterSets)

    /** Empacota o access unit em `data[offset until offset+length]`; [rtpTimestamp] (90 kHz) vale para o quadro todo. */
    fun sendAccessUnit(data: ByteArray, offset: Int, length: Int, rtpTimestamp: Long)
}
