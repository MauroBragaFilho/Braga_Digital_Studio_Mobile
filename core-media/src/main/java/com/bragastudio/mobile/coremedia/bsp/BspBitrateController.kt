package com.bragastudio.mobile.coremedia.bsp

/**
 * Controlador de bitrate adaptativo da fonte (`.docs/BSP_ESPECIFICACAO.md`, seção 7 e 0.2 item 7).
 * Puro e testável: o relógio é injetado e a saída é [bitrateBps] (o chamador aplica no codificador).
 *
 * - **Piso** [floorBps]: 2 Mbps a 1080p, proporcional à área, mínimo de 1 Mbps ([floorBpsFor]).
 * - **Teto**: o bitrate configurado ([configuredBps], o máximo da tela ou o automático por resolução e
 *   fps) vezes o fator térmico: `MODERATE` × 0,7, `SEVERE` ou pior × 0,5 ([onThermalStatus]). Se o teto
 *   cair abaixo do atual, o atual desce na hora. [setConfiguredBps] troca o máximo com a fonte no ar.
 * - **Redução** (× 0,85, sem passar do piso) se um REPORT trouxer `lossFracV > 5%` (>= 13/255), ou
 *   `delayGradUs > 0` pela 2ª vez seguida, ou `bufferMs < 20` pela 2ª vez seguida (um buffer baixo
 *   isolado no preset de 40 ms é comum e não indica congestionamento; com perda no mesmo REPORT, vale
 *   já no 1º). Reduz se QUALQUER sessão pedir.
 * - **Aumento** (× 1,05, sem passar do teto) quando TODAS as sessões ativas têm 12 REPORTs seguidos com
 *   `lossFracV == 0`, `delayGradUs <= 0` e `bufferMs >= 20` (e sem pedido de redução). A contagem não
 *   zera depois de um aumento: com o canal limpo, sobe 5% por segundo (limite abaixo).
 * - No máximo **1 mudança por segundo** (a térmica também conta, mas nunca espera).
 * - Se as reduções por rede acumularem mais de 30% numa janela de 5 s, pede um IDR
 *   ([consumeKeyframeRequest]). Reduções térmicas não contam (não há perda a recuperar).
 * - REPORT com `recvKbps == 0` (sessão pausada, sem mídia) é ignorado. Uma sessão sem REPORT válido
 *   há mais de [STALE_MS] não impede o aumento (e, ao voltar, recomeça as contagens do zero).
 *
 * Thread-safe (métodos sincronizados): REPORTs vêm da thread de retorno, o térmico do laço de 500 ms.
 */
class BspBitrateController(
    configuredBps: Int,
    floorBps: Int,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    companion object {
        /** `lossFracV` a partir do qual reduz (> 5%: 13/255 = 5,1%). */
        const val LOSS_FRAC_DECREASE = 13
        const val MIN_BUFFER_MS = 20
        const val DELAY_GRAD_REPORTS = 2

        /** REPORTs seguidos com `bufferMs < 20` (sem perda) para reduzir. */
        const val LOW_BUFFER_REPORTS = 2
        const val CLEAN_REPORTS = 12
        const val DECREASE_FACTOR = 0.85
        const val INCREASE_FACTOR = 1.05
        const val MIN_CHANGE_INTERVAL_MS = 1_000L
        const val KEYFRAME_WINDOW_MS = 5_000L

        /** Fração restante abaixo da qual (redução acumulada > 30%) pede IDR. */
        const val KEYFRAME_REMAINING_FRACTION = 0.70
        const val STALE_MS = 2_000L

        /** Valores de `PowerManager.THERMAL_STATUS_*` (API 29+), repetidos aqui para a classe não depender do Android. */
        const val THERMAL_MODERATE = 2
        const val THERMAL_SEVERE = 3
        const val THERMAL_MODERATE_FACTOR = 0.7
        const val THERMAL_SEVERE_FACTOR = 0.5

        private const val FLOOR_1080P_BPS = 2_000_000L
        private const val MIN_FLOOR_BPS = 1_000_000L
        private const val NEVER = Long.MIN_VALUE
        private const val REDUCTION_HISTORY = 8

        /** Piso (0.2 item 7): 2 Mbps a 1080p, proporcional à área, mínimo de 1 Mbps. */
        fun floorBpsFor(width: Int, height: Int): Int {
            val scaled = FLOOR_1080P_BPS * width * height / (1920L * 1080L)
            return maxOf(scaled, MIN_FLOOR_BPS).toInt()
        }

        /** Fator do teto para o estado térmico de `PowerManager.currentThermalStatus`. */
        fun thermalFactor(status: Int): Double = when {
            status >= THERMAL_SEVERE -> THERMAL_SEVERE_FACTOR
            status >= THERMAL_MODERATE -> THERMAL_MODERATE_FACTOR
            else -> 1.0
        }
    }

    private class SessionState {
        var delayGradStreak = 0
        var lowBufferStreak = 0
        var cleanStreak = 0
        var lastValidMs = NEVER
    }

    private val requestedFloorBps = floorBps

    /** Máximo configurado (sem o fator térmico). */
    @get:Synchronized
    var configuredBps: Int = configuredBps
        private set

    /** Piso efetivo (nunca acima do configurado). */
    @get:Synchronized
    val floorBps: Int get() = minOf(requestedFloorBps, configuredBps)

    private val sessions = HashMap<Int, SessionState>()

    @get:Synchronized
    var ceilingBps: Int = configuredBps
        private set

    @get:Synchronized
    var bitrateBps: Int = configuredBps
        private set

    @get:Synchronized
    var thermalStatus = 0
        private set

    private var lastChangeMs = NEVER
    private var keyframeRequested = false

    // reduções por rede recentes (instante e fator), para a regra dos 30% em 5 s
    private val reductionAtMs = LongArray(REDUCTION_HISTORY)
    private val reductionFactor = DoubleArray(REDUCTION_HISTORY)
    private var reductionCount = 0
    private var reductionNext = 0

    /** Quantas mudanças de bitrate o controlador já fez (diagnóstico e testes). */
    @get:Synchronized
    var changes = 0
        private set

    /**
     * Aplica o REPORT da sessão [sessionId]. Devolve true se [bitrateBps] mudou (o chamador aplica no
     * codificador e confere [consumeKeyframeRequest]).
     */
    @Synchronized
    fun onReport(sessionId: Int, report: BspFeedbackMessage.Report): Boolean {
        if (report.recvKbps == 0) return false // sem mídia (pausada): não diz nada do canal
        val now = clockMs()
        val s = sessions.getOrPut(sessionId) { SessionState() }
        if (s.lastValidMs != NEVER && now - s.lastValidMs > STALE_MS) {
            s.delayGradStreak = 0
            s.lowBufferStreak = 0
            s.cleanStreak = 0
        }
        s.lastValidMs = now
        s.delayGradStreak = if (report.delayGradientUs > 0) s.delayGradStreak + 1 else 0
        val lowBuffer = report.bufferMs < MIN_BUFFER_MS
        s.lowBufferStreak = if (lowBuffer) s.lowBufferStreak + 1 else 0
        val wantsDecrease = report.lossFracVideo >= LOSS_FRAC_DECREASE ||
            s.delayGradStreak >= DELAY_GRAD_REPORTS ||
            (lowBuffer && (s.lowBufferStreak >= LOW_BUFFER_REPORTS || report.lossFracVideo > 0))
        s.cleanStreak = if (!wantsDecrease && !lowBuffer && report.lossFracVideo == 0 && report.delayGradientUs <= 0) s.cleanStreak + 1 else 0

        if (lastChangeMs != NEVER && now - lastChangeMs < MIN_CHANGE_INTERVAL_MS) return false
        if (wantsDecrease) return decrease(now)
        if (bitrateBps < ceilingBps && allSessionsAllowIncrease(now)) return increase(now)
        return false
    }

    /**
     * Novo máximo (o usuário trocou a qualidade com a fonte no ar). O bitrate vai direto ao novo teto
     * (com o fator térmico): é a escolha explícita do usuário; se a rede reclamar, os REPORTs descem
     * de novo. Devolve true se [bitrateBps] mudou.
     */
    @Synchronized
    fun setConfiguredBps(bps: Int): Boolean {
        if (bps <= 0 || bps == configuredBps) return false
        configuredBps = bps
        ceilingBps = maxOf(floorBps, (configuredBps * thermalFactor(thermalStatus)).toInt())
        if (bitrateBps == ceilingBps) return false
        bitrateBps = ceilingBps
        lastChangeMs = clockMs()
        changes++
        return true
    }

    /** Estado térmico de `PowerManager.currentThermalStatus` (0 sem API 29). Devolve true se [bitrateBps] mudou. */
    @Synchronized
    fun onThermalStatus(status: Int): Boolean {
        thermalStatus = status
        val ceiling = maxOf(floorBps, (configuredBps * thermalFactor(status)).toInt())
        if (ceiling == ceilingBps) return false
        ceilingBps = ceiling
        if (bitrateBps <= ceiling) return false
        bitrateBps = ceiling
        lastChangeMs = clockMs()
        changes++
        return true
    }

    /** A sessão terminou: deixa de contar para o aumento. */
    @Synchronized
    fun removeSession(sessionId: Int) {
        sessions.remove(sessionId)
    }

    /** true (e zera) se as reduções passaram de 30% em 5 s: o chamador pede um IDR (limitado a 1 por 500 ms). */
    @Synchronized
    fun consumeKeyframeRequest(): Boolean {
        val r = keyframeRequested
        keyframeRequested = false
        return r
    }

    private fun allSessionsAllowIncrease(now: Long): Boolean {
        var any = false
        for (s in sessions.values) {
            if (s.lastValidMs == NEVER || now - s.lastValidMs > STALE_MS) continue
            if (s.cleanStreak < CLEAN_REPORTS) return false
            any = true
        }
        return any
    }

    private fun decrease(now: Long): Boolean {
        val next = maxOf(floorBps, (bitrateBps * DECREASE_FACTOR).toInt())
        if (next >= bitrateBps) return false
        val factor = next.toDouble() / bitrateBps
        bitrateBps = next
        lastChangeMs = now
        changes++
        recordReduction(now, factor)
        return true
    }

    private fun increase(now: Long): Boolean {
        val next = minOf(ceilingBps, (bitrateBps * INCREASE_FACTOR).toInt())
        if (next <= bitrateBps) return false
        bitrateBps = next
        lastChangeMs = now
        changes++
        return true
    }

    /** Guarda a redução e, se as da janela de 5 s somarem mais de 30%, pede IDR e recomeça a contagem. */
    private fun recordReduction(now: Long, factor: Double) {
        reductionAtMs[reductionNext] = now
        reductionFactor[reductionNext] = factor
        reductionNext = (reductionNext + 1) % REDUCTION_HISTORY
        if (reductionCount < REDUCTION_HISTORY) reductionCount++
        var remaining = 1.0
        for (i in 0 until reductionCount) {
            if (now - reductionAtMs[i] < KEYFRAME_WINDOW_MS) remaining *= reductionFactor[i]
        }
        if (remaining < KEYFRAME_REMAINING_FRACTION) {
            keyframeRequested = true
            reductionCount = 0
            reductionNext = 0
        }
    }
}
