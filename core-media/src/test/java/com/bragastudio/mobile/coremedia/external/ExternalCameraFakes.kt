package com.bragastudio.mobile.coremedia.external

import com.bragastudio.mobile.camera.api.CameraAction
import com.bragastudio.mobile.camera.api.CameraControlDriver
import com.bragastudio.mobile.camera.api.CameraDriverFactory
import com.bragastudio.mobile.camera.api.CameraEvent
import com.bragastudio.mobile.camera.api.CameraIdentity
import com.bragastudio.mobile.camera.api.Capability
import com.bragastudio.mobile.camera.api.DriverState
import com.bragastudio.mobile.camera.api.LiveViewFormat
import com.bragastudio.mobile.camera.api.LiveViewFrame
import com.bragastudio.mobile.camera.api.LiveViewSink
import com.bragastudio.mobile.camera.api.LiveViewSource
import com.bragastudio.mobile.camera.api.PropertyId
import com.bragastudio.mobile.camera.api.PropertyState
import com.bragastudio.mobile.camera.api.PropertyValue
import com.bragastudio.mobile.camera.api.RawProperty
import com.bragastudio.mobile.camera.api.UsbDeviceInfo
import com.bragastudio.mobile.camera.api.UsbInterfaceInfo
import com.bragastudio.mobile.camera.api.UsbPipe
import com.bragastudio.mobile.camera.usb.UsbCameraAccess
import com.bragastudio.mobile.camera.usb.mjpeg.MjpegSurfaceWriter
import java.io.IOException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

internal fun camera(key: String = "/dev/bus/usb/001/002", vendor: Int = 0x054C) = UsbDeviceInfo(key, vendor, 0x0D9B, "Sony", "ZV-E10", null, listOf(UsbInterfaceInfo(0, 0, 6, 1, 1)))

internal class FakeLiveView : LiveViewSource {
    override val format = LiveViewFormat.JPEG
    var sink: LiveViewSink? = null
    var stopped = false

    override suspend fun start(sink: LiveViewSink) {
        this.sink = sink
    }

    override suspend fun stop() {
        stopped = true
        sink = null
    }

    fun push(ptsNs: Long) = sink?.onFrame(LiveViewFrame(byteArrayOf(1, 2, 3), 0, 3, LiveViewFormat.JPEG, ptsNs))
}

internal class FakeDriver(val live: FakeLiveView? = FakeLiveView()) : CameraControlDriver {
    override val identity = CameraIdentity("Sony", "ZV-E10", "fake")
    override val state = MutableStateFlow<DriverState>(DriverState.Ready)
    override val capabilities = MutableStateFlow(setOf(Capability.LIVE_VIEW))
    override val properties = MutableStateFlow(mapOf(PropertyId.ISO to PropertyState(PropertyId.ISO, PropertyValue.Iso(400), emptyList(), true)))
    override val recording = MutableStateFlow(false)
    override val events = MutableSharedFlow<CameraEvent>()
    override val diagnostics = MutableStateFlow(emptyList<RawProperty>())
    var closed = false

    override suspend fun set(id: PropertyId, value: PropertyValue): Result<Unit> = Result.success(Unit)

    override suspend fun perform(action: CameraAction): Result<Unit> = Result.success(Unit)

    override fun liveView(): LiveViewSource? = live

    override fun close() {
        closed = true
    }
}

internal class FakeFactory(var failWith: Exception? = null, val drivers: MutableList<FakeDriver> = mutableListOf()) : CameraDriverFactory {
    override val id = "fake"
    override val brand = "Fake"

    override fun match(device: UsbDeviceInfo): Int = if (device.vendorId == 0x054C && device.firstPtpInterface() != null) 10 else 0

    override suspend fun open(device: UsbDeviceInfo, pipe: UsbPipe): CameraControlDriver {
        failWith?.let { throw it }
        return FakeDriver().also { drivers += it }
    }
}

internal class FakePipe : UsbPipe {
    override val maxPacketSize = 512
    override val hasInterruptEndpoint = false
    var closed = false

    override fun bulkOut(data: ByteArray, offset: Int, length: Int, timeoutMs: Int) = length

    override fun bulkIn(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int) = -1

    override fun interruptIn(buffer: ByteArray, timeoutMs: Int) = -1

    override fun close() {
        closed = true
    }
}

internal class FakeUsbAccess(var denyPermission: Boolean = false) : UsbCameraAccess {
    override val devices = MutableStateFlow<List<UsbDeviceInfo>>(emptyList())
    val pipes = mutableListOf<FakePipe>()
    var watching = false

    override fun startWatching() {
        watching = true
    }

    override fun refresh() = Unit

    override fun hasPermission(device: UsbDeviceInfo) = !denyPermission

    override suspend fun open(device: UsbDeviceInfo, usbInterface: UsbInterfaceInfo): UsbPipe {
        if (denyPermission) throw IOException("Acesso USB negado")
        return FakePipe().also { pipes += it }
    }
}

internal class FakeConnector(private val driver: FakeDriver) : ExternalCameraConnector {
    override val activeDriver = MutableStateFlow<com.bragastudio.mobile.camera.api.CameraControlDriver?>(null)
    var disconnects = 0

    override suspend fun connect(): CameraControlDriver {
        activeDriver.value = driver
        return driver
    }

    override suspend fun disconnect() {
        disconnects++
        activeDriver.value = null
    }
}

/** Pintor falso: "desenha" na hora e avisa o ouvinte. */
internal class FakeSink(private val listener: MjpegSurfaceWriter.Listener) : LiveViewSinkFactory.ClosableSink {
    var frames = 0
    var closed = false

    override fun onFrame(frame: LiveViewFrame) {
        frames++
        listener.onFrameDrawn(640, 360, frame.ptsNs)
    }

    override fun close() {
        closed = true
    }
}
