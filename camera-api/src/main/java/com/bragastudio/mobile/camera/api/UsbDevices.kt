package com.bragastudio.mobile.camera.api

/** Interface de um dispositivo USB, sem tipos do Android. [index] é a posição no dispositivo. */
data class UsbInterfaceInfo(
    val index: Int,
    val id: Int,
    val interfaceClass: Int,
    val subclass: Int,
    val protocol: Int,
) {
    /** Imagem estática / PTP (classe 6, subclasse 1, protocolo 1): o modo "PC Remote" das câmeras. */
    val isPtp: Boolean get() = interfaceClass == PTP_CLASS && subclass == PTP_SUBCLASS && protocol == PTP_PROTOCOL

    companion object {
        const val PTP_CLASS = 6
        const val PTP_SUBCLASS = 1
        const val PTP_PROTOCOL = 1
    }
}

/**
 * Dispositivo USB conectado, como o host o descreve aos drivers. [key] identifica o dispositivo
 * enquanto ele estiver plugado (o nome do nó no sistema); [serial] só é legível com permissão.
 */
data class UsbDeviceInfo(
    val key: String,
    val vendorId: Int,
    val productId: Int,
    val manufacturer: String? = null,
    val product: String? = null,
    val serial: String? = null,
    val interfaces: List<UsbInterfaceInfo> = emptyList(),
) {
    val displayName: String
        get() = listOfNotNull(manufacturer?.trim(), product?.trim())
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .ifEmpty { "USB %04X:%04X".format(vendorId, productId) }

    fun firstPtpInterface(): UsbInterfaceInfo? = interfaces.firstOrNull { it.isPtp }
}

/**
 * Canal USB bruto, já autorizado pelo usuário e com a interface do driver reivindicada. As leituras e
 * escritas bloqueiam até [timeoutMs] e devolvem a quantidade de bytes, ou um valor negativo em erro ou
 * tempo esgotado. O host cria e fecha o canal; o driver só o usa.
 */
interface UsbPipe : AutoCloseable {
    /** Tamanho máximo de pacote do endpoint bulk de entrada (512 em USB 2.0 high-speed). */
    val maxPacketSize: Int

    /** Há endpoint de interrupção (eventos da câmera)? */
    val hasInterruptEndpoint: Boolean

    /** Maior leitura ou escrita por chamada (o Android antes do 9 limita a 16 KB). */
    val maxTransferSize: Int get() = DEFAULT_MAX_TRANSFER

    companion object {
        const val DEFAULT_MAX_TRANSFER = 16 * 1024
    }

    fun bulkOut(data: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int

    fun bulkIn(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int

    fun interruptIn(buffer: ByteArray, timeoutMs: Int): Int
}
