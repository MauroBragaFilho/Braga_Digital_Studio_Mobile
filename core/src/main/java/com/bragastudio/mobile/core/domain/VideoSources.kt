package com.bragastudio.mobile.core.domain

/**
 * Interruptor ÚNICO dos recursos opcionais de captura. Para religar a fonte "Sony Camera (Wi-Fi)"
 * basta trocar [SONY_WIFI_ENABLED] para `true` (e restaurar no `AndroidManifest.xml` as permissões e o
 * cleartext listados em `.docs/ARQUITETURA.md`, "Sony Wi-Fi desativada por flag").
 *
 * Com `false` (padrão atual): a opção some dos seletores, nenhuma descoberta SSDP/HTTP/socket da Sony
 * é iniciada e uma configuração persistida "SONY" cai para a câmera do celular (ver [VideoSources]).
 * A câmera Sony entra no app como fonte de vídeo pela placa HDMI-USB (fonte "USB"/UVC).
 */
object CaptureFeatureFlags {
    const val SONY_WIFI_ENABLED = false

    /**
     * Câmeras digitais por USB com driver próprio (PTP; hoje a Sony no modo "PC Remote"): fonte
     * [VideoSources.EXTERNAL], com live view e controles da câmera. Com `false` a opção some e um valor
     * salvo cai para a câmera do celular.
     */
    const val EXTERNAL_USB_ENABLED = true
}

/** Valores persistidos de [VideoSettings.videoSource] e regras puras (testadas em JVM) de disponibilidade. */
object VideoSources {
    const val CAMERA = "Camera"
    const val USB = "USB"
    const val SONY = "SONY"

    /** Câmera digital por USB com driver (PTP), sem marca no valor salvo: o driver é escolhido na conexão. */
    const val EXTERNAL = "EXTERNAL"

    /** A fonte Sony Wi-Fi está disponível? (um único ponto: o interruptor [CaptureFeatureFlags]). */
    fun sonyWifiEnabled(): Boolean = CaptureFeatureFlags.SONY_WIFI_ENABLED

    /** A fonte de câmera digital por USB está disponível? */
    fun externalUsbEnabled(): Boolean = CaptureFeatureFlags.EXTERNAL_USB_ENABLED

    /** Fontes que o usuário pode escolher, na ordem de exibição. */
    fun available(sonyEnabled: Boolean = sonyWifiEnabled(), externalEnabled: Boolean = externalUsbEnabled()): List<String> = buildList {
        add(CAMERA)
        add(USB)
        if (externalEnabled) add(EXTERNAL)
        if (sonyEnabled) add(SONY)
    }

    /**
     * Valor efetivo de uma fonte persistida: "SONY" ou "EXTERNAL" sem o recurso viram [CAMERA] (câmera do
     * celular). Só normaliza na leitura; o valor salvo não é apagado (religar o recurso restaura a escolha).
     */
    fun normalize(persisted: String?, sonyEnabled: Boolean = sonyWifiEnabled(), externalEnabled: Boolean = externalUsbEnabled()): String {
        val value = persisted?.trim().orEmpty()
        return when {
            value.equals(SONY, ignoreCase = true) -> if (sonyEnabled) SONY else CAMERA
            value.equals(EXTERNAL, ignoreCase = true) -> if (externalEnabled) EXTERNAL else CAMERA
            value.equals(USB, ignoreCase = true) -> USB
            else -> CAMERA
        }
    }

    /** O valor pode ser salvo agora (fonte existente e com o recurso ligado)? */
    fun isSelectable(source: String, sonyEnabled: Boolean = sonyWifiEnabled(), externalEnabled: Boolean = externalUsbEnabled()): Boolean = when {
        source.equals(SONY, ignoreCase = true) -> sonyEnabled
        source.equals(EXTERNAL, ignoreCase = true) -> externalEnabled
        else -> true
    }

    /** Próxima fonte do ciclo rápido do Monitor, só entre as disponíveis. */
    fun next(current: String?, sonyEnabled: Boolean = sonyWifiEnabled(), externalEnabled: Boolean = externalUsbEnabled()): String {
        val list = available(sonyEnabled, externalEnabled)
        val index = list.indexOf(normalize(current, sonyEnabled, externalEnabled))
        return list[(index + 1) % list.size]
    }
}

/**
 * [VideoSettings] com a fonte efetiva ([VideoSources.normalize]); as demais configurações ficam
 * intactas. É o que o repositório entrega a Monitor, Home, Ajustes e MediaGraph.
 */
fun VideoSettings.withEffectiveSource(
    sonyEnabled: Boolean = VideoSources.sonyWifiEnabled(),
    externalEnabled: Boolean = VideoSources.externalUsbEnabled(),
): VideoSettings {
    val effective = VideoSources.normalize(videoSource, sonyEnabled, externalEnabled)
    return if (effective == videoSource) this else copy(videoSource = effective)
}
