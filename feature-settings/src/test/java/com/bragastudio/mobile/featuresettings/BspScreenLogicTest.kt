package com.bragastudio.mobile.featuresettings

import com.bragastudio.mobile.core.domain.BSP_BITRATE_AUTO
import com.bragastudio.mobile.core.domain.BSP_CODEC_H264
import com.bragastudio.mobile.core.domain.BSP_CODEC_HEVC
import com.bragastudio.mobile.coremedia.domain.BspStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BspScreenLogicTest {

    @Test
    fun offWhenNotEnabledRegardlessOfTheRest() {
        assertEquals(BspScreenPhase.OFF, BspScreenLogic.phase(enabled = false, active = false, failed = false, receiversStreaming = 0, captureFlowing = false))
        assertEquals(BspScreenPhase.OFF, BspScreenLogic.phase(enabled = false, active = true, failed = true, receiversStreaming = 2, captureFlowing = true))
    }

    @Test
    fun startingUntilTheSourceIsUpThenErrorIfItFails() {
        assertEquals(BspScreenPhase.STARTING, BspScreenLogic.phase(true, active = false, failed = false, receiversStreaming = 0, captureFlowing = false))
        assertEquals(BspScreenPhase.ERROR, BspScreenLogic.phase(true, active = false, failed = true, receiversStreaming = 0, captureFlowing = false))
    }

    @Test
    fun activeSourceWaitsForAReceiverThenForTheMonitorThenStreams() {
        assertEquals(BspScreenPhase.WAITING_RECEIVER, BspScreenLogic.phase(true, true, false, receiversStreaming = 0, captureFlowing = true))
        assertEquals(BspScreenPhase.WAITING_RECEIVER, BspScreenLogic.phase(true, true, false, receiversStreaming = 0, captureFlowing = false))
        assertEquals(BspScreenPhase.WAITING_MONITOR, BspScreenLogic.phase(true, true, false, receiversStreaming = 1, captureFlowing = false))
        assertEquals(BspScreenPhase.STREAMING, BspScreenLogic.phase(true, true, false, receiversStreaming = 1, captureFlowing = true))
        assertEquals(BspScreenPhase.STREAMING, BspScreenLogic.phase(true, true, false, receiversStreaming = 2, captureFlowing = true))
    }

    @Test
    fun activeBeatsAStaleFailure() {
        assertEquals(BspScreenPhase.WAITING_RECEIVER, BspScreenLogic.phase(true, active = true, failed = true, receiversStreaming = 0, captureFlowing = false))
    }

    @Test
    fun metricFormatting() {
        assertEquals("--", BspScreenLogic.formatBitrate(0f))
        assertEquals("9.8 Mbps", BspScreenLogic.formatBitrate(9.83f))
        assertEquals("--", BspScreenLogic.formatRtt(0))
        assertEquals("12 ms", BspScreenLogic.formatRtt(12))
        assertEquals("--", BspScreenLogic.formatFps(0))
        assertEquals("30 fps", BspScreenLogic.formatFps(30))
        assertEquals("1.5%", BspScreenLogic.formatLoss(1.52f))
        assertEquals("0.0%", BspScreenLogic.formatLoss(0f))
    }

    @Test
    fun readableErrorTrimsAndCapsLongMessages() {
        assertNull(BspScreenLogic.readableError(null))
        assertNull(BspScreenLogic.readableError("   "))
        assertEquals("Falha", BspScreenLogic.readableError("  Falha "))
        val long = BspScreenLogic.readableError("x".repeat(500))!!
        assertTrue(long.length <= 140)
        assertTrue(long.endsWith("…"))
    }

    // ---- Fase 3: métricas da Fase 2 e nome próprio da fonte ----

    @Test
    fun videoBitrateShowsKbpsBelowOneMbpsAndMbpsAbove() {
        assertEquals("--", BspScreenLogic.formatKbps(0))
        assertEquals("900 kbps", BspScreenLogic.formatKbps(900))
        assertEquals("1.0 Mbps", BspScreenLogic.formatKbps(1000))
        assertEquals("8.5 Mbps", BspScreenLogic.formatKbps(8500))
    }

    @Test
    fun fecIsActiveWhenAnySessionHasIt() {
        assertFalse(BspScreenLogic.fecActive(BspStats()))
        assertTrue(BspScreenLogic.fecActive(BspStats(fecSessions = 1)))
    }

    @Test
    fun liveMetricsOnlyWhileStreaming() {
        BspScreenPhase.entries.forEach { phase ->
            assertEquals(phase == BspScreenPhase.STREAMING, BspScreenLogic.showsLiveMetrics(phase))
        }
    }

    @Test
    fun renameIsANoOpWhenTheSanitizedNameIsTheSame() {
        assertFalse(BspScreenLogic.nameChanged("Camera Palco", current = "Camera Palco", deviceName = "Galaxy A51"))
        assertFalse(BspScreenLogic.nameChanged("  Camera Palco  ", current = "Camera Palco", deviceName = "Galaxy A51"))
        // vazio volta ao nome do aparelho: só muda se o atual for outro
        assertFalse(BspScreenLogic.nameChanged("", current = "Galaxy A51", deviceName = "Galaxy A51"))
        assertTrue(BspScreenLogic.nameChanged("", current = "Camera Palco", deviceName = "Galaxy A51"))
        assertTrue(BspScreenLogic.nameChanged("Camera 2", current = "Camera Palco", deviceName = "Galaxy A51"))
    }

    @Test
    fun qualityOptionsAreAutomaticThenTenToFiftyMbps() {
        // 35 e 50 são para LAN 5 GHz/6E; o automático segue primeiro e inalterado
        assertEquals(listOf(BSP_BITRATE_AUTO, 10, 15, 20, 25, 35, 50), BspScreenLogic.bitrateOptions)
    }

    @Test
    fun hevcIsTheDefaultOnlyWithHardwareSupport() {
        assertEquals(listOf(BSP_CODEC_HEVC, BSP_CODEC_H264), BspScreenLogic.codecOptions)
        assertEquals(BSP_CODEC_HEVC, BspScreenLogic.effectiveCodec(BSP_CODEC_HEVC, hevcSupported = true))
        assertEquals(BSP_CODEC_H264, BspScreenLogic.effectiveCodec(BSP_CODEC_HEVC, hevcSupported = false))
        assertEquals(BSP_CODEC_H264, BspScreenLogic.effectiveCodec(BSP_CODEC_H264, hevcSupported = true))
        assertTrue(BspScreenLogic.codecFallsBack(BSP_CODEC_HEVC, hevcSupported = false))
        assertFalse(BspScreenLogic.codecFallsBack(BSP_CODEC_HEVC, hevcSupported = true))
        assertFalse(BspScreenLogic.codecFallsBack(BSP_CODEC_H264, hevcSupported = false))
    }
}
