package com.bragastudio.mobile.camera.usb.ptp

/**
 * Container PTP sobre USB: cabeçalho de 12 bytes (tamanho total u32, tipo u16, código u16, id da transação
 * u32) e a carga. Comandos, respostas e eventos levam até 5 parâmetros u32 na carga.
 */
class PtpContainer(
    val type: Int,
    val code: Int,
    val transactionId: Int,
    val payload: ByteArray,
) {
    /** Parâmetros u32 da carga (comando, resposta, evento). */
    fun params(): List<Int> {
        val reader = PtpReader(payload)
        return List(payload.size / 4) { reader.i32() }
    }

    companion object {
        const val HEADER_SIZE = 12
        const val MAX_PARAMS = 5

        fun encode(type: Int, code: Int, transactionId: Int, payload: ByteArray = ByteArray(0)): ByteArray = PtpWriter()
            .u32(HEADER_SIZE + payload.size)
            .u16(type)
            .u16(code)
            .u32(transactionId)
            .bytes(payload)
            .toByteArray()

        fun encodeCommand(code: Int, transactionId: Int, params: List<Int>): ByteArray {
            require(params.size <= MAX_PARAMS) { "PTP aceita no máximo $MAX_PARAMS parâmetros" }
            val writer = PtpWriter()
            params.forEach { writer.u32(it) }
            return encode(PtpContainerType.COMMAND, code, transactionId, writer.toByteArray())
        }

        /** Cabeçalho: (tamanho total, tipo, código, transação). */
        fun parseHeader(data: ByteArray, offset: Int = 0): Header {
            val reader = PtpReader(data, offset, offset + HEADER_SIZE)
            return Header(length = reader.u32(), type = reader.u16(), code = reader.u16(), transactionId = reader.i32())
        }

        /** Um container completo (ex.: evento lido do endpoint de interrupção). */
        fun parse(data: ByteArray, length: Int = data.size): PtpContainer {
            if (length < HEADER_SIZE) throw PtpProtocolException("Container curto: $length bytes")
            val header = parseHeader(data)
            val total = header.length.coerceAtMost(length.toLong()).toInt()
            if (total < HEADER_SIZE) throw PtpProtocolException("Tamanho de container inválido: ${header.length}")
            return PtpContainer(header.type, header.code, header.transactionId, data.copyOfRange(HEADER_SIZE, total))
        }
    }

    data class Header(val length: Long, val type: Int, val code: Int, val transactionId: Int)
}

/** Resposta de uma transação: código, parâmetros e os dados recebidos (se houve fase de dados). */
class PtpResponse(
    val operation: Int,
    val code: Int,
    val params: List<Int>,
    val data: ByteArray?,
) {
    val isOk: Boolean get() = code == PtpResponseCode.OK

    /** Os dados, ou lança [PtpResponseException] se a câmera recusou. */
    fun requireData(): ByteArray {
        requireOk()
        return data ?: ByteArray(0)
    }

    fun requireOk(): PtpResponse {
        if (!isOk) throw PtpResponseException(operation, code)
        return this
    }
}

/** Evento recebido pelo endpoint de interrupção. */
data class PtpEvent(val code: Int, val params: List<Int>)
