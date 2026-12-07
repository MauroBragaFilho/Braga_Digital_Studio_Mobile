package com.bragastudio.mobile.coremedia.bsp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Anel de retransmissão, teto de 15%, IDR com o teto barrando e fila de NACKs (0.2 item 4). */
class BspRetransmitTest {

    private val ms = 1_000_000L
    private val videoSsrc = 0x5EED0001
    private val audioSsrc = 0x5EED0002

    private class RecordingSink : BspRetransmitter.Sink {
        val sent = ArrayList<ByteArray>()
        val audio = ArrayList<Boolean>()
        override fun send(buffer: ByteArray, offset: Int, length: Int, audio: Boolean): Boolean {
            sent += buffer.copyOfRange(offset, offset + length)
            this.audio += audio
            return true
        }

        fun seqs(): List<Int> = sent.map { ((it[2].toInt() and 0xFF) shl 8) or (it[3].toInt() and 0xFF) }
    }

    /** Datagrama "enviado" (RTP de [size] bytes no total). */
    private fun datagram(seq: Int, ssrc: Int = videoSsrc, size: Int = 200): ByteArray {
        val p = ByteArray(size)
        writeRtpHeader(p, false, 96, seq and 0xFFFF, 90_000L + seq, ssrc)
        for (i in RTP_HEADER_SIZE until size) p[i] = (seq * 31 + i).toByte()
        return p
    }

    /** Sem teto (100%) para os testes que não são do teto. */
    private fun unlimited() = BspRetransmitter(maxSharePercent = 100)

    private fun BspRetransmitter.sent(d: ByteArray, nowNs: Long, audio: Boolean = false) {
        store(d, d.size, audio, nowNs)
        countSent(d.size, nowNs)
    }

    // ---- Anel ---------------------------------------------------------------------------

    @Test
    fun retransmittedBytesAreExactlyTheSealedDatagramThatWasSent() {
        val keys = BspCrypto.deriveSessionKeys(ByteArray(32) { 9 }, ByteArray(16) { 1 }, ByteArray(16) { 2 }, 42)
        val sealer = BspStreamSealer(keys.key, keys.nonceSalt, videoSsrc)
        val rtx = unlimited()
        val sealed = (0 until 5).map { i ->
            val plain = datagram(100 + i)
            val out = ByteArray(plain.size + BspCrypto.TAG_LEN)
            val n = sealer.seal(plain, plain.size, out)
            out.copyOf(n).also { rtx.sent(it, 0) }
        }
        val sink = RecordingSink()
        assertEquals(BspRetransmitter.NACK_SERVED, rtx.handleNack(videoSsrc, 101, 0b10, 10 * ms, sink))
        assertEquals(listOf(101, 103), sink.seqs())
        assertArrayEquals("mesmo seq, mesmo texto cifrado, mesma tag", sealed[1], sink.sent[0])
        assertArrayEquals(sealed[3], sink.sent[1])
        assertFalse(sink.audio.any { it })
        // o receptor abre o reenvio com a chave da sessão: é o mesmo datagrama AEAD
        val out = ByteArray(300)
        val n = BspStreamOpener(keys.key, keys.nonceSalt, videoSsrc).open(sink.sent[1], sink.sent[1].size, out)
        assertArrayEquals(datagram(103), out.copyOf(n))
        assertEquals(2L, rtx.packetsRetransmitted)
    }

    @Test
    fun packetsOlderThan250msAreIgnored() {
        val rtx = unlimited()
        rtx.sent(datagram(7), 1_000 * ms)
        val sink = RecordingSink()
        assertEquals("com exatamente 250 ms ainda serve", BspRetransmitter.NACK_SERVED, rtx.handleNack(videoSsrc, 7, 0, 1_250 * ms, sink))
        assertEquals(BspRetransmitter.NACK_IGNORED, rtx.handleNack(videoSsrc, 7, 0, 1_250 * ms + 1, sink))
        assertEquals(1, sink.sent.size)
        assertEquals("nunca enviado", BspRetransmitter.NACK_IGNORED, rtx.handleNack(videoSsrc, 8, 0, 1_000 * ms, sink))
    }

    @Test
    fun seqWrapsAround65536() {
        val rtx = unlimited()
        for (seq in intArrayOf(65533, 65534, 65535, 0, 1, 2)) rtx.sent(datagram(seq), 0)
        val sink = RecordingSink()
        assertEquals(BspRetransmitter.NACK_SERVED, rtx.handleNack(videoSsrc, 65534, 0b111, ms, sink))
        assertEquals(listOf(65534, 65535, 0, 1), sink.seqs())
        sink.sent.clear()
        rtx.handleNack(videoSsrc, 65535, 0b10, ms, sink)
        assertEquals("bit 1 de 65535 = 1", listOf(65535, 1), sink.seqs())
        // o mesmo seq numa volta seguinte (65536 pacotes depois) acha o registro antigo, que já expirou
        assertEquals(BspRetransmitter.NACK_IGNORED, rtx.handleNack(videoSsrc, 0, 0, 30_000 * ms, sink))
    }

    @Test
    fun bitmaskExpandsToBaseSeqPlusBitPlusOne() {
        val rtx = unlimited()
        for (seq in 1000..1020) rtx.sent(datagram(seq), 0)
        val sink = RecordingSink()
        rtx.handleNack(videoSsrc, 1000, 0b1000_0000_0000_0101, ms, sink)
        assertEquals("bits 0, 2 e 15", listOf(1000, 1001, 1003, 1016), sink.seqs())
        sink.sent.clear()
        rtx.handleNack(videoSsrc, 1004, 0xFFFF, ms, sink)
        assertEquals((1004..1020).toList(), sink.seqs())
    }

    @Test
    fun overwrittenSlotsUnknownSsrcsAndTheAudioRingAreHandled() {
        val rtx = unlimited()
        rtx.sent(datagram(5), 0)
        rtx.sent(datagram(5 + BspRetransmitter.VIDEO_CAPACITY), 0) // mesmo slot: sobrescreve
        rtx.sent(datagram(5, ssrc = audioSsrc, size = 80), 0, audio = true)
        val sink = RecordingSink()
        assertEquals("saiu do anel", BspRetransmitter.NACK_IGNORED, rtx.handleNack(videoSsrc, 5, 0, ms, sink))
        assertEquals(BspRetransmitter.NACK_SERVED, rtx.handleNack(videoSsrc, 5 + BspRetransmitter.VIDEO_CAPACITY, 0, ms, sink))
        assertEquals(BspRetransmitter.NACK_SERVED, rtx.handleNack(audioSsrc, 5, 0, ms, sink))
        assertEquals(listOf(false, true), sink.audio)
        assertEquals(80, sink.sent[1].size)
        assertEquals("SSRC desconhecido (p.ex. o de FEC)", BspRetransmitter.NACK_IGNORED, rtx.handleNack(0x0FEC0FEC, 5, 0, ms, sink))
    }

    @Test
    fun aFailedSendIsNotCountedAsRetransmitted() {
        val rtx = unlimited()
        rtx.sent(datagram(1), 0)
        assertEquals(BspRetransmitter.NACK_IGNORED, rtx.handleNack(videoSsrc, 1, 0, ms) { _, _, _, _ -> false })
        assertEquals(0L, rtx.packetsRetransmitted)
    }

    // ---- Teto de 15% e IDR --------------------------------------------------------------

    @Test
    fun retransmissionsStayWithin15PercentOfTheBytesSentInTheLastSecond() {
        val rtx = BspRetransmitter()
        for (seq in 0 until 20) rtx.sent(datagram(seq, size = 1000), 100 * ms)
        val sink = RecordingSink()
        // 20 000 B enviados: cabem 3 reenvios de 1000 B (3000 <= 15% de 23 000); o 4º passaria
        assertEquals(BspRetransmitter.NACK_CAPPED, rtx.handleNack(videoSsrc, 0, 0b111, 150 * ms, sink))
        assertEquals(listOf(0, 1, 2), sink.seqs())
        assertEquals(3L, rtx.packetsRetransmitted)
        assertEquals(1L, rtx.nacksCapped)
        val now = 150 * ms
        assertTrue(rtx.bytesRetransmittedLastSecond(now) * 100 <= rtx.bytesSentLastSecond(now) * 15)
        assertEquals(23_000L, rtx.bytesSentLastSecond(now))

        // passado 1 s a janela esvazia; com mídia nova, o teto volta a ter folga
        sink.sent.clear()
        for (seq in 20 until 40) rtx.sent(datagram(seq, size = 1000), 1_200 * ms)
        assertEquals(20_000L, rtx.bytesSentLastSecond(1_200 * ms))
        assertEquals(0L, rtx.bytesRetransmittedLastSecond(1_200 * ms))
        assertEquals(BspRetransmitter.NACK_SERVED, rtx.handleNack(videoSsrc, 39, 0, 1_210 * ms, sink))
    }

    @Test
    fun capBarringNacksForMoreThan500msInARowAsksForAKeyframe() {
        val rtx = BspRetransmitter()
        val sink = RecordingSink()
        var seq = 0

        // sem bytes enviados contados, todo reenvio passa do teto: cada NACK é barrado
        fun nackAt(tMs: Long): Int {
            val d = datagram(seq++)
            rtx.store(d, d.size, false, tMs * ms) // pacote recente, ainda no anel
            return rtx.handleNack(videoSsrc, seq - 1, 0, tMs * ms, sink)
        }
        for (t in 0L..500L step 100) assertEquals("t=$t: barrado há <= 500 ms", BspRetransmitter.NACK_CAPPED, nackAt(t))
        assertEquals(BspRetransmitter.NACK_CAPPED_KEYFRAME, nackAt(600))
        for (t in 700L..1100L step 100) assertEquals("o trecho recomeça depois do pedido (t=$t)", BspRetransmitter.NACK_CAPPED, nackAt(t))
        assertEquals(BspRetransmitter.NACK_CAPPED_KEYFRAME, nackAt(1200))
        assertTrue(sink.sent.isEmpty())

        // um NACK atendido zera a contagem
        rtx.countSent(1_000_000, 1_300 * ms)
        assertEquals(BspRetransmitter.NACK_SERVED, nackAt(1300))
        // a folga dura 1 s; depois volta a barrar e são precisos mais 500 ms seguidos para o IDR
        for (t in 2400L..2900L step 100) assertEquals("t=$t", BspRetransmitter.NACK_CAPPED, nackAt(t))
        assertEquals(BspRetransmitter.NACK_CAPPED_KEYFRAME, nackAt(3000))

        // um intervalo de mais de 500 ms sem NACK barrado também recomeça o trecho
        assertEquals(BspRetransmitter.NACK_CAPPED, nackAt(3100))
        assertEquals(BspRetransmitter.NACK_CAPPED, nackAt(3700))
        assertEquals(BspRetransmitter.NACK_CAPPED, nackAt(3800))
    }

    // ---- Janela de bytes e fila ---------------------------------------------------------

    @Test
    fun byteWindowSlidesOverOneSecond() {
        val w = BspByteWindow()
        w.add(0, 100)
        w.add(500 * ms, 50)
        assertEquals(150L, w.sum(900 * ms))
        assertEquals(150L, w.sum(949 * ms))
        assertEquals("o balde do instante 0 saiu", 50L, w.sum(1_000 * ms))
        assertEquals(0L, w.sum(1_500 * ms))
        w.add(10_000 * ms, 7)
        assertEquals("balde reaproveitado não soma o valor antigo", 7L, w.sum(10_000 * ms))
    }

    @Test
    fun nackQueuePacksWithoutLossAndIsBounded() {
        val p = BspNackQueue.pack(0xFEDCBA98.toInt(), 65535, 0x8001)
        assertEquals(0xFEDCBA98.toInt(), BspNackQueue.ssrcOf(p))
        assertEquals(65535, BspNackQueue.baseSeqOf(p))
        assertEquals(0x8001, BspNackQueue.bitmaskOf(p))
        val q = BspNackQueue(4)
        for (i in 0 until 4) assertTrue(q.offer(i.toLong()))
        assertFalse("cheia: descarta", q.offer(99))
        val dest = LongArray(3)
        assertEquals(3, q.drainTo(dest))
        assertArrayEquals(longArrayOf(0, 1, 2), dest)
        assertTrue(q.offer(4))
        assertEquals(2, q.drainTo(dest))
        assertEquals(3L, dest[0])
        assertEquals(4L, dest[1])
        assertEquals(0, q.drainTo(dest))
    }
}
