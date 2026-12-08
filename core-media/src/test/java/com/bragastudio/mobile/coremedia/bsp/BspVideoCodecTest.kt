package com.bragastudio.mobile.coremedia.bsp

import com.bragastudio.mobile.coremedia.bsp.BspCodecNegotiation.Outcome
import com.bragastudio.mobile.coremedia.bsp.BspEncoderPlanner.AVC_PROFILE_HIGH
import com.bragastudio.mobile.coremedia.bsp.BspEncoderPlanner.AVC_PROFILE_MAIN
import com.bragastudio.mobile.coremedia.bsp.BspEncoderPlanner.HEVC_PROFILE_MAIN
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BspVideoCodecTest {

    @Test
    fun wireNamesAndH265Alias() {
        assertEquals(BspVideoCodec.H264, BspVideoCodec.fromWire("h264"))
        assertEquals(BspVideoCodec.HEVC, BspVideoCodec.fromWire("hevc"))
        assertEquals(BspVideoCodec.HEVC, BspVideoCodec.fromWire(" H265 "))
        assertNull(BspVideoCodec.fromWire("av1"))
        assertNull(BspVideoCodec.fromWire(null))
        assertEquals("video/hevc", BspVideoCodec.HEVC.mime)
    }

    @Test
    fun negotiationFollowsTheReceiverCaps() {
        assertEquals(Outcome.ACCEPT, BspCodecNegotiation.negotiate(BspVideoCodec.HEVC, listOf("h264", "hevc")))
        assertEquals(Outcome.ACCEPT, BspCodecNegotiation.negotiate(BspVideoCodec.HEVC, listOf("h265")))
        assertEquals(Outcome.ACCEPT, BspCodecNegotiation.negotiate(BspVideoCodec.H264, listOf("h264", "hevc")))
        assertEquals("receptor só H.264: a fonte cai para H.264", Outcome.NEEDS_H264, BspCodecNegotiation.negotiate(BspVideoCodec.HEVC, listOf("h264")))
        assertEquals("sem caps.video = receptor antigo (H.264)", Outcome.NEEDS_H264, BspCodecNegotiation.negotiate(BspVideoCodec.HEVC, emptyList()))
        assertEquals(Outcome.ACCEPT, BspCodecNegotiation.negotiate(BspVideoCodec.H264, emptyList()))
        assertEquals(Outcome.REJECT, BspCodecNegotiation.negotiate(BspVideoCodec.H264, listOf("hevc")))
        assertEquals(Outcome.REJECT, BspCodecNegotiation.negotiate(BspVideoCodec.HEVC, listOf("av1")))
    }

    @Test
    fun h264TriesHighThenMainThenTheEncoderDefaultEachWithCbrThenVbr() {
        val list = BspEncoderPlanner.attempts(BspVideoCodec.H264, null, 1920, 1080, 60, 18_000_000)
        assertEquals(
            listOf(
                BspEncoderAttempt(BspVideoCodec.H264, AVC_PROFILE_HIGH, 0x2000, true),
                BspEncoderAttempt(BspVideoCodec.H264, AVC_PROFILE_HIGH, 0x2000, false),
                BspEncoderAttempt(BspVideoCodec.H264, AVC_PROFILE_MAIN, 0x2000, true),
                BspEncoderAttempt(BspVideoCodec.H264, AVC_PROFILE_MAIN, 0x2000, false),
                BspEncoderAttempt(BspVideoCodec.H264, null, null, true),
                BspEncoderAttempt(BspVideoCodec.H264, null, null, false),
            ),
            list,
        )
        assertEquals("High 4.2 CBR", BspEncoderPlanner.describe(list[0]))
        assertEquals("Main 4.2 VBR", BspEncoderPlanner.describe(list[3]))
        assertEquals("padrão CBR", BspEncoderPlanner.describe(list[4]))
    }

    @Test
    fun undeclaredProfileIsSkippedAndTheLevelIsCappedToTheDeclaredMaximum() {
        val mainOnly = listOf(BspProfileLevel(AVC_PROFILE_MAIN, 0x800), BspProfileLevel(AVC_PROFILE_MAIN, 0x1000))
        val list = BspEncoderPlanner.attempts(BspVideoCodec.H264, mainOnly, 1920, 1080, 60, 18_000_000)
        assertEquals(BspEncoderAttempt(BspVideoCodec.H264, AVC_PROFILE_MAIN, 0x1000, true), list[0])
        assertEquals(4, list.size)
    }

    @Test
    fun hevcTriesMainThenTheEncoderDefault() {
        val list = BspEncoderPlanner.attempts(BspVideoCodec.HEVC, listOf(BspProfileLevel(HEVC_PROFILE_MAIN, 0x10000)), 1920, 1080, 60, 18_000_000)
        assertEquals(BspEncoderAttempt(BspVideoCodec.HEVC, HEVC_PROFILE_MAIN, 0x1000, true), list[0])
        assertEquals("Main 4.1 CBR", BspEncoderPlanner.describe(list[0]))
        assertEquals(4, list.size)
    }

    @Test
    fun levelIsTheSmallestThatFitsSizeRateAndBitrate() {
        val p = BspEncoderPlanner
        assertEquals("1080p30 12 Mbps: 4", 0x800, p.levelFor(BspVideoCodec.H264, AVC_PROFILE_HIGH, 1920, 1080, 30, 12_000_000))
        assertEquals("Main 25 Mbps passa do MaxBR do 4", 0x1000, p.levelFor(BspVideoCodec.H264, AVC_PROFILE_MAIN, 1920, 1080, 30, 25_000_000))
        assertEquals("High aceita 1,25x: 25 Mbps ainda é 4", 0x800, p.levelFor(BspVideoCodec.H264, AVC_PROFILE_HIGH, 1920, 1080, 30, 25_000_000))
        assertEquals(0x2000, p.levelFor(BspVideoCodec.H264, AVC_PROFILE_HIGH, 1920, 1080, 60, 18_000_000))
        assertEquals("4K60 além da tabela: o maior", 0x10000, p.levelFor(BspVideoCodec.H264, AVC_PROFILE_HIGH, 7680, 4320, 60, 25_000_000))
        assertEquals("HEVC 1080p30 12 Mbps: 4", 0x400, p.levelFor(BspVideoCodec.HEVC, HEVC_PROFILE_MAIN, 1920, 1080, 30, 12_000_000))
        assertEquals("HEVC 1080p60 18 Mbps: 4.1", 0x1000, p.levelFor(BspVideoCodec.HEVC, HEVC_PROFILE_MAIN, 1920, 1080, 60, 18_000_000))
        assertEquals("HEVC 1080p60 25 Mbps: 5", 0x4000, p.levelFor(BspVideoCodec.HEVC, HEVC_PROFILE_MAIN, 1920, 1080, 60, 25_000_000))
    }
}
