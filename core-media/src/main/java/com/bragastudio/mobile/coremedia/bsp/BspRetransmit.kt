package com.bragastudio.mobile.coremedia.bsp

/**
 * Soma de bytes numa janela deslizante (padrão 1 s) em baldes de tempo fixos (padrão 20 de 50 ms):
 * a janela efetiva cobre entre 950 e 1000 ms. Sem alocação depois da construção; uma thread só.
 */
class BspByteWindow(private val buckets: Int = 20, private val bucketNs: Long = 50_000_000L) {
    private val epochs = LongArray(buckets) { Long.MIN_VALUE }
    private val bytes = LongArray(buckets)

    fun add(nowNs: Long, count: Int) {
        val epoch = Math.floorDiv(nowNs, bucketNs)
        val i = Math.floorMod(epoch, buckets.toLong()).toInt()
        if (epochs[i] != epoch) {
            epochs[i] = epoch
            bytes[i] = 0L
        }
        bytes[i] += count.toLong()
    }

    fun sum(nowNs: Long): Long {
        val epoch = Math.floorDiv(nowNs, bucketNs)
        val oldest = epoch - buckets
        var total = 0L
        for (i in 0 until buckets) {
            val e = epochs[i]
            if (e in (oldest + 1)..epoch) total += bytes[i]
        }
        return total
    }
}

/**
 * Anel de datagramas JÁ ENVIADOS de UM fluxo (vídeo ou áudio) de UMA sessão (0.2 item 4): guarda os
 * bytes exatos que saíram (cabeçalho RTP em claro + payload cifrado + tag), indexados por `seq`
 * (`slot = seq % capacity`, com [capacity] potência de 2, então a volta em 65536 não desalinha). Um slot
 * só vale para o par (SSRC, `seq`) gravado nele e enquanto for mais novo que o prazo pedido em [find].
 *
 * Memória fixa, alocada uma vez (um só array de `capacity * slotSize`). Uma thread só (a de envio).
 */
class BspRetransmitRing(val capacity: Int, private val slotSize: Int) {
    init {
        require(capacity in 1..0x10000 && capacity and (capacity - 1) == 0) { "capacidade deve ser potência de 2 até 65536" }
    }

    private val mask = capacity - 1

    /** Datagramas guardados, um por slot (ver [offset]). */
    val buffer = ByteArray(capacity * slotSize)
    private val lengths = IntArray(capacity)
    private val seqs = IntArray(capacity) { -1 }
    private val ssrcs = IntArray(capacity)
    private val sentAtNs = LongArray(capacity)

    fun offset(slot: Int): Int = slot * slotSize

    fun length(slot: Int): Int = lengths[slot]

    /** Guarda `datagram[0 until length]` (lê SSRC e `seq` do cabeçalho RTP). false = não coube. */
    fun store(datagram: ByteArray, length: Int, nowNs: Long): Boolean {
        if (length < RTP_HEADER_SIZE || length > slotSize) return false
        val seq = ((datagram[2].toInt() and 0xFF) shl 8) or (datagram[3].toInt() and 0xFF)
        val slot = seq and mask
        System.arraycopy(datagram, 0, buffer, slot * slotSize, length)
        lengths[slot] = length
        seqs[slot] = seq
        ssrcs[slot] = ((datagram[8].toInt() and 0xFF) shl 24) or ((datagram[9].toInt() and 0xFF) shl 16) or
            ((datagram[10].toInt() and 0xFF) shl 8) or (datagram[11].toInt() and 0xFF)
        sentAtNs[slot] = nowNs
        return true
    }

    /** Slot do datagrama (ssrc, seq) enviado há no máximo [maxAgeNs], ou -1 (nunca guardado, sobrescrito ou expirado). */
    fun find(ssrc: Int, seq: Int, nowNs: Long, maxAgeNs: Long): Int {
        val slot = seq and mask
        if (seqs[slot] != (seq and 0xFFFF) || ssrcs[slot] != ssrc) return -1
        val age = nowNs - sentAtNs[slot]
        return if (age in 0..maxAgeNs) slot else -1
    }
}

/**
 * Retransmissão seletiva de UMA sessão (0.2 item 4; 6.2): anéis de vídeo e de áudio com os datagramas
 * cifrados dos últimos [retentionNs] (250 ms), janela de 1 s dos bytes enviados à sessão e o teto: as
 * retransmissões ficam em no máximo [maxSharePercent] (15%) dos bytes enviados a ela no último 1 s
 * (mídia, FEC e as próprias retransmissões). Acima disso o NACK é ignorado; se o teto barrar NACKs
 * por mais de [capStreakNs] (500 ms) seguidos, [handleNack] devolve [NACK_CAPPED_KEYFRAME] para o
 * chamador pedir um IDR (pelo mesmo limite do PLI).
 *
 * Expansão do NACK (RTCP Generic NACK, PID+BLP): `baseSeq` e, para cada bit i do `bitmask`,
 * `baseSeq + i + 1` (volta em 65536). O datagrama reenviado é o MESMO (mesmo `seq`, mesma tag AEAD).
 *
 * Confinado à thread de envio (o retorno chega por [BspNackQueue]). Sem alocação depois da construção.
 */
class BspRetransmitter(
    videoCapacity: Int = VIDEO_CAPACITY,
    audioCapacity: Int = AUDIO_CAPACITY,
    slotSize: Int = SLOT_SIZE,
    private val retentionNs: Long = RETENTION_NS,
    private val maxSharePercent: Int = MAX_SHARE_PERCENT,
    private val capStreakNs: Long = CAP_STREAK_NS,
) {
    companion object {
        /** 2048 pacotes de vídeo: ~1300 em 250 ms a 50 Mbps (o teto do seletor de qualidade, 0.4). */
        const val VIDEO_CAPACITY = 2048

        /** 64 pacotes de áudio: AAC a 48 kHz dá ~12 em 250 ms. */
        const val AUDIO_CAPACITY = 64

        /** Maior datagrama de mídia: RTP + payload de vídeo (1200) + tag AEAD. */
        const val SLOT_SIZE = BspMediaPipeline.SLOT_SIZE + BspCrypto.TAG_LEN
        const val RETENTION_NS = 250_000_000L
        const val MAX_SHARE_PERCENT = 15
        const val CAP_STREAK_NS = 500_000_000L

        /** Nada a reenviar: pacotes fora do anel ou expirados. */
        const val NACK_IGNORED = 0

        /** Pelo menos um pacote reenviado e nenhum barrado pelo teto. */
        const val NACK_SERVED = 1

        /** O teto barrou o NACK (todo ou o restante dele). */
        const val NACK_CAPPED = 2

        /** Como [NACK_CAPPED], e o teto barra NACKs há mais de 500 ms seguidos: pedir IDR. */
        const val NACK_CAPPED_KEYFRAME = 3

        private const val NONE = Long.MIN_VALUE
    }

    /** Destino dos datagramas reenviados (a thread de envio manda pelo socket do fluxo). true = saiu. */
    fun interface Sink {
        fun send(buffer: ByteArray, offset: Int, length: Int, audio: Boolean): Boolean
    }

    private val video = BspRetransmitRing(videoCapacity, slotSize)
    private val audio = BspRetransmitRing(audioCapacity, slotSize)
    private val sentWindow = BspByteWindow()
    private val retransmitWindow = BspByteWindow()

    private var cappedSinceNs = NONE
    private var lastCappedNs = NONE

    // estado de um handleNack (campos para não alocar)
    private var pendingSent = 0L
    private var pendingRetransmitted = 0L
    private var pendingServed = 0
    private var pendingCapped = false

    var nacksHandled = 0L
        private set

    var nacksCapped = 0L
        private set

    var packetsRetransmitted = 0L
        private set

    var bytesRetransmitted = 0L
        private set

    /** Guarda o datagrama de mídia que vai sair (vídeo ou áudio) no anel do fluxo. */
    fun store(datagram: ByteArray, length: Int, audio: Boolean, nowNs: Long) {
        (if (audio) this.audio else video).store(datagram, length, nowNs)
    }

    /** Conta [length] bytes enviados à sessão (mídia, FEC) na janela de 1 s do teto. */
    fun countSent(length: Int, nowNs: Long) = sentWindow.add(nowNs, length)

    /** Bytes enviados à sessão no último 1 s (inclui as retransmissões). */
    fun bytesSentLastSecond(nowNs: Long): Long = sentWindow.sum(nowNs)

    /** Bytes retransmitidos à sessão no último 1 s. */
    fun bytesRetransmittedLastSecond(nowNs: Long): Long = retransmitWindow.sum(nowNs)

    /** Atende um NACK; devolve um dos `NACK_*`. Os datagramas reenviados saem por [sink]. */
    fun handleNack(ssrc: Int, baseSeq: Int, bitmask: Int, nowNs: Long, sink: Sink): Int {
        nacksHandled++
        pendingSent = sentWindow.sum(nowNs)
        pendingRetransmitted = retransmitWindow.sum(nowNs)
        pendingServed = 0
        pendingCapped = false
        retransmitOne(ssrc, baseSeq and 0xFFFF, nowNs, sink)
        var bit = 0
        while (bit < 16 && !pendingCapped) {
            if ((bitmask ushr bit) and 1 != 0) retransmitOne(ssrc, (baseSeq + bit + 1) and 0xFFFF, nowNs, sink)
            bit++
        }
        if (pendingCapped) {
            nacksCapped++
            if (cappedSinceNs == NONE || nowNs - lastCappedNs > capStreakNs) cappedSinceNs = nowNs
            lastCappedNs = nowNs
            if (nowNs - cappedSinceNs > capStreakNs) {
                // um pedido por trecho de 500 ms barrado; o limite de 1 IDR/500 ms do PLI vale por cima
                cappedSinceNs = nowNs
                return NACK_CAPPED_KEYFRAME
            }
            return NACK_CAPPED
        }
        if (pendingServed > 0) {
            cappedSinceNs = NONE
            return NACK_SERVED
        }
        return NACK_IGNORED
    }

    private fun retransmitOne(ssrc: Int, seq: Int, nowNs: Long, sink: Sink) {
        if (pendingCapped) return
        var ring = video
        var isAudio = false
        var slot = video.find(ssrc, seq, nowNs, retentionNs)
        if (slot < 0) {
            ring = audio
            isAudio = true
            slot = audio.find(ssrc, seq, nowNs, retentionNs)
        }
        if (slot < 0) return // já saiu do anel (ou nunca foi enviado a esta sessão): ignora
        val length = ring.length(slot)
        // teto: depois deste reenvio, retransmitido <= 15% do total enviado no último 1 s
        if ((pendingRetransmitted + length) * 100 > (pendingSent + length) * maxSharePercent) {
            pendingCapped = true
            return
        }
        if (!sink.send(ring.buffer, ring.offset(slot), length, isAudio)) return
        pendingSent += length
        pendingRetransmitted += length
        sentWindow.add(nowNs, length)
        retransmitWindow.add(nowNs, length)
        pendingServed++
        packetsRetransmitted++
        bytesRetransmitted += length
    }
}

/**
 * Fila LIMITADA de NACKs de UMA sessão, da thread de retorno (produtor) para a de envio (consumidor).
 * Cada NACK vai empacotado num `Long` (`ssrc u32 | baseSeq u16 | bitmask u16`), sem alocação. Cheia:
 * o NACK é descartado (o receptor limita a 200 pacotes/s; a fila só enche se a thread de envio travar).
 */
class BspNackQueue(capacity: Int = DEFAULT_CAPACITY) {
    companion object {
        const val DEFAULT_CAPACITY = 64

        fun pack(ssrc: Int, baseSeq: Int, bitmask: Int): Long = (ssrc.toLong() shl 32) or ((baseSeq.toLong() and 0xFFFF) shl 16) or (bitmask.toLong() and 0xFFFF)

        fun ssrcOf(packed: Long): Int = (packed ushr 32).toInt()

        fun baseSeqOf(packed: Long): Int = ((packed ushr 16) and 0xFFFF).toInt()

        fun bitmaskOf(packed: Long): Int = (packed and 0xFFFF).toInt()
    }

    private val items = LongArray(capacity)
    private var head = 0
    private var size = 0

    @Synchronized
    fun offer(packed: Long): Boolean {
        if (size == items.size) return false
        items[(head + size) % items.size] = packed
        size++
        return true
    }

    /** Move até `dest.size` NACKs para [dest] (do mais antigo ao mais novo); devolve quantos. */
    @Synchronized
    fun drainTo(dest: LongArray): Int {
        val n = minOf(size, dest.size)
        for (i in 0 until n) dest[i] = items[(head + i) % items.size]
        head = (head + n) % items.size
        size -= n
        return n
    }

    @Synchronized
    fun clear() {
        head = 0
        size = 0
    }
}
