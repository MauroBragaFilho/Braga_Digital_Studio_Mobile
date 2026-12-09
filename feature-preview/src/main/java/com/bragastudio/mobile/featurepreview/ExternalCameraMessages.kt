package com.bragastudio.mobile.featurepreview

import com.bragastudio.mobile.camera.api.PropertyFormat
import com.bragastudio.mobile.camera.api.PropertyId
import com.bragastudio.mobile.camera.api.PropertyState
import com.bragastudio.mobile.camera.api.PropertyValue
import com.bragastudio.mobile.core.domain.VideoSources
import com.bragastudio.mobile.corecapture.domain.CaptureState
import com.bragastudio.mobile.coremedia.external.ExternalCameraStatus

/** Rótulos das fontes de vídeo no Monitor (o valor salvo continua "Camera", "USB", "EXTERNAL"...). */
internal object VideoSourceLabels {
    fun of(source: String?): String = when (VideoSources.normalize(source)) {
        VideoSources.USB -> "Câmera USB (UVC)"
        VideoSources.EXTERNAL -> "Câmera digital USB"
        VideoSources.SONY -> "Sony (Wi-Fi)"
        else -> "Câmera do celular"
    }

    /** Fonte externa ao aparelho (não gira com o display). */
    fun isExternalFeed(source: String?): Boolean = VideoSources.normalize(source).let { it == VideoSources.USB || it == VideoSources.EXTERNAL }
}

/** Textos do Monitor para a câmera digital por USB (lógica pura, testada em JVM). */
internal object ExternalCameraMessages {

    const val PC_REMOTE_HINT = "Na câmera, ajuste Conexão USB para \"PC Remote\" (Controle remoto pelo PC), use um cabo de dados e ligue a câmera."

    data class Overlay(val title: String, val detail: String?, val hint: String?, val isError: Boolean, val showRetry: Boolean)

    /** Overlay sobre a imagem enquanto não há live view; null quando a imagem já chega. */
    fun overlay(status: ExternalCameraStatus, captureState: CaptureState): Overlay? = when {
        captureState == CaptureState.READY || captureState == CaptureState.RECORDING -> null

        status is ExternalCameraStatus.Failed -> Overlay("⚠️ A câmera USB não conectou", status.message, PC_REMOTE_HINT, isError = true, showRetry = true)

        status is ExternalCameraStatus.Searching -> Overlay("Conecte a câmera por USB", null, PC_REMOTE_HINT, isError = false, showRetry = false)

        status is ExternalCameraStatus.Connecting -> Overlay("Conectando a ${status.name}...", "Se o Android perguntar, permita o acesso USB.", null, isError = false, showRetry = false)

        captureState == CaptureState.ERROR -> Overlay(
            "⚠️ O live view da câmera parou",
            "O cabo saiu, a bateria acabou ou a câmera deixou o modo PC Remote.",
            PC_REMOTE_HINT,
            isError = true,
            showRetry = true,
        )

        status is ExternalCameraStatus.Connected -> Overlay("Abrindo o live view de ${status.identity.displayName}...", null, null, isError = false, showRetry = false)

        else -> Overlay("Aguardando câmera USB...", null, null, isError = false, showRetry = false)
    }

    /** Texto curto do chip. */
    fun chip(status: ExternalCameraStatus): String = when (status) {
        is ExternalCameraStatus.Connected -> status.identity.displayName
        is ExternalCameraStatus.Connecting -> "Conectando..."
        is ExternalCameraStatus.Failed -> "Sem conexão"
        ExternalCameraStatus.Searching -> "Procurando..."
        ExternalCameraStatus.Idle -> "Câmera USB"
    }

    /** Valor de uma propriedade para o painel ("--" se a câmera não informou). */
    fun value(properties: Map<PropertyId, PropertyState>, id: PropertyId): String = properties[id]?.value?.let(PropertyFormat::text) ?: "--"

    /** "76%" / "--". */
    fun battery(properties: Map<PropertyId, PropertyState>): String = (properties[PropertyId.BATTERY]?.value as? PropertyValue.Percent)?.let { "${it.value}%" } ?: "--"

    /** "12,4 GB" livres, "Sem cartão" ou "--". */
    fun storageShort(properties: Map<PropertyId, PropertyState>): String {
        val storage = properties[PropertyId.STORAGE]?.value as? PropertyValue.Storage ?: return "--"
        if (!storage.present) return "Sem cartão"
        return storage.freeBytes?.let(PropertyFormat::bytes) ?: "Cartão"
    }

    /** Propriedades que o painel mostra com −/+, na ordem. */
    val controls: List<Pair<PropertyId, String>> = listOf(
        PropertyId.ISO to "ISO",
        PropertyId.APERTURE to "Abertura",
        PropertyId.SHUTTER to "Obturador",
        PropertyId.WHITE_BALANCE to "Balanço de branco",
        PropertyId.COLOR_TEMPERATURE to "Temperatura",
        PropertyId.EXPOSURE_BIAS to "Compensação",
        PropertyId.FOCUS_MODE to "Foco",
    )
}
