package com.bragastudio.mobile.network.sharing

import com.bragastudio.mobile.core.database.RecordingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Montagem do `lut` de `GET /api/media` a partir das colunas da v5 (R4). */
class MediaLibraryServiceLutTest {

    private fun rec(
        lutRelativePath: String? = null,
        lutSha256: String? = null,
        lutName: String? = null,
        lutIntensity: Float? = null,
    ) = RecordingEntity(
        id = "r", fileName = "r.mp4", filePath = "/x/r.mp4", thumbnailPath = "", durationMs = 1, sizeBytes = 1,
        resolution = "1080p", frameRate = 30, codec = "H.264", bitrate = 10, audioCodec = "AAC",
        audioSampleRate = 48_000, createdAt = 0L, status = "COMPLETED",
        lutRelativePath = lutRelativePath, lutSha256 = lutSha256, lutName = lutName, lutIntensity = lutIntensity,
    )

    @Test
    fun semRegistro_eNull() {
        assertNull(MediaLibraryService.lutOf(rec()))
        // sem nome não há registro de LUT (o celular sempre grava o nome junto)
        assertNull(MediaLibraryService.lutOf(rec(lutRelativePath = "a.cube", lutSha256 = "ab".repeat(32), lutIntensity = 1f)))
    }

    @Test
    fun registroCompleto_vaiComoEsta() {
        val hash = "0f".repeat(32)
        assertEquals(
            RecordingLutDto("cinema/a.cube", "A", hash, 0.25f),
            MediaLibraryService.lutOf(rec("cinema/a.cube", hash, "A", 0.25f)),
        )
    }

    @Test
    fun camposAusentes_viramStringVaziaEIntensidadeUm() {
        assertEquals(RecordingLutDto("", "Rec709", "", 1f), MediaLibraryService.lutOf(rec(lutName = "Rec709")))
    }

    @Test
    fun intensidadeForaDaFaixa_eLimitada() {
        assertEquals(1f, MediaLibraryService.lutOf(rec(lutName = "A", lutIntensity = 3f))!!.intensity)
        assertEquals(0f, MediaLibraryService.lutOf(rec(lutName = "A", lutIntensity = -1f))!!.intensity)
        assertEquals(1f, MediaLibraryService.lutOf(rec(lutName = "A", lutIntensity = Float.NaN))!!.intensity)
    }
}
