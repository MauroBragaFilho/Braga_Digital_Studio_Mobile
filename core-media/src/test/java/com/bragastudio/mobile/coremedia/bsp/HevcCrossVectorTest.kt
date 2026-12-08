package com.bragastudio.mobile.coremedia.bsp

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Vetores cruzados com o Braga Link: os pacotes que o [HevcRtpPacketizer] produz para quadros fixos
 * ficam em `src/test/resources/bsp/hevc_cross_vectors.txt`, e o MESMO arquivo está no Braga Link
 * (`tests/data/hevc_bdsm_vectors.txt`), onde o `bsp_depack.cpp` tem de remontar cada quadro byte a byte.
 *
 * Se o empacotador mudar de propósito: rode este teste com `BSP_WRITE_VECTORS=<arquivo>`, confira o
 * arquivo gerado e copie-o para os dois lugares.
 */
class HevcCrossVectorTest {

    private class Frame(val ts: Long, val key: Boolean, val au: ByteArray, val expected: List<ByteArray>)

    private val sc4 = byteArrayOf(0, 0, 0, 1)
    private val sc3 = byteArrayOf(0, 0, 1)

    /** NAL HEVC determinístico (TID 1, LayerId 0), sem 00 00 0x no corpo; [firstSlice] no 3º byte dos VCL. */
    private fun nal(type: Int, size: Int, seed: Int, firstSlice: Boolean = true): ByteArray = ByteArray(size) { i ->
        when (i) {
            0 -> (type shl 1).toByte()
            1 -> 0x01.toByte()
            2 -> if (type <= 31) (if (firstSlice) 0xAC else 0x2C).toByte() else (seed + 7).toByte()
            else -> (((i * 37 + seed) % 251) + 1).toByte()
        }
    }

    private val vps = nal(AnnexB.HEVC_VPS, 24, 1)
    private val sps = nal(AnnexB.HEVC_SPS, 40, 2)
    private val pps = nal(AnnexB.HEVC_PPS, 8, 3)

    private fun frames(): List<Frame> {
        val idr = nal(19, 3000, 4) // IDR_W_RADL
        val p1 = nal(1, 700, 5) // TRAIL_R
        val s1 = nal(1, 1500, 6)
        val s2 = nal(1, 300, 7, firstSlice = false)
        val cra = nal(21, 900, 8) // CRA sem VPS/SPS/PPS no quadro: o empacotador reinjeta os guardados
        val exact = nal(1, H264RtpPacketizer.MAX_RTP_PAYLOAD, 9)
        return listOf(
            Frame(0, true, sc4 + vps + sc4 + sps + sc4 + pps + sc4 + idr, listOf(vps, sps, pps, idr)),
            Frame(1500, false, sc4 + p1, listOf(p1)),
            Frame(3000, false, sc4 + s1 + sc3 + s2, listOf(s1, s2)),
            Frame(4500, true, sc4 + cra, listOf(vps, sps, pps, cra)),
            Frame(6000, false, sc4 + exact, listOf(exact)),
        )
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun render(): String {
        val packets = mutableListOf<ByteArray>()
        val packetizer = HevcRtpPacketizer(
            sink = RtpPacketSink { buf, len -> packets += buf.copyOf(len) },
            payloadType = 96,
            ssrc = SSRC,
            initialSequenceNumber = 65_534, // passa pela volta do seq de 16 bits
        )
        packetizer.setParameterSets(BspParameterSets(vps, sps, pps))
        val out = StringBuilder()
        out.append("# Vetores cruzados BSP v2 / HEVC (RFC 7798, sem DONL), gerados pelo HevcRtpPacketizer do BDSM.\n")
        out.append("# Gerador: core-media/src/test/java/com/bragastudio/mobile/coremedia/bsp/HevcCrossVectorTest.kt\n")
        out.append("#   (BSP_WRITE_VECTORS=<arquivo> regrava). No Braga Link: tests/test_bsp_depack.cpp.\n")
        out.append("# frame <rtpTs> <key 0|1>: os NALs que o receptor deve entregar vêm em seguida (nal <hex>), na ordem;\n")
        out.append("# pkt <seq> <marker 0|1> <payload RTP em hex>: os pacotes do quadro, na ordem de envio.\n")
        for (f in frames()) {
            packets.clear()
            packetizer.sendAccessUnit(f.au, 0, f.au.size, f.ts)
            out.append("frame ${f.ts} ${if (f.key) 1 else 0}\n")
            for (n in f.expected) out.append("nal ${hex(n)}\n")
            for (p in packets) {
                assertEquals(0x80, p[0].toInt() and 0xFF)
                assertEquals(96, p[1].toInt() and 0x7F)
                assertEquals(f.ts, ((p[4].toLong() and 0xFF) shl 24) or ((p[5].toLong() and 0xFF) shl 16) or ((p[6].toLong() and 0xFF) shl 8) or (p[7].toLong() and 0xFF))
                assertEquals(SSRC, ((p[8].toInt() and 0xFF) shl 24) or ((p[9].toInt() and 0xFF) shl 16) or ((p[10].toInt() and 0xFF) shl 8) or (p[11].toInt() and 0xFF))
                val seq = ((p[2].toInt() and 0xFF) shl 8) or (p[3].toInt() and 0xFF)
                val marker = if ((p[1].toInt() and 0x80) != 0) 1 else 0
                out.append("pkt $seq $marker ${hex(p.copyOfRange(RTP_HEADER_SIZE, p.size))}\n")
            }
        }
        return out.toString()
    }

    @Test
    fun packetsMatchTheVectorsSharedWithBragaLink() {
        val rendered = render()
        System.getenv("BSP_WRITE_VECTORS")?.let { File(it).writeText(rendered, Charsets.UTF_8) }
        val golden = javaClass.getResourceAsStream("/bsp/hevc_cross_vectors.txt")?.use { it.readBytes().toString(Charsets.UTF_8) }
        assertNotNull("vetores ausentes: rode com BSP_WRITE_VECTORS=<arquivo> e copie para src/test/resources/bsp", golden)
        assertEquals("o empacotador HEVC mudou: o Braga Link tem os mesmos vetores", golden!!.replace("\r\n", "\n"), rendered)
    }

    private companion object {
        const val SSRC = 0x5EED0001
    }
}
