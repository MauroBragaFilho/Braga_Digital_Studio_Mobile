package com.bragastudio.mobile.coremedia.bsp

import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun u16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)

private fun u32(b: ByteArray, i: Int): Long = (u16(b, i).toLong() shl 16) or u16(b, i + 2).toLong()

/** Pacote RTP de vídeo em claro (PT 96) para os testes de FEC. */
internal fun fecTestPacket(seq: Int, ts: Long, marker: Boolean, payload: ByteArray, ssrc: Int = 0x11111111): ByteArray {
    val p = ByteArray(RTP_HEADER_SIZE + payload.size)
    writeRtpHeader(p, marker, 96, seq and 0xFFFF, ts, ssrc)
    System.arraycopy(payload, 0, p, RTP_HEADER_SIZE, payload.size)
    return p
}

/**
 * RECUPERAÇÃO do lado do receptor (0.2 item 3), escrita aqui só para provar o gerador: com exatamente 1
 * pacote faltando no grupo, payload = paridade XOR os outros, cortado em `lengthRecovery` XOR os outros
 * tamanhos; `ts` e M da mesma forma; PT 96 e o SSRC de vídeo. [fec] = pacote FEC em claro (RTP + payload
 * FEC); [received] = os pacotes do grupo que chegaram. Devolve o pacote recuperado, ou null se não faltar
 * exatamente 1.
 */
internal fun recoverFecPacket(fec: ByteArray, received: List<ByteArray>, videoSsrc: Int): ByteArray? {
    val h = RTP_HEADER_SIZE
    val baseSeq = u16(fec, h)
    val k = fec[h + 2].toInt() and 0xFF
    val groupSeqs = (0 until k).map { (baseSeq + it) and 0xFFFF }
    val receivedSeqs = received.map { u16(it, 2) }
    val missing = groupSeqs.filter { it !in receivedSeqs }
    if (missing.size != 1 || received.size != k - 1) return null
    var length = u16(fec, h + 3)
    var ts = u32(fec, h + 5)
    var marker = fec[h + 9].toInt() and 1
    val payload = fec.copyOfRange(h + BspFec.HEADER_SIZE, fec.size)
    for (p in received) {
        val n = p.size - RTP_HEADER_SIZE
        length = length xor n
        ts = ts xor u32(p, 4)
        marker = marker xor ((p[1].toInt() ushr 7) and 1)
        for (i in 0 until n) payload[i] = (payload[i].toInt() xor p[RTP_HEADER_SIZE + i].toInt()).toByte()
    }
    if (length > payload.size) return null
    val out = ByteArray(RTP_HEADER_SIZE + length)
    writeRtpHeader(out, marker == 1, 96, missing.single(), ts, videoSsrc)
    System.arraycopy(payload, 0, out, RTP_HEADER_SIZE, length)
    return out
}

class BspFecTest {

    private val videoSsrc = 0x11111111
    private val fecSsrc = 0x0FEC0FEC

    private fun hex(b: ByteArray, from: Int, to: Int) = (from until to).joinToString("") { "%02x".format(b[it].toInt() and 0xFF) }

    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun finish(group: BspFecGroup, fecSeq: Int = 7): ByteArray {
        val out = ByteArray(BspFec.maxPacketSize())
        val n = group.finish(out, fecSeq, fecSsrc)
        return out.copyOf(n)
    }

    // ---- Vetor de referência (0.2 item 3) -----------------------------------------------

    @Test
    fun referenceVectorMatchesByteForByte() {
        // (seq, ts, M, payload) do vetor; o M = 1 do 1º não fecha nada aqui: o acumulador não aplica a regra de grupo
        val packets = listOf(
            fecTestPacket(65534, 0x11223344L, true, bytes("010203")),
            fecTestPacket(65535, 0x55667788L, false, bytes("0a0b0c0d0e")),
            fecTestPacket(0, 0x55667788L, true, bytes("ff")),
        )
        val g = BspFecGroup()
        packets.forEach { assertTrue(g.add(it, it.size)) }
        val fec = finish(g, fecSeq = 0x1234)
        assertEquals("fffe0300071122334400f4090f0d0e", hex(fec, RTP_HEADER_SIZE, fec.size))
        // cabeçalho RTP do FEC: V=2, M=0, PT 98, seq do fluxo FEC, ts do último protegido, SSRC do FEC
        assertEquals(0x80, fec[0].toInt() and 0xFF)
        assertEquals(98, fec[1].toInt() and 0xFF)
        assertEquals(0x1234, u16(fec, 2))
        assertEquals(0x55667788L, u32(fec, 4))
        assertEquals(fecSsrc.toLong(), u32(fec, 8))
        assertEquals("o grupo esvazia depois do finish", 0, g.count)
    }

    @Test
    fun referenceVectorIsRecoverableInEveryPosition() {
        val packets = listOf(
            fecTestPacket(65534, 0x11223344L, true, bytes("010203")),
            fecTestPacket(65535, 0x55667788L, false, bytes("0a0b0c0d0e")),
            fecTestPacket(0, 0x55667788L, true, bytes("ff")),
        )
        val g = BspFecGroup()
        packets.forEach { g.add(it, it.size) }
        val fec = finish(g)
        for (lost in packets.indices) {
            val recovered = recoverFecPacket(fec, packets.filterIndexed { i, _ -> i != lost }, videoSsrc)
            assertArrayEquals("perdido: $lost", packets[lost], recovered)
        }
    }

    // ---- Recuperação de 1 perda em todas as posições, K = 1..16 -------------------------

    private fun randomGroup(rnd: Random, k: Int, baseSeq: Int, markers: (Int) -> Boolean): List<ByteArray> = (0 until k).map { i ->
        // tamanhos variados, incluindo os extremos (1 e 1200 bytes)
        val len = when (rnd.nextInt(6)) {
            0 -> 1
            1 -> H264RtpPacketizer.MAX_RTP_PAYLOAD
            else -> 1 + rnd.nextInt(H264RtpPacketizer.MAX_RTP_PAYLOAD)
        }
        val payload = ByteArray(len).also { rnd.nextBytes(it) }
        fecTestPacket(baseSeq + i, rnd.nextLong() and 0xFFFFFFFFL, markers(i), payload)
    }

    @Test
    fun encoderRecoversOneLossInEveryPositionForKFrom1To16IncludingSeqWrap() {
        val rnd = Random(20261207)
        for (k in 1..BspFec.MAX_K) {
            // bases que cruzam a volta de 65536 no meio do grupo, no início e longe dela
            for (base in intArrayOf(65536 - k / 2 - 1, 65535, 0, 1234)) {
                val encoder = BspFecEncoder(fecSsrc, groupSize = k, initialSequenceNumber = 500)
                val out = ByteArray(BspFec.maxPacketSize())
                // M = 1 só no último (o grupo fecha por K); o M do último varia para exercitar o mRecovery
                val lastMarker = rnd.nextBoolean()
                val packets = randomGroup(rnd, k, base) { i -> i == k - 1 && lastMarker }
                var fecLength = 0
                packets.forEachIndexed { i, p ->
                    assertEquals("sem buraco: nada a fechar", 0, encoder.closeIfGap(p, out))
                    fecLength = encoder.add(p, p.size, out)
                    if (i < k - 1) assertEquals("K=$k: o grupo só fecha no pacote $k", 0, fecLength)
                }
                assertTrue("K=$k base=$base: o FEC sai com o último do grupo", fecLength > 0)
                val fec = out.copyOf(fecLength)
                assertEquals((base and 0xFFFF), u16(fec, RTP_HEADER_SIZE))
                assertEquals(k, fec[RTP_HEADER_SIZE + 2].toInt())
                assertEquals("ts = do último protegido", u32(packets.last(), 4), u32(fec, 4))
                assertEquals("M = 0 no FEC", 0, (fec[1].toInt() ushr 7) and 1)
                assertEquals(500, u16(fec, 2))
                for (lost in 0 until k) {
                    val recovered = recoverFecPacket(fec, packets.filterIndexed { i, _ -> i != lost }, videoSsrc)
                    assertArrayEquals("K=$k base=$base perdido=$lost", packets[lost], recovered)
                }
            }
        }
    }

    @Test
    fun parityRecoversAnyMarkerPatternInEveryPosition() {
        // marcadores aleatórios no meio do grupo: o acumulador (sem a regra de fechamento) os protege também
        val rnd = Random(7)
        for (k in 1..BspFec.MAX_K) {
            val packets = randomGroup(rnd, k, 65530) { rnd.nextBoolean() }
            val g = BspFecGroup()
            packets.forEach { assertTrue(g.add(it, it.size)) }
            val fec = finish(g)
            for (lost in 0 until k) {
                assertArrayEquals("K=$k perdido=$lost", packets[lost], recoverFecPacket(fec, packets.filterIndexed { i, _ -> i != lost }, videoSsrc))
            }
            assertNull("2 perdas não se recuperam", if (k >= 2) recoverFecPacket(fec, packets.drop(2), videoSsrc) else null)
        }
    }

    @Test
    fun groupRefusesMoreThan16PacketsAndOversizedPayloads() {
        val g = BspFecGroup(maxPayload = 100)
        assertFalse("payload acima do máximo", g.add(fecTestPacket(1, 1, false, ByteArray(101)), RTP_HEADER_SIZE + 101))
        assertFalse("pacote curto", g.add(ByteArray(8), 8))
        for (i in 0 until BspFec.MAX_K) assertTrue(g.add(fecTestPacket(i, 1, false, ByteArray(10)), RTP_HEADER_SIZE + 10))
        assertFalse(g.add(fecTestPacket(16, 1, false, ByteArray(10)), RTP_HEADER_SIZE + 10))
    }

    // ---- Regra de fechamento do grupo ---------------------------------------------------

    @Test
    fun groupClosesAtTheEndOfAFrameBeforeReachingK() {
        val encoder = BspFecEncoder(fecSsrc, groupSize = 10, initialSequenceNumber = 65535)
        val out = ByteArray(BspFec.maxPacketSize())
        assertEquals(0, encoder.add(fecTestPacket(100, 9000, false, ByteArray(50)), 62, out))
        assertEquals(0, encoder.add(fecTestPacket(101, 9000, false, ByteArray(50)), 62, out))
        val n = encoder.add(fecTestPacket(102, 9000, true, ByteArray(30)), 42, out)
        assertEquals("fim do quadro (M=1) fecha com K=3", RTP_HEADER_SIZE + BspFec.HEADER_SIZE + 50, n)
        assertEquals(100, u16(out, RTP_HEADER_SIZE))
        assertEquals(3, out[RTP_HEADER_SIZE + 2].toInt())
        assertEquals(65535, u16(out, 2))
        assertEquals("seq do fluxo FEC dá a volta", 0, encoder.nextSequenceNumber)
        assertEquals(0, encoder.pendingPackets)

        // o quadro seguinte (grande) fecha a cada 10 pacotes
        var closes = 0
        for (i in 0 until 25) {
            val len = encoder.add(fecTestPacket(103 + i, 12000, false, ByteArray(100)), 112, out)
            if (len > 0) {
                closes++
                assertEquals(103 + (closes - 1) * 10, u16(out, RTP_HEADER_SIZE))
                assertEquals(10, out[RTP_HEADER_SIZE + 2].toInt())
            }
        }
        assertEquals(2, closes)
        assertEquals(5, encoder.pendingPackets)
        assertEquals(3L, encoder.packetsGenerated)
    }

    @Test
    fun aSeqGapClosesTheOpenGroupBeforeThePacketThatBreaksIt() {
        val encoder = BspFecEncoder(fecSsrc, groupSize = 10, initialSequenceNumber = 0)
        val out = ByteArray(BspFec.maxPacketSize())
        val a = fecTestPacket(200, 1, false, ByteArray(20))
        val b = fecTestPacket(201, 1, false, ByteArray(40))
        encoder.add(a, a.size, out)
        assertEquals("continua o grupo: nada a fechar", 0, encoder.closeIfGap(b, out))
        encoder.add(b, b.size, out)
        val jump = fecTestPacket(205, 2, false, ByteArray(10)) // 202..204 descartados na fila
        val n = encoder.closeIfGap(jump, out)
        assertTrue(n > 0)
        assertEquals(200, u16(out, RTP_HEADER_SIZE))
        assertEquals("só os consecutivos", 2, out[RTP_HEADER_SIZE + 2].toInt())
        assertArrayEquals(a, recoverFecPacket(out.copyOf(n), listOf(b), videoSsrc))
        assertEquals(0, encoder.add(jump, jump.size, out))
        assertEquals("o pacote que quebrou abre o grupo novo", 1, encoder.pendingPackets)
        encoder.reset()
        assertEquals(0, encoder.pendingPackets)
    }

    // ---- Liga/desliga por sessão (0.2 item 5) -------------------------------------------

    @Test
    fun fecSwitchTurnsOnAbove1PercentAndOffAfter10sBelowHalfAPercent() {
        val sw = BspFecSwitch()
        assertFalse("2/255 = 0,78%: não liga", sw.onReport(2, 0))
        assertTrue("3/255 = 1,18%: liga", sw.onReport(3, 250))
        var t = 500L
        while (t < 500L + BspFecSwitch.CALM_MS) {
            assertTrue("ainda não completou 10 s de calma (t=$t)", sw.onReport(if (t % 500 == 0L) 1 else 0, t))
            t += 250
        }
        assertFalse("10 s seguidos com <= 1/255: desliga", sw.onReport(0, 500L + BspFecSwitch.CALM_MS))
        assertFalse(sw.active)

        // uma perda intermediária (2/255) não religa, mas zera a contagem de calma
        assertTrue(sw.onReport(40, 20_000))
        assertTrue(sw.onReport(0, 20_250))
        assertTrue(sw.onReport(2, 25_000))
        assertTrue(sw.onReport(0, 25_250))
        assertTrue("só 8,75 s desde o recomeço", sw.onReport(0, 34_000))
        assertFalse(sw.onReport(0, 35_250))
    }
}
