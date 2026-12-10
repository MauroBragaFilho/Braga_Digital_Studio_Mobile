package com.bragastudio.mobile.camera.driver.sony

import com.bragastudio.mobile.camera.api.FocusMode
import com.bragastudio.mobile.camera.api.PropertyFormat
import com.bragastudio.mobile.camera.api.PropertyId
import com.bragastudio.mobile.camera.api.PropertyState
import com.bragastudio.mobile.camera.api.PropertyValue
import com.bragastudio.mobile.camera.api.RawProperty
import com.bragastudio.mobile.camera.api.WhiteBalanceMode
import com.bragastudio.mobile.camera.usb.ptp.PtpDataType
import com.bragastudio.mobile.camera.usb.ptp.PtpValue

/** Tradução pura entre os códigos e valores da Sony e as propriedades neutras do app. */
object SonyProperties {

    /** Propriedade neutra -> código Sony. */
    val codes: Map<PropertyId, Int> = mapOf(
        PropertyId.ISO to SonyPtp.PROP_ISO,
        PropertyId.SHUTTER to SonyPtp.PROP_SHUTTER_SPEED,
        PropertyId.APERTURE to SonyPtp.PROP_F_NUMBER,
        PropertyId.WHITE_BALANCE to SonyPtp.PROP_WHITE_BALANCE,
        PropertyId.COLOR_TEMPERATURE to SonyPtp.PROP_COLOR_TEMPERATURE,
        PropertyId.EXPOSURE_BIAS to SonyPtp.PROP_EXPOSURE_BIAS,
        PropertyId.FOCUS_MODE to SonyPtp.PROP_FOCUS_MODE,
        PropertyId.EXPOSURE_MODE to SonyPtp.PROP_EXPOSURE_PROGRAM,
        PropertyId.BATTERY to SonyPtp.PROP_BATTERY_LEVEL,
    )

    private val whiteBalanceModes: Map<Long, WhiteBalanceMode> = mapOf(
        0x0002L to WhiteBalanceMode.AUTO,
        0x0004L to WhiteBalanceMode.DAYLIGHT,
        0x0005L to WhiteBalanceMode.FLUORESCENT,
        0x0006L to WhiteBalanceMode.TUNGSTEN,
        0x0007L to WhiteBalanceMode.FLASH,
        0x8001L to WhiteBalanceMode.FLUORESCENT,
        0x8002L to WhiteBalanceMode.FLUORESCENT,
        0x8003L to WhiteBalanceMode.FLUORESCENT,
        0x8004L to WhiteBalanceMode.FLUORESCENT,
        0x8010L to WhiteBalanceMode.CLOUDY,
        0x8011L to WhiteBalanceMode.SHADE,
        0x8012L to WhiteBalanceMode.COLOR_TEMPERATURE,
        0x8020L to WhiteBalanceMode.CUSTOM,
        0x8021L to WhiteBalanceMode.CUSTOM,
        0x8022L to WhiteBalanceMode.CUSTOM,
        0x8030L to WhiteBalanceMode.UNDERWATER,
    )

    // a confirmar na ZV-E10: AF-A e DMF trocados em alguns modelos
    private val focusModes: Map<Long, FocusMode> = mapOf(
        0x0001L to FocusMode.MANUAL,
        0x0002L to FocusMode.AF_SINGLE,
        0x8004L to FocusMode.AF_CONTINUOUS,
        0x8005L to FocusMode.AF_AUTO,
        0x8006L to FocusMode.DMF,
    )

    private val exposureModes: Map<Long, String> = mapOf(
        0x0001L to "M",
        0x0002L to "P",
        0x0003L to "A",
        0x0004L to "S",
        0x8000L to "Auto",
        0x8001L to "Auto+",
        0x8050L to "Filme P",
        0x8051L to "Filme A",
        0x8052L to "Filme S",
        0x8053L to "Filme M",
    )

    /** Valor Sony -> neutro. */
    fun decode(id: PropertyId, raw: Long): PropertyValue = when (id) {
        PropertyId.ISO -> decodeIso(raw)
        PropertyId.SHUTTER -> decodeShutter(raw)
        PropertyId.APERTURE -> if (raw in 1..0xFFFD) PropertyValue.FNumber(raw.toInt()) else PropertyValue.Text("--")
        PropertyId.WHITE_BALANCE -> PropertyValue.WhiteBalance(whiteBalanceModes[raw] ?: WhiteBalanceMode.OTHER)
        PropertyId.COLOR_TEMPERATURE -> PropertyValue.Kelvin(raw.toInt())
        PropertyId.EXPOSURE_BIAS -> PropertyValue.ExposureBias(raw.toShort().toInt())
        PropertyId.FOCUS_MODE -> PropertyValue.Focus(focusModes[raw] ?: FocusMode.OTHER)
        PropertyId.EXPOSURE_MODE -> PropertyValue.Text(exposureModes[raw] ?: "0x%X".format(raw))
        PropertyId.BATTERY -> if (raw in 0..100) PropertyValue.Percent(raw.toInt()) else PropertyValue.Text("--")
        PropertyId.STORAGE -> PropertyValue.Raw(raw)
    }

    fun decodeIso(raw: Long): PropertyValue {
        val value = raw and 0xFFFFFFFFL
        val iso = value and SonyPtp.ISO_AUTO
        val flags = value ushr 24
        return when {
            iso == SonyPtp.ISO_AUTO -> PropertyValue.Auto
            flags == 0L -> PropertyValue.Iso(iso.toInt())
            else -> PropertyValue.Text("$iso NR")
        }
    }

    /** u32 com o numerador nos 16 bits de cima e o denominador nos de baixo; 0 = BULB; 0xFFFFFFFF = automático. */
    fun decodeShutter(raw: Long): PropertyValue {
        val value = raw and 0xFFFFFFFFL
        return when (value) {
            0L -> PropertyValue.Bulb
            0xFFFFFFFFL -> PropertyValue.Auto
            else -> PropertyValue.Shutter((value ushr 16).toInt(), (value and 0xFFFF).toInt())
        }
    }

    /** Neutro -> valor Sony; null se não houver tradução. */
    fun encode(id: PropertyId, value: PropertyValue): Long? = when {
        id == PropertyId.ISO && value == PropertyValue.Auto -> SonyPtp.ISO_AUTO
        id == PropertyId.ISO && value is PropertyValue.Iso -> value.value.toLong()
        id == PropertyId.SHUTTER && value == PropertyValue.Bulb -> 0L
        id == PropertyId.SHUTTER && value is PropertyValue.Shutter -> (value.numerator.toLong() shl 16) or value.denominator.toLong()
        id == PropertyId.APERTURE && value is PropertyValue.FNumber -> value.hundredths.toLong()
        id == PropertyId.COLOR_TEMPERATURE && value is PropertyValue.Kelvin -> value.value.toLong()
        id == PropertyId.EXPOSURE_BIAS && value is PropertyValue.ExposureBias -> value.milliEv.toLong()
        id == PropertyId.WHITE_BALANCE && value is PropertyValue.WhiteBalance -> whiteBalanceModes.entries.firstOrNull { it.value == value.mode }?.key
        id == PropertyId.FOCUS_MODE && value is PropertyValue.Focus -> focusModes.entries.firstOrNull { it.value == value.mode }?.key
        else -> null
    }

    /**
     * Valores para andar com −/+ a partir do atual. No ISO, só os da mesma família (sem misturar com os de
     * redução de ruído multiquadro).
     */
    fun steppable(id: PropertyId, desc: SonyPropDesc): List<Long> {
        val allowed = desc.allowedRaw
        if (id != PropertyId.ISO) return allowed
        val flags = (desc.currentRaw ?: 0L) ushr 24 and 0xFF
        return allowed.filter { ((it ushr 24) and 0xFF) == flags }
    }

    /** Propriedades neutras a partir da lista crua (só as conhecidas e com valor numérico). */
    fun toNeutral(descs: Collection<SonyPropDesc>): Map<PropertyId, PropertyState> {
        val byCode = descs.associateBy { it.code }
        return codes.mapNotNull { (id, code) ->
            val desc = byCode[code] ?: return@mapNotNull null
            val raw = desc.currentRaw ?: return@mapNotNull null
            id to PropertyState(
                id = id,
                value = decode(id, raw),
                allowed = steppable(id, desc).map { decode(id, it) },
                writable = desc.writable,
            )
        }.toMap()
    }

    fun diagnostics(descs: Collection<SonyPropDesc>): List<RawProperty> = descs.sortedBy { it.code }.map { desc ->
        RawProperty(
            code = desc.code,
            name = SonyPtp.propertyName(desc.code),
            value = currentText(desc),
            writable = desc.writable,
            dataType = typeText(desc.dataType),
            getSet = desc.getSet,
            isEnabled = desc.isEnabled,
            supported = supportedSummary(desc),
        )
    }

    /** Valor atual: traduzido com o cru entre parênteses ("800 (0x320)") ou só o cru. */
    fun currentText(desc: SonyPropDesc): String {
        val id = codes.entries.firstOrNull { it.value == desc.code }?.key
        val raw = desc.currentRaw
        // sem String.format no texto: valores como "76%" quebrariam o formatador
        return when {
            id != null && raw != null -> PropertyFormat.text(decode(id, raw)) + " (" + hex(unsigned(raw, desc.dataType)) + ")"
            else -> valueText(desc.current, desc.dataType)
        }
    }

    /** "UINT16 (0x0004)". */
    fun typeText(type: Int): String = PtpDataType.name(type) + " (" + hex(type.toLong(), digits = 4) + ")"

    /** Valores aceitos, resumidos: faixa em decimal; lista com a contagem, os primeiros e o último, em hex. */
    fun supportedSummary(desc: SonyPropDesc): String = when (desc.formFlag) {
        SonyPropDesc.FORM_RANGE -> desc.range?.let { "faixa ${it.min}..${it.max} passo ${it.step}" } ?: "faixa"

        SonyPropDesc.FORM_ENUM -> {
            val values = "lista " + listSummary(desc.values, desc.dataType)
            if (desc.setValues.isEmpty() || desc.setValues == desc.values) values else values + "; set " + listSummary(desc.setValues, desc.dataType)
        }

        else -> "sem lista"
    }

    private fun listSummary(values: List<PtpValue>, type: Int): String {
        val texts = values.map { valueText(it, type) }
        val shown = if (texts.size <= LIST_SHOWN + 1) texts else texts.take(LIST_SHOWN) + "..." + texts.last()
        return "${values.size}: " + shown.joinToString(", ")
    }

    private fun valueText(value: PtpValue, type: Int): String = when (value) {
        is PtpValue.Number -> hex(unsigned(value.value, type))
        is PtpValue.Text -> "\"" + value.value + "\""
        is PtpValue.Array -> "[" + value.values.joinToString(", ") { hex(unsigned(it, type and PtpDataType.ARRAY_FLAG.inv())) } + "]"
    }

    /** Bits do valor no tamanho do tipo (−300 em INT16 vira 0xFED4). */
    private fun unsigned(value: Long, type: Int): Long {
        val size = PtpDataType.scalarSize(type) ?: return value
        return if (size >= Long.SIZE_BYTES) value else value and ((1L shl (size * Byte.SIZE_BITS)) - 1)
    }

    fun hex(value: Long, digits: Int = 0): String = "0x" + java.lang.Long.toHexString(value).uppercase().padStart(digits, '0')

    /** Quantos valores da lista aparecem antes do "..." (mais o último). */
    private const val LIST_SHOWN = 6
}
