package com.bragastudio.mobile.coremedia.bsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Controlador de bitrate adaptativo (seção 7 e 0.2 item 7) com séries sintéticas de REPORTs. */
class BspBitrateControllerTest {

    private var now = 0L
    private val ceiling = 10_000_000
    private val floor = 2_000_000
    private val ctl = BspBitrateController(ceiling, floor) { now }

    private fun report(loss: Int = 0, grad: Int = 0, buffer: Int = 100, kbps: Int = 8_000) = BspFeedbackMessage.Report(
        tsMs = now,
        highestSeqVideo = 0,
        lossFracVideo = loss,
        jitterMs = 2,
        delayGradientUs = grad,
        bufferMs = buffer,
        recvKbps = kbps,
        lossFracAudio = 0,
    )

    /** Avança o relógio e entrega o REPORT da sessão [session]. */
    private fun at(tMs: Long, session: Int = 1, r: () -> BspFeedbackMessage.Report = { report() }): Boolean {
        now = tMs
        return ctl.onReport(session, r())
    }

    @Test
    fun floorIsTwoMbpsAt1080pProportionalToAreaWithAOneMbpsMinimum() {
        assertEquals(2_000_000, BspBitrateController.floorBpsFor(1920, 1080))
        assertEquals(8_000_000, BspBitrateController.floorBpsFor(3840, 2160))
        assertEquals("720p daria 0,89 Mbps", 1_000_000, BspBitrateController.floorBpsFor(1280, 720))
        assertEquals(1_000_000, BspBitrateController.floorBpsFor(640, 480))
        assertEquals(ceiling, ctl.bitrateBps)
        assertEquals(ceiling, ctl.ceilingBps)
    }

    @Test
    fun lossAbove5PercentReduces() {
        assertFalse("12/255 = 4,7%: não reduz", at(0) { report(loss = 12) })
        assertTrue("13/255 = 5,1%: reduz", at(250) { report(loss = 13) })
        assertEquals(8_500_000, ctl.bitrateBps)
    }

    @Test
    fun positiveDelayGradientReducesOnlyOnTheSecondReportInARow() {
        assertFalse(at(0) { report(grad = 1_500) })
        assertFalse("não seguidos", at(250) { report(grad = 0) })
        assertFalse(at(500) { report(grad = 1_500) })
        assertTrue("2º seguido", at(750) { report(grad = 2_000) })
        assertEquals(8_500_000, ctl.bitrateBps)
    }

    @Test
    fun receiverBufferBelow20msReducesOnlyOnTheSecondReportInARow() {
        assertFalse(at(0) { report(buffer = 20) })
        assertFalse("1º abaixo de 20 ms: comum no preset de 40 ms", at(250) { report(buffer = 19) })
        assertFalse("não seguidos", at(500) { report(buffer = 40) })
        assertFalse(at(750) { report(buffer = 12) })
        assertTrue("2º seguido", at(1_000) { report(buffer = 15) })
        assertEquals(8_500_000, ctl.bitrateBps)
    }

    @Test
    fun lowBufferWithRealLossReducesAtOnce() {
        assertTrue("buffer baixo + perda (mesmo < 5%)", at(0) { report(buffer = 10, loss = 1) })
        assertEquals(8_500_000, ctl.bitrateBps)
    }

    @Test
    fun lowBufferIsNeverACleanReport() {
        assertTrue(at(0) { report(loss = 50) })
        // buffer baixo isolado, alternado com normal: não reduz, mas zera a contagem de limpos
        var t = 0L
        for (i in 1..20) {
            t += 250
            assertFalse("t=$t", at(t) { report(buffer = if (i % 2 == 0) 10 else 100) })
        }
        assertEquals(8_500_000, ctl.bitrateBps)
    }

    @Test
    fun configuredBitrateChangesTheCeilingAndJumpsToIt() {
        assertTrue(at(0) { report(loss = 50) })
        assertEquals(8_500_000, ctl.bitrateBps)
        assertTrue("o usuário subiu para 20 Mbps", ctl.setConfiguredBps(20_000_000))
        assertEquals(20_000_000, ctl.ceilingBps)
        assertEquals(20_000_000, ctl.bitrateBps)
        assertFalse("mesmo valor", ctl.setConfiguredBps(20_000_000))
        assertTrue(ctl.onThermalStatus(BspBitrateController.THERMAL_MODERATE))
        assertEquals(14_000_000, ctl.bitrateBps)
        assertTrue("com o aquecimento o teto novo também é reduzido", ctl.setConfiguredBps(10_000_000))
        assertEquals(7_000_000, ctl.ceilingBps)
        assertEquals(7_000_000, ctl.bitrateBps)
        assertFalse(ctl.setConfiguredBps(0))
        assertEquals("o piso nunca passa do teto", floor, ctl.floorBps)
        assertTrue(ctl.setConfiguredBps(1_500_000))
        assertEquals(1_500_000, ctl.floorBps)
        assertEquals(1_500_000, ctl.bitrateBps)
    }

    @Test
    fun increasesAfter12CleanReportsUpToTheCeiling() {
        assertTrue(at(0) { report(loss = 50) })
        assertEquals(8_500_000, ctl.bitrateBps)
        for (i in 1..11) assertFalse("limpo nº $i", at(i * 250L))
        assertTrue("12º limpo", at(12 * 250L))
        assertEquals(8_925_000, ctl.bitrateBps)
        // a contagem segue: com o canal limpo sobe de novo 1 s depois (limite de 1 mudança/s)
        assertFalse(at(3_250))
        assertTrue(at(4_000))
        assertEquals(9_371_250, ctl.bitrateBps)
        var t = 4_000L
        while (t < 20_000) {
            t += 250
            at(t)
        }
        assertEquals("nunca passa do teto", ceiling, ctl.bitrateBps)
        // uma perda pequena (não reduz) ou um gradiente positivo isolado zeram a contagem de limpos
        assertTrue(at(21_000) { report(loss = 50) })
        for (i in 1..6) at(21_000 + i * 250L)
        at(22_750) { report(loss = 1) }
        for (i in 1..11) assertFalse(at(22_750 + i * 250L))
        assertTrue(at(22_750 + 12 * 250L))
    }

    @Test
    fun atMostOneChangePerSecond() {
        assertTrue(at(0) { report(loss = 100) })
        assertFalse(at(250) { report(loss = 100) })
        assertFalse(at(500) { report(loss = 100) })
        assertFalse(at(999) { report(loss = 100) })
        assertTrue(at(1_000) { report(loss = 100) })
        assertEquals(7_225_000, ctl.bitrateBps)
        assertEquals(2, ctl.changes)
    }

    @Test
    fun neverGoesBelowTheFloor() {
        var t = 0L
        repeat(30) {
            at(t) { report(loss = 255) }
            t += 1_000
        }
        assertEquals(floor, ctl.bitrateBps)
        assertFalse("no piso não há mais mudança", at(t) { report(loss = 255) })
    }

    @Test
    fun thermalModerateAndSevereLowerTheCeilingAndPullTheBitrateDown() {
        assertFalse("LIGHT não muda", ctl.onThermalStatus(1))
        assertTrue(ctl.onThermalStatus(BspBitrateController.THERMAL_MODERATE))
        assertEquals(7_000_000, ctl.ceilingBps)
        assertEquals(7_000_000, ctl.bitrateBps)
        assertTrue(ctl.onThermalStatus(BspBitrateController.THERMAL_SEVERE))
        assertEquals(5_000_000, ctl.bitrateBps)
        assertFalse("CRITICAL = mesmo teto do SEVERE", ctl.onThermalStatus(4))
        assertEquals(5_000_000, ctl.ceilingBps)
        // esfriou: o teto volta, mas o bitrate só sobe pelos REPORTs limpos
        assertFalse(ctl.onThermalStatus(0))
        assertEquals(ceiling, ctl.ceilingBps)
        assertEquals(5_000_000, ctl.bitrateBps)
        var t = 1_000L
        while (t < 6_000) {
            t += 250
            at(t)
        }
        assertTrue(ctl.bitrateBps > 5_000_000)
        assertFalse("redução térmica não conta para o IDR", ctl.consumeKeyframeRequest())
    }

    @Test
    fun thermalCeilingAboveTheCurrentBitrateDoesNotChangeIt() {
        var t = 0L
        repeat(4) {
            at(t) { report(loss = 255) }
            t += 1_000
        }
        val reduced = ctl.bitrateBps
        assertTrue(reduced < 7_000_000)
        assertFalse(ctl.onThermalStatus(BspBitrateController.THERMAL_MODERATE))
        assertEquals(reduced, ctl.bitrateBps)
    }

    @Test
    fun reductionAbove30PercentWithin5sAsksForOneKeyframe() {
        assertTrue(at(0) { report(loss = 100) })
        assertFalse(ctl.consumeKeyframeRequest())
        assertTrue(at(1_000) { report(loss = 100) })
        assertFalse("27,75%: ainda não", ctl.consumeKeyframeRequest())
        assertTrue(at(2_000) { report(loss = 100) })
        assertTrue("38,6% em 2 s: IDR", ctl.consumeKeyframeRequest())
        assertFalse("consumido", ctl.consumeKeyframeRequest())
        // a contagem recomeça depois do pedido
        assertTrue(at(3_000) { report(loss = 100) })
        assertFalse(ctl.consumeKeyframeRequest())
    }

    @Test
    fun reductionsSpreadOverMoreThan5sDoNotAskForAKeyframe() {
        for (t in longArrayOf(0, 3_000, 6_000, 9_000, 12_000)) {
            assertTrue(at(t) { report(loss = 100) })
            assertFalse("t=$t", ctl.consumeKeyframeRequest())
        }
    }

    @Test
    fun anySessionCanReduceButIncreaseNeedsEveryActiveSession() {
        // sessão 2 limpa, sessão 1 com perda: reduz
        at(0, session = 2)
        assertTrue(at(100, session = 1) { report(loss = 40) })
        // as duas limpas a cada 250 ms; a 1 só completa 12 limpos depois
        var t = 100L
        var increased = false
        for (i in 1..11) {
            t += 250
            assertFalse(at(t, session = 2))
            assertFalse("a sessão 1 ainda não permite (i=$i)", at(t + 10, session = 1))
        }
        t += 250
        increased = at(t, session = 2) || increased
        increased = at(t + 10, session = 1) || increased
        assertTrue("12 limpos nas duas: aumenta", increased)
    }

    @Test
    fun aSessionThatStopsReportingStopsBlockingTheIncrease() {
        assertTrue(at(0, session = 1) { report(loss = 40) })
        var t = 0L
        var increased = false
        repeat(12) {
            t += 250
            increased = at(t, session = 1) || increased
            // 1/255: não reduz, mas também não é "limpo"
            increased = at(t + 5, session = 2) { report(loss = 1) } || increased
        }
        assertFalse("a sessão 2 (sem 12 limpos) impede o aumento", increased)
        // a sessão 2 para de mandar REPORT (último em 3005); a 1 segue limpa a cada 250 ms
        var firstIncrease = -1L
        while (t < 6_000) {
            t += 250
            if (at(t, session = 1) && firstIncrease < 0) firstIncrease = t
        }
        assertEquals("só quando a sessão 2 passa de 2 s sem REPORT válido", 5_250L, firstIncrease)
    }

    @Test
    fun aClosedSessionStopsCounting() {
        assertTrue(at(0, session = 1) { report(loss = 40) })
        var t = 0L
        repeat(12) {
            t += 250
            at(t, session = 2) { report(loss = 1) }
            assertFalse(at(t + 5, session = 1))
        }
        ctl.removeSession(2)
        assertTrue(at(t + 250, session = 1))
    }

    @Test
    fun reportsWithoutMediaAreIgnored() {
        assertFalse("pausada: perda total sem mídia não reduz", at(0) { report(loss = 255, buffer = 0, kbps = 0) })
        assertEquals(ceiling, ctl.bitrateBps)
        assertTrue(at(250) { report(loss = 40) })
        for (i in 1..11) {
            at(250 + i * 250L)
            if (i == 5) assertFalse("ignorado: não zera nem conta", at(250 + i * 250L + 100) { report(loss = 255, grad = 5_000, kbps = 0) })
        }
        assertTrue("12º limpo válido", at(250 + 12 * 250L))
    }
}
