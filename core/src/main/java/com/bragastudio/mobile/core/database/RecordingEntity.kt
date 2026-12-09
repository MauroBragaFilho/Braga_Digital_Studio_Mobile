package com.bragastudio.mobile.core.database

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Entidade que representa uma gravação no banco de dados.
 */
// Índice por filePath: a sincronização disco <-> Room consulta por caminho (migração 3 -> 4).
@Entity(tableName = "recording_table", indices = [Index(value = ["filePath"])])
data class RecordingEntity(
    @PrimaryKey
    val id: String,

    val fileName: String,

    val filePath: String,

    val thumbnailPath: String,

    val durationMs: Long,

    val sizeBytes: Long,

    val resolution: String,

    val frameRate: Int,

    val codec: String,

    val bitrate: Int,

    val audioCodec: String,

    val audioSampleRate: Int,

    val createdAt: Long,

    val isFavorite: Boolean = false,

    // Coluna TEXT mantida (RecordManager grava String). Valores: ver [RecordingStatus].
    val status: String, // COMPLETED, IN_PROGRESS, CORRUPTED, DELETED

    val projectTag: String? = null,

    val contentUri: String? = null,

    // ---- v5 (R3): LUT do monitor no INÍCIO do take; só metadado (o arquivo gravado nunca leva a LUT).
    // Todos null = nenhuma LUT ligada no monitor ao começar, ou gravação anterior à versão 5.

    /** Caminho da LUT dentro de `luts/` (mesmo `relativePath` de `GET /api/luts`); null se não der para expressá-lo. */
    val lutRelativePath: String? = null,

    /** SHA-256 (hex minúsculo) do .cube no início do take; null se ainda não estava calculado. */
    val lutSha256: String? = null,

    /** Nome de exibição da LUT no celular (o que o operador escolheu no monitor). */
    val lutName: String? = null,

    /** Intensidade da LUT no monitor (0..1, `lut_intensity`). */
    val lutIntensity: Float? = null,
)
