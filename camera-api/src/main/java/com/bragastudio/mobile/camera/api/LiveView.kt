package com.bragastudio.mobile.camera.api

enum class LiveViewFormat {
    JPEG,
}

/**
 * Um quadro do live view. [data] pertence ao quadro (o driver não reaproveita o array depois de entregá-lo).
 * [ptsNs] é o instante da captura no relógio monotônico do aparelho (`System.nanoTime`): o da câmera, se
 * ela informar, ou o da chegada pelo USB. [width] e [height] valem 0 quando o driver não sabe.
 */
class LiveViewFrame(
    val data: ByteArray,
    val offset: Int,
    val length: Int,
    val format: LiveViewFormat,
    val ptsNs: Long,
    val width: Int = 0,
    val height: Int = 0,
) {
    init {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) { "Faixa inválida: $offset+$length de ${data.size}" }
    }
}

/** Quem recebe os quadros (implementado no app; o driver nunca vê Surface nem GL). */
fun interface LiveViewSink {
    /** Chamado na thread do driver; não deve bloquear (o receptor descarta quadros se atrasar). */
    fun onFrame(frame: LiveViewFrame)
}

interface LiveViewSource {
    val format: LiveViewFormat

    /** Começa a entregar quadros a [sink]. Chamar de novo troca o receptor. */
    suspend fun start(sink: LiveViewSink)

    suspend fun stop()
}
