package com.bragastudio.mobile.core.domain

import android.content.Context
import android.provider.Settings

/**
 * Nome com que o aparelho aparece na rede, comum a todas as saídas (BSP e, enquanto existir, NDI).
 * O OBS e o vMix mostram `BDSM (nome)`: [MACHINE_NAME] fixo e, entre parênteses, o nome da fonte
 * (definido pelo usuário ou, sem ele, o nome do aparelho).
 */
object DeviceNaming {
    const val MACHINE_NAME = "BDSM"
    private const val MAX_LENGTH = 64
    private val LEGACY_PREFIX = Regex("""^\s*BDSM\s*[-–—:]\s*""", RegexOption.IGNORE_CASE)

    /** Nome do aparelho definido pelo usuário no Android; senão o modelo. */
    fun deviceName(context: Context): String {
        val configured = try {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        } catch (_: Exception) {
            null
        }
        return fallbackName(configured)
    }

    /** Nome padrão sem acesso a Context (modelo do aparelho). */
    fun fallbackName(configured: String? = null): String = clean(configured).ifEmpty { clean(android.os.Build.MODEL) }.ifEmpty { "Android" }

    /**
     * Nome da fonte (a parte entre parênteses). Remove o prefixo antigo "BDSM - " (que, junto da
     * máquina "BDSM", ficaria repetido) e cai no [deviceName] se ficar vazio. No máximo 64 caracteres.
     */
    fun sourceName(raw: String?, deviceName: String): String {
        val withoutPrefix = clean(raw).replace(LEGACY_PREFIX, "").trim()
        return withoutPrefix.ifEmpty { clean(deviceName).ifEmpty { "Android" } }.take(MAX_LENGTH)
    }

    /**
     * Nome da fonte BSP. Vale o gravado na tela do BSP ([bspName]). Sem ele, o nome que o BSP já usava
     * antes de ter nome próprio ([legacyName], o antigo nome do NDI), para as fontes já criadas no OBS
     * continuarem achando o celular pelo nome. Sem nenhum dos dois, o nome do aparelho.
     */
    fun bspSourceName(bspName: String?, legacyName: String?, deviceName: String): String = sourceName(bspName?.takeIf { it.isNotBlank() } ?: legacyName, deviceName)

    private fun clean(s: String?): String = s.orEmpty().filter { !it.isISOControl() }.trim()
}
