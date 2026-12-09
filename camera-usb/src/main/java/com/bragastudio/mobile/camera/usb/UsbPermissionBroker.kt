package com.bragastudio.mobile.camera.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Porteiro ÚNICO de permissão USB das câmeras externas. Um pedido por vez.
 *
 * - `PendingIntent` explícita (`setPackage`) e `FLAG_MUTABLE`: o sistema precisa preencher os extras
 *   (dispositivo e resultado), e o Android 14+ recusa intent implícita mutável.
 * - Receptor `RECEIVER_NOT_EXPORTED`: só o próprio app (via a PendingIntent) consegue responder; e o
 *   resultado vem sempre do `UsbManager.hasPermission`, nunca do extra da intent.
 * - Dispositivos de classe 6 (PTP) não exigem a permissão `CAMERA` (só o UVC exige).
 *
 * Os drivers nunca pedem permissão: recebem o canal já autorizado.
 */
class UsbPermissionBroker(context: Context) {

    private val app: Context = context.applicationContext
    private val usbManager: UsbManager? = app.getSystemService(UsbManager::class.java)
    private val mutex = Mutex()
    private val action = "${app.packageName}.CAMERA_USB_PERMISSION"

    fun hasPermission(device: UsbDevice): Boolean = usbManager?.hasPermission(device) == true

    /** true se o usuário liberou (ou já estava liberado); false se negou ou não respondeu em [timeoutMs]. */
    suspend fun request(device: UsbDevice, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean = mutex.withLock {
        val manager = usbManager ?: return@withLock false
        if (manager.hasPermission(device)) return@withLock true
        withTimeoutOrNull(timeoutMs) { awaitAnswer(manager, device) } ?: false
    }

    private suspend fun awaitAnswer(manager: UsbManager, device: UsbDevice): Boolean = suspendCancellableCoroutine { cont ->
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != action) return
                val answered = intent.usbDeviceExtra()
                if (answered != null && answered.deviceName != device.deviceName) return
                runCatching { app.unregisterReceiver(this) }
                // vale o que o UsbManager diz (o extra só acorda a espera)
                if (cont.isActive) cont.resume(manager.hasPermission(device))
            }
        }
        app.registerNotExportedReceiver(receiver, IntentFilter(action))
        cont.invokeOnCancellation { runCatching { app.unregisterReceiver(receiver) } }
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pending = PendingIntent.getBroadcast(
            app,
            REQUEST_CODE,
            Intent(action).setPackage(app.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or mutable,
        )
        manager.requestPermission(device, pending)
    }

    private companion object {
        const val REQUEST_CODE = 0x5054 // "PT"
        const val DEFAULT_TIMEOUT_MS = 120_000L
    }
}
