package com.bragastudio.mobile.camera.usb.ptp

import java.io.ByteArrayOutputStream

/** Leitor little-endian dos datasets PTP, com checagem de limites. */
class PtpReader(private val data: ByteArray, start: Int = 0, private val end: Int = data.size) {
    var position: Int = start
        private set

    val remaining: Int get() = end - position

    init {
        require(start in 0..end && end <= data.size) { "Faixa inválida: $start..$end de ${data.size}" }
    }

    private fun need(count: Int) {
        if (count < 0 || remaining < count) throw PtpProtocolException("Dados curtos: faltam ${count - remaining} bytes na posição $position")
    }

    fun skip(count: Int) {
        need(count)
        position += count
    }

    fun u8(): Int {
        need(1)
        return data[position++].toInt() and 0xFF
    }

    fun i8(): Int = u8().toByte().toInt()

    fun u16(): Int {
        need(2)
        val value = (data[position].toInt() and 0xFF) or ((data[position + 1].toInt() and 0xFF) shl 8)
        position += 2
        return value
    }

    fun i16(): Int = u16().toShort().toInt()

    /** 32 bits sem sinal no padrão de bits de um Int (0xFFFFC002 vira negativo; use [u32] para o valor). */
    fun i32(): Int {
        need(4)
        var value = 0
        for (i in 0 until 4) value = value or ((data[position + i].toInt() and 0xFF) shl (8 * i))
        position += 4
        return value
    }

    fun u32(): Long = i32().toLong() and 0xFFFF_FFFFL

    fun i64(): Long {
        need(8)
        var value = 0L
        for (i in 0 until 8) value = value or ((data[position + i].toLong() and 0xFF) shl (8 * i))
        position += 8
        return value
    }

    /** String PTP: 1 byte com o total de unidades UTF-16 (incluindo o NUL final), depois as unidades. */
    fun string(): String {
        val units = u8()
        if (units == 0) return ""
        need(units * 2)
        val chars = CharArray(units) { i ->
            val base = position + i * 2
            ((data[base].toInt() and 0xFF) or ((data[base + 1].toInt() and 0xFF) shl 8)).toChar()
        }
        position += units * 2
        return String(chars).trimEnd('\u0000')
    }

    fun u16Array(): List<Int> {
        val count = u32()
        if (count > remaining / 2) throw PtpProtocolException("Array de $count itens maior que os dados")
        return List(count.toInt()) { u16() }
    }

    fun u32Array(): List<Long> {
        val count = u32()
        if (count > remaining / 4) throw PtpProtocolException("Array de $count itens maior que os dados")
        return List(count.toInt()) { u32() }
    }

    fun bytes(count: Int): ByteArray {
        need(count)
        val out = data.copyOfRange(position, position + count)
        position += count
        return out
    }
}

/** Escritor little-endian. */
class PtpWriter {
    private val out = ByteArrayOutputStream()

    fun u8(value: Int) = apply { out.write(value and 0xFF) }

    fun u16(value: Int) = apply {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    fun u32(value: Int) = apply {
        for (i in 0 until 4) out.write((value ushr (8 * i)) and 0xFF)
    }

    fun u64(value: Long) = apply {
        for (i in 0 until 8) out.write(((value ushr (8 * i)) and 0xFF).toInt())
    }

    fun string(value: String) = apply {
        if (value.isEmpty()) {
            u8(0)
        } else {
            u8(value.length + 1)
            value.forEach { u16(it.code) }
            u16(0)
        }
    }

    fun bytes(value: ByteArray) = apply { out.write(value) }

    fun toByteArray(): ByteArray = out.toByteArray()
}
