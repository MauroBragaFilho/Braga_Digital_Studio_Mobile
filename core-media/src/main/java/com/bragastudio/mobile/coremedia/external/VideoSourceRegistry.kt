package com.bragastudio.mobile.coremedia.external

import com.bragastudio.mobile.camera.api.CameraDriverFactory
import com.bragastudio.mobile.core.domain.VideoSources
import com.bragastudio.mobile.corecapture.domain.CaptureDevice

/** Uma fonte de vídeo que o app oferece. */
data class VideoSourceEntry(val id: String, val label: String, val device: CaptureDevice)

/**
 * Reúne as fontes de vídeo do app num lugar só: as fixas (câmera do celular, placa UVC, Sony Wi-Fi) e a
 * de câmeras externas por USB, que serve qualquer marca com driver registrado ([drivers], vindos do Hilt
 * via `@IntoSet` e de carregadores neutros). O grafo pede o dispositivo pelo valor salvo; nenhuma marca
 * aparece aqui.
 */
class VideoSourceRegistry(
    entries: List<VideoSourceEntry>,
    val drivers: List<CameraDriverFactory>,
) {
    private val byId: Map<String, VideoSourceEntry> = entries.associateBy { it.id }
    private val fallback: VideoSourceEntry = byId[VideoSources.CAMERA] ?: entries.first()

    init {
        require(entries.isNotEmpty()) { "Sem fontes de vídeo" }
    }

    /** Dispositivo da fonte salva (normalizada pelos interruptores; desconhecida = câmera do celular). */
    fun deviceFor(source: String?): CaptureDevice = entryFor(source).device

    fun entryFor(source: String?): VideoSourceEntry = byId[VideoSources.normalize(source)] ?: fallback

    /** Fontes oferecidas agora, na ordem de [VideoSources.available]. */
    fun available(): List<VideoSourceEntry> = VideoSources.available().mapNotNull { byId[it] }

    /** Rótulo curto da fonte (telemetria do Link). */
    fun label(source: String?): String = entryFor(source).label

    /** Resumo para diagnóstico: "Camera, USB, EXTERNAL [sony-ptp]". */
    fun describe(): String = available().joinToString { it.id } + drivers.joinToString(prefix = " [", postfix = "]") { it.id }
}
