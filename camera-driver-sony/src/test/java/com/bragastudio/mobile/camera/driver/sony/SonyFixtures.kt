package com.bragastudio.mobile.camera.driver.sony

import com.bragastudio.mobile.camera.usb.ptp.PtpDataType
import com.bragastudio.mobile.camera.usb.ptp.PtpValues
import com.bragastudio.mobile.camera.usb.ptp.PtpWriter

/** Bytes simulados da extensão SDIO da Sony (sem câmera). */
object SonyFixtures {

    class Prop(
        val code: Int,
        val type: Int,
        var current: Long,
        val values: List<Long> = emptyList(),
        val range: Triple<Long, Long, Long>? = null,
        val getSet: Int = 1,
        val enabled: Int = 1,
    )

    fun prop(p: Prop, dual: Boolean): ByteArray {
        val w = PtpWriter().u16(p.code).u16(p.type).u8(p.getSet).u8(p.enabled)
        w.bytes(PtpValues.encode(p.type, p.current)).bytes(PtpValues.encode(p.type, p.current))
        when {
            p.range != null -> {
                w.u8(1)
                w.bytes(PtpValues.encode(p.type, p.range.first)).bytes(PtpValues.encode(p.type, p.range.second)).bytes(PtpValues.encode(p.type, p.range.third))
            }

            p.values.isNotEmpty() -> {
                w.u8(2)
                w.u16(p.values.size)
                p.values.forEach { w.bytes(PtpValues.encode(p.type, it)) }
                if (dual) {
                    w.u16(p.values.size)
                    p.values.forEach { w.bytes(PtpValues.encode(p.type, it)) }
                }
            }

            else -> w.u8(0)
        }
        return w.toByteArray()
    }

    fun allProps(props: List<Prop>, dual: Boolean): ByteArray {
        val w = PtpWriter().u64(props.size.toLong())
        props.forEach { w.bytes(prop(it, dual)) }
        return w.toByteArray()
    }

    fun extDeviceInfo(version: Int, properties: List<Int>, controls: List<Int>): ByteArray {
        val w = PtpWriter().u16(version).u32(properties.size)
        properties.forEach { w.u16(it) }
        w.u32(controls.size)
        controls.forEach { w.u16(it) }
        return w.toByteArray()
    }

    fun shutter(numerator: Int, denominator: Int): Long = (numerator.toLong() shl 16) or denominator.toLong()

    /** Propriedades típicas de uma ZV-E10 em modo Filme M. */
    fun zvE10Props(): MutableList<Prop> = mutableListOf(
        Prop(SonyPtp.PROP_ISO, PtpDataType.UINT32, 400, listOf(SonyPtp.ISO_AUTO, 100, 200, 400, 800, 1600)),
        Prop(SonyPtp.PROP_F_NUMBER, PtpDataType.UINT16, 400, listOf(280, 400, 560, 800)),
        Prop(SonyPtp.PROP_SHUTTER_SPEED, PtpDataType.UINT32, shutter(1, 50), listOf(shutter(1, 30), shutter(1, 50), shutter(1, 60), shutter(1, 100))),
        Prop(SonyPtp.PROP_WHITE_BALANCE, PtpDataType.UINT16, 0x0002, listOf(0x0002, 0x0004, 0x8012)),
        Prop(SonyPtp.PROP_COLOR_TEMPERATURE, PtpDataType.UINT16, 5600, range = Triple(2500L, 9900L, 100L)),
        Prop(SonyPtp.PROP_EXPOSURE_BIAS, PtpDataType.INT16, -300, listOf(-1000, -700, -300, 0, 300, 700, 1000)),
        Prop(SonyPtp.PROP_FOCUS_MODE, PtpDataType.UINT16, 0x8004, listOf(0x0001, 0x0002, 0x8004)),
        Prop(SonyPtp.PROP_EXPOSURE_PROGRAM, PtpDataType.UINT16, 0x8053, getSet = 0),
        Prop(SonyPtp.PROP_BATTERY_LEVEL, PtpDataType.INT8, 76, getSet = 0),
    )

    /** JPEG mínimo (SOI ... EOI) com um byte variável. */
    fun jpeg(marker: Int = 1): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDB.toByte(), 0x00, 0x03, marker.toByte(), 0xFF.toByte(), 0xD9.toByte(),
    )

    /** Objeto do live view: cabeçalho (deslocamento e tamanho do JPEG) + enchimento + JPEG + sobra. */
    fun liveViewObject(jpeg: ByteArray, offset: Int = 136): ByteArray {
        val header = PtpWriter().u32(offset).u32(jpeg.size).toByteArray()
        return header + ByteArray(offset - header.size) + jpeg + ByteArray(16)
    }
}
