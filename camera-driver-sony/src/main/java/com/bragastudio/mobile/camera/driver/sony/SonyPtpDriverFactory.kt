package com.bragastudio.mobile.camera.driver.sony

import com.bragastudio.mobile.camera.api.CameraControlDriver
import com.bragastudio.mobile.camera.api.CameraDriverFactory
import com.bragastudio.mobile.camera.api.UsbDeviceInfo
import com.bragastudio.mobile.camera.api.UsbPipe
import com.bragastudio.mobile.camera.usb.ptp.PtpSession
import kotlin.coroutines.cancellation.CancellationException

/**
 * Câmeras Sony por USB no modo "PC Remote" (ZV-E10, A7 III/IV, A6xxx, FX30...): fabricante 0x054C com
 * interface de imagem estática (classe 6, subclasse 1, protocolo 1). No modo "Mass Storage" a câmera não
 * expõe essa interface e não casa.
 */
class SonyPtpDriverFactory : CameraDriverFactory {
    override val id: String = ID
    override val brand: String = "Sony"

    override fun match(device: UsbDeviceInfo): Int = if (device.vendorId == SonyPtp.VENDOR_ID && device.firstPtpInterface() != null) SCORE else 0

    override suspend fun open(device: UsbDeviceInfo, pipe: UsbPipe): CameraControlDriver {
        val driver = SonyPtpDriver(PtpSession(pipe), device)
        try {
            driver.connect()
        } catch (e: CancellationException) {
            driver.close()
            throw e
        } catch (e: Exception) {
            driver.close()
            throw e
        }
        return driver
    }

    companion object {
        const val ID = "sony-ptp"
        private const val SCORE = 100
    }
}
