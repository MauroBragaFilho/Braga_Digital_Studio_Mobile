package com.bragastudio.mobile.coremedia.domain

/**
 * Regras puras do ciclo de vida da fonte BSP no [MediaGraph]: o que fazer quando as preferências ou o fps
 * da câmera mudam. Sem estado e sem efeitos: o MediaGraph lê o estado e aplica a decisão sempre com o
 * `bspLifecycleMutex` tomado.
 */
object BspLifecyclePolicy {

    /** O que as preferências do BSP pedem agora. */
    enum class SettingsAction {
        START,
        STOP,
        NONE,
        RESTART_NAME,
        RESTART_CODEC,
        RESTART_MAX,
        APPLY,
        ;

        /** Derruba a fonte atual (parada ou reinício): outro reinício antes deste seria desperdício. */
        val replacesSource: Boolean
            get() = this == STOP || this == RESTART_NAME || this == RESTART_CODEC || this == RESTART_MAX
    }

    /**
     * Uma mudança por vez, nesta ordem: ligar, desligar, nome, codec, máximo que pede outro encoder (teto de
     * QP ou nível); o resto (máximo dentro do nível, flags) vale na hora, sem reiniciar.
     */
    fun settingsAction(
        enabled: Boolean,
        active: Boolean,
        nameChanged: Boolean,
        codecChanged: Boolean,
        maxNeedsRestart: Boolean,
    ): SettingsAction = when {
        enabled && !active -> SettingsAction.START
        !enabled -> if (active) SettingsAction.STOP else SettingsAction.NONE
        nameChanged -> SettingsAction.RESTART_NAME
        codecChanged -> SettingsAction.RESTART_CODEC
        maxNeedsRestart -> SettingsAction.RESTART_MAX
        else -> SettingsAction.APPLY
    }

    /**
     * Referência de fps da partida do BSP: o fps configurado naquele momento e se a câmera já informava o
     * fps dela ([measured]); sem isso a partida usou o configurado, que é só um palpite.
     */
    data class FpsReference(val configured: Int, val measured: Boolean)

    sealed interface FpsDecision {
        data object Restart : FpsDecision

        /** Não reinicia; [reference] é a referência a guardar (pode ter sido atualizada). */
        data class Keep(val reference: FpsReference) : FpsDecision
    }

    /**
     * O fps da câmera mudou com o BSP no ar (já assentado). [deviceFps] é o que o dispositivo informa (0 = não
     * informa: sessão fechada, UVC, Sony); o efetivo é ele ou o [configured]. [activeFps] é o do encoder.
     *
     * Reinicia só quando o encoder está num fps diferente do efetivo E a diferença tem dono:
     * - o usuário trocou o fps configurado desde a partida;
     * - a partida usou um palpite (a câmera não informava) e agora a câmera mede outro valor;
     * - a câmera chegou ao fps escolhido e o encoder ficou para trás (partida com o HAL limitando).
     *
     * Mudança só do efetivo, com o mesmo configurado e a câmera medindo (exposição manual longa), não derruba
     * os receptores; nem a sessão que fechou (sem quadros, nada a corrigir). Depois de no máximo um reinício
     * por troca o encoder converge para o fps configurado, então ajustes de obturador não ficam reiniciando.
     */
    fun fpsDecision(deviceFps: Int, configured: Int, activeFps: Int, start: FpsReference): FpsDecision {
        val measuring = deviceFps > 0
        val effective = FpsResolver.effective(deviceFps, configured)
        return when {
            effective == activeFps -> FpsDecision.Keep(FpsReference(configured, start.measured || measuring))
            configured != start.configured -> FpsDecision.Restart
            measuring && !start.measured -> FpsDecision.Restart
            measuring && effective == configured -> FpsDecision.Restart
            else -> FpsDecision.Keep(start)
        }
    }
}
