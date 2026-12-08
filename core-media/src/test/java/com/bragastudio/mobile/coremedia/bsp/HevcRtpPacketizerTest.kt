package com.bragastudio.mobile.coremedia.bsp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Empacotamento HEVC (RFC 7798, sem DONL) no formato que o `bsp_depack.cpp` do Braga Link lê. */
class HevcRtpPacketizerTest {

    private val packets = mutableListOf<ByteArray>()

    private fun packetizer(initialSeq: Int = 1000, maxPayload: Int = H264RtpPacketizer.MAX_RTP_PAYLOAD) = HevcRtpPacketizer(
        sink = RtpPacketSink { buf, len -> packets += buf.copyOf(len) },
        payloadType = 96,
        ssrc = 0x11223344,
        initialSequenceNumber = initialSeq,
        maxPayload = maxPayload,
    )

    private val sc4 = byteArrayOf(0, 0, 0, 1)
    private val sc3 = byteArrayOf(0, 0, 1)

    /** NAL HEVC sintético: cabeçalho de 2 bytes (tipo, LayerId, TID) + corpo sem 00 00 0x. */
    private fun nal(type: Int, size: Int, layerId: Int = 0, tid: Int = 1): ByteArray = ByteArray(size) { i ->
        when (i) {
            0 -> ((type shl 1) or ((layerId ushr 5) and 0x01)).toByte()
            1 -> (((layerId and 0x1F) shl 3) or (tid and 0x07)).toByte()
            else -> ((i % 200) + 5).toByte()
        }
    }

    private val vps = nal(AnnexB.HEVC_VPS, 24)
    private val sps = nal(AnnexB.HEVC_SPS, 40)
    private val pps = nal(AnnexB.HEVC_PPS, 8)

    private fun send(p: HevcRtpPacketizer, au: ByteArray, ts: Long = 90_000) = p.sendAccessUnit(au, 0, au.size, ts)

    private fun marker(p: ByteArray) = (p[1].toInt() and 0x80) != 0
    private fun seq(p: ByteArray) = ((p[2].toInt() and 0xFF) shl 8) or (p[3].toInt() and 0xFF)
    private fun timestamp(p: ByteArray): Long = ((p[4].toLong() and 0xFF) shl 24) or ((p[5].toLong() and 0xFF) shl 16) or
        ((p[6].toLong() and 0xFF) shl 8) or (p[7].toLong() and 0xFF)
    private fun payload(p: ByteArray) = p.copyOfRange(12, p.size)
    private fun type(payload: ByteArray) = (payload[0].toInt() ushr 1) and 0x3F

    /** Lê um AP como o `bsp_depack.cpp`: depois dos 2 bytes de cabeçalho, `[tamanho16][NAL]` repetidos. */
    private fun apNals(payload: ByteArray): List<ByteArray> {
        assertEquals(HevcRtpPacketizer.NAL_AP, type(payload))
        val out = mutableListOf<ByteArray>()
        var i = 2
        while (i + 2 <= payload.size) {
            val len = ((payload[i].toInt() and 0xFF) shl 8) or (payload[i + 1].toInt() and 0xFF)
            out += payload.copyOfRange(i + 2, i + 2 + len)
            i += 2 + len
        }
        assertEquals("o AP não pode ter sobras", payload.size, i)
        return out
    }

    /** Remonta um NAL de FUs como o receptor: cabeçalho `(p0 & 0x81) | (FuType << 1), p1` + fragmentos. */
    private fun reassembleFu(fragments: List<ByteArray>): ByteArray {
        val first = payload(fragments.first())
        val fuType = first[2].toInt() and 0x3F
        var nal = byteArrayOf(((first[0].toInt() and 0x81) or (fuType shl 1)).toByte(), first[1])
        for (p in fragments) nal += payload(p).copyOfRange(3, payload(p).size)
        return nal
    }

    @Test
    fun smallNalGoesAsOneSingleNalPacketWithMarker() {
        val trail = nal(1, 300)
        send(packetizer(), sc4 + trail, ts = 123_456)
        assertEquals(1, packets.size)
        val p = packets[0]
        assertEquals(0x80, p[0].toInt() and 0xFF)
        assertEquals(96, p[1].toInt() and 0x7F)
        assertTrue(marker(p))
        assertEquals(1000, seq(p))
        assertEquals(123_456L, timestamp(p))
        assertArrayEquals(trail, payload(p))
    }

    @Test
    fun nalOfExactlyTheMaximumPayloadIsNotFragmented() {
        val trail = nal(1, 1200)
        send(packetizer(), sc4 + trail)
        assertEquals(1, packets.size)
        assertArrayEquals(trail, payload(packets[0]))
    }

    @Test
    fun inBandVpsSpsPpsGoInOneApBeforeTheIrap() {
        val idr = nal(19, 500) // IDR_W_RADL
        send(packetizer(), sc4 + vps + sc4 + sps + sc3 + pps + sc4 + idr)
        assertEquals(2, packets.size)
        val ap = payload(packets[0])
        assertEquals("F=0, tipo 48, LayerId 0, TID 1", listOf(0x60, 0x01), listOf(ap[0].toInt() and 0xFF, ap[1].toInt() and 0xFF))
        val inner = apNals(ap)
        assertEquals(3, inner.size)
        assertArrayEquals(vps, inner[0])
        assertArrayEquals(sps, inner[1])
        assertArrayEquals(pps, inner[2])
        assertFalse("o marker só vai no último pacote", marker(packets[0]))
        assertTrue(marker(packets[1]))
        assertArrayEquals(idr, payload(packets[1]))
        assertEquals("mesmo timestamp no access unit", timestamp(packets[0]), timestamp(packets[1]))
        assertEquals(seq(packets[0]) + 1, seq(packets[1]))
    }

    @Test
    fun bigNalIsSplitIntoFuWithStartAndEndBitsAndReassemblesByteForByte() {
        val trail = nal(1, 3000)
        send(packetizer(), sc4 + trail)
        // 2998 bytes de corpo em pedaços de 1200 - 3 = 1197: 1197 + 1197 + 604
        assertEquals(3, packets.size)
        val fu = packets.map { payload(it) }
        for (p in packets) assertTrue("cabe no MTU", p.size <= 12 + 1200)
        for (f in fu) {
            assertEquals(HevcRtpPacketizer.NAL_FU, type(f))
            assertEquals("TID copiado do NAL", 0x01, f[1].toInt() and 0xFF)
            assertEquals("FuType", 1, f[2].toInt() and 0x3F)
        }
        assertEquals("S no primeiro", 0x80, fu[0][2].toInt() and 0xC0)
        assertEquals("nem S nem E no meio", 0x00, fu[1][2].toInt() and 0xC0)
        assertEquals("E no último", 0x40, fu[2][2].toInt() and 0xC0)
        assertEquals(listOf(false, false, true), packets.map { marker(it) })
        assertEquals(listOf(1200, 1200, 607), fu.map { it.size })
        assertArrayEquals(trail, reassembleFu(packets))
    }

    @Test
    fun fuKeepsTheForbiddenBitLayerIdAndTid() {
        val odd = nal(1, 2000, layerId = 33, tid = 3).also { it[0] = (it[0].toInt() or 0x80).toByte() }
        send(packetizer(), sc4 + odd)
        val f = payload(packets[0])
        assertEquals("F e o bit alto do LayerId ficam; o tipo vira 49", 0x80 or (49 shl 1) or 0x01, f[0].toInt() and 0xFF)
        assertEquals(odd[1], f[1])
        assertArrayEquals(odd, reassembleFu(packets))
    }

    @Test
    fun cachedParameterSetsAreReinjectedBeforeAnIrapThatCameWithoutThem() {
        val p = packetizer()
        p.setParameterSets(BspParameterSets(vps, sps, pps))
        val cra = nal(21, 400)
        send(p, sc4 + cra)
        assertEquals(2, packets.size)
        val inner = apNals(payload(packets[0]))
        assertArrayEquals(vps, inner[0])
        assertArrayEquals(sps, inner[1])
        assertArrayEquals(pps, inner[2])
        assertFalse(marker(packets[0]))
        assertArrayEquals(cra, payload(packets[1]))
        assertTrue(marker(packets[1]))

        // quadro comum: sem AP
        packets.clear()
        send(p, sc4 + nal(1, 200))
        assertEquals(1, packets.size)
        assertEquals(1, type(payload(packets[0])))
    }

    @Test
    fun withoutTheThreeCachedSetsNothingIsInjected() {
        val p = packetizer()
        p.setParameterSets(BspParameterSets(null, sps, pps))
        send(p, sc4 + nal(19, 100))
        assertEquals(1, packets.size)
        assertEquals(19, type(payload(packets[0])))
    }

    @Test
    fun configOnlyBufferIsOneApWithMarker() {
        send(packetizer(), sc4 + vps + sc4 + sps + sc4 + pps)
        assertEquals(1, packets.size)
        assertTrue(marker(packets[0]))
        assertEquals(3, apNals(payload(packets[0])).size)
    }

    @Test
    fun parameterSetsTooBigForOneApGoOneByOne() {
        send(packetizer(maxPayload = 64), sc4 + vps + sc4 + sps + sc4 + pps + sc4 + nal(19, 50))
        assertEquals(listOf(32, 33, 34, 19), packets.map { type(payload(it)) })
        assertEquals(listOf(false, false, false, true), packets.map { marker(it) })
    }

    @Test
    fun multipleSlicesCarryTheMarkerOnlyOnTheLast() {
        send(packetizer(), sc4 + nal(1, 1500) + sc3 + nal(1, 100))
        assertEquals(3, packets.size)
        assertEquals(listOf(false, false, true), packets.map { marker(it) })
    }

    @Test
    fun sequenceNumberWrapsAt16Bits() {
        val p = packetizer(initialSeq = 0xFFFF)
        send(p, sc4 + nal(1, 50))
        send(p, sc4 + nal(1, 50))
        assertEquals(listOf(0xFFFF, 0), packets.map { seq(it) })
        assertEquals(1, p.nextSequenceNumber)
        assertEquals(2L, p.packetsSent)
    }

    @Test
    fun irapRangeAndParameterSetTypes() {
        assertFalse(HevcRtpPacketizer.isIrap(15))
        assertTrue(HevcRtpPacketizer.isIrap(16))
        assertTrue(HevcRtpPacketizer.isIrap(19))
        assertTrue(HevcRtpPacketizer.isIrap(23))
        assertFalse(HevcRtpPacketizer.isIrap(24))
        assertTrue(HevcRtpPacketizer.isParameterSet(32))
        assertTrue(HevcRtpPacketizer.isParameterSet(34))
        assertFalse(HevcRtpPacketizer.isParameterSet(35))
    }

    @Test
    fun annexBExtractsHevcParameterSets() {
        val au = sc4 + vps + sc4 + sps + sc3 + pps + sc4 + nal(19, 60)
        val sets = AnnexB.hevcParameterSets(au)
        assertArrayEquals(vps, sets.vps)
        assertArrayEquals(sps, sets.sps)
        assertArrayEquals(pps, sets.pps)
        assertEquals(33, AnnexB.hevcNalType(sps[0]))
        val h264 = AnnexB.parameterSets(BspVideoCodec.H264, sc4 + byteArrayOf(0x67, 1, 2) + sc4 + byteArrayOf(0x68, 3))
        assertNull("H.264 não tem VPS", h264.vps)
        assertArrayEquals(byteArrayOf(0x67, 1, 2), h264.sps)
        assertArrayEquals(byteArrayOf(0x68, 3), h264.pps)
    }
}
