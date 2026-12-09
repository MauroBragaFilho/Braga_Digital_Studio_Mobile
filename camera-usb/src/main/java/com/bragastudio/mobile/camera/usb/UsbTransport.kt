package com.bragastudio.mobile.camera.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import com.bragastudio.mobile.camera.api.UsbPipe
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [UsbPipe] sobre `UsbDeviceConnection`: interface reivindicada com `force = true` (a galeria ou o MTP do
 * sistema podem estar segurando a câmera), endpoints bulk IN/OUT e o de interrupção (eventos), se houver.
 */
class UsbTransport private constructor(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val bulkInEndpoint: UsbEndpoint,
    private val bulkOutEndpoint: UsbEndpoint,
    private val interruptEndpoint: UsbEndpoint?,
) : UsbPipe {

    private val closed = AtomicBoolean(false)

    override val maxPacketSize: Int = bulkInEndpoint.maxPacketSize

    override val hasInterruptEndpoint: Boolean = interruptEndpoint != null

    // Android 9+ aceita transferências grandes numa chamada só; antes, 16 KB.
    override val maxTransferSize: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) LARGE_TRANSFER else UsbPipe.DEFAULT_MAX_TRANSFER

    override fun bulkOut(data: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int = transfer { connection.bulkTransfer(bulkOutEndpoint, data, offset, length, timeoutMs) }

    override fun bulkIn(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int = transfer { connection.bulkTransfer(bulkInEndpoint, buffer, offset, length, timeoutMs) }

    override fun interruptIn(buffer: ByteArray, timeoutMs: Int): Int {
        val endpoint = interruptEndpoint ?: return -1
        return transfer { connection.bulkTransfer(endpoint, buffer, 0, buffer.size, timeoutMs) }
    }

    private inline fun transfer(block: () -> Int): Int {
        if (closed.get()) return -1
        return try {
            block()
        } catch (e: RuntimeException) {
            // conexão fechada no meio da chamada (câmera desplugada)
            -1
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { connection.releaseInterface(usbInterface) }
        runCatching { connection.close() }
    }

    companion object {
        private const val LARGE_TRANSFER = 256 * 1024

        /** Abre e reivindica a interface [interfaceIndex]. Lança [UsbAccessException]. */
        fun open(manager: UsbManager, device: UsbDevice, interfaceIndex: Int): UsbTransport {
            if (interfaceIndex !in 0 until device.interfaceCount) {
                throw UsbAccessException(UsbAccessException.Reason.OPEN_FAILED, "Interface $interfaceIndex não existe em ${device.deviceName}")
            }
            val usbInterface = device.getInterface(interfaceIndex)
            var bulkIn: UsbEndpoint? = null
            var bulkOut: UsbEndpoint? = null
            var interrupt: UsbEndpoint? = null
            for (i in 0 until usbInterface.endpointCount) {
                val endpoint = usbInterface.getEndpoint(i)
                val isIn = endpoint.direction == UsbConstants.USB_DIR_IN
                when (endpoint.type) {
                    UsbConstants.USB_ENDPOINT_XFER_BULK -> if (isIn) bulkIn = endpoint else bulkOut = endpoint
                    UsbConstants.USB_ENDPOINT_XFER_INT -> if (isIn) interrupt = endpoint
                }
            }
            if (bulkIn == null || bulkOut == null) {
                throw UsbAccessException(UsbAccessException.Reason.OPEN_FAILED, "A interface não tem endpoints bulk de entrada e saída")
            }
            val connection = manager.openDevice(device)
                ?: throw UsbAccessException(UsbAccessException.Reason.OPEN_FAILED, "O Android não abriu o dispositivo USB")
            if (!connection.claimInterface(usbInterface, true)) {
                connection.close()
                throw UsbAccessException(UsbAccessException.Reason.INTERFACE_BUSY, "Outro app está usando a câmera (interface ocupada)")
            }
            return UsbTransport(connection, usbInterface, bulkIn, bulkOut, interrupt)
        }
    }
}

/** Falha ao obter o canal USB. */
class UsbAccessException(val reason: Reason, message: String) : java.io.IOException(message) {
    enum class Reason {
        NOT_FOUND,
        PERMISSION_DENIED,
        OPEN_FAILED,
        INTERFACE_BUSY,
    }
}
