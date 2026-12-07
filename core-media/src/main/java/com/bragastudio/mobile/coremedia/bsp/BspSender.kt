package com.bragastudio.mobile.coremedia.bsp

import android.util.Log
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.random.Random

private const val TAG = "BspSender"

/**
 * Destino de mídia de uma sessão: endereço UDP do receptor e, com AEAD, um cifrador por fluxo.
 *
 * Fase 2 (0.2): com [nack] negociado, guarda os datagramas enviados num anel ([retransmitter], só da
 * thread de envio) e recebe os NACKs pela [nackQueue]; com [fec] negociado, o FEC é ligado/desligado
 * pelo REPORT ([fecSwitch], só da thread de retorno) e a decisão chega à thread de envio por [fecActive].
 */
class BspMediaTarget(
    val sessionId: Int,
    internal val address: InetSocketAddress,
    internal val videoSealer: BspStreamSealer?,
    internal val audioSealer: BspStreamSealer?,
    nack: Boolean = false,
    /** O receptor declarou `caps.fec` (WELCOME com `fecK > 0`). */
    internal val fec: Boolean = false,
    /** Cifrador do fluxo de FEC (`fecSsrc`); null sem AEAD ou sem FEC. */
    internal val fecSealer: BspStreamSealer? = null,
) {
    /** O receptor pediu STOP (ou o Monitor fechou): não envia mídia, mas mantém a sessão. */
    @Volatile var paused = false

    /** Anel e teto de retransmissão (só com NACK). Confinado à thread de envio. */
    internal val retransmitter: BspRetransmitter? = if (nack) BspRetransmitter() else null

    /** NACKs da thread de retorno para a de envio (só com NACK). */
    internal val nackQueue: BspNackQueue? = if (nack) BspNackQueue() else null

    /** Histerese do FEC sob demanda (0.2 item 5). Só a thread de retorno usa. */
    internal val fecSwitch: BspFecSwitch? = if (fec) BspFecSwitch() else null

    /** FEC ligado para esta sessão (escrito pela thread de retorno, lido pela de envio). */
    @Volatile var fecActive = false
        internal set

    /**
     * `seq` do fluxo de FEC DESTA sessão (só a thread de envio). É por sessão, e não o do gerador
     * compartilhado, para que cada receptor veja a numeração contínua mesmo com o FEC ligado e
     * desligado em momentos diferentes em cada sessão: um salto de mais de 32768 levaria o estimador
     * de rollover (5.3) a errar o índice do nonce.
     */
    internal var fecSeq = Random.nextInt(0x10000)
}

/**
 * Thread única de saída de mídia do BSP (11): tira da fila os pacotes de vídeo e áudio quando o
 * horário de pacing vence, cifra por sessão (AEAD, se houver) e envia por UDP. Dois sockets, um por
 * tipo, para o DSCP diferir: vídeo AF41 e áudio EF (5.4); o efeito depende do roteador/WMM (não
 * garantido). Sem alocação por pacote: buffers e [DatagramPacket] reaproveitados.
 *
 * Fase 2 (0.2 itens 2 a 5), tudo nesta mesma thread:
 * - **NACK:** o retorno só enfileira o pedido ([onNack]) e acorda a thread; aqui os NACKs são
 *   atendidos ANTES de qualquer pacote novo, reenviando o datagrama idêntico guardado no anel da sessão.
 *   Se o teto de 15% barrar NACKs por mais de 500 ms, chama [keyframeRequester].
 * - **FEC:** com [fecSsrc] != 0, um gerador XOR compartilhado protege os pacotes de vídeo originais (em
 *   claro) na ordem de envio; o pacote FEC sai logo depois do último do grupo, cifrado por sessão, só
 *   para as sessões com o FEC ligado. Sem nenhuma, o gerador fica parado.
 */
class BspSender(
    private val videoQueue: PacedPacketQueue,
    private val audioQueue: PacedPacketQueue,
    private val slotSize: Int,
    private val nanoClock: () -> Long = System::nanoTime,
    /** SSRC do fluxo de FEC; 0 = sem FEC. */
    private val fecSsrc: Int = 0,
    fecGroupSize: Int = BspFec.DEFAULT_K,
    /** Pede um IDR (o chamador aplica o limite de 1 por 500 ms do PLI). Chamado na thread de envio. */
    private val keyframeRequester: () -> Unit = {},
) {
    companion object {
        const val DSCP_AF41_TOS = 0x88 // DSCP 34 << 2
        const val DSCP_EF_TOS = 0xB8 // DSCP 46 << 2
        private const val MIN_WAIT_NS = 50_000L
    }

    private val targetsLock = Any()

    @Volatile private var targets: Array<BspMediaTarget> = emptyArray()
    private val bytes = AtomicLong(0)
    private val packets = AtomicLong(0)
    private val errors = AtomicLong(0)
    private val nacksIn = AtomicLong(0)
    private val nacksDropped = AtomicLong(0)
    private val retransmitted = AtomicLong(0)
    private val nacksCappedCount = AtomicLong(0)
    private val fecSent = AtomicLong(0)

    @Volatile private var running = false

    @Volatile private var thread: Thread? = null

    @Volatile private var nackPending = false
    private var videoSocket: DatagramSocket? = null
    private var audioSocket: DatagramSocket? = null

    private val maxPayload = slotSize - RTP_HEADER_SIZE
    private val fec: BspFecEncoder? = if (fecSsrc != 0) BspFecEncoder(fecSsrc, fecGroupSize, maxPayload) else null
    private var fecRunning = false

    /** Bytes de datagramas efetivamente enviados (todas as sessões; inclui retransmissões e FEC). */
    val bytesSent: Long get() = bytes.get()
    val packetsSent: Long get() = packets.get()
    val sendErrors: Long get() = errors.get()

    /** NACKs recebidos do retorno (todas as sessões). */
    val nacksReceived: Long get() = nacksIn.get()

    /** Pacotes reenviados por NACK. */
    val packetsRetransmitted: Long get() = retransmitted.get()

    /** NACKs barrados pelo teto de 15%. */
    val nacksCapped: Long get() = nacksCappedCount.get()

    /** NACKs descartados com a fila da sessão cheia (a thread de envio não acompanhou). */
    val nacksQueueDropped: Long get() = nacksDropped.get()

    /** Datagramas de FEC enviados (somando as sessões). */
    val fecPacketsSent: Long get() = fecSent.get()

    val hasTargets: Boolean get() = targets.any { !it.paused }

    @Synchronized
    fun start() {
        if (running) return
        videoSocket = DatagramSocket().also { setTos(it, DSCP_AF41_TOS) }
        audioSocket = DatagramSocket().also { setTos(it, DSCP_EF_TOS) }
        running = true
        thread = Thread({ loop() }, "bsp-sender").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        val t = thread
        LockSupport.unpark(t)
        t?.join(1000)
        thread = null
        videoSocket?.close()
        audioSocket?.close()
        videoSocket = null
        audioSocket = null
        synchronized(targetsLock) { targets = emptyArray() }
        videoQueue.clear()
        audioQueue.clear()
    }

    fun addTarget(target: BspMediaTarget) {
        synchronized(targetsLock) {
            targets = (targets.filter { it.sessionId != target.sessionId } + target).toTypedArray()
        }
    }

    fun removeTarget(sessionId: Int) {
        synchronized(targetsLock) {
            targets = targets.filter { it.sessionId != sessionId }.toTypedArray()
        }
    }

    fun target(sessionId: Int): BspMediaTarget? = targets.firstOrNull { it.sessionId == sessionId }

    /** Acorda a thread de envio (chamado pelo produtor depois de `endFrame`). */
    fun wake() = LockSupport.unpark(thread)

    /**
     * NACK do retorno (thread de retorno): enfileira para as sessões com NACK do IP [from] e acorda a
     * thread de envio. NACK para o SSRC de FEC é ignorado (0.2 item 4).
     */
    fun onNack(from: InetAddress, ssrc: Long, baseSeq: Int, bitmask: Int) {
        nacksIn.incrementAndGet()
        val ssrcInt = ssrc.toInt()
        if (fecSsrc != 0 && ssrcInt == fecSsrc) return
        val packed = BspNackQueue.pack(ssrcInt, baseSeq, bitmask)
        var queued = false
        val ts = targets
        for (i in ts.indices) {
            val t = ts[i]
            val q = t.nackQueue ?: continue
            if (t.address.address != from) continue
            if (q.offer(packed)) queued = true else nacksDropped.incrementAndGet()
        }
        if (queued) {
            nackPending = true
            wake()
        }
    }

    /**
     * Perda de vídeo do REPORT (thread de retorno): liga/desliga o FEC das sessões do IP [from] que o
     * negociaram (0.2 item 5).
     */
    fun onLossReport(from: InetAddress, lossFracVideo: Int, nowMs: Long) {
        val ts = targets
        for (i in ts.indices) {
            val t = ts[i]
            val sw = t.fecSwitch ?: continue
            if (t.address.address != from) continue
            t.fecActive = sw.onReport(lossFracVideo, nowMs)
        }
    }

    /** Sessões com o FEC ligado agora (para as estatísticas). */
    val fecActiveSessions: Int get() = targets.count { it.fecActive }

    private fun setTos(socket: DatagramSocket, tos: Int) {
        try {
            socket.trafficClass = tos
        } catch (e: Exception) {
            Log.w(TAG, "DSCP não aplicado: ${e.javaClass.simpleName}")
        }
    }

    private fun loop() {
        val plain = ByteArray(slotSize)
        val fecMax = BspFec.maxPacketSize(maxPayload)
        val fecPlain = ByteArray(fecMax)
        val out = ByteArray(maxOf(slotSize, fecMax) + BspCrypto.TAG_LEN)
        val datagram = DatagramPacket(out, 0, 0)
        val nacks = LongArray(BspNackQueue.DEFAULT_CAPACITY)
        val sink = RetransmitSink()
        while (running) {
            val now = nanoClock()
            // retransmissões primeiro (0.2 item 4): prioridade sobre pacotes novos
            if (nackPending) {
                nackPending = false
                serviceNacks(now, nacks, sink)
                continue
            }
            // áudio primeiro: pacotes pequenos e sensíveis a atraso
            var length = audioQueue.pollDue(now, plain)
            if (length > 0) {
                transmit(plain, length, true, out, datagram, now)
                continue
            }
            length = videoQueue.pollDue(now, plain)
            if (length > 0) {
                transmitVideo(plain, length, fecPlain, out, datagram, now)
                continue
            }
            val next = minOf(videoQueue.nextDueNs(), audioQueue.nextDueNs())
            if (next == Long.MAX_VALUE) {
                LockSupport.park(this)
            } else {
                LockSupport.parkNanos(this, maxOf(next - now, MIN_WAIT_NS))
            }
        }
    }

    /** Atende os NACKs enfileirados de todas as sessões (thread de envio). */
    private fun serviceNacks(now: Long, nacks: LongArray, sink: RetransmitSink) {
        val ts = targets
        for (i in ts.indices) {
            val t = ts[i]
            val q = t.nackQueue ?: continue
            val rtx = t.retransmitter ?: continue
            var n = q.drainTo(nacks)
            while (n > 0) {
                if (!t.paused) {
                    sink.target = t
                    for (k in 0 until n) {
                        val p = nacks[k]
                        val before = rtx.packetsRetransmitted
                        val outcome = rtx.handleNack(BspNackQueue.ssrcOf(p), BspNackQueue.baseSeqOf(p), BspNackQueue.bitmaskOf(p), now, sink)
                        retransmitted.addAndGet(rtx.packetsRetransmitted - before)
                        if (outcome == BspRetransmitter.NACK_CAPPED || outcome == BspRetransmitter.NACK_CAPPED_KEYFRAME) nacksCappedCount.incrementAndGet()
                        if (outcome == BspRetransmitter.NACK_CAPPED_KEYFRAME) keyframeRequester()
                    }
                    sink.target = null
                }
                n = q.drainTo(nacks)
            }
        }
    }

    /** Pacote de vídeo original: FEC (se alguma sessão o tem ligado) em volta do envio normal. */
    private fun transmitVideo(plain: ByteArray, length: Int, fecPlain: ByteArray, out: ByteArray, datagram: DatagramPacket, now: Long) {
        val generator = fec
        if (generator == null || !updateFecRunning(generator)) {
            transmit(plain, length, false, out, datagram, now)
            return
        }
        // pacote que não continua o grupo (descarte na fila): o FEC do grupo anterior sai antes dele
        var n = generator.closeIfGap(plain, fecPlain)
        if (n > 0) transmitFec(fecPlain, n, out, datagram, now)
        transmit(plain, length, false, out, datagram, now)
        n = generator.add(plain, length, fecPlain)
        if (n > 0) transmitFec(fecPlain, n, out, datagram, now)
    }

    /** O gerador só trabalha enquanto alguma sessão ativa tem o FEC ligado; ao ligar ou desligar, recomeça o grupo. */
    private fun updateFecRunning(generator: BspFecEncoder): Boolean {
        var any = false
        val ts = targets
        for (i in ts.indices) {
            val t = ts[i]
            if (t.fec && t.fecActive && !t.paused) {
                any = true
                break
            }
        }
        if (any != fecRunning) {
            generator.reset()
            fecRunning = any
        }
        return any
    }

    private fun transmit(plain: ByteArray, length: Int, audio: Boolean, out: ByteArray, datagram: DatagramPacket, now: Long) {
        val socket = (if (audio) audioSocket else videoSocket) ?: return
        val ts = targets
        for (i in ts.indices) {
            val target = ts[i]
            if (target.paused) {
                // o índice do nonce acompanha o fluxo mesmo sem envio: a pausa não pode fazer o rollover voltar
                (if (audio) target.audioSealer else target.videoSealer)?.skip(plain, length)
                continue
            }
            try {
                val sealer = if (audio) target.audioSealer else target.videoSealer
                val n = if (sealer != null) {
                    sealer.seal(plain, length, out)
                } else {
                    System.arraycopy(plain, 0, out, 0, length)
                    length
                }
                // guarda o datagrama exato (já cifrado) antes de enviar: um envio que falhe ainda pode ser pedido por NACK
                target.retransmitter?.store(out, n, audio, now)
                datagram.setData(out, 0, n)
                datagram.socketAddress = target.address
                socket.send(datagram)
                target.retransmitter?.countSent(n, now)
                bytes.addAndGet(n.toLong())
                packets.incrementAndGet()
            } catch (e: IOException) {
                // rede indisponível/destino inalcançável: perda esperada em UDP; só conta
                errors.incrementAndGet()
            } catch (e: RuntimeException) {
                // falha de cifra/tamanho: não derruba a thread de envio
                errors.incrementAndGet()
            } catch (e: java.security.GeneralSecurityException) {
                errors.incrementAndGet()
            }
        }
    }

    /** Pacote FEC em claro `fecPlain[0 until length]`: vai só às sessões com o FEC ligado, com o `seq` de cada uma. */
    private fun transmitFec(fecPlain: ByteArray, length: Int, out: ByteArray, datagram: DatagramPacket, now: Long) {
        val socket = videoSocket ?: return
        val ts = targets
        for (i in ts.indices) {
            val target = ts[i]
            if (target.paused || !target.fec || !target.fecActive) continue
            try {
                val seq = target.fecSeq
                target.fecSeq = (seq + 1) and 0xFFFF
                fecPlain[2] = (seq ushr 8).toByte()
                fecPlain[3] = seq.toByte()
                val sealer = target.fecSealer
                val n = if (sealer != null) {
                    sealer.seal(fecPlain, length, out)
                } else {
                    System.arraycopy(fecPlain, 0, out, 0, length)
                    length
                }
                datagram.setData(out, 0, n)
                datagram.socketAddress = target.address
                socket.send(datagram)
                target.retransmitter?.countSent(n, now)
                bytes.addAndGet(n.toLong())
                packets.incrementAndGet()
                fecSent.incrementAndGet()
            } catch (e: IOException) {
                errors.incrementAndGet()
            } catch (e: RuntimeException) {
                errors.incrementAndGet()
            } catch (e: java.security.GeneralSecurityException) {
                errors.incrementAndGet()
            }
        }
    }

    /** Envia os datagramas do anel de [target] pelo socket do fluxo (thread de envio). */
    private inner class RetransmitSink : BspRetransmitter.Sink {
        var target: BspMediaTarget? = null
        private val packet = DatagramPacket(ByteArray(0), 0)

        override fun send(buffer: ByteArray, offset: Int, length: Int, audio: Boolean): Boolean {
            val t = target ?: return false
            val socket = (if (audio) audioSocket else videoSocket) ?: return false
            return try {
                packet.setData(buffer, offset, length)
                packet.socketAddress = t.address
                socket.send(packet)
                bytes.addAndGet(length.toLong())
                packets.incrementAndGet()
                true
            } catch (e: IOException) {
                errors.incrementAndGet()
                false
            }
        }
    }
}
