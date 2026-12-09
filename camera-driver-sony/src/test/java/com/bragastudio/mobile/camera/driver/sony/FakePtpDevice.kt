package com.bragastudio.mobile.camera.driver.sony

import com.bragastudio.mobile.camera.api.UsbPipe
import com.bragastudio.mobile.camera.usb.ptp.PtpContainer
import com.bragastudio.mobile.camera.usb.ptp.PtpContainerType
import com.bragastudio.mobile.camera.usb.ptp.PtpOperation
import com.bragastudio.mobile.camera.usb.ptp.PtpResponseCode
import com.bragastudio.mobile.camera.usb.ptp.PtpWriter
import java.io.ByteArrayOutputStream

/**
 * Câmera PTP simulada sobre o [UsbPipe]: decodifica os containers que o host escreve, chama [handler] e
 * enfileira a fase de dados e a resposta para as leituras bulk. Sem hardware.
 */
class FakePtpDevice(
    override val maxPacketSize: Int = 512,
    override val hasInterruptEndpoint: Boolean = false,
    override val maxTransferSize: Int = UsbPipe.DEFAULT_MAX_TRANSFER,
    /** Operações que recebem uma fase de dados do host. */
    private val dataOutOperations: Set<Int> = setOf(PtpOperation.SET_DEVICE_PROP_VALUE),
    /** Junta dados e resposta num único pacote (testa os bytes que sobram de uma leitura). */
    var coalesce: Boolean = false,
    /** Insere um pacote de tamanho zero antes de cada resposta. */
    var zeroLengthBeforeResponse: Boolean = false,
    var handler: (Command) -> Reply = { Reply() },
) : UsbPipe {

    class Command(val code: Int, val transactionId: Int, val params: List<Int>, val data: ByteArray?)

    class Reply(val code: Int = PtpResponseCode.OK, val data: ByteArray? = null, val params: List<Int> = emptyList())

    val commands = mutableListOf<Command>()
    val events = ArrayDeque<ByteArray>()
    var zeroLengthWrites = 0
        private set
    var failReads = false
    var closed = false
        private set

    private val written = ByteArrayOutputStream()
    private val segments = ArrayDeque<ByteArray>()
    private var pending: Command? = null

    /** Enfileira bytes crus para a próxima leitura (ex.: sobra de outra transação). */
    fun enqueueRaw(bytes: ByteArray) = segments.addLast(bytes)

    override fun bulkOut(data: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        if (closed) return -1
        if (length == 0) {
            zeroLengthWrites++
            return 0
        }
        written.write(data, offset, length)
        drainWritten()
        return length
    }

    private fun drainWritten() {
        while (true) {
            val bytes = written.toByteArray()
            if (bytes.size < PtpContainer.HEADER_SIZE) return
            val header = PtpContainer.parseHeader(bytes)
            if (bytes.size < header.length) return
            val container = PtpContainer.parse(bytes, header.length.toInt())
            written.reset()
            written.write(bytes, header.length.toInt(), bytes.size - header.length.toInt())
            when (container.type) {
                PtpContainerType.COMMAND -> {
                    val command = Command(container.code, container.transactionId, container.params(), null)
                    if (container.code in dataOutOperations) pending = command else respond(command)
                }

                PtpContainerType.DATA -> {
                    val command = pending ?: error("Fase de dados sem comando")
                    pending = null
                    respond(Command(command.code, command.transactionId, command.params, container.payload))
                }

                else -> error("Container inesperado do host: ${container.type}")
            }
        }
    }

    private fun respond(command: Command) {
        commands += command
        val reply = handler(command)
        val params = PtpWriter().apply { reply.params.forEach { u32(it) } }.toByteArray()
        val response = PtpContainer.encode(PtpContainerType.RESPONSE, reply.code, command.transactionId, params)
        val data = reply.data?.let { PtpContainer.encode(PtpContainerType.DATA, command.code, command.transactionId, it) }
        if (zeroLengthBeforeResponse) segments.addLast(ByteArray(0))
        if (coalesce && data != null) {
            segments.addLast(data + response)
        } else {
            data?.let { segments.addLast(it) }
            segments.addLast(response)
        }
    }

    override fun bulkIn(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        if (failReads || closed) return -1
        val segment = segments.removeFirstOrNull() ?: return -1
        val count = minOf(length, segment.size)
        segment.copyInto(buffer, offset, 0, count)
        if (count < segment.size) segments.addFirst(segment.copyOfRange(count, segment.size))
        return count
    }

    override fun interruptIn(buffer: ByteArray, timeoutMs: Int): Int {
        val event = events.removeFirstOrNull() ?: return -1
        event.copyInto(buffer)
        return event.size
    }

    override fun close() {
        closed = true
    }
}
