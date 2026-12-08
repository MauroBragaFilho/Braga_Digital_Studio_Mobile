package com.bragastudio.mobile.coremedia.bsp

import kotlin.random.Random

/**
 * Empacota um access unit HEVC (Annex-B, como o MediaCodec entrega com entrada por Surface) em RTP
 * conforme a RFC 7798, sem DONL (`sprop-max-don-diff = 0`), como o receptor do Braga Link espera:
 *
 * - NAL <= [maxPayload]: um pacote (Single NAL Unit);
 * - NAL maior: fragmentado em FU (tipo 49): cabeçalho de payload de 2 bytes com F, LayerId e TID do
 *   NAL original, e cabeçalho FU `S|E|FuType`;
 * - VPS+SPS+PPS: agregados em UM pacote AP (tipo 48) antes de cada IRAP (tipos 16 a 23, 5.2). Se o
 *   encoder não os repetiu no próprio quadro (ou se o IRAP veio sem eles), usa os guardados por
 *   [setParameterSets];
 * - o bit marker só vai no ÚLTIMO pacote do access unit.
 *
 * Caminho quente sem alocação, como o [H264RtpPacketizer]. Uso previsto: UMA thread.
 */
class HevcRtpPacketizer(
    private val sink: RtpPacketSink,
    private val payloadType: Int = 96,
    private val ssrc: Int = Random.nextInt(1, Int.MAX_VALUE),
    initialSequenceNumber: Int = Random.nextInt(0x10000),
    private val maxPayload: Int = H264RtpPacketizer.MAX_RTP_PAYLOAD,
) : BspVideoPacketizer {
    companion object {
        const val NAL_AP = 48
        const val NAL_FU = 49
        private const val IRAP_FIRST = 16
        private const val IRAP_LAST = 23

        /** Cabeçalho de payload (2 B) + cabeçalho FU (1 B). */
        private const val FU_OVERHEAD = 3

        fun isIrap(type: Int) = type in IRAP_FIRST..IRAP_LAST
        fun isParameterSet(type: Int) = type == AnnexB.HEVC_VPS || type == AnnexB.HEVC_SPS || type == AnnexB.HEVC_PPS
    }

    init {
        require(maxPayload in 64..1400) { "payload fora da faixa" }
    }

    private var seq = initialSequenceNumber and 0xFFFF
    private val packet = ByteArray(RTP_HEADER_SIZE + maxPayload)
    private val nals = NalTable()

    @Volatile private var cached: Array<ByteArray>? = null

    @Volatile override var packetsSent = 0L
        private set

    @Volatile override var bytesSent = 0L
        private set

    /** Próximo número de sequência (para testes e diagnóstico). */
    val nextSequenceNumber: Int get() = seq

    /** Guarda VPS, SPS e PPS (os três são necessários para repetir antes de um IRAP que chegar sem eles). */
    override fun setParameterSets(params: BspParameterSets) {
        val vps = params.vps
        val sps = params.sps
        val pps = params.pps
        cached = if (vps != null && sps != null && pps != null && vps.size >= 2 && sps.size >= 2 && pps.size >= 2) {
            arrayOf(vps.copyOf(), sps.copyOf(), pps.copyOf())
        } else {
            null
        }
    }

    override fun sendAccessUnit(data: ByteArray, offset: Int, length: Int, rtpTimestamp: Long) {
        if (length <= 0) return
        nals.scan(data, offset, length)
        val count = nals.count
        if (count == 0) return
        val start = nals.start
        val end = nals.end

        var leading = 0
        while (leading < count && end[leading] - start[leading] >= 2 && isParameterSet(AnnexB.hevcNalType(data[start[leading]]))) leading++
        var hasIrap = false
        for (i in leading until count) if (isIrap(AnnexB.hevcNalType(data[start[i]]))) hasIrap = true

        val ts = rtpTimestamp and 0xFFFFFFFFL
        var first = 0
        if (leading > 0) {
            // VPS/SPS/PPS no próprio quadro (PREPEND_HEADER_TO_SYNC_FRAMES): agrega num AP
            sendParameterSets(data, start, end, leading, ts, marker = leading == count)
            if (leading == count) return
            first = leading
        } else if (hasIrap) {
            cached?.let { sendCachedParameterSets(it, ts) }
        }
        for (i in first until count) {
            sendNal(data, start[i], end[i], ts, marker = i == count - 1)
        }
    }

    /** AP com os NALs `[0, n)` da tabela; se não couber num pacote (ou for um só), vão um a um. */
    private fun sendParameterSets(data: ByteArray, start: IntArray, end: IntArray, n: Int, ts: Long, marker: Boolean) {
        var total = 2
        for (i in 0 until n) total += 2 + (end[i] - start[i])
        if (n < 2 || total > maxPayload) {
            for (i in 0 until n) sendNal(data, start[i], end[i], ts, marker = marker && i == n - 1)
            return
        }
        var p = RTP_HEADER_SIZE + 2
        var forbidden = 0
        var layerId = Int.MAX_VALUE
        var tid = Int.MAX_VALUE
        for (i in 0 until n) {
            val s = start[i]
            val len = end[i] - s
            forbidden = forbidden or (data[s].toInt() and 0x80)
            layerId = minOf(layerId, layerIdOf(data[s], data[s + 1]))
            tid = minOf(tid, data[s + 1].toInt() and 0x07)
            packet[p++] = (len ushr 8).toByte()
            packet[p++] = len.toByte()
            System.arraycopy(data, s, packet, p, len)
            p += len
        }
        writePayloadHeader(forbidden, NAL_AP, layerId, tid)
        emit(p, ts, marker)
    }

    private fun sendCachedParameterSets(sets: Array<ByteArray>, ts: Long) {
        var total = 2
        for (nal in sets) total += 2 + nal.size
        if (total > maxPayload) {
            for (nal in sets) sendNal(nal, 0, nal.size, ts, marker = false)
            return
        }
        var p = RTP_HEADER_SIZE + 2
        var forbidden = 0
        var layerId = Int.MAX_VALUE
        var tid = Int.MAX_VALUE
        for (nal in sets) {
            forbidden = forbidden or (nal[0].toInt() and 0x80)
            layerId = minOf(layerId, layerIdOf(nal[0], nal[1]))
            tid = minOf(tid, nal[1].toInt() and 0x07)
            packet[p++] = (nal.size ushr 8).toByte()
            packet[p++] = nal.size.toByte()
            System.arraycopy(nal, 0, packet, p, nal.size)
            p += nal.size
        }
        writePayloadHeader(forbidden, NAL_AP, layerId, tid)
        emit(p, ts, false)
    }

    private fun sendNal(data: ByteArray, start: Int, end: Int, ts: Long, marker: Boolean) {
        val size = end - start
        if (size <= 0) return
        if (size <= maxPayload) {
            System.arraycopy(data, start, packet, RTP_HEADER_SIZE, size)
            emit(RTP_HEADER_SIZE + size, ts, marker)
            return
        }
        // FU: o cabeçalho de 2 bytes do NAL vira o cabeçalho de payload (tipo 49) + o tipo no cabeçalho FU
        val h0 = data[start].toInt() and 0xFF
        val h1 = data[start + 1].toInt() and 0xFF
        val nalType = (h0 ushr 1) and 0x3F
        val payloadHeader0 = ((h0 and 0x81) or (NAL_FU shl 1)).toByte()
        var offset = start + 2
        var firstFragment = true
        while (offset < end) {
            val chunk = minOf(maxPayload - FU_OVERHEAD, end - offset)
            val last = offset + chunk >= end
            var fuHeader = nalType
            if (firstFragment) fuHeader = fuHeader or 0x80
            if (last) fuHeader = fuHeader or 0x40
            packet[RTP_HEADER_SIZE] = payloadHeader0
            packet[RTP_HEADER_SIZE + 1] = h1.toByte()
            packet[RTP_HEADER_SIZE + 2] = fuHeader.toByte()
            System.arraycopy(data, offset, packet, RTP_HEADER_SIZE + FU_OVERHEAD, chunk)
            emit(RTP_HEADER_SIZE + FU_OVERHEAD + chunk, ts, marker && last)
            offset += chunk
            firstFragment = false
        }
    }

    /** `nuh_layer_id` (6 bits): o último bit do 1º byte e os 5 primeiros do 2º. */
    private fun layerIdOf(b0: Byte, b1: Byte): Int = ((b0.toInt() and 0x01) shl 5) or ((b1.toInt() and 0xF8) ushr 3)

    /** Cabeçalho de payload HEVC: F | Type(6) | LayerId(6) | TID(3). */
    private fun writePayloadHeader(forbidden: Int, type: Int, layerId: Int, tid: Int) {
        packet[RTP_HEADER_SIZE] = (forbidden or (type shl 1) or ((layerId ushr 5) and 0x01)).toByte()
        packet[RTP_HEADER_SIZE + 1] = (((layerId and 0x1F) shl 3) or (tid and 0x07)).toByte()
    }

    private fun emit(length: Int, ts: Long, marker: Boolean) {
        writeRtpHeader(packet, marker, payloadType, seq, ts, ssrc)
        seq = (seq + 1) and 0xFFFF
        sink.send(packet, length)
        packetsSent++
        bytesSent += length
    }
}
