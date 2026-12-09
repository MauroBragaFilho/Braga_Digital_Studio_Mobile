package com.bragastudio.mobile.featurepreview

import com.bragastudio.mobile.camera.api.CameraIdentity
import com.bragastudio.mobile.camera.api.PropertyId
import com.bragastudio.mobile.camera.api.PropertyState
import com.bragastudio.mobile.camera.api.PropertyValue
import com.bragastudio.mobile.corecapture.domain.CaptureState
import com.bragastudio.mobile.coremedia.external.ExternalCameraStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalCameraMessagesTest {

    private val zvE10 = CameraIdentity("Sony", "ZV-E10", "sony-ptp")

    @Test
    fun noOverlayOnceTheLiveViewArrives() {
        assertNull(ExternalCameraMessages.overlay(ExternalCameraStatus.Connected(zvE10), CaptureState.READY))
        assertNull(ExternalCameraMessages.overlay(ExternalCameraStatus.Connected(zvE10), CaptureState.RECORDING))
    }

    @Test
    fun failureShowsTheReasonThePcRemoteHintAndRetry() {
        val overlay = ExternalCameraMessages.overlay(ExternalCameraStatus.Failed("Acesso USB negado"), CaptureState.INITIALIZING)!!
        assertTrue(overlay.isError)
        assertTrue(overlay.showRetry)
        assertEquals("Acesso USB negado", overlay.detail)
        assertTrue(overlay.hint!!.contains("PC Remote"))
    }

    @Test
    fun waitingStatesExplainWhatIsHappening() {
        val searching = ExternalCameraMessages.overlay(ExternalCameraStatus.Searching, CaptureState.INITIALIZING)!!
        assertEquals("Conecte a câmera por USB", searching.title)
        assertFalse(searching.showRetry)
        assertEquals("Conectando a Sony ZV-E10...", ExternalCameraMessages.overlay(ExternalCameraStatus.Connecting("Sony ZV-E10"), CaptureState.INITIALIZING)!!.title)
        assertEquals("Abrindo o live view de Sony ZV-E10...", ExternalCameraMessages.overlay(ExternalCameraStatus.Connected(zvE10), CaptureState.INITIALIZING)!!.title)
        val stopped = ExternalCameraMessages.overlay(ExternalCameraStatus.Connected(zvE10), CaptureState.ERROR)!!
        assertTrue(stopped.isError && stopped.showRetry)
    }

    @Test
    fun chipAndSummaryValues() {
        val properties = mapOf(
            PropertyId.BATTERY to PropertyState(PropertyId.BATTERY, PropertyValue.Percent(76), emptyList(), false),
            PropertyId.STORAGE to PropertyState(PropertyId.STORAGE, PropertyValue.Storage(true, 12_400_000_000, 64_000_000_000), emptyList(), false),
            PropertyId.APERTURE to PropertyState(PropertyId.APERTURE, PropertyValue.FNumber(280), emptyList(), true),
        )
        assertEquals("Sony ZV-E10", ExternalCameraMessages.chip(ExternalCameraStatus.Connected(zvE10)))
        assertEquals("76%", ExternalCameraMessages.battery(properties))
        assertEquals("f/2.8", ExternalCameraMessages.value(properties, PropertyId.APERTURE))
        assertEquals("--", ExternalCameraMessages.value(properties, PropertyId.ISO))
        assertEquals("Sem cartão", ExternalCameraMessages.storageShort(mapOf(PropertyId.STORAGE to PropertyState(PropertyId.STORAGE, PropertyValue.Storage(false), emptyList(), false))))
        assertEquals("--", ExternalCameraMessages.storageShort(emptyMap()))
    }

    @Test
    fun sourceLabelsAndExternalFeeds() {
        assertEquals("Câmera digital USB", VideoSourceLabels.of("EXTERNAL"))
        assertEquals("Câmera USB (UVC)", VideoSourceLabels.of("USB"))
        assertEquals("Câmera do celular", VideoSourceLabels.of("Camera"))
        assertTrue(VideoSourceLabels.isExternalFeed("EXTERNAL"))
        assertTrue(VideoSourceLabels.isExternalFeed("USB"))
        assertFalse(VideoSourceLabels.isExternalFeed("Camera"))
    }
}
