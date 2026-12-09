package com.bragastudio.mobile.network.sharing

import com.bragastudio.mobile.core.database.RecordingEntity
import com.bragastudio.mobile.core.recording.RecordingFormat
import com.bragastudio.mobile.core.repository.RecordingRepository
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable

@Serializable
data class MediaItemDto(
    val id: String,
    val filename: String,
    val filesize: Long,
    val duration: Double,
    val width: Int,
    val height: Int,
    val fps: Double,
    val codec: String,
    val createdAt: String,
    /**
     * LUT que estava ligada no monitor no início do take (R4; só metadado, o arquivo nunca leva a
     * LUT). null = gravado sem LUT, ou gravação anterior ao registro de LUT.
     */
    val lut: RecordingLutDto? = null,
)

/**
 * LUT de uma gravação, como o celular registrou no início do take.
 *
 * @property relativePath caminho em `GET /api/luts` (baixar com `GET /api/luts/{relativePath}`);
 *   "" se a LUT não pode ser baixada pelo Link (embutida no app).
 * @property name nome de exibição da LUT no celular.
 * @property hash SHA-256 (hex minúsculo) do .cube no início do take, comparável ao `hash` de
 *   `GET /api/luts`; "" se ainda não estava calculado (mesma convenção de [LutItemDto.hash]).
 * @property intensity intensidade no monitor, 0..1.
 */
@Serializable
data class RecordingLutDto(
    val relativePath: String,
    val name: String,
    val hash: String,
    val intensity: Float,
)

@Singleton
class MediaLibraryService @Inject constructor(
    private val recordingRepository: RecordingRepository,
) {
    private val isoDateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    companion object {
        /**
         * Só gravações concluídas são expostas pelo Link: IN_PROGRESS ainda está sendo
         * escrita, COPYING está sendo copiada para o destino SAF (em andamento), CORRUPTED/DELETED não são confiáveis para download.
         */
        private val SERVABLE_STATUS = setOf("COMPLETED", "COPIED")

        /** Estados em andamento: nunca listar, baixar nem apagar. */
        private val IN_FLIGHT_STATUS = setOf("IN_PROGRESS", "COPYING")

        internal fun isServable(entity: RecordingEntity): Boolean = entity.status in SERVABLE_STATUS

        /** Quadro anunciado quando a resolução salva não é reconhecida (comportamento anterior). */
        private const val FALLBACK_WIDTH = 1920
        private const val FALLBACK_HEIGHT = 1080

        /**
         * LUT registrada no take (colunas `lut*` do Room v5), ou null se não há registro. O nome
         * só falta quando nenhuma LUT foi registrada (desligada no monitor ou take anterior à v5).
         */
        internal fun lutOf(entity: RecordingEntity): RecordingLutDto? {
            val name = entity.lutName ?: return null
            val intensity = entity.lutIntensity?.takeIf { !it.isNaN() }?.coerceIn(0f, 1f) ?: 1f
            return RecordingLutDto(
                relativePath = entity.lutRelativePath.orEmpty(),
                name = name,
                hash = entity.lutSha256.orEmpty(),
                intensity = intensity,
            )
        }
    }

    suspend fun getMediaList(): List<MediaItemDto> {
        val recordings = recordingRepository.getAllRecordings().first().filter { isServable(it) }
        return recordings.map { entity ->
            // "1080p"/"4K" (o que o RecordManager grava) ou "LxA" (registros antigos/importados).
            val (width, height) = RecordingFormat.sizeFromResolution(entity.resolution)
                ?: (FALLBACK_WIDTH to FALLBACK_HEIGHT)
            val durationSec = entity.durationMs / 1000.0
            val dateString = synchronized(isoDateFormat) {
                isoDateFormat.format(Date(entity.createdAt))
            }

            MediaItemDto(
                id = entity.id,
                filename = entity.fileName,
                filesize = entity.sizeBytes,
                duration = durationSec,
                width = width,
                height = height,
                fps = entity.frameRate.toDouble(),
                codec = entity.codec.lowercase(Locale.ROOT),
                createdAt = dateString,
                lut = lutOf(entity),
            )
        }
    }

    suspend fun getMediaFile(id: String): File? {
        val recording = recordingRepository.getRecordingById(id) ?: return null
        if (!isServable(recording)) return null
        val file = File(recording.filePath)
        return if (file.isFile) file else null
    }

    suspend fun getThumbnailFile(id: String): File? {
        val recording = recordingRepository.getRecordingById(id) ?: return null
        if (!isServable(recording) || recording.thumbnailPath.isBlank()) return null
        val file = File(recording.thumbnailPath)
        return if (file.isFile) file else null
    }

    /**
     * Apaga o arquivo e, só então, a linha do Room. Se o arquivo existe e não pôde ser
     * apagado, a linha é mantida (senão a gravação "sumiria" da lista mas continuaria no
     * disco) e o resultado é false. Uma gravação em andamento nunca é apagada por aqui.
     */
    suspend fun deleteMedia(id: String): Boolean {
        val recording = recordingRepository.getRecordingById(id) ?: return false
        if (recording.status in IN_FLIGHT_STATUS) return false

        val media = File(recording.filePath)
        val deleted = try {
            !media.exists() || media.delete()
        } catch (e: SecurityException) {
            false
        }
        if (!deleted) return false

        if (recording.thumbnailPath.isNotBlank()) {
            try {
                File(recording.thumbnailPath).delete()
            } catch (e: SecurityException) {
                // Miniatura é melhor-esforço.
            }
        }
        recordingRepository.deleteRecording(id)
        return true
    }
}
