package com.bragastudio.mobile.coremedia.domain

import com.bragastudio.mobile.coremedia.domain.BspLifecyclePolicy.FpsDecision
import com.bragastudio.mobile.coremedia.domain.BspLifecyclePolicy.FpsReference
import com.bragastudio.mobile.coremedia.domain.BspLifecyclePolicy.SettingsAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BspLifecyclePolicyTest {

    private fun settings(
        enabled: Boolean = true,
        active: Boolean = true,
        name: Boolean = false,
        codec: Boolean = false,
        max: Boolean = false,
    ) = BspLifecyclePolicy.settingsAction(enabled, active, name, codec, max)

    @Test
    fun ligarComAFonteParadaSobeMesmoComOutrasMudancas() {
        assertEquals(SettingsAction.START, settings(active = false, name = true, codec = true, max = true))
    }

    @Test
    fun desligarSoParaSeEstiverNoAr() {
        assertEquals(SettingsAction.STOP, settings(enabled = false))
        assertEquals(SettingsAction.NONE, settings(enabled = false, active = false))
    }

    @Test
    fun umaMudancaPorVezNaOrdemNomeCodecMaximo() {
        assertEquals(SettingsAction.RESTART_NAME, settings(name = true, codec = true, max = true))
        assertEquals(SettingsAction.RESTART_CODEC, settings(codec = true, max = true))
        assertEquals(SettingsAction.RESTART_MAX, settings(max = true))
        assertEquals(SettingsAction.APPLY, settings())
    }

    @Test
    fun soPararOuReiniciarSubstituemAFonte() {
        val replaces = SettingsAction.entries.filter { it.replacesSource }.toSet()
        assertEquals(
            setOf(SettingsAction.STOP, SettingsAction.RESTART_NAME, SettingsAction.RESTART_CODEC, SettingsAction.RESTART_MAX),
            replaces,
        )
        assertFalse(SettingsAction.START.replacesSource)
        assertFalse(SettingsAction.APPLY.replacesSource)
    }

    private val measured30 = FpsReference(configured = 30, measured = true)
    private val measured60 = FpsReference(configured = 60, measured = true)

    @Test
    fun trocaDoUsuarioReiniciaMesmoDepoisDeUmReinicioQueLeuOFpsVelho() {
        // vale também para a partida em andamento que leu 30 enquanto o usuário escolhia 60: com a trava, a
        // decisão vem depois dela e vê o encoder em 30 com o configurado novo (antes o evento era descartado)
        assertEquals(FpsDecision.Restart, BspLifecyclePolicy.fpsDecision(deviceFps = 60, configured = 60, activeFps = 30, start = measured30))
    }

    @Test
    fun encoderJaNoFpsNovoNaoReiniciaDeNovo() {
        // outro reinício (codec, nome) já subiu em 60: o evento de fps que esperava a trava só registra
        val decision = BspLifecyclePolicy.fpsDecision(deviceFps = 60, configured = 60, activeFps = 60, start = measured30)
        assertEquals(FpsDecision.Keep(measured60), decision)
    }

    @Test
    fun exposicaoManualLongaNaoDerrubaOsReceptores() {
        val decision = BspLifecyclePolicy.fpsDecision(deviceFps = 25, configured = 60, activeFps = 60, start = measured60)
        assertEquals(FpsDecision.Keep(measured60), decision)
    }

    @Test
    fun partidaComPalpiteReiniciaQuandoACameraMedeOutroValor() {
        // BSP ligado com o Monitor fechado (sem fps da câmera): usou o configurado (60); a câmera abre em 30
        val guess = FpsReference(configured = 60, measured = false)
        assertEquals(FpsDecision.Restart, BspLifecyclePolicy.fpsDecision(deviceFps = 30, configured = 60, activeFps = 60, start = guess))
    }

    @Test
    fun partidaComPalpiteConfirmadoPassaAMedirEDepoisIgnoraAExposicao() {
        val guess = FpsReference(configured = 60, measured = false)
        val confirmed = BspLifecyclePolicy.fpsDecision(deviceFps = 60, configured = 60, activeFps = 60, start = guess)
        assertEquals(FpsDecision.Keep(measured60), confirmed)
        val exposure = BspLifecyclePolicy.fpsDecision(deviceFps = 25, configured = 60, activeFps = 60, start = measured60)
        assertEquals(FpsDecision.Keep(measured60), exposure)
    }

    @Test
    fun halQueLimitouSoRegistraEReiniciaUmaVezQuandoACameraChegaAoEscolhido() {
        // usuário pediu 60, o HAL segurou em 30 (o encoder segue em 30): só registra o configurado
        val limited = BspLifecyclePolicy.fpsDecision(deviceFps = 30, configured = 60, activeFps = 30, start = measured30)
        assertEquals(FpsDecision.Keep(measured60), limited)
        // depois a câmera chega a 60: o encoder ficou para trás e reinicia uma vez
        assertEquals(FpsDecision.Restart, BspLifecyclePolicy.fpsDecision(deviceFps = 60, configured = 60, activeFps = 30, start = measured60))
        // com o encoder em 60, voltar a limitar pela exposição não reinicia mais
        assertEquals(
            FpsDecision.Keep(measured60),
            BspLifecyclePolicy.fpsDecision(deviceFps = 30, configured = 60, activeFps = 60, start = measured60),
        )
    }

    @Test
    fun sessaoQueFechouNaoReinicia() {
        // encoder em 30 medido (HAL limitou o pedido de 60); o Monitor fecha e a câmera para de informar
        val decision = BspLifecyclePolicy.fpsDecision(deviceFps = 0, configured = 60, activeFps = 30, start = measured60)
        assertTrue(decision is FpsDecision.Keep)
    }

    @Test
    fun fonteSemFpsProprioReiniciaSoComATrocaDoUsuario() {
        // UVC e Sony não informam fps: o efetivo é sempre o configurado
        val uvc = FpsReference(configured = 30, measured = false)
        assertEquals(FpsDecision.Restart, BspLifecyclePolicy.fpsDecision(deviceFps = 0, configured = 60, activeFps = 30, start = uvc))
        assertEquals(FpsDecision.Keep(uvc), BspLifecyclePolicy.fpsDecision(deviceFps = 0, configured = 30, activeFps = 30, start = uvc))
    }
}
