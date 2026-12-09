package com.bragastudio.mobile.camera.usb.mjpeg

/** Regras puras para achar e medir JPEGs dentro de buffers (live view de câmera, MJPEG). */
object JpegFrames {

    /** Trecho [offset], [length] de um buffer. */
    data class Slice(val offset: Int, val length: Int)

    /** Posição do primeiro SOI (FF D8) em [from, to), ou -1. */
    fun findSoi(data: ByteArray, from: Int = 0, to: Int = data.size): Int = findMarker(data, 0xD8, from, to)

    /** Posição logo depois do primeiro EOI (FF D9) em [from, to), ou -1. */
    fun findEoiEnd(data: ByteArray, from: Int = 0, to: Int = data.size): Int {
        val at = findMarker(data, 0xD9, from, to)
        return if (at < 0) -1 else at + 2
    }

    private fun findMarker(data: ByteArray, marker: Int, from: Int, to: Int): Int {
        val end = minOf(to, data.size) - 1
        var i = maxOf(from, 0)
        while (i < end) {
            if ((data[i].toInt() and 0xFF) == 0xFF && (data[i + 1].toInt() and 0xFF) == marker) return i
            i++
        }
        return -1
    }

    /**
     * Primeiro JPEG de [from, to): do SOI até o EOI (inclusive), ou até [to] se o EOI não vier (o
     * decodificador para no fim dos dados de imagem). null se não houver SOI.
     */
    fun extract(data: ByteArray, from: Int = 0, to: Int = data.size): Slice? {
        val start = findSoi(data, from, to)
        if (start < 0) return null
        val end = findEoiEnd(data, start + 2, to).takeIf { it > 0 } ?: minOf(to, data.size)
        return Slice(start, end - start)
    }

    /** Começa com SOI? */
    fun startsWithSoi(data: ByteArray, offset: Int): Boolean = offset >= 0 && offset + 1 < data.size && (data[offset].toInt() and 0xFF) == 0xFF && (data[offset + 1].toInt() and 0xFF) == 0xD8

    /** Largura e altura lidas do marcador SOFn, sem decodificar; null se não achar. */
    fun dimensions(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Pair<Int, Int>? {
        val end = minOf(data.size, offset + length)
        if (!startsWithSoi(data, offset)) return null
        var i = offset + 2
        while (i + 3 < end) {
            if ((data[i].toInt() and 0xFF) != 0xFF) return null
            var marker = data[i + 1].toInt() and 0xFF
            // bytes de preenchimento FF FF ... antes do marcador
            while (marker == 0xFF && i + 2 < end) {
                i++
                marker = data[i + 1].toInt() and 0xFF
            }
            i += 2
            when {
                marker == 0xD9 || marker == 0xDA -> return null
                marker == 0x01 || marker in 0xD0..0xD7 -> continue
            }
            if (i + 1 >= end) return null
            val segment = u16be(data, i)
            if (isSof(marker)) {
                if (i + 6 >= end) return null
                val height = u16be(data, i + 3)
                val width = u16be(data, i + 5)
                return if (width > 0 && height > 0) width to height else null
            }
            if (segment < 2) return null
            i += segment
        }
        return null
    }

    private fun isSof(marker: Int): Boolean = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC

    private fun u16be(data: ByteArray, at: Int): Int = ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)
}

/** Retângulo de destino. */
data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float)

/** Encaixe sem esticar: a imagem inteira dentro do destino, com barras pretas no que sobrar. */
object FitCenter {
    fun box(srcWidth: Int, srcHeight: Int, dstWidth: Int, dstHeight: Int): Box {
        if (srcWidth <= 0 || srcHeight <= 0 || dstWidth <= 0 || dstHeight <= 0) return Box(0f, 0f, dstWidth.toFloat(), dstHeight.toFloat())
        val scale = minOf(dstWidth.toFloat() / srcWidth, dstHeight.toFloat() / srcHeight)
        val width = srcWidth * scale
        val height = srcHeight * scale
        val left = (dstWidth - width) / 2f
        val top = (dstHeight - height) / 2f
        return Box(left, top, left + width, top + height)
    }
}

/** Quadros por segundo numa janela deslizante (pura; o relógio vem de fora). */
class FrameRateMeter(private val windowNs: Long = DEFAULT_WINDOW_NS) {
    private val times = ArrayDeque<Long>()

    fun onFrame(nowNs: Long) {
        times.addLast(nowNs)
        while (times.size > 1 && nowNs - times.first() > windowNs) times.removeFirst()
    }

    /** Tempo coberto pelas amostras atuais. */
    val spanNs: Long get() = if (times.size < 2) 0L else times.last() - times.first()

    fun fps(): Double = if (times.size < 2 || spanNs <= 0) 0.0 else (times.size - 1) * NANOS_PER_SECOND / spanNs

    /** Fps agora: descarta o que saiu da janela (sem quadros novos, cai para 0). */
    fun fps(nowNs: Long): Double {
        while (times.isNotEmpty() && nowNs - times.first() > windowNs) times.removeFirst()
        return fps()
    }

    fun reset() = times.clear()

    companion object {
        const val DEFAULT_WINDOW_NS = 2_000_000_000L
        private const val NANOS_PER_SECOND = 1e9
    }
}
