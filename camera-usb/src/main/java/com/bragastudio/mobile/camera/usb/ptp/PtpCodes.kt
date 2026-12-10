package com.bragastudio.mobile.camera.usb.ptp

/** Tipos de container PTP sobre USB (PIMA 15740 / ISO 15740, classe de imagem estática). */
object PtpContainerType {
    const val COMMAND = 1
    const val DATA = 2
    const val RESPONSE = 3
    const val EVENT = 4
}

/** Operações padrão usadas pelo host (os fabricantes acrescentam as suas, 0x9xxx). */
object PtpOperation {
    const val GET_DEVICE_INFO = 0x1001
    const val OPEN_SESSION = 0x1002
    const val CLOSE_SESSION = 0x1003
    const val GET_STORAGE_IDS = 0x1004
    const val GET_STORAGE_INFO = 0x1005
    const val GET_OBJECT_INFO = 0x1008
    const val GET_OBJECT = 0x1009
    const val GET_DEVICE_PROP_DESC = 0x1014
    const val GET_DEVICE_PROP_VALUE = 0x1015
    const val SET_DEVICE_PROP_VALUE = 0x1016
}

object PtpResponseCode {
    const val OK = 0x2001
    const val GENERAL_ERROR = 0x2002
    const val SESSION_NOT_OPEN = 0x2003
    const val OPERATION_NOT_SUPPORTED = 0x2005
    const val PARAMETER_NOT_SUPPORTED = 0x2006
    const val STORE_NOT_AVAILABLE = 0x2013
    const val ACCESS_DENIED = 0x200F
    const val DEVICE_BUSY = 0x2019
    const val INVALID_DEVICE_PROP_VALUE = 0x201C
    const val SESSION_ALREADY_OPEN = 0x201E

    /** A câmera não pôde atender agora, mas pode na próxima tentativa (live view ainda subindo, menu aberto...). */
    fun isTransient(code: Int): Boolean = code == ACCESS_DENIED || code == DEVICE_BUSY

    fun name(code: Int): String = when (code) {
        OK -> "OK"
        GENERAL_ERROR -> "GeneralError"
        SESSION_NOT_OPEN -> "SessionNotOpen"
        OPERATION_NOT_SUPPORTED -> "OperationNotSupported"
        PARAMETER_NOT_SUPPORTED -> "ParameterNotSupported"
        STORE_NOT_AVAILABLE -> "StoreNotAvailable"
        ACCESS_DENIED -> "AccessDenied"
        DEVICE_BUSY -> "DeviceBusy"
        INVALID_DEVICE_PROP_VALUE -> "InvalidDevicePropValue"
        SESSION_ALREADY_OPEN -> "SessionAlreadyOpen"
        else -> "0x%04X".format(code)
    }
}

/** Tipos de dado das propriedades (DataType). Arrays = 0x4000 | tipo base; texto = 0xFFFF. */
object PtpDataType {
    const val INT8 = 0x0001
    const val UINT8 = 0x0002
    const val INT16 = 0x0003
    const val UINT16 = 0x0004
    const val INT32 = 0x0005
    const val UINT32 = 0x0006
    const val INT64 = 0x0007
    const val UINT64 = 0x0008
    const val INT128 = 0x0009
    const val UINT128 = 0x000A
    const val ARRAY_FLAG = 0x4000
    const val STRING = 0xFFFF

    /** Tamanho em bytes de um escalar; null para array, texto ou tipo desconhecido. */
    fun scalarSize(type: Int): Int? = when (type) {
        INT8, UINT8 -> 1
        INT16, UINT16 -> 2
        INT32, UINT32 -> 4
        INT64, UINT64 -> 8
        INT128, UINT128 -> 16
        else -> null
    }

    fun isSigned(type: Int): Boolean = type == INT8 || type == INT16 || type == INT32 || type == INT64 || type == INT128

    fun isArray(type: Int): Boolean = type != STRING && (type and ARRAY_FLAG) != 0 && scalarSize(type and ARRAY_FLAG.inv()) != null

    fun isKnown(type: Int): Boolean = type == STRING || scalarSize(type) != null || isArray(type)

    /** Nome do tipo para o diagnóstico: "UINT16", "AINT8" (array), "STR"; o código em hex se for desconhecido. */
    fun name(type: Int): String = when {
        type == STRING -> "STR"
        isArray(type) -> "A" + name(type and ARRAY_FLAG.inv())
        else -> scalarName(type) ?: "0x%04X".format(type)
    }

    private fun scalarName(type: Int): String? = when (type) {
        INT8 -> "INT8"
        UINT8 -> "UINT8"
        INT16 -> "INT16"
        UINT16 -> "UINT16"
        INT32 -> "INT32"
        UINT32 -> "UINT32"
        INT64 -> "INT64"
        UINT64 -> "UINT64"
        INT128 -> "INT128"
        UINT128 -> "UINT128"
        else -> null
    }
}

/** Falha de transporte (USB): a sessão não serve mais. */
open class PtpIoException(message: String, cause: Throwable? = null) : java.io.IOException(message, cause)

/** Dados fora do formato PTP. */
class PtpProtocolException(message: String) : PtpIoException(message)

/** A câmera respondeu, mas com código diferente de OK. */
class PtpResponseException(val operation: Int, val code: Int) : java.io.IOException("Operação 0x%04X recusada: %s".format(operation, PtpResponseCode.name(code)))
