package com.bragastudio.mobile.camera.driver.sony

import com.bragastudio.mobile.camera.api.CameraAction
import com.bragastudio.mobile.camera.api.Capability
import com.bragastudio.mobile.camera.api.DriverState
import com.bragastudio.mobile.camera.api.LiveViewFrame
import com.bragastudio.mobile.camera.api.PropertyId
import com.bragastudio.mobile.camera.api.PropertyValue
import com.bragastudio.mobile.camera.api.UsbDeviceInfo
import com.bragastudio.mobile.camera.api.UsbInterfaceInfo
import com.bragastudio.mobile.camera.usb.ptp.PtpDataType
import com.bragastudio.mobile.camera.usb.ptp.PtpOperation
import com.bragastudio.mobile.camera.usb.ptp.PtpReader
import com.bragastudio.mobile.camera.usb.ptp.PtpResponseCode
import com.bragastudio.mobile.camera.usb.ptp.PtpSession
import com.bragastudio.mobile.camera.usb.ptp.PtpWriter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SonyPtpDriverTest {

    /** ZV-E10 simulada: responde ao handshake, às propriedades, ao cartão, ao live view e aos comandos. */
    private class FakeZvE10 {
        val props = SonyFixtures.zvE10Props()
        var jpeg = SonyFixtures.jpeg(1)
        var refuseAbsoluteShutter = false
        val device = FakePtpDevice(dataOutOperations = setOf(SonyPtp.OP_SDIO_SET_EXT_DEVICE_PROP_VALUE, SonyPtp.OP_SDIO_CONTROL_DEVICE), handler = ::handle)

        fun prop(code: Int) = props.first { it.code == code }

        private fun handle(command: FakePtpDevice.Command): FakePtpDevice.Reply = when (command.code) {
            PtpOperation.GET_DEVICE_INFO -> FakePtpDevice.Reply(data = deviceInfo())

            SonyPtp.OP_SDIO_GET_EXT_DEVICE_INFO -> FakePtpDevice.Reply(
                data = SonyFixtures.extDeviceInfo(300, props.map { it.code }, listOf(SonyPtp.CONTROL_MOVIE_REC, SonyPtp.CONTROL_S1_HALF_PRESS, SonyPtp.CONTROL_S2_SHUTTER)),
            )

            SonyPtp.OP_SDIO_GET_ALL_EXT_DEVICE_PROP_INFO -> FakePtpDevice.Reply(data = SonyFixtures.allProps(props, dual = true))

            PtpOperation.GET_STORAGE_IDS -> FakePtpDevice.Reply(data = PtpWriter().u32(1).u32(0x00010001).toByteArray())

            PtpOperation.GET_STORAGE_INFO -> FakePtpDevice.Reply(
                data = PtpWriter().u16(4).u16(3).u16(0).u64(128_000_000_000).u64(100_000_000_000).u32(0).string("").string("SD").toByteArray(),
            )

            PtpOperation.GET_OBJECT -> if (command.params.first() == SonyPtp.LIVE_VIEW_HANDLE) {
                FakePtpDevice.Reply(data = SonyFixtures.liveViewObject(jpeg))
            } else {
                FakePtpDevice.Reply(PtpResponseCode.PARAMETER_NOT_SUPPORTED)
            }

            SonyPtp.OP_SDIO_SET_EXT_DEVICE_PROP_VALUE -> setAbsolute(command)

            SonyPtp.OP_SDIO_CONTROL_DEVICE -> control(command)

            else -> FakePtpDevice.Reply()
        }

        private fun setAbsolute(command: FakePtpDevice.Command): FakePtpDevice.Reply {
            val p = prop(command.params.first())
            if (refuseAbsoluteShutter && p.code == SonyPtp.PROP_SHUTTER_SPEED) return FakePtpDevice.Reply(PtpResponseCode.ACCESS_DENIED)
            val reader = PtpReader(command.data!!)
            p.current = when (p.type) {
                PtpDataType.UINT16 -> reader.u16().toLong()
                PtpDataType.INT16 -> reader.i16().toLong()
                else -> reader.u32()
            }
            return FakePtpDevice.Reply()
        }

        private fun control(command: FakePtpDevice.Command): FakePtpDevice.Reply {
            val code = command.params.first()
            if (code == SonyPtp.PROP_SHUTTER_SPEED) {
                val p = prop(code)
                val direction = if (command.data!![0].toInt() and 0xFF == 0x01) 1 else -1
                val index = (p.values.indexOf(p.current) + direction).coerceIn(0, p.values.lastIndex)
                p.current = p.values[index]
            }
            return FakePtpDevice.Reply()
        }

        private fun deviceInfo(): ByteArray = PtpWriter()
            .u16(100).u32(0x11).u16(100).string("Sony PTP Extensions").u16(0)
            .u32(0).u32(0).u32(0).u32(0).u32(0)
            .string("Sony Corporation").string("ZV-E10").string("2.01").string("0123456789")
            .toByteArray()
    }

    private val usbDevice = UsbDeviceInfo("/dev/bus/usb/001/002", 0x054C, 0x0D9B, "Sony", "ZV-E10", null, listOf(UsbInterfaceInfo(0, 0, 6, 1, 1)))

    private fun TestScope.driverFor(camera: FakeZvE10): SonyPtpDriver {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val settings = SonyPtpDriver.Settings(clockNs = { testScheduler.currentTime * 1_000_000 }, wallClockMs = { WALL_CLOCK_MS + testScheduler.currentTime })
        return SonyPtpDriver(PtpSession(camera.device), usbDevice, settings, dispatcher)
    }

    private fun FakeZvE10.controls() = device.commands.filter { it.code == SonyPtp.OP_SDIO_CONTROL_DEVICE }

    @Test
    fun handshakeFollowsTheSdioSequenceAndPublishesTheCamera() = runTest {
        val camera = FakeZvE10()
        val driver = driverFor(camera)
        try {
            driver.connect()
            val sequence = camera.device.commands.map { it.code to it.params }
            assertEquals(PtpOperation.OPEN_SESSION to listOf(1), sequence[0])
            assertEquals(PtpOperation.GET_DEVICE_INFO to emptyList<Int>(), sequence[1])
            assertEquals(SonyPtp.OP_SDIO_CONNECT to listOf(1, 0, 0), sequence[2])
            assertEquals(SonyPtp.OP_SDIO_CONNECT to listOf(2, 0, 0), sequence[3])
            assertEquals(SonyPtp.OP_SDIO_GET_EXT_DEVICE_INFO to listOf(SonyPtp.SDIO_VERSION_300), sequence[4])
            assertEquals(SonyPtp.OP_SDIO_CONNECT to listOf(3, 0, 0), sequence[5])
            assertEquals(SonyPtp.OP_SDIO_GET_ALL_EXT_DEVICE_PROP_INFO, sequence[6].first)

            assertEquals(DriverState.Ready, driver.state.value)
            assertEquals("Sony ZV-E10", driver.identity.displayName)
            assertEquals("2.01", driver.identity.firmware)
            assertEquals(300, driver.protocolVersion)
            val properties = driver.properties.value
            assertEquals(PropertyValue.Iso(400), properties.getValue(PropertyId.ISO).value)
            assertEquals(PropertyValue.Percent(76), properties.getValue(PropertyId.BATTERY).value)
            assertEquals(
                PropertyValue.Storage(present = true, freeBytes = 100_000_000_000, capacityBytes = 128_000_000_000, label = "SD"),
                properties.getValue(PropertyId.STORAGE).value,
            )
            assertTrue(Capability.REC_ON_CAMERA in driver.capabilities.value)
            assertTrue(Capability.MANUAL_FOCUS_STEP !in driver.capabilities.value)
        } finally {
            driver.close()
        }
    }

    @Test
    fun diagnosticsCarryProtocolBatteryAndStorageRaw() = runTest {
        val camera = FakeZvE10()
        val driver = driverFor(camera)
        try {
            driver.connect()
            val diagnostics = driver.driverDiagnostics.value
            assertEquals("PTP com extensão SDIO 3.00", diagnostics.protocol)
            assertEquals("SDIOGetAllExtDevicePropInfo (0x9209)", diagnostics.propertiesSource)
            assertEquals("0xD218 = 76% (0x4C), INT8 (0x0001), getSet=0 isEnabled=1", diagnostics.batteryRaw)
            assertEquals(
                "GetStorageIDs: [0x00010001]; 0x00010001 livre 100000000000 B de 128000000000 B, tipo 0x0004, acesso 0, rótulo \"SD\"",
                diagnostics.storageRaw,
            )
            assertNull(diagnostics.lastError)
            val iso = driver.diagnostics.value.first { it.code == SonyPtp.PROP_ISO }
            assertEquals("UINT32 (0x0006)", iso.dataType)
            assertEquals(1, iso.isEnabled)
        } finally {
            driver.close()
        }
    }

    @Test
    fun refusedStorageAndBusyLiveViewAreRecorded() = runTest {
        val camera = FakeZvE10()
        val inner = camera.device.handler
        camera.device.handler = {
            when (it.code) {
                PtpOperation.GET_STORAGE_IDS -> FakePtpDevice.Reply(PtpResponseCode.OPERATION_NOT_SUPPORTED)
                PtpOperation.GET_OBJECT -> FakePtpDevice.Reply(PtpResponseCode.DEVICE_BUSY)
                else -> inner(it)
            }
        }
        val driver = driverFor(camera)
        try {
            driver.connect()
            assertEquals("GetStorageIDs recusado: OperationNotSupported", driver.driverDiagnostics.value.storageRaw)
            driver.liveView().start { }
            advanceTimeBy(100)
            runCurrent()
            val error = driver.driverDiagnostics.value.lastError
            assertEquals("GetObject 0xFFFFC002 (live view): DeviceBusy (transitório)", error?.message)
            // o mesmo erro repetido não troca a hora do primeiro
            assertTrue(error!!.atEpochMs < WALL_CLOCK_MS + 100)
            driver.liveView().stop()
        } finally {
            driver.close()
        }
    }

    @Test
    fun liveViewDeliversEachNewJpegOnce() = runTest {
        val camera = FakeZvE10()
        val driver = driverFor(camera)
        val frames = mutableListOf<LiveViewFrame>()
        try {
            driver.connect()
            driver.liveView().start { frames += it }
            advanceTimeBy(100)
            runCurrent()
            assertEquals(1, frames.size)
            val frame = frames.single()
            assertEquals(camera.jpeg.toList(), frame.data.copyOfRange(frame.offset, frame.offset + frame.length).toList())
            camera.jpeg = SonyFixtures.jpeg(2)
            advanceTimeBy(100)
            runCurrent()
            assertEquals(2, frames.size)
            assertTrue(camera.device.commands.any { it.code == PtpOperation.GET_OBJECT && it.params == listOf(SonyPtp.LIVE_VIEW_HANDLE) })
            driver.liveView().stop()
        } finally {
            driver.close()
        }
    }

    @Test
    fun isoIsSetAbsolutely() = runTest {
        val camera = FakeZvE10()
        val driver = driverFor(camera)
        try {
            driver.connect()
            assertTrue(driver.set(PropertyId.ISO, PropertyValue.Iso(800)).isSuccess)
            val set = camera.device.commands.last { it.code == SonyPtp.OP_SDIO_SET_EXT_DEVICE_PROP_VALUE }
            assertEquals(listOf(SonyPtp.PROP_ISO), set.params)
            assertEquals(800L, PtpReader(set.data!!).u32())
            advanceTimeBy(600)
            runCurrent()
            assertEquals(PropertyValue.Iso(800), driver.properties.value.getValue(PropertyId.ISO).value)
        } finally {
            driver.close()
        }
    }

    @Test
    fun stepPropertyMovesToTheNeighbourValue() = runTest {
        val camera = FakeZvE10()
        val driver = driverFor(camera)
        try {
            driver.connect()
            assertTrue(driver.perform(CameraAction.StepProperty(PropertyId.APERTURE, 1)).isSuccess)
            assertEquals(560L, camera.prop(SonyPtp.PROP_F_NUMBER).current)
        } finally {
            driver.close()
        }
    }

    @Test
    fun dialPropertiesAreSteppedWhenAbsoluteSetIsRefused() = runTest {
        val camera = FakeZvE10().apply { refuseAbsoluteShutter = true }
        val driver = driverFor(camera)
        try {
            driver.connect()
            assertTrue(driver.set(PropertyId.SHUTTER, PropertyValue.Shutter(1, 100)).isSuccess)
            assertEquals(SonyFixtures.shutter(1, 100), camera.prop(SonyPtp.PROP_SHUTTER_SPEED).current)
            assertEquals(2, camera.controls().count { it.params == listOf(SonyPtp.PROP_SHUTTER_SPEED) })
        } finally {
            driver.close()
        }
    }

    @Test
    fun recordUsesTheMovieButton() = runTest {
        val camera = FakeZvE10()
        val driver = driverFor(camera)
        try {
            driver.connect()
            assertTrue(driver.perform(CameraAction.Record(start = true)).isSuccess)
            assertTrue(driver.recording.value)
            assertTrue(driver.perform(CameraAction.Record(start = false)).isSuccess)
            val movie = camera.controls().filter { it.params == listOf(SonyPtp.CONTROL_MOVIE_REC) }
            assertEquals(listOf(2, 1), movie.map { PtpReader(it.data!!).u16() })
            assertEquals(false, driver.recording.value)
        } finally {
            driver.close()
        }
    }

    @Test
    fun readOnlyPropertyIsRefusedWithoutTalkingToTheCamera() = runTest {
        val camera = FakeZvE10()
        val driver = driverFor(camera)
        try {
            driver.connect()
            val before = camera.device.commands.size
            assertTrue(driver.set(PropertyId.BATTERY, PropertyValue.Percent(100)).isFailure)
            assertEquals(before, camera.device.commands.size)
        } finally {
            driver.close()
        }
    }

    @Test
    fun usbFailureMarksTheDriverLost() = runTest {
        val camera = FakeZvE10()
        val driver = driverFor(camera)
        try {
            driver.connect()
            camera.device.failReads = true
            advanceTimeBy(600)
            runCurrent()
            assertTrue(driver.state.value is DriverState.Lost)
        } finally {
            driver.close()
        }
    }

    @Test
    fun refusedHandshakeExplainsThePcRemoteMode() = runTest {
        val camera = FakeZvE10()
        val inner = camera.device.handler
        camera.device.handler = { if (it.code == SonyPtp.OP_SDIO_CONNECT) FakePtpDevice.Reply(PtpResponseCode.OPERATION_NOT_SUPPORTED) else inner(it) }
        val driver = driverFor(camera)
        try {
            driver.connect()
            throw AssertionError("deveria falhar")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("PC Remote"))
            assertEquals("Conexão: Operação 0x9201 recusada: OperationNotSupported", driver.driverDiagnostics.value.lastError?.message)
        } finally {
            driver.close()
        }
    }

    private companion object {
        const val WALL_CLOCK_MS = 1_765_000_000_000L
    }
}
