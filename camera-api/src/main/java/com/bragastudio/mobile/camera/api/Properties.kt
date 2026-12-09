package com.bragastudio.mobile.camera.api

import java.util.Locale
import kotlin.math.abs

/** Propriedades neutras (sem código de fabricante). */
enum class PropertyId {
    ISO,
    SHUTTER,
    APERTURE,
    WHITE_BALANCE,
    COLOR_TEMPERATURE,
    EXPOSURE_BIAS,
    FOCUS_MODE,
    EXPOSURE_MODE,
    BATTERY,
    STORAGE,
}

enum class WhiteBalanceMode {
    AUTO,
    DAYLIGHT,
    SHADE,
    CLOUDY,
    TUNGSTEN,
    FLUORESCENT,
    FLASH,
    COLOR_TEMPERATURE,
    CUSTOM,
    UNDERWATER,
    OTHER,
}

enum class FocusMode {
    MANUAL,
    AF_SINGLE,
    AF_CONTINUOUS,
    AF_AUTO,
    DMF,
    OTHER,
}

/** Valores em unidades neutras: obturador como fração de segundo, abertura em f, balanço em Kelvin, EV em milésimos. */
sealed interface PropertyValue {
    data object Auto : PropertyValue

    data class Iso(val value: Int) : PropertyValue

    /** Tempo de exposição em segundos = [numerator] / [denominator] (1/250 = 1, 250; 2" = 2, 1). */
    data class Shutter(val numerator: Int, val denominator: Int) : PropertyValue {
        val seconds: Double get() = if (denominator == 0) 0.0 else numerator.toDouble() / denominator
    }

    data object Bulb : PropertyValue

    /** Número f em centésimos (f/2.8 = 280). */
    data class FNumber(val hundredths: Int) : PropertyValue

    data class Kelvin(val value: Int) : PropertyValue

    data class WhiteBalance(val mode: WhiteBalanceMode) : PropertyValue

    /** Compensação de exposição em milésimos de EV (+0.7 EV = 700). */
    data class ExposureBias(val milliEv: Int) : PropertyValue

    data class Focus(val mode: FocusMode) : PropertyValue

    data class Percent(val value: Int) : PropertyValue

    data class Storage(
        val present: Boolean,
        val freeBytes: Long? = null,
        val capacityBytes: Long? = null,
        val label: String? = null,
    ) : PropertyValue

    data class Text(val value: String) : PropertyValue

    /** Valor do fabricante sem tradução. */
    data class Raw(val value: Long) : PropertyValue
}

/** Estado de uma propriedade: valor atual, o que a câmera aceita agora e se dá para mudar. */
data class PropertyState(
    val id: PropertyId,
    val value: PropertyValue,
    val allowed: List<PropertyValue> = emptyList(),
    val writable: Boolean = false,
) {
    /** Valor [steps] posições adiante na lista de permitidos (limitado às pontas); null sem lista ou fora dela. */
    fun neighbor(steps: Int): PropertyValue? {
        val index = allowed.indexOf(value)
        if (index < 0) return null
        return allowed[(index + steps).coerceIn(0, allowed.lastIndex)]
    }
}

/** Texto curto para a tela (pt-BR, sem marca). */
object PropertyFormat {

    fun text(value: PropertyValue): String = when (value) {
        PropertyValue.Auto -> "AUTO"
        is PropertyValue.Iso -> value.value.toString()
        is PropertyValue.Shutter -> shutter(value)
        PropertyValue.Bulb -> "BULB"
        is PropertyValue.FNumber -> fNumber(value.hundredths)
        is PropertyValue.Kelvin -> "${value.value}K"
        is PropertyValue.WhiteBalance -> whiteBalance(value.mode)
        is PropertyValue.ExposureBias -> exposureBias(value.milliEv)
        is PropertyValue.Focus -> focus(value.mode)
        is PropertyValue.Percent -> "${value.value}%"
        is PropertyValue.Storage -> storage(value)
        is PropertyValue.Text -> value.value
        is PropertyValue.Raw -> "0x%X".format(value.value)
    }

    fun shutter(value: PropertyValue.Shutter): String {
        val (num, den) = value.numerator to value.denominator
        return when {
            den <= 0 || num <= 0 -> "--"

            den == 1 -> "$num\""

            num == 1 -> "1/$den"

            // 4/10 -> 0.4", 13/10 -> 1.3" (como a câmera mostra)
            else -> String.format(Locale.US, "%.1f\"", value.seconds)
        }
    }

    fun fNumber(hundredths: Int): String = when {
        hundredths <= 0 -> "--"
        hundredths % 100 == 0 -> "f/${hundredths / 100}"
        else -> String.format(Locale.US, "f/%.1f", hundredths / 100.0)
    }

    fun exposureBias(milliEv: Int): String {
        val tenths = Math.round(abs(milliEv) / 100.0).toInt()
        val sign = when {
            tenths == 0 -> ""
            milliEv > 0 -> "+"
            else -> "-"
        }
        return "$sign${tenths / 10}.${tenths % 10} EV"
    }

    fun whiteBalance(mode: WhiteBalanceMode): String = when (mode) {
        WhiteBalanceMode.AUTO -> "AWB"
        WhiteBalanceMode.DAYLIGHT -> "Luz do dia"
        WhiteBalanceMode.SHADE -> "Sombra"
        WhiteBalanceMode.CLOUDY -> "Nublado"
        WhiteBalanceMode.TUNGSTEN -> "Tungstênio"
        WhiteBalanceMode.FLUORESCENT -> "Fluorescente"
        WhiteBalanceMode.FLASH -> "Flash"
        WhiteBalanceMode.COLOR_TEMPERATURE -> "Temp. de cor"
        WhiteBalanceMode.CUSTOM -> "Personalizado"
        WhiteBalanceMode.UNDERWATER -> "Subaquático"
        WhiteBalanceMode.OTHER -> "Outro"
    }

    fun focus(mode: FocusMode): String = when (mode) {
        FocusMode.MANUAL -> "MF"
        FocusMode.AF_SINGLE -> "AF-S"
        FocusMode.AF_CONTINUOUS -> "AF-C"
        FocusMode.AF_AUTO -> "AF-A"
        FocusMode.DMF -> "DMF"
        FocusMode.OTHER -> "?"
    }

    fun storage(value: PropertyValue.Storage): String {
        if (!value.present) return "Sem cartão"
        val free = value.freeBytes ?: return value.label ?: "Cartão"
        val capacity = value.capacityBytes
        return if (capacity != null && capacity > 0) "${bytes(free)} livres de ${bytes(capacity)}" else "${bytes(free)} livres"
    }

    /** 1 GB = 10^9 bytes, como os cartões são vendidos. */
    fun bytes(count: Long): String = when {
        count >= 1_000_000_000L -> String.format(Locale.US, "%.1f GB", count / 1e9)
        count >= 1_000_000L -> String.format(Locale.US, "%.0f MB", count / 1e6)
        else -> "$count B"
    }
}
