package com.bragastudio.mobile.coremedia.bsp

import kotlin.random.Random

/** Constantes do fluxo de FEC XOR do BSP v2 (`.docs/BSP_ESPECIFICACAO.md`, 0.2 itens 2, 3 e 5; 6.3). */
object BspFec {
    /** Payload type do fluxo de FEC (WELCOME `net.fecPt`). */
    const val PAYLOAD_TYPE = 98

    /** Tamanho de grupo anunciado no WELCOME (`net.fecK`) quando o receptor declara `caps.fec`. */
    const val DEFAULT_K = 10

    /** Maior `K` que cabe no cabeçalho (0.2 item 3: 1..16). */
    const val MAX_K = 16

    /** Cabeçalho do payload FEC: `baseSeq u16, K u8, lengthRecovery u16, tsRecovery u32, mRecovery u8`. */
    const val HEADER_SIZE = 10

    /** Maior pacote FEC em claro para payloads de vídeo de até [maxPayload]: RTP + cabeçalho + paridade. */
    fun maxPacketSize(maxPayload: Int = H264RtpPacketizer.MAX_RTP_PAYLOAD): Int = RTP_HEADER_SIZE + HEADER_SIZE + maxPayload
}

private fun rtpU16(b: ByteArray, i: Int): Int = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)

private fun rtpU32(b: ByteArray, i: Int): Long = (rtpU16(b, i).toLong() shl 16) or rtpU16(b, i + 2).toLong()

/**
 * Acumulador da paridade XOR de UM grupo de FEC (0.2 item 3). Recebe os pacotes de vídeo ORIGINAIS em
 * claro (cabeçalho RTP de 12 bytes + payload, antes do AEAD) e, em [finish], escreve o pacote RTP de FEC:
 * V=2, PT 98, M=0, timestamp do último protegido; payload big-endian `baseSeq u16, K u8,
 * lengthRecovery u16, tsRecovery u32, mRecovery u8` seguido da paridade (XOR dos payloads, cada um
 * completado com zeros até o maior; o tamanho da paridade é o do maior payload).
 *
 * Não decide quando o grupo fecha (isso é do [BspFecEncoder]) nem confere a continuidade do `seq`.
 * Sem alocação depois da construção; uma thread só.
 */
class BspFecGroup(maxPayload: Int = H264RtpPacketizer.MAX_RTP_PAYLOAD) {
    private val parity = ByteArray(maxPayload)
    private var maxLength = 0
    private var lengthRecovery = 0
    private var tsRecovery = 0L
    private var markerRecovery = 0
    private var lastTimestamp = 0L

    /** Pacotes no grupo aberto. */
    var count = 0
        private set

    /** `seq` do primeiro pacote do grupo (vale com [count] > 0). */
    var baseSeq = 0
        private set

    /** `seq` que continuaria o grupo (com volta em 65536). */
    val nextSeq: Int get() = (baseSeq + count) and 0xFFFF

    /**
     * Acrescenta o pacote RTP em claro `packet[0 until length]`. false = não entrou (pacote curto,
     * payload maior que o máximo ou grupo já com [BspFec.MAX_K] pacotes).
     */
    fun add(packet: ByteArray, length: Int): Boolean {
        val payloadLength = length - RTP_HEADER_SIZE
        if (payloadLength < 0 || payloadLength > parity.size || count >= BspFec.MAX_K) return false
        if (count == 0) baseSeq = rtpU16(packet, 2)
        for (i in 0 until payloadLength) {
            parity[i] = (parity[i].toInt() xor packet[RTP_HEADER_SIZE + i].toInt()).toByte()
        }
        if (payloadLength > maxLength) maxLength = payloadLength
        lengthRecovery = lengthRecovery xor payloadLength
        val ts = rtpU32(packet, 4)
        tsRecovery = tsRecovery xor ts
        markerRecovery = markerRecovery xor ((packet[1].toInt() ushr 7) and 1)
        lastTimestamp = ts
        count++
        return true
    }

    /**
     * Escreve em [out] o pacote RTP de FEC do grupo (precisa de [BspFec.maxPacketSize] bytes) com
     * [fecSeq] e [fecSsrc] e esvazia o grupo. Devolve o tamanho, ou 0 se o grupo estava vazio.
     */
    fun finish(out: ByteArray, fecSeq: Int, fecSsrc: Int): Int {
        if (count == 0) return 0
        writeRtpHeader(out, marker = false, payloadType = BspFec.PAYLOAD_TYPE, seq = fecSeq and 0xFFFF, timestamp = lastTimestamp, ssrc = fecSsrc)
        var p = RTP_HEADER_SIZE
        out[p++] = (baseSeq ushr 8).toByte()
        out[p++] = baseSeq.toByte()
        out[p++] = count.toByte()
        out[p++] = (lengthRecovery ushr 8).toByte()
        out[p++] = lengthRecovery.toByte()
        out[p++] = (tsRecovery ushr 24).toByte()
        out[p++] = (tsRecovery ushr 16).toByte()
        out[p++] = (tsRecovery ushr 8).toByte()
        out[p++] = tsRecovery.toByte()
        out[p++] = (markerRecovery and 1).toByte()
        System.arraycopy(parity, 0, out, p, maxLength)
        p += maxLength
        clear()
        return p
    }

    /** Descarta o grupo aberto (só zera a parte usada da paridade). */
    fun clear() {
        parity.fill(0, 0, maxLength)
        maxLength = 0
        lengthRecovery = 0
        tsRecovery = 0L
        markerRecovery = 0
        lastTimestamp = 0L
        count = 0
    }
}

/**
 * Gerador de FEC XOR da fonte (0.2 itens 2, 3 e 5): UM só, compartilhado pelas sessões. Recebe, na
 * ordem de envio, os pacotes de vídeo ORIGINAIS em claro (nunca retransmissões, nunca áudio) e fecha
 * um grupo ao juntar [groupSize] pacotes OU no fim de um quadro (M = 1), o que vier antes; o pacote
 * FEC sai logo depois do último pacote do grupo.
 *
 * Os protegidos são sempre `baseSeq .. baseSeq+K-1` consecutivos: se a fila de pacing descartou
 * pacotes (o `seq` pulou), [closeIfGap] fecha o grupo antes do pacote que não o continua.
 *
 * O `seq` escrito aqui é o contador do fluxo de FEC; o [BspSender] o reescreve por sessão (ver lá).
 * Uso previsto: só a thread de envio. Sem alocação depois da construção.
 */
class BspFecEncoder(
    private val ssrc: Int,
    private val groupSize: Int = BspFec.DEFAULT_K,
    maxPayload: Int = H264RtpPacketizer.MAX_RTP_PAYLOAD,
    initialSequenceNumber: Int = Random.nextInt(0x10000),
) {
    init {
        require(groupSize in 1..BspFec.MAX_K) { "K fora de 1..${BspFec.MAX_K}" }
    }

    private val group = BspFecGroup(maxPayload)
    private var seq = initialSequenceNumber and 0xFFFF

    /** Pacotes no grupo aberto (diagnóstico e testes). */
    val pendingPackets: Int get() = group.count

    /** Próximo `seq` do fluxo de FEC. */
    val nextSequenceNumber: Int get() = seq

    /** Pacotes FEC gerados desde a criação. */
    var packetsGenerated = 0L
        private set

    /** Descarta o grupo aberto (FEC desligado em todas as sessões, ou religado). */
    fun reset() = group.clear()

    /**
     * Chamar ANTES de enviar um pacote de vídeo: se ele não continua o grupo aberto (pacotes
     * descartados na fila), fecha o grupo e escreve o FEC em [out]. Devolve o tamanho ou 0.
     */
    fun closeIfGap(packet: ByteArray, out: ByteArray): Int {
        if (group.count == 0) return 0
        if (rtpU16(packet, 2) == group.nextSeq) return 0
        return emit(out)
    }

    /**
     * Chamar DEPOIS de enviar o pacote de vídeo `packet[0 until length]`: protege-o e, se o grupo
     * fechou ([groupSize] pacotes ou M = 1), escreve o FEC em [out]. Devolve o tamanho ou 0.
     */
    fun add(packet: ByteArray, length: Int, out: ByteArray): Int {
        if (length < RTP_HEADER_SIZE) return 0
        // segurança: sem o closeIfGap antes, um grupo não consecutivo seria irrecuperável; descarta
        if (group.count > 0 && rtpU16(packet, 2) != group.nextSeq) group.clear()
        if (!group.add(packet, length)) {
            // payload maior que o previsto (não acontece com o empacotador): fecha o que havia
            return if (group.count > 0) emit(out) else 0
        }
        val marker = (packet[1].toInt() and 0x80) != 0
        return if (group.count >= groupSize || marker) emit(out) else 0
    }

    private fun emit(out: ByteArray): Int {
        val n = group.finish(out, seq, ssrc)
        seq = (seq + 1) and 0xFFFF
        packetsGenerated++
        return n
    }
}

/**
 * Liga/desliga do FEC de UMA sessão pelo REPORT (0.2 item 5), com histerese:
 * - liga quando `lossFracV > 1%` (>= [ON_LOSS_FRAC] = 3/255);
 * - desliga depois de [CALM_MS] (10 s) seguidos de REPORTs com `lossFracV < 0,5%` (<= [CALM_LOSS_FRAC] = 1/255);
 *   um REPORT com perda entre os dois limiares (2/255) não liga, mas zera a contagem de calma.
 *
 * Uso previsto: só a thread de retorno (a decisão vai para a de envio por um campo volátil do alvo).
 */
class BspFecSwitch {
    companion object {
        const val ON_LOSS_FRAC = 3
        const val CALM_LOSS_FRAC = 1
        const val CALM_MS = 10_000L
        private const val NEVER = Long.MIN_VALUE
    }

    var active = false
        private set

    private var calmSinceMs = NEVER

    /** Aplica um REPORT e devolve o novo estado. */
    fun onReport(lossFracVideo: Int, nowMs: Long): Boolean {
        if (!active) {
            if (lossFracVideo >= ON_LOSS_FRAC) {
                active = true
                calmSinceMs = NEVER
            }
        } else if (lossFracVideo <= CALM_LOSS_FRAC) {
            if (calmSinceMs == NEVER) {
                calmSinceMs = nowMs
            } else if (nowMs - calmSinceMs >= CALM_MS) {
                active = false
                calmSinceMs = NEVER
            }
        } else {
            calmSinceMs = NEVER
        }
        return active
    }
}
