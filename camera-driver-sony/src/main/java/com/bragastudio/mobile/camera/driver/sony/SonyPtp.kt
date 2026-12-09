package com.bragastudio.mobile.camera.driver.sony

/**
 * Códigos da extensão Sony do PTP (modo USB "PC Remote"), como o libgphoto2 e o Camera Remote SDK os usam.
 * Os marcados "a confirmar" ainda não foram vistos numa ZV-E10 real: a tela de diagnóstico mostra todos os
 * códigos que a câmera informa, para corrigir a tabela no primeiro teste.
 */
object SonyPtp {
    const val VENDOR_ID = 0x054C

    // Operações SDIO
    const val OP_SDIO_CONNECT = 0x9201
    const val OP_SDIO_GET_EXT_DEVICE_INFO = 0x9202
    const val OP_SDIO_SET_EXT_DEVICE_PROP_VALUE = 0x9205
    const val OP_SDIO_CONTROL_DEVICE = 0x9207
    const val OP_SDIO_GET_ALL_EXT_DEVICE_PROP_INFO = 0x9209

    /** Versões do protocolo SDIO pedidas no 0x9202 (3.00 primeiro, depois 2.00). */
    const val SDIO_VERSION_300 = 0x012C
    const val SDIO_VERSION_200 = 0x00C8

    /** Objeto virtual do live view (GetObject devolve o quadro JPEG atual). */
    const val LIVE_VIEW_HANDLE = 0xFFFFC002.toInt()

    // Propriedades (padrão PTP)
    const val PROP_WHITE_BALANCE = 0x5005
    const val PROP_F_NUMBER = 0x5007
    const val PROP_FOCUS_MODE = 0x500A
    const val PROP_EXPOSURE_PROGRAM = 0x500E
    const val PROP_EXPOSURE_BIAS = 0x5010

    // Propriedades Sony
    const val PROP_SHUTTER_SPEED = 0xD20D
    const val PROP_COLOR_TEMPERATURE = 0xD20F
    const val PROP_BATTERY_LEVEL = 0xD218 // a confirmar
    const val PROP_ISO = 0xD21E

    // Controles (botões) via 0x9207: 2 = apertar, 1 = soltar
    const val CONTROL_S1_HALF_PRESS = 0xD2C1
    const val CONTROL_S2_SHUTTER = 0xD2C2
    const val CONTROL_MOVIE_REC = 0xD2C8
    const val CONTROL_NEAR_FAR = 0xD2D1

    const val BUTTON_DOWN = 2L
    const val BUTTON_UP = 1L

    // Eventos
    const val EVENT_OBJECT_ADDED = 0xC201
    const val EVENT_OBJECT_REMOVED = 0xC202
    const val EVENT_PROPERTY_CHANGED = 0xC203

    /** ISO automático (24 bits de baixo); os 8 de cima marcam redução de ruído multiquadro. */
    const val ISO_AUTO = 0x00FFFFFFL

    /** Nome legível dos códigos conhecidos (diagnóstico). */
    fun propertyName(code: Int): String = when (code) {
        PROP_WHITE_BALANCE -> "Balanço de branco"
        PROP_F_NUMBER -> "Abertura"
        PROP_FOCUS_MODE -> "Modo de foco"
        PROP_EXPOSURE_PROGRAM -> "Modo de exposição"
        PROP_EXPOSURE_BIAS -> "Compensação"
        PROP_SHUTTER_SPEED -> "Obturador"
        PROP_COLOR_TEMPERATURE -> "Temperatura de cor"
        PROP_BATTERY_LEVEL -> "Bateria"
        PROP_ISO -> "ISO"
        CONTROL_S1_HALF_PRESS -> "Meio-clique (S1)"
        CONTROL_S2_SHUTTER -> "Disparo (S2)"
        CONTROL_MOVIE_REC -> "Gravar vídeo"
        CONTROL_NEAR_FAR -> "Foco perto/longe"
        else -> "0x%04X".format(code)
    }
}
