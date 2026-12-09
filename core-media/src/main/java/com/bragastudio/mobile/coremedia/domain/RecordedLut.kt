package com.bragastudio.mobile.coremedia.domain

import com.bragastudio.mobile.core.model.Lut

/**
 * LUT que estava LIGADA no monitor no início de um take (R3). É só metadado: o arquivo gravado
 * nunca leva a LUT (a passada de gravação do GL usa o programa limpo; o HDR vai direto da câmera).
 *
 * Regras (Fase 1):
 *  - LUT desligada no monitor, ou nenhuma LUT ativa → nada é registrado (null).
 *  - Vale o retrato do início do take; trocas durante a gravação são ignoradas.
 *  - A intensidade (`lut_intensity`) vai junto.
 *
 * @property relativePath caminho dentro de `luts/` (o mesmo `relativePath` de `GET /api/luts`, que o
 *   PC usa para baixar o .cube); null se a LUT não está em `luts/` (ex.: embutida nos assets) ou se o
 *   caminho foge das regras do Link (até 4 segmentos, 255 caracteres, `.cube`).
 * @property sha256 hash do conteúdo já calculado pela sincronização (`lut_table.checksumSha256`); null
 *   se ainda não estava pronto. Nunca é calculado aqui: o início do REC não lê arquivo de LUT.
 * @property name nome de exibição da LUT no celular.
 * @property intensity intensidade no monitor, 0..1.
 */
data class RecordedLut(
    val relativePath: String?,
    val sha256: String?,
    val name: String,
    val intensity: Float,
) {
    companion object {
        private const val MAX_PATH_LENGTH = 255
        private const val MAX_SEGMENTS = 4
        private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

        /**
         * Retrato para o take que está começando.
         * @param lut LUT ativa (`lut_table.isActive`), ou null.
         * @param monitorEnabled a LUT está ligada no monitor (botão LUT) e carregada.
         * @param intensity `lut_intensity` atual.
         * @param lutsRootPath caminho absoluto de `luts/` (getExternalFilesDir/luts), ou null se indisponível.
         */
        fun capture(lut: Lut?, monitorEnabled: Boolean, intensity: Float, lutsRootPath: String?): RecordedLut? {
            if (lut == null || !monitorEnabled) return null
            return RecordedLut(
                relativePath = if (lut.isBuiltIn) null else relativePathOf(lut.filePath, lutsRootPath),
                sha256 = lut.checksumSha256?.takeIf { SHA256_HEX.matches(it) },
                name = lut.displayName.ifBlank { lut.fileName },
                intensity = if (intensity.isNaN()) 1f else intensity.coerceIn(0f, 1f),
            )
        }

        /**
         * Caminho de [filePath] relativo a [rootPath] com "/" (como o Link expõe), ou null se o
         * arquivo não estiver dentro da raiz ou o resultado não for aceito por `resolveSafe` do Link.
         */
        internal fun relativePathOf(filePath: String, rootPath: String?): String? {
            if (rootPath.isNullOrBlank()) return null
            val file = filePath.replace('\\', '/')
            val root = rootPath.replace('\\', '/').trimEnd('/')
            if (root.isEmpty() || !file.startsWith("$root/")) return null
            val rel = file.substring(root.length + 1)
            if (rel.isEmpty() || rel.length > MAX_PATH_LENGTH) return null
            if (!rel.endsWith(".cube", ignoreCase = true)) return null
            val segments = rel.split('/')
            if (segments.size > MAX_SEGMENTS) return null
            if (segments.any { it.isEmpty() || it == "." || it == ".." || it.any(Char::isISOControl) }) return null
            return rel
        }
    }
}
