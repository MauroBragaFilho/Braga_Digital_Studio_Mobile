package com.bragastudio.mobile.camera.driver.sony

import com.bragastudio.mobile.camera.usb.mjpeg.JpegFrames
import com.bragastudio.mobile.camera.usb.ptp.PtpDataType
import com.bragastudio.mobile.camera.usb.ptp.PtpProtocolException
import com.bragastudio.mobile.camera.usb.ptp.PtpReader
import com.bragastudio.mobile.camera.usb.ptp.PtpValue
import com.bragastudio.mobile.camera.usb.ptp.PtpValues

/** Resposta do SDIOGetExtDeviceInfo (0x9202): versão do protocolo, propriedades e controles suportados. */
data class SonyExtDeviceInfo(val version: Int, val properties: List<Int>, val controls: List<Int>)

/**
 * Descrição de uma propriedade no SDIOGetAllExtDevicePropInfo (0x9209). [getSet] e [isEnabled] são os dois
 * bytes que seguem o tipo (1 = muda / habilitada).
 */
data class SonyPropDesc(
    val code: Int,
    val dataType: Int,
    val getSet: Int,
    val isEnabled: Int,
    val factoryDefault: PtpValue,
    val current: PtpValue,
    val formFlag: Int,
    val range: Range? = null,
    val values: List<PtpValue> = emptyList(),
    val setValues: List<PtpValue> = emptyList(),
) {
    data class Range(val min: Long, val max: Long, val step: Long)

    val writable: Boolean get() = getSet == 1 && isEnabled == 1

    val currentRaw: Long? get() = current.asLong()

    /** Valores que dá para escolher (a lista "set", quando a câmera manda as duas). */
    val allowedRaw: List<Long> get() = (setValues.ifEmpty { values }).mapNotNull { it.asLong() }

    companion object {
        const val FORM_NONE = 0
        const val FORM_RANGE = 1
        const val FORM_ENUM = 2
    }
}

/** Regras puras da extensão SDIO (testadas com bytes simulados). */
object SonySdio {

    /** Layout da lista de valores: uma lista, ou duas (valores e valores "set", protocolo 3.00). */
    enum class EnumLayout {
        SINGLE,
        DUAL,
    }

    private const val MAX_PROPERTIES = 2_000

    fun parseExtDeviceInfo(data: ByteArray): SonyExtDeviceInfo {
        val reader = PtpReader(data)
        val version = reader.u16()
        val properties = if (reader.remaining >= 4) reader.u16Array() else emptyList()
        val controls = if (reader.remaining >= 4) reader.u16Array() else emptyList()
        return SonyExtDeviceInfo(version, properties, controls)
    }

    /**
     * Todas as propriedades. O layout da lista de valores muda entre versões do protocolo e não está
     * documentado: tenta os dois e fica com o que lê o buffer inteiro de forma coerente (a versão informada
     * no 0x9202 só desempata).
     */
    fun parseAllPropInfo(data: ByteArray, version: Int = 0): List<SonyPropDesc> {
        val preferred = if (version >= SonyPtp.SDIO_VERSION_300) EnumLayout.DUAL else EnumLayout.SINGLE
        val other = if (preferred == EnumLayout.DUAL) EnumLayout.SINGLE else EnumLayout.DUAL
        val first = tryParse(data, preferred)
        if (first != null && first.second == 0) return first.first
        val second = tryParse(data, other)
        if (second != null && second.second == 0) return second.first
        return first?.first ?: second?.first ?: throw PtpProtocolException("Lista de propriedades da Sony em formato desconhecido")
    }

    /** (propriedades, bytes que sobraram) ou null se o layout não bate. */
    fun tryParse(data: ByteArray, layout: EnumLayout): Pair<List<SonyPropDesc>, Int>? = try {
        val reader = PtpReader(data)
        val count = reader.i64()
        if (count < 0 || count > MAX_PROPERTIES) {
            null
        } else {
            val list = ArrayList<SonyPropDesc>(count.toInt())
            var plausible = true
            while (plausible && list.size < count) {
                val desc = parseOne(reader, layout)
                plausible = isPlausible(desc)
                if (plausible) list += desc
            }
            if (plausible) list to reader.remaining else null
        }
    } catch (e: PtpProtocolException) {
        null
    }

    private fun parseOne(reader: PtpReader, layout: EnumLayout): SonyPropDesc {
        val code = reader.u16()
        val type = reader.u16()
        if (!PtpDataType.isKnown(type)) throw PtpProtocolException("Tipo 0x%04X desconhecido em 0x%04X".format(type, code))
        val getSet = reader.u8()
        val isEnabled = reader.u8()
        val factory = PtpValues.read(reader, type)
        val current = PtpValues.read(reader, type)
        val form = reader.u8()
        var range: SonyPropDesc.Range? = null
        var values: List<PtpValue> = emptyList()
        var setValues: List<PtpValue> = emptyList()
        when (form) {
            SonyPropDesc.FORM_RANGE -> {
                val min = PtpValues.read(reader, type).asLong() ?: 0
                val max = PtpValues.read(reader, type).asLong() ?: 0
                val step = PtpValues.read(reader, type).asLong() ?: 0
                range = SonyPropDesc.Range(min, max, step)
            }

            SonyPropDesc.FORM_ENUM -> {
                values = List(reader.u16()) { PtpValues.read(reader, type) }
                if (layout == EnumLayout.DUAL) setValues = List(reader.u16()) { PtpValues.read(reader, type) }
            }

            SonyPropDesc.FORM_NONE -> Unit

            else -> throw PtpProtocolException("Forma 0x%02X desconhecida em 0x%04X".format(form, code))
        }
        return SonyPropDesc(code, type, getSet, isEnabled, factory, current, form, range, values, setValues)
    }

    private fun isPlausible(desc: SonyPropDesc): Boolean = desc.code in 0x5000..0xFFFF && desc.getSet <= 2 && desc.isEnabled <= 2

    /**
     * Recorta o JPEG do quadro de live view (GetObject 0xFFFFC002). O quadro começa com um cabeçalho cujos
     * dois primeiros u32 são o deslocamento e o tamanho da imagem; se não baterem com um JPEG, procura o SOI e
     * o EOI no buffer (como o libgphoto2 faz).
     */
    fun extractLiveViewJpeg(data: ByteArray): JpegFrames.Slice? {
        if (data.size >= 8) {
            val reader = PtpReader(data)
            val offset = reader.u32()
            val size = reader.u32()
            if (offset >= 8 && size > 0 && offset + size <= data.size && JpegFrames.startsWithSoi(data, offset.toInt())) {
                return JpegFrames.Slice(offset.toInt(), size.toInt())
            }
        }
        return JpegFrames.extract(data)
    }
}
