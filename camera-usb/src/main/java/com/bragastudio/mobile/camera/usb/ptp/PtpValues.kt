package com.bragastudio.mobile.camera.usb.ptp

/** Valor de propriedade decodificado conforme o [PtpDataType]. */
sealed interface PtpValue {
    /** Escalar (128 bits: só os 64 de baixo). Sem sinal em [value] quando o tipo é sem sinal. */
    data class Number(val value: Long) : PtpValue

    data class Text(val value: String) : PtpValue

    data class Array(val values: List<Long>) : PtpValue

    /** Número como Long, ou null se não for escalar. */
    fun asLong(): Long? = (this as? Number)?.value
}

object PtpValues {

    fun read(reader: PtpReader, type: Int): PtpValue = when {
        type == PtpDataType.STRING -> PtpValue.Text(reader.string())

        PtpDataType.isArray(type) -> {
            val base = type and PtpDataType.ARRAY_FLAG.inv()
            val count = reader.u32()
            val size = PtpDataType.scalarSize(base) ?: 1
            if (count > reader.remaining / size) throw PtpProtocolException("Array de $count itens maior que os dados")
            PtpValue.Array(List(count.toInt()) { readScalar(reader, base) })
        }

        PtpDataType.scalarSize(type) != null -> PtpValue.Number(readScalar(reader, type))

        else -> throw PtpProtocolException("Tipo de dado desconhecido: 0x%04X".format(type))
    }

    private fun readScalar(reader: PtpReader, type: Int): Long = when (type) {
        PtpDataType.INT8 -> reader.i8().toLong()
        PtpDataType.UINT8 -> reader.u8().toLong()
        PtpDataType.INT16 -> reader.i16().toLong()
        PtpDataType.UINT16 -> reader.u16().toLong()
        PtpDataType.INT32 -> reader.i32().toLong()
        PtpDataType.UINT32 -> reader.u32()
        PtpDataType.INT64, PtpDataType.UINT64 -> reader.i64()
        PtpDataType.INT128, PtpDataType.UINT128 -> reader.i64().also { reader.skip(8) }
        else -> throw PtpProtocolException("Tipo escalar desconhecido: 0x%04X".format(type))
    }

    /** Bytes de um escalar no tipo pedido (para Set...PropValue). */
    fun encode(type: Int, value: Long): ByteArray {
        val writer = PtpWriter()
        when (type) {
            PtpDataType.INT8, PtpDataType.UINT8 -> writer.u8(value.toInt())
            PtpDataType.INT16, PtpDataType.UINT16 -> writer.u16(value.toInt())
            PtpDataType.INT32, PtpDataType.UINT32 -> writer.u32(value.toInt())
            PtpDataType.INT64, PtpDataType.UINT64 -> writer.u64(value)
            PtpDataType.INT128, PtpDataType.UINT128 -> writer.u64(value).u64(if (value < 0 && PtpDataType.isSigned(type)) -1L else 0L)
            else -> throw IllegalArgumentException("Tipo não escalar: 0x%04X".format(type))
        }
        return writer.toByteArray()
    }

    fun encodeText(value: String): ByteArray = PtpWriter().string(value).toByteArray()
}
