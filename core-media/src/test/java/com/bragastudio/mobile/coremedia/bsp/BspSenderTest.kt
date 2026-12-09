package com.bragastudio.mobile.coremedia.bsp

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Thread de envio com UDP real em loopback: pacing, AEAD por sessão, pausa, NACK e FEC. */
class BspSenderTest {
    private val frameNs = 33_333_333L
    private lateinit var videoQueue: PacedPacketQueue
    private lateinit var audioQueue: PacedPacketQueue
    private lateinit var sender: BspSender
    private lateinit var receiver: DatagramSocket

    @Before
    fun setUp() {
        videoQueue = PacedPacketQueue(256, BspMediaPipeline.SLOT_SIZE, frameNs * 2)
        audioQueue = PacedPacketQueue(64, BspMediaPipeline.SLOT_SIZE, Long.MAX_VALUE / 4)
        sender = BspSender(videoQueue, audioQueue, BspMediaPipeline.SLOT_SIZE)
        receiver = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).also { it.soTimeout = 2000 }
        sender.start()
    }

    @After
    fun tearDown() {
        sender.stop()
        receiver.close()
    }

    private fun target(id: Int = 1, video: BspStreamSealer? = null, audio: BspStreamSealer? = null) = BspMediaTarget(id, InetSocketAddress("127.0.0.1", receiver.localPort), video, audio)

    private fun rtp(seq: Int, ssrc: Int, size: Int = 100): ByteArray {
        val p = ByteArray(size)
        writeRtpHeader(p, true, 96, seq, 1000L + seq, ssrc)
        for (i in 12 until size) p[i] = (seq + i).toByte()
        return p
    }

    private fun enqueueFrame(vararg packets: ByteArray, key: Boolean = false, wake: Boolean = true) {
        videoQueue.beginFrame(key)
        packets.forEach { videoQueue.send(it, it.size) }
        videoQueue.endFrame(System.nanoTime(), frameNs)
        if (wake) sender.wake()
    }

    private fun receiveOne(): ByteArray {
        val buf = ByteArray(2000)
        val dp = DatagramPacket(buf, buf.size)
        receiver.receive(dp)
        return buf.copyOf(dp.length)
    }

    @Test
    fun plainPacketsReachTheReceiverInOrderAndSpreadOverTime() {
        sender.addTarget(target())
        val packets = (1..10).map { rtp(it, 0x11) }
        val started = System.nanoTime()
        enqueueFrame(*packets.toTypedArray())
        val received = (1..10).map { receiveOne() }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
        packets.forEachIndexed { i, p -> assertArrayEquals(p, received[i]) }
        // o espaçamento exato (1/3 do intervalo) é verificado em PacedPacketQueueTest; aqui só a entrega, com folga p/ máquina carregada
        assertTrue("entrega de um quadro de 10 pacotes: ${elapsedMs}ms", elapsedMs < 2000)
        // a thread de envio soma os contadores depois do socket.send: o pacote pode chegar antes
        waitUntil { sender.packetsSent >= 10L }
        assertEquals(10L, sender.packetsSent)
        assertEquals(1000L, sender.bytesSent)
    }

    @Test
    fun sealedPacketsAreDecryptableOnlyWithTheSessionKey() {
        val kt = BspCrypto.sha256("t".toByteArray())
        val keys = BspCrypto.deriveSessionKeys(kt, ByteArray(16) { 1 }, ByteArray(16) { 2 }, 99)
        val ssrc = 0x2222
        sender.addTarget(target(video = BspStreamSealer(keys.key, keys.nonceSalt, ssrc)))
        val packet = rtp(5, ssrc, 200)
        enqueueFrame(packet)
        val datagram = receiveOne()
        assertEquals(packet.size + 16, datagram.size)
        assertFalse("payload não vai em claro", packet.copyOfRange(12, 200).contentEquals(datagram.copyOfRange(12, 200)))
        val out = ByteArray(datagram.size)
        val n = BspStreamOpener(keys.key, keys.nonceSalt, ssrc).open(datagram, datagram.size, out)
        assertEquals(packet.size, n)
        assertArrayEquals(packet, out.copyOf(n))
        waitUntil { sender.bytesSent >= packet.size + 16L }
        assertEquals((packet.size + 16).toLong(), sender.bytesSent)
    }

    @Test
    fun eachTargetGetsItsOwnCiphertextWithItsOwnKey() {
        val receiver2 = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).also { it.soTimeout = 2000 }
        try {
            val ssrc = 0x33
            val kA = BspCrypto.deriveSessionKeys(ByteArray(32) { 1 }, ByteArray(16), ByteArray(16), 1)
            val kB = BspCrypto.deriveSessionKeys(ByteArray(32) { 2 }, ByteArray(16), ByteArray(16), 2)
            sender.addTarget(target(1, BspStreamSealer(kA.key, kA.nonceSalt, ssrc)))
            sender.addTarget(BspMediaTarget(2, InetSocketAddress("127.0.0.1", receiver2.localPort), BspStreamSealer(kB.key, kB.nonceSalt, ssrc), null))
            val packet = rtp(1, ssrc, 120)
            enqueueFrame(packet)
            val a = receiveOne()
            val buf = ByteArray(2000)
            val dp = DatagramPacket(buf, buf.size)
            receiver2.receive(dp)
            val b = buf.copyOf(dp.length)
            assertFalse(a.contentEquals(b))
            val out = ByteArray(200)
            assertEquals(packet.size, BspStreamOpener(kA.key, kA.nonceSalt, ssrc).open(a, a.size, out))
            assertEquals(packet.size, BspStreamOpener(kB.key, kB.nonceSalt, ssrc).open(b, b.size, out))
            assertEquals(-1, BspStreamOpener(kA.key, kA.nonceSalt, ssrc).open(b, b.size, out))
        } finally {
            receiver2.close()
        }
    }

    @Test
    fun pausedTargetKeepsTheNonceIndexInStepWithTheStream() {
        // a sessão pausada não recebe, mas o índice do nonce acompanha o seq comum: ao voltar, o datagrama
        // é o mesmo de um cifrador que viu todos os pacotes (sem a correção, o rollover voltaria)
        val keys = BspCrypto.deriveSessionKeys(ByteArray(32) { 4 }, ByteArray(16) { 5 }, ByteArray(16) { 6 }, 7)
        val ssrc = 0x4444
        val t = target(video = BspStreamSealer(keys.key, keys.nonceSalt, ssrc))
        sender.addTarget(t)
        val reference = BspStreamSealer(keys.key, keys.nonceSalt, ssrc)
        val scratch = ByteArray(300)
        enqueueFrame(rtp(50_000, ssrc)) // índice 50000: primeiro pacote enviado
        receiveOne()
        reference.seal(rtp(50_000, ssrc), 100, scratch)
        t.paused = true
        enqueueFrame(rtp(10_000, ssrc)) // índice 75536 (volta 1)
        enqueueFrame(rtp(40_000, ssrc)) // índice 105536
        reference.seal(rtp(10_000, ssrc), 100, scratch)
        reference.seal(rtp(40_000, ssrc), 100, scratch)
        receiver.soTimeout = 400
        try {
            receiveOne()
            throw AssertionError("alvo pausado não deve receber")
        } catch (_: SocketTimeoutException) {
            // esperado: a thread de envio já passou pelos dois quadros
        }
        t.paused = false
        receiver.soTimeout = 2000
        enqueueFrame(rtp(60_000, ssrc)) // índice 125536
        val resumed = receiveOne()
        val expected = ByteArray(300)
        val n = reference.seal(rtp(60_000, ssrc), 100, expected)
        assertArrayEquals(expected.copyOf(n), resumed)
    }

    @Test
    fun pausedTargetsReceiveNothingAndResumeWorks() {
        val t = target()
        t.paused = true
        sender.addTarget(t)
        assertFalse(sender.hasTargets)
        enqueueFrame(rtp(1, 1))
        receiver.soTimeout = 400
        try {
            receiveOne()
            throw AssertionError("alvo pausado não deve receber")
        } catch (_: SocketTimeoutException) {
            // esperado
        }
        t.paused = false
        assertTrue(sender.hasTargets)
        receiver.soTimeout = 2000
        enqueueFrame(rtp(2, 1))
        val d = receiveOne()
        assertEquals(2, ((d[2].toInt() and 0xFF) shl 8) or (d[3].toInt() and 0xFF))
    }

    @Test
    fun removedTargetStopsReceiving() {
        sender.addTarget(target(7))
        enqueueFrame(rtp(1, 1))
        receiveOne()
        sender.removeTarget(7)
        assertFalse(sender.hasTargets)
        enqueueFrame(rtp(2, 1))
        receiver.soTimeout = 400
        try {
            receiveOne()
            throw AssertionError("alvo removido não deve receber")
        } catch (_: SocketTimeoutException) {
            // esperado
        }
    }

    @Test
    fun audioPacketsAreSentImmediatelyEvenWithVideoPending() {
        sender.addTarget(target())
        // vídeo grande em pacing + um pacote de áudio logo depois. A thread de envio só acorda
        // com os dois na fila: acordar antes deixava o vídeo sair na frente do áudio num runner
        // lento (CI de 09/12/2026), e o teste dependia da velocidade da máquina.
        enqueueFrame(*(1..30).map { rtp(it, 0x11) }.toTypedArray(), wake = false)
        audioQueue.beginFrame(true)
        val audio = rtp(77, 0x99, 60)
        audioQueue.send(audio, audio.size)
        audioQueue.endFrame(System.nanoTime(), 0)
        sender.wake()
        val first = (1..8).map { receiveOne() }
        assertTrue("o áudio não espera o quadro de vídeo inteiro", first.any { it.size == 60 })
    }

    // ---- Fase 2: NACK e FEC (0.2 itens 2 a 5) ------------------------------------------

    private val localhost: InetAddress = InetAddress.getByName("127.0.0.1")

    private fun keys(seed: Int) = BspCrypto.deriveSessionKeys(ByteArray(32) { seed.toByte() }, ByteArray(16) { 3 }, ByteArray(16) { 4 }, seed)

    private fun videoPacket(seq: Int, ssrc: Int, marker: Boolean, size: Int): ByteArray {
        val p = ByteArray(size)
        writeRtpHeader(p, marker, 96, seq, 9_000L + seq, ssrc)
        for (i in 12 until size) p[i] = (seq * 7 + i).toByte()
        return p
    }

    private fun seqOf(d: ByteArray) = ((d[2].toInt() and 0xFF) shl 8) or (d[3].toInt() and 0xFF)

    private fun restartSender(build: () -> BspSender) {
        sender.stop()
        sender = build()
        sender.start()
    }

    private fun expectNothing(socket: DatagramSocket = receiver, waitMs: Int = 400) {
        val old = socket.soTimeout
        socket.soTimeout = waitMs
        try {
            val buf = ByteArray(2000)
            socket.receive(DatagramPacket(buf, buf.size))
            throw AssertionError("não deveria chegar nada")
        } catch (_: SocketTimeoutException) {
            // esperado
        } finally {
            socket.soTimeout = old
        }
    }

    private fun waitUntil(timeoutMs: Long = 4000, condition: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (!condition()) {
            if (System.nanoTime() > end) error("condição não ocorreu em ${timeoutMs}ms")
            Thread.sleep(5)
        }
    }

    @Test
    fun nackResendsTheIdenticalSealedDatagram() {
        val k = keys(3)
        val ssrc = 0x4444
        sender.addTarget(BspMediaTarget(1, InetSocketAddress(localhost, receiver.localPort), BspStreamSealer(k.key, k.nonceSalt, ssrc), null, nack = true))
        val packets = (0 until 40).map { videoPacket(100 + it, ssrc, it == 39, 200) }
        enqueueFrame(*packets.toTypedArray())
        val originals = (0 until 40).map { receiveOne() }
        sender.onNack(localhost, ssrc.toLong(), 137, 0b10) // 137 e 139
        val first = receiveOne()
        val second = receiveOne()
        assertArrayEquals("mesmo datagrama: mesmo seq e mesma tag AEAD", originals[37], first)
        assertArrayEquals(originals[39], second)
        assertEquals(139, seqOf(second))
        waitUntil { sender.packetsRetransmitted == 2L }
        assertEquals(1L, sender.nacksReceived)
        assertEquals(0L, sender.nacksCapped)
        // o receptor abre o reenvio com a chave da sessão (pacote ainda não visto por ele)
        val out = ByteArray(300)
        assertEquals(200, BspStreamOpener(k.key, k.nonceSalt, ssrc).open(first, first.size, out))
        assertArrayEquals(packets[37], out.copyOf(200))
    }

    @Test
    fun nacksForTheFecStreamFromAnotherIpOrWithoutNackAreIgnored() {
        restartSender { BspSender(videoQueue, audioQueue, BspMediaPipeline.SLOT_SIZE, fecSsrc = 0x0FEC) }
        val receiver2 = DatagramSocket(0, localhost).also { it.soTimeout = 2000 }
        try {
            sender.addTarget(BspMediaTarget(1, InetSocketAddress(localhost, receiver.localPort), null, null, nack = true))
            sender.addTarget(BspMediaTarget(2, InetSocketAddress(localhost, receiver2.localPort), null, null)) // sem NACK negociado
            val big = (0 until 30).map { videoPacket(it, 0x11, it == 29, 500) }
            enqueueFrame(*big.toTypedArray())
            repeat(30) { receiveOne() }
            repeat(30) { receiver2.receive(DatagramPacket(ByteArray(2000), 2000)) }
            sender.onNack(localhost, 0x0FEC, 5, 0) // SSRC do FEC
            sender.onNack(InetAddress.getByName("127.0.0.2"), 0x11, 5, 0) // IP de nenhuma sessão
            expectNothing()
            expectNothing(receiver2, 100)
            assertEquals(2L, sender.nacksReceived)
            assertEquals(0L, sender.packetsRetransmitted)
            // com mídia nova (a anterior já passou dos 250 ms), o NACK do IP certo é atendido, só
            // para a sessão que negociou NACK
            val fresh = (30 until 60).map { videoPacket(it, 0x11, it == 59, 500) }
            enqueueFrame(*fresh.toTypedArray())
            repeat(30) { receiveOne() }
            repeat(30) { receiver2.receive(DatagramPacket(ByteArray(2000), 2000)) }
            sender.onNack(localhost, 0x11, 35, 0)
            assertArrayEquals(fresh[5], receiveOne())
            expectNothing(receiver2, 300)
        } finally {
            receiver2.close()
        }
    }

    @Test
    fun fecFollowsTheGroupOnlyToSessionsWithFecOnAndRecoversALoss() {
        val fecSsrc = 0x0FEC0FEC
        restartSender { BspSender(videoQueue, audioQueue, BspMediaPipeline.SLOT_SIZE, fecSsrc = fecSsrc) }
        val receiver2 = DatagramSocket(0, localhost).also { it.soTimeout = 2000 }
        try {
            val ssrc = 0x5555
            val k = keys(5)
            sender.addTarget(
                BspMediaTarget(
                    1,
                    InetSocketAddress(localhost, receiver.localPort),
                    BspStreamSealer(k.key, k.nonceSalt, ssrc),
                    null,
                    fec = true,
                    fecSealer = BspStreamSealer(k.key, k.nonceSalt, fecSsrc),
                ),
            )
            sender.addTarget(BspMediaTarget(2, InetSocketAddress(localhost, receiver2.localPort), null, null)) // sem FEC negociado

            // sem REPORT com perda o FEC fica desligado: só a mídia sai
            enqueueFrame(videoPacket(10, ssrc, true, 300))
            receiveOne()
            receiver2.receive(DatagramPacket(ByteArray(2000), 2000))
            expectNothing(waitMs = 200)
            assertEquals(0, sender.fecActiveSessions)

            sender.onLossReport(localhost, 3, 0L) // 3/255 > 1%: liga só onde foi negociado
            assertEquals(1, sender.fecActiveSessions)
            val packets = listOf(videoPacket(11, ssrc, false, 300), videoPacket(12, ssrc, false, 500), videoPacket(13, ssrc, true, 100))
            enqueueFrame(*packets.toTypedArray())
            val got = (0 until 4).map { receiveOne() }
            assertEquals(listOf(11, 12, 13), got.take(3).map { seqOf(it) })

            // o 4º é o FEC, cifrado com o SSRC de FEC da sessão
            val out = ByteArray(2000)
            val n = BspStreamOpener(k.key, k.nonceSalt, fecSsrc).open(got[3], got[3].size, out)
            assertTrue("o FEC abre com o fecSsrc", n > 0)
            val fec = out.copyOf(n)
            assertEquals(98, fec[1].toInt() and 0x7F)
            assertEquals("M = 0", 0, (fec[1].toInt() ushr 7) and 1)
            assertEquals(11, ((fec[12].toInt() and 0xFF) shl 8) or (fec[13].toInt() and 0xFF))
            assertEquals("fecha no M = 1 com K = 3", 3, fec[14].toInt())

            // perda do 12: recupera com o FEC e os outros dois
            val video = BspStreamOpener(k.key, k.nonceSalt, ssrc)
            val p11 = ByteArray(2000).let { it.copyOf(video.open(got[0], got[0].size, it)) }
            val p13 = ByteArray(2000).let { it.copyOf(video.open(got[2], got[2].size, it)) }
            assertArrayEquals(packets[1], recoverFecPacket(fec, listOf(p11, p13), ssrc))

            // a sessão sem FEC recebeu só os 3 de mídia
            repeat(3) { receiver2.receive(DatagramPacket(ByteArray(2000), 2000)) }
            expectNothing(receiver2, 300)
            waitUntil { sender.fecPacketsSent == 1L }
        } finally {
            receiver2.close()
        }
    }

    @Test
    fun capBarringNacksForMoreThan500msRequestsAKeyframe() {
        val skewNs = AtomicLong(0)
        val keyframes = AtomicInteger(0)
        restartSender {
            BspSender(
                videoQueue,
                audioQueue,
                BspMediaPipeline.SLOT_SIZE,
                nanoClock = { System.nanoTime() + skewNs.get() },
                keyframeRequester = { keyframes.incrementAndGet() },
            )
        }
        sender.addTarget(BspMediaTarget(1, InetSocketAddress(localhost, receiver.localPort), null, null, nack = true))
        val ssrc = 0x66
        // pouca mídia enviada: todo reenvio passaria de 15% e cada NACK é barrado
        var capped = 0L
        for ((seq, skewMs) in listOf(0L, 150L, 300L, 600L).withIndex()) {
            skewNs.set(skewMs * 1_000_000L)
            enqueueFrame(videoPacket(seq, ssrc, true, 100))
            receiveOne()
            sender.onNack(localhost, ssrc.toLong(), seq, 0)
            capped++
            waitUntil { sender.nacksCapped == capped }
            if (skewMs < 600) assertEquals("barrado há <= 500 ms: sem IDR", 0, keyframes.get())
        }
        assertEquals("barrado há mais de 500 ms seguidos: pede IDR", 1, keyframes.get())
        assertEquals(0L, sender.packetsRetransmitted)
        expectNothing(waitMs = 200)
    }
}
