package com.bragastudio.mobile.coremedia.external

import android.view.Surface
import com.bragastudio.mobile.camera.api.DriverError
import com.bragastudio.mobile.camera.api.DriverState
import com.bragastudio.mobile.core.domain.VideoSources
import com.bragastudio.mobile.corecapture.domain.CaptureDevice
import com.bragastudio.mobile.corecapture.domain.CaptureState
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExternalCameraTest {

    @Test
    fun fpsSnapsToTheConfiguredRateAndIgnoresSmallSwings() {
        val estimator = LiveFpsEstimator()
        assertEquals(30, estimator.update(29.4, 30))
        assertEquals(30, estimator.update(31.9, 30))
        assertEquals(24, estimator.update(24.4, 30))
        // oscilação de 1 quadro não troca o valor publicado (o BSP não reinicia à toa)
        assertEquals(24, estimator.update(25.2, 30))
        assertEquals(27, estimator.update(26.6, 30))
        assertEquals(0, estimator.update(0.0, 30))
        assertEquals(17, estimator.update(16.8, 30))
    }

    @Test
    fun inputSurfaceIsCappedAt1080pWidth() {
        assertEquals(1920 to 1080, ExternalSourceSize.bestFor(3840, 2160))
        assertEquals(1280 to 720, ExternalSourceSize.bestFor(1280, 720))
        assertEquals(1920 to 1012, ExternalSourceSize.bestFor(4096, 2160))
        assertEquals(1920 to 1080, ExternalSourceSize.bestFor(0, 0))
    }

    @Test
    fun registryResolvesSourcesThroughTheFlags() {
        val phone = mockk<CaptureDevice>(relaxed = true)
        val uvc = mockk<CaptureDevice>(relaxed = true)
        val external = mockk<CaptureDevice>(relaxed = true)
        val sony = mockk<CaptureDevice>(relaxed = true)
        val registry = VideoSourceRegistry(
            listOf(
                VideoSourceEntry(VideoSources.CAMERA, "Câmera", phone),
                VideoSourceEntry(VideoSources.USB, "USB", uvc),
                VideoSourceEntry(VideoSources.EXTERNAL, "USB PTP", external),
                VideoSourceEntry(VideoSources.SONY, "Sony", sony),
            ),
            drivers = listOf(FakeFactory()),
        )
        assertSame(external, registry.deviceFor("EXTERNAL"))
        assertSame(uvc, registry.deviceFor(" usb "))
        // Sony Wi-Fi desligada neste build: cai na câmera do celular
        assertSame(phone, registry.deviceFor("SONY"))
        assertSame(phone, registry.deviceFor(null))
        assertEquals(listOf("Camera", "USB", "EXTERNAL"), registry.available().map { it.id })
        assertEquals("USB PTP", registry.label("EXTERNAL"))
        assertEquals("Camera, USB, EXTERNAL [fake]", registry.describe())
    }

    @Test
    fun onlyDevicesWithADriverBecomeCandidates() {
        val list = ExternalCameraMatching.candidates(listOf(camera("a"), camera("b", vendor = 0x1234)), listOf(FakeFactory()))
        assertEquals(listOf("a"), list.map { it.device.key })
        assertEquals("fake", list.single().driverId)
    }

    @Test
    fun hubWaitsForACameraConnectsAndReleasesItOnDetach() = runTest {
        val usb = FakeUsbAccess()
        val factory = FakeFactory()
        val hub = ExternalCameraHub(usb, listOf(factory), StandardTestDispatcher(testScheduler), wallClockMs = { 7L })
        val connecting = async { hub.connect() }
        runCurrent()
        assertTrue(usb.watching)
        assertEquals(ExternalCameraStatus.Searching, hub.status.value)

        usb.devices.value = listOf(camera())
        runCurrent()
        val driver = connecting.await()
        assertSame(factory.drivers.single(), driver)
        assertEquals(ExternalCameraStatus.Connected(driver.identity), hub.status.value)
        assertSame(driver, hub.activeDriver.value)
        // segunda chamada reaproveita o driver ativo
        assertSame(driver, hub.connect())

        usb.devices.value = emptyList()
        runCurrent()
        assertTrue(factory.drivers.single().closed)
        assertNull(hub.activeDriver.value)
        assertTrue(hub.status.value is ExternalCameraStatus.Failed)
        assertEquals(DriverError("Câmera solta: Câmera desconectada do USB", 7L), hub.lastFailure.value)
        hub.disconnect()
        assertEquals(ExternalCameraStatus.Idle, hub.status.value)
    }

    @Test
    fun hubReportsFailureAndRetriesWhenTheUsbChanges() = runTest {
        val usb = FakeUsbAccess()
        val factory = FakeFactory(failWith = IOException("Ajuste Conexão USB para PC Remote"))
        val hub = ExternalCameraHub(usb, listOf(factory), StandardTestDispatcher(testScheduler), wallClockMs = { 42L })
        assertNull(hub.lastFailure.value)
        usb.devices.value = listOf(camera("x"))
        runCurrent()
        val connecting = async { hub.connect() }
        runCurrent()
        assertEquals(ExternalCameraStatus.Failed("Ajuste Conexão USB para PC Remote"), hub.status.value)
        assertEquals(DriverError("Falha ao conectar: Ajuste Conexão USB para PC Remote", 42L), hub.lastFailure.value)
        assertTrue(usb.pipes.single().closed)

        factory.failWith = null
        usb.devices.value = listOf(camera("y")) // câmera replugada (modo trocado)
        runCurrent()
        assertSame(factory.drivers.single(), connecting.await())
        hub.disconnect()
        assertTrue(factory.drivers.single().closed)
    }

    @Test
    fun captureDeviceStreamsPublishesFpsAndStopsCleanly() = runTest {
        val driver = FakeDriver()
        val connector = FakeConnector(driver)
        val sinks = mutableListOf<FakeSink>()
        val device = ExternalCameraCaptureDevice(
            connector,
            LiveViewSinkFactory { _, listener -> FakeSink(listener).also { sinks += it } },
            StandardTestDispatcher(testScheduler),
            clockNs = { testScheduler.currentTime * 1_000_000 },
        )
        assertTrue(device.holdsInputSurfaceAfterStop)
        device.configure("1080p", 30)
        device.start(mockk<Surface>(relaxed = true))
        runCurrent()
        assertEquals(CaptureState.READY, device.state.value)
        assertEquals("Sony ZV-E10", device.deviceName)

        repeat(90) {
            driver.live!!.push(testScheduler.currentTime * 1_000_000)
            advanceTimeBy(33)
        }
        runCurrent()
        assertEquals(30, device.effectiveFps.value)
        assertEquals(90, sinks.single().frames)
        val stats = device.liveViewStats.value
        assertEquals(30, stats.publishedFps)
        assertTrue("fps medido ${stats.measuredFps}", stats.measuredFps in 25.0..35.0)
        assertTrue(stats.framesDrawn in 60L..90L)

        device.stop()
        assertEquals(CaptureState.IDLE, device.state.value)
        assertEquals(0, device.effectiveFps.value)
        assertEquals(LiveViewStats(), device.liveViewStats.value)
        assertTrue(sinks.single().closed)
        assertTrue(driver.live!!.stopped)
        assertEquals(1, connector.disconnects)
    }

    @Test
    fun lostCameraTurnsTheSourceIntoAnError() = runTest {
        val driver = FakeDriver()
        val device = ExternalCameraCaptureDevice(
            FakeConnector(driver),
            LiveViewSinkFactory { _, listener -> FakeSink(listener) },
            StandardTestDispatcher(testScheduler),
            clockNs = { testScheduler.currentTime * 1_000_000 },
        )
        device.start(mockk<Surface>(relaxed = true))
        runCurrent()
        driver.state.value = DriverState.Lost("Câmera desconectada")
        runCurrent()
        assertEquals(CaptureState.ERROR, device.state.value)
        device.stop()
        assertFalse(device.state.value == CaptureState.ERROR)
    }

    @Test
    fun cameraWithoutLiveViewIsAnError() = runTest {
        val device = ExternalCameraCaptureDevice(
            FakeConnector(FakeDriver(live = null)),
            LiveViewSinkFactory { _, listener -> FakeSink(listener) },
            StandardTestDispatcher(testScheduler),
        )
        device.start(mockk<Surface>(relaxed = true))
        runCurrent()
        assertEquals(CaptureState.ERROR, device.state.value)
        device.stop()
    }
}
