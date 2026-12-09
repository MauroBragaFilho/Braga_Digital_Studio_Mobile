package com.bragastudio.mobile.camera.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.bragastudio.mobile.camera.api.UsbDeviceInfo
import com.bragastudio.mobile.camera.api.UsbInterfaceInfo
import com.bragastudio.mobile.camera.api.UsbPipe
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** O que o app precisa do USB para as câmeras externas (o [UsbCameraHost] no aparelho; falsos nos testes). */
interface UsbCameraAccess {
    /** Dispositivos USB conectados agora. */
    val devices: StateFlow<List<UsbDeviceInfo>>

    /** Começa a acompanhar conexões e desconexões. Idempotente. */
    fun startWatching()

    fun refresh()

    fun hasPermission(device: UsbDeviceInfo): Boolean

    /** Pede permissão (se preciso), abre o dispositivo e reivindica [usbInterface]. Lança [UsbAccessException]. */
    suspend fun open(device: UsbDeviceInfo, usbInterface: UsbInterfaceInfo): UsbPipe
}

/** Acompanha os dispositivos USB e abre canais autorizados pelo [UsbPermissionBroker]. */
class UsbCameraHost(
    context: Context,
    private val broker: UsbPermissionBroker,
) : UsbCameraAccess {

    private val app: Context = context.applicationContext
    private val manager: UsbManager? = app.getSystemService(UsbManager::class.java)
    private val watching = AtomicBoolean(false)
    private val _devices = MutableStateFlow<List<UsbDeviceInfo>>(emptyList())
    override val devices: StateFlow<List<UsbDeviceInfo>> = _devices.asStateFlow()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }

    override fun startWatching() {
        if (!watching.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        // Broadcasts do sistema chegam a receptor não exportado.
        app.registerNotExportedReceiver(receiver, filter)
        refresh()
    }

    override fun refresh() {
        val list = manager?.deviceList?.values.orEmpty()
        _devices.value = list.map { it.toInfo() }.sortedBy { it.key }
    }

    override fun hasPermission(device: UsbDeviceInfo): Boolean = find(device)?.let { broker.hasPermission(it) } == true

    override suspend fun open(device: UsbDeviceInfo, usbInterface: UsbInterfaceInfo): UsbPipe {
        val manager = manager ?: throw UsbAccessException(UsbAccessException.Reason.OPEN_FAILED, "Este aparelho não tem host USB")
        val usbDevice = find(device) ?: throw UsbAccessException(UsbAccessException.Reason.NOT_FOUND, "A câmera foi desconectada")
        if (!broker.request(usbDevice)) throw UsbAccessException(UsbAccessException.Reason.PERMISSION_DENIED, "Acesso USB negado")
        return withContext(Dispatchers.IO) { UsbTransport.open(manager, usbDevice, usbInterface.index) }
    }

    private fun find(device: UsbDeviceInfo): UsbDevice? = manager?.deviceList?.get(device.key)

    private fun UsbDevice.toInfo(): UsbDeviceInfo = UsbDeviceInfo(
        key = deviceName,
        vendorId = vendorId,
        productId = productId,
        manufacturer = manufacturerName,
        product = productName,
        // Android 10+ só deixa ler o serial com permissão.
        serial = if (broker.hasPermission(this)) runCatching { serialNumber }.getOrNull() else null,
        interfaces = (0 until interfaceCount).map { index ->
            val usbInterface = getInterface(index)
            UsbInterfaceInfo(
                index = index,
                id = usbInterface.id,
                interfaceClass = usbInterface.interfaceClass,
                subclass = usbInterface.interfaceSubclass,
                protocol = usbInterface.interfaceProtocol,
            )
        },
    )
}
