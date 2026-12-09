package com.bragastudio.mobile.coremedia.bsp

import com.bragastudio.mobile.coremedia.bsp.BspCodecNegotiation.Outcome
import com.bragastudio.mobile.coremedia.bsp.BspEncoderPlanner.AVC_PROFILE_HIGH
import com.bragastudio.mobile.coremedia.bsp.BspEncoderPlanner.AVC_PROFILE_MAIN
import com.bragastudio.mobile.coremedia.bsp.BspEncoderPlanner.HEVC_PROFILE_MAIN
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun h264TriesHighThenMainThenTheEncoderDefaultEachWithVbrThenCbr() {
        val list = BspEncoderPlanner.attempts(BspVideoCodec.H264, null, 1920, 1080, 60, 18_000_000)
        assertEquals(
            listOf(
                BspEncoderAttempt(BspVideoCodec.H264, AVC_PROFILE_HIGH, 0x2000, false),
                BspEncoderAttempt(BspVideoCodec.H264, AVC_PROFILE_HIGH, 0x2000, true),
                BspEncoderAttempt(BspVideoCodec.H264, AVC_PROFILE_MAIN, 0x2000, false),
                BspEncoderAttempt(BspVideoCodec.H264, AVC_PROFILE_MAIN, 0x2000, true),
                BspEncoderAttempt(BspVideoCodec.H264, null, null, false),
                BspEncoderAttempt(BspVideoCodec.H264, null, null, true),
            ),
            list,
        )
        assertEquals("High 4.2 VBR", BspEncoderPlanner.describe(list[0]))
        assertEquals("Main 4.2 CBR", BspEncoderPlanner.describe(list[3]))
        assertEquals("padrão VBR", BspEncoderPlanner.describe(list[4]))
    }

    @Test
    fun withAQpCeilingEachModeTriesItFirstAndThenWithoutIt() {
        val qp = BspEncoderPlanner.QP_MAX
        val list = BspEncoderPlanner.attempts(BspVideoCodec.HEVC, null, 1920, 1080, 60, 18_000_000, qpMax = qp)
        assertEquals(
            listOf(
                BspEncoderAttempt(BspVideoCodec.HEVC, HEVC_PROFILE_MAIN, 0x1000, false, qp),
                BspEncoderAttempt(BspVideoCodec.HEVC, HEVC_PROFILE_MAIN, 0x1000, false),
                BspEncoderAttempt(BspVideoCodec.HEVC, HEVC_PROFILE_MAIN, 0x1000, true, qp),
                BspEncoderAttempt(BspVideoCodec.HEVC, HEVC_PROFILE_MAIN, 0x1000, true),
                BspEncoderAttempt(BspVideoCodec.HEVC, null, null, false, qp),
                BspEncoderAttempt(BspVideoCodec.HEVC, null, null, false),
                BspEncoderAttempt(BspVideoCodec.HEVC, null, null, true, qp),
                BspEncoderAttempt(BspVideoCodec.HEVC, null, null, true),
            ),
            list,
        )
        assertEquals(34, qp)
        assertEquals("Main 4.1 VBR QP≤34", BspEncoderPlanner.describe(list[0]))
        assertEquals("Main 4.1 VBR", BspEncoderPlanner.describe(list[1]))
        assertEquals("padrão CBR QP≤34", BspEncoderPlanner.describe(list[6]))
        val noQp = BspEncoderPlanner.attempts(BspVideoCodec.HEVC, null, 1920, 1080, 60, 18_000_000)
        assertEquals("sem teto de QP (Android < 12): só VBR e CBR de cada perfil", 4, noQp.size)
        assertTrue("nenhuma tentativa manda a chave", noQp.none { it.qpMax != null })
    }

    @Test
    fun theQpCeilingIsOnlyRequestedWithThe35Or50MbpsChoiceOnAndroid12OrLater() {
        assertEquals(34, BspEncoderPlanner.qpMaxFor(qpCap = true, sdkInt = 31))
        assertEquals(34, BspEncoderPlanner.qpMaxFor(qpCap = true, sdkInt = 36))
        assertNull("Android 11: sem a chave", BspEncoderPlanner.qpMaxFor(qpCap = true, sdkInt = 30))
        assertNull("automático e 10 a 25 Mbps: sem teto, como antes", BspEncoderPlanner.qpMaxFor(qpCap = false, sdkInt = 36))
    }

    @Test
    fun theLevelFollowsTheStartBitrateSoTheAutomaticModeIsUnchanged() {
        // automático em HEVC 1080p60 (18 Mbps): o mesmo 4.1 de antes da 0.4
        assertEquals(0x1000, BspEncoderPlanner.attempts(BspVideoCodec.HEVC, null, 1920, 1080, 60, 18_000_000)[0].level)
        // escolhido 50 Mbps na partida: 5.2; 35 Mbps: 5.1
        assertEquals(0x40000, BspEncoderPlanner.attempts(BspVideoCodec.HEVC, null, 1920, 1080, 60, 50_000_000)[0].level)
        assertEquals(0x10000, BspEncoderPlanner.attempts(BspVideoCodec.HEVC, null, 1920, 1080, 60, 35_000_000)[0].level)
    }

    @Test
    fun raisingTheBitrateLiveAboveTheLevelNeedsARestartOnlyIfAHigherLevelIsAvailable() {
        val p = BspEncoderPlanner
        val hevc41 = BspEncoderAttempt(BspVideoCodec.HEVC, HEVC_PROFILE_MAIN, 0x1000, false, 34)
        assertTrue("automático (18) -> 50 Mbps: 4.1 não comporta", p.needsHigherLevel(hevc41, null, 1920, 1080, 60, 50_000_000))
        assertFalse("-> 20 Mbps: ainda cabe no 4.1", p.needsHigherLevel(hevc41, null, 1920, 1080, 60, 20_000_000))
        assertFalse("descer nunca reinicia", p.needsHigherLevel(hevc41, null, 1920, 1080, 60, 10_000_000))
        // já no maior nível declarado: reiniciar não mudaria nada
        val hevc51 = BspEncoderAttempt(BspVideoCodec.HEVC, HEVC_PROFILE_MAIN, 0x10000, false)
        assertFalse(p.needsHigherLevel(hevc51, listOf(BspProfileLevel(HEVC_PROFILE_MAIN, 0x10000)), 1920, 1080, 60, 50_000_000))
        // nível escolhido pelo encoder (tentativa "padrão"): não há o que comparar
        assertFalse(p.needsHigherLevel(BspEncoderAttempt(BspVideoCodec.HEVC, null, null, false), null, 1920, 1080, 60, 50_000_000))
        // H.264 High 1080p60 em 4.2 comporta 62,5 Mbps: 50 não reinicia
        assertFalse(p.needsHigherLevel(BspEncoderAttempt(BspVideoCodec.H264, AVC_PROFILE_HIGH, 0x2000, false), null, 1920, 1080, 60, 50_000_000))
    }

    @Test
    fun aHevcLevelDeclaredOnlyInTheHighTierIsUsedAsBeforeAndNamedInTheLabel() {
        // HEVCHighTierLevel51 (0x20000) como maior declarado e o modo pede 5.2: o teto é o declarado, como antes da 0.4
        val list = BspEncoderPlanner.attempts(BspVideoCodec.HEVC, listOf(BspProfileLevel(HEVC_PROFILE_MAIN, 0x20000)), 1920, 1080, 60, 50_000_000)
        assertEquals(0x20000, list[0].level)
        assertEquals("Main 5.1 tier High VBR", BspEncoderPlanner.describe(list[0]))
        // nível pedido abaixo do declarado (High 4.1 = 0x2000 > Main 4 = 0x400): segue o calculado
        assertEquals(0x400, BspEncoderPlanner.attempts(BspVideoCodec.HEVC, listOf(BspProfileLevel(HEVC_PROFILE_MAIN, 0x2000)), 1920, 1080, 30, 12_000_000)[0].level)
    }

    @Test
    fun undeclaredProfileIsSkippedAndTheLevelIsCappedToTheDeclaredMaximum() {
        val mainOnly = listOf(BspProfileLevel(AVC_PROFILE_MAIN, 0x800), BspProfileLevel(AVC_PROFILE_MAIN, 0x1000))
        val list = BspEncoderPlanner.attempts(BspVideoCodec.H264, mainOnly, 1920, 1080, 60, 18_000_000)
        assertEquals(BspEncoderAttempt(BspVideoCodec.H264, AVC_PROFILE_MAIN, 0x1000, false), list[0])
        assertEquals(4, list.size)
    }

    @Test
    fun hevcTriesMainThenTheEncoderDefault() {
        val list = BspEncoderPlanner.attempts(BspVideoCodec.HEVC, listOf(BspProfileLevel(HEVC_PROFILE_MAIN, 0x10000)), 1920, 1080, 60, 18_000_000)
        assertEquals(BspEncoderAttempt(BspVideoCodec.HEVC, HEVC_PROFILE_MAIN, 0x1000, false), list[0])
        assertEquals("Main 4.1 VBR", BspEncoderPlanner.describe(list[0]))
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
        assertEquals("HEVC 35 Mbps: 5.1", 0x10000, p.levelFor(BspVideoCodec.HEVC, HEVC_PROFILE_MAIN, 1920, 1080, 60, 35_000_000))
        assertEquals("HEVC 50 Mbps: 5.2", 0x40000, p.levelFor(BspVideoCodec.HEVC, HEVC_PROFILE_MAIN, 1920, 1080, 60, 50_000_000))
        assertEquals("H.264 High 1080p60 50 Mbps: 4.2", 0x2000, p.levelFor(BspVideoCodec.H264, AVC_PROFILE_HIGH, 1920, 1080, 60, 50_000_000))
        assertEquals("H.264 Main 1080p60 50 Mbps: 4.2 (MaxBR 50)", 0x2000, p.levelFor(BspVideoCodec.H264, AVC_PROFILE_MAIN, 1920, 1080, 60, 50_000_000))
    }
}
