package com.bragastudio.mobile.coremedia.persistence

import com.bragastudio.mobile.coremedia.domain.LutParseException
import com.bragastudio.mobile.coremedia.domain.LutParser
import com.bragastudio.mobile.network.sharing.LutContentValidator
import java.io.ByteArrayInputStream

/**
 * Validação do upload de LUT do Link com o MESMO parser que aplica a LUT no monitor: só passa
 * o que o celular consegue usar (LUT 3D, `LUT_3D_SIZE` 2..65, contagem exata, até
 * [LutParser.MAX_FILE_BYTES]). LUT 1D, arquivo truncado ou corrompido volta com o motivo.
 */
class ParserLutContentValidator : LutContentValidator {
    override fun problemWith(content: ByteArray): String? {
        if (content.isEmpty()) return "Arquivo LUT vazio."
        if (content.size.toLong() > LutParser.MAX_FILE_BYTES) {
            return "Arquivo LUT maior que ${LutParser.MAX_FILE_BYTES / (1024 * 1024)} MB."
        }
        return try {
            ByteArrayInputStream(content).use { LutParser.parse(it) }
            null
        } catch (e: LutParseException) {
            e.message ?: "Arquivo LUT inválido."
        } catch (e: Exception) {
            "Arquivo LUT inválido."
        }
    }
}
