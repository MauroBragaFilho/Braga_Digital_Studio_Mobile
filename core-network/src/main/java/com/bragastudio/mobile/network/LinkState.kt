package com.bragastudio.mobile.network

import kotlinx.serialization.Serializable

/**
 * Estado publicado a ~2 Hz no WebSocket `/ws/link`. Os padrões representam "sem dado"
 * (o [MetadataCollector] preenche com a telemetria real); precisam ser serializados
 * sempre — ver [LinkJson].
 */
@Serializable
data class LinkState(
    val deviceName: String = "BDSM Device",
    val batteryLevel: Int = 0,
    val isCharging: Boolean = false,
    val captureSource: String = "--",
    val cameraLens: String = "--",
    val fps: Int = 0,
    val microphone: String = "--",
    val isRecording: Boolean = false,
    /** Nome do stream NDI; nulo = NDI desligado. */
    val ndiStreamName: String? = null,
    /**
     * Nome da fonte BSP (o `nome` de `BDSM (nome)` anunciado em `_bsp._tcp`); nulo = BSP desligado. Diz ao
     * dock do OBS que o celular está disponível pelo BSP e alimenta o tally automático das fontes BSP,
     * sem depender do NDI.
     */
    val bspStreamName: String? = null,
    /** "OFF", "PREVIEW" ou "PROGRAM" (nome de [TallyState]). */
    val tally: String = TallyState.OFF.name,
    /** Intensidade do sinal Wi-Fi em barras (0..4); nulo = fora do Wi-Fi ou indisponível. */
    val wifiLevel: Int? = null,
    /** RSSI do Wi-Fi em dBm (-127..0); nulo = indisponível. É sinal de rádio, não velocidade nem latência. */
    val wifiRssiDbm: Int? = null,
)
