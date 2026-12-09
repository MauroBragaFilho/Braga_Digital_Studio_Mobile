package com.bragastudio.mobile.camera.usb.mjpeg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JpegFramesTest {

    /** JPEG mínimo: SOI, APP0 curto, SOF0 (640x360), SOS e EOI. */
    private fun jpeg(width: Int = 640, height: Int = 360): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(),
        0xFF.toByte(), 0xE0.toByte(), 0x00, 0x04, 0x4A, 0x46,
        0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08,
        (height shr 8).toByte(), height.toByte(), (width shr 8).toByte(), width.toByte(),
        0x01, 0x01, 0x11, 0x00,
        0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02, 0x12, 0x34,
        0xFF.toByte(), 0xD9.toByte(),
    )

    @Test
    fun extractsFromSoiToEoi() {
        val image = jpeg()
        val buffer = byteArrayOf(1, 2, 3) + image + byteArrayOf(9, 9)
        assertEquals(JpegFrames.Slice(3, image.size), JpegFrames.extract(buffer))
    }

    @Test
    fun withoutEoiTakesTheRest() {
        val image = jpeg().copyOfRange(0, 20)
        val buffer = byteArrayOf(0, 0) + image
        assertEquals(JpegFrames.Slice(2, image.size), JpegFrames.extract(buffer))
    }

    @Test
    fun noSoiIsNull() {
        assertNull(JpegFrames.extract(byteArrayOf(0xFF.toByte(), 0x00, 0x12)))
    }

    @Test
    fun readsDimensionsFromTheFrameHeader() {
        assertEquals(1024 to 576, JpegFrames.dimensions(jpeg(1024, 576)))
        assertNull(JpegFrames.dimensions(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun fitCenterLetterboxes() {
        assertEquals(Box(0f, 0f, 1920f, 1080f), FitCenter.box(640, 360, 1920, 1080))
        // 4:3 dentro de 16:9: barras nas laterais
        assertEquals(Box(240f, 0f, 1680f, 1080f), FitCenter.box(640, 480, 1920, 1080))
    }

    @Test
    fun frameRateOverTheWindow() {
        val meter = FrameRateMeter(windowNs = 2_000_000_000L)
        for (i in 0..60) meter.onFrame(i * 33_333_333L)
        assertEquals(30.0, meter.fps(), 0.5)
        // sem quadros novos por mais que a janela: zera
        assertEquals(0.0, meter.fps(10_000_000_000L), 0.0)
    }
}
