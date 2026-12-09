package com.bragastudio.mobile.camera.usb.ptp

import com.bragastudio.mobile.camera.api.UsbPipe
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Pilha PTP genérica sobre um [UsbPipe]: uma transação por vez (comando, dados opcionais, resposta), na
 * ordem de chegada (trava justa, para o live view não monopolizar a câmera). Bloqueante: chame fora da
 * thread principal. Uma falha de transporte marca a sessão como interrompida ([isBroken]); respostas
 * diferentes de OK não interrompem (vêm em [PtpResponse.code]).
 *
 * Detalhes de USB tratados aqui: leituras em blocos múltiplos do pacote máximo, bytes que sobram de uma
 * leitura (fim de uma fase de dados sem pacote curto) guardados para o próximo container, pacote de
 * tamanho zero ignorado e enviado quando a escrita termina num múltiplo do pacote.
 */
class PtpSession(
    private val pipe: UsbPipe,
    private val defaultTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
) : AutoCloseable {

    private val lock = ReentrantLock(true)
    private var nextTransactionId = 0
    private val chunkSize: Int = run {
        val packet = pipe.maxPacketSize.coerceAtLeast(MIN_PACKET)
        (pipe.maxTransferSize.coerceAtLeast(packet) / packet) * packet
    }
    private val chunk = ByteArray(chunkSize)

    /** Bytes já lidos do USB que pertencem ao próximo container. */
    private var carry = ByteArray(0)

    @Volatile
    var isBroken: Boolean = false
        private set

    /** O dispositivo tem endpoint de eventos (interrupção)? */
    val supportsEvents: Boolean get() = pipe.hasInterruptEndpoint

    /** Sessão aberta (0 = nenhuma). */
    @Volatile
    var sessionId: Int = 0
        private set

    /** Executa uma transação. [dataOut] != null envia uma fase de dados ao dispositivo. */
    fun transaction(
        operation: Int,
        params: List<Int> = emptyList(),
        dataOut: ByteArray? = null,
        timeoutMs: Int = defaultTimeoutMs,
    ): PtpResponse = lock.withLock {
        if (isBroken) throw PtpIoException("Sessão PTP interrompida")
        val transactionId = nextTransactionId++
        try {
            write(PtpContainer.encodeCommand(operation, transactionId, params), timeoutMs)
            if (dataOut != null) write(PtpContainer.encode(PtpContainerType.DATA, operation, transactionId, dataOut), timeoutMs)
            var data: ByteArray? = null
            var response: PtpResponse? = null
            var skipped = 0
            while (response == null) {
                val container = readContainer(timeoutMs)
                if (container.transactionId != transactionId) {
                    // sobra de uma transação anterior: descarta e continua esperando a desta
                    if (++skipped > MAX_STALE_CONTAINERS) throw PtpProtocolException("Transação $transactionId sem resposta")
                    continue
                }
                when (container.type) {
                    PtpContainerType.DATA -> data = container.payload
                    PtpContainerType.RESPONSE -> response = PtpResponse(operation, container.code, container.params(), data)
                    else -> Unit
                }
            }
            response
        } catch (e: PtpIoException) {
            isBroken = true
            throw e
        }
    }

    /** OpenSession. A transação do OpenSession é a 0; as seguintes começam em 1. */
    fun openSession(id: Int = 1) {
        lock.withLock { nextTransactionId = 0 }
        val response = transaction(PtpOperation.OPEN_SESSION, listOf(id))
        if (!response.isOk && response.code != PtpResponseCode.SESSION_ALREADY_OPEN) throw PtpResponseException(PtpOperation.OPEN_SESSION, response.code)
        sessionId = id
    }

    /** CloseSession, sem esperar mais que [timeoutMs] por uma transação em andamento (ex.: um quadro do live view). */
    fun closeSession(timeoutMs: Int = SHORT_TIMEOUT_MS) {
        if (sessionId == 0 || isBroken) return
        val locked = try {
            lock.tryLock(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (locked) {
            try {
                runCatching { transaction(PtpOperation.CLOSE_SESSION, timeoutMs = timeoutMs) }
            } finally {
                lock.unlock()
            }
        }
        sessionId = 0
    }

    fun getDeviceInfo(): PtpDeviceInfo = PtpDeviceInfo.parse(transaction(PtpOperation.GET_DEVICE_INFO).requireData())

    fun getStorageIds(): List<Long> = PtpReader(transaction(PtpOperation.GET_STORAGE_IDS).requireData()).u32Array()

    fun getStorageInfo(storageId: Long): PtpStorageInfo = PtpStorageInfo.parse(transaction(PtpOperation.GET_STORAGE_INFO, listOf(storageId.toInt())).requireData())

    /** GetObject; a resposta crua (o chamador decide o que fazer com AccessDenied/DeviceBusy). */
    fun getObject(handle: Int, timeoutMs: Int = defaultTimeoutMs): PtpResponse = transaction(PtpOperation.GET_OBJECT, listOf(handle), timeoutMs = timeoutMs)

    fun getDevicePropValue(code: Int): ByteArray = transaction(PtpOperation.GET_DEVICE_PROP_VALUE, listOf(code)).requireData()

    fun setDevicePropValue(code: Int, value: ByteArray): PtpResponse = transaction(PtpOperation.SET_DEVICE_PROP_VALUE, listOf(code), dataOut = value)

    /** Próximo evento do endpoint de interrupção, ou null (sem endpoint, sem evento no prazo ou lixo). */
    fun readEvent(timeoutMs: Int): PtpEvent? {
        if (!pipe.hasInterruptEndpoint || isBroken) return null
        val buffer = ByteArray(EVENT_BUFFER)
        val read = pipe.interruptIn(buffer, timeoutMs)
        if (read < PtpContainer.HEADER_SIZE) return null
        val container = runCatching { PtpContainer.parse(buffer, read) }.getOrNull() ?: return null
        if (container.type != PtpContainerType.EVENT) return null
        return PtpEvent(container.code, container.params())
    }

    /** Fecha a sessão (se possível) e o canal USB. */
    override fun close() {
        closeSession()
        runCatching { pipe.close() }
    }

    private fun write(bytes: ByteArray, timeoutMs: Int) {
        var offset = 0
        while (offset < bytes.size) {
            val length = minOf(chunkSize, bytes.size - offset)
            val written = pipe.bulkOut(bytes, offset, length, timeoutMs)
            if (written <= 0) throw PtpIoException("Falha ao enviar ao dispositivo ($written)")
            offset += written
        }
        // fase que termina exatamente num pacote cheio: o pacote de tamanho zero marca o fim
        if (bytes.size % pipe.maxPacketSize.coerceAtLeast(MIN_PACKET) == 0) pipe.bulkOut(bytes, 0, 0, timeoutMs)
    }

    private fun readContainer(timeoutMs: Int): PtpContainer {
        val header = PtpContainer.parseHeader(readExactly(PtpContainer.HEADER_SIZE, timeoutMs))
        if (header.length < PtpContainer.HEADER_SIZE || header.length > MAX_CONTAINER_BYTES) {
            carry = ByteArray(0)
            throw PtpProtocolException("Tamanho de container inválido: ${header.length}")
        }
        val payload = readExactly((header.length - PtpContainer.HEADER_SIZE).toInt(), timeoutMs)
        return PtpContainer(header.type, header.code, header.transactionId, payload)
    }

    /** Lê exatamente [count] bytes, começando pelos que sobraram da leitura anterior. */
    private fun readExactly(count: Int, timeoutMs: Int): ByteArray {
        val out = ByteArray(count)
        var filled = minOf(carry.size, count)
        carry.copyInto(out, 0, 0, filled)
        carry = if (filled < carry.size) carry.copyOfRange(filled, carry.size) else ByteArray(0)
        var zeroReads = 0
        while (filled < count) {
            val read = pipe.bulkIn(chunk, 0, chunkSize, timeoutMs)
            if (read < 0) throw PtpIoException("Tempo esgotado ou falha ao ler do dispositivo ($read)")
            if (read == 0) {
                // pacote de tamanho zero (fim de uma fase anterior): ignora alguns, depois desiste
                if (++zeroReads > MAX_ZERO_READS) throw PtpIoException("Dispositivo só devolve pacotes vazios")
                continue
            }
            zeroReads = 0
            val used = minOf(read, count - filled)
            chunk.copyInto(out, filled, 0, used)
            filled += used
            if (used < read) carry = chunk.copyOfRange(used, read)
        }
        return out
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000
        const val SHORT_TIMEOUT_MS = 1_000
        private const val MIN_PACKET = 64
        private const val EVENT_BUFFER = 512
        private const val MAX_ZERO_READS = 4
        private const val MAX_STALE_CONTAINERS = 8

        /** Maior container aceito (um quadro de live view tem centenas de KB; um arquivo RAW, dezenas de MB). */
        const val MAX_CONTAINER_BYTES = 256L * 1024 * 1024
    }
}
