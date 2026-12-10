package com.bragastudio.mobile.featurepreview

import com.bragastudio.mobile.camera.api.CameraIdentity
import com.bragastudio.mobile.camera.api.Capability
import com.bragastudio.mobile.camera.api.DriverDiagnostics
import com.bragastudio.mobile.camera.api.DriverError
import com.bragastudio.mobile.camera.api.DriverState
import com.bragastudio.mobile.camera.api.PropertyId
import com.bragastudio.mobile.camera.api.PropertyState
import com.bragastudio.mobile.camera.api.PropertyValue
import com.bragastudio.mobile.camera.api.RawProperty
import com.bragastudio.mobile.corecapture.domain.CaptureState
import com.bragastudio.mobile.coremedia.external.ExternalCameraStatus
import com.bragastudio.mobile.coremedia.external.LiveViewStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalCameraDiagnosticsReportTest {

    private val identity = CameraIdentity(brand = "Marca", model = "Modelo X", driverId = "driver-x", firmware = "2.01", serial = "0123")

    private fun input(
        status: ExternalCameraStatus = ExternalCameraStatus.Connected(this.identity),
        identity: CameraIdentity? = this.identity,
        driver: DriverDiagnostics = DriverDiagnostics(),
        raw: List<RawProperty> = emptyList(),
        hubFailure: DriverError? = null,
    ) = ExternalCameraDiagnosticsReport.Input(
        generatedAtMs = 1_000,
        status = status,
        identity = identity,
        driverState = if (identity == null) null else DriverState.Ready,
        captureState = CaptureState.READY,
        liveView = LiveViewStats(measuredFps = 28.66, publishedFps = 30, framesDrawn = 1532),
        capabilities = setOf(Capability.REC_ON_CAMERA, Capability.LIVE_VIEW),
        properties = mapOf(
            PropertyId.BATTERY to PropertyState(PropertyId.BATTERY, PropertyValue.Percent(76)),
            PropertyId.STORAGE to PropertyState(PropertyId.STORAGE, PropertyValue.Storage(present = true, freeBytes = 12_400_000_000, capacityBytes = 64_000_000_000)),
        ),
        driver = driver,
        rawProperties = raw,
        hubFailure = hubFailure,
        registeredDrivers = listOf("driver-x"),
    )

    private fun format(input: ExternalCameraDiagnosticsReport.Input) = ExternalCameraDiagnosticsReport.format(input) { "T$it" }

    @Test
    fun reportListsCameraConnectionLiveViewBatteryStorageAndErrors() {
        val text = format(
            input(
                driver = DriverDiagnostics(
                    protocol = "PTP com extensão 3.00",
                    propertiesSource = "GetAll (0x9999)",
                    batteryRaw = "0xB001 = 76% (0x4C)",
                    storageRaw = "GetStorageIDs: [0x00010001]",
                    lastError = DriverError("GetObject: DeviceBusy (transitório)", 900),
                ),
            ),
        )
        val lines = text.lines()
        assertEquals("Diagnóstico da câmera digital USB", lines[0])
        assertEquals("Gerado em T1000", lines[1])
        assertTrue(text, "Câmera: Marca Modelo X (firmware 2.01, série 0123)" in lines)
        assertTrue(text, "Driver: driver-x (registrados: driver-x)" in lines)
        assertTrue(text, "Protocolo: PTP com extensão 3.00" in lines)
        assertTrue(text, "Conexão: conectada; driver pronto; captura READY" in lines)
        assertTrue(text, "Live view: 28.7 fps medidos, 30 fps publicados, 1532 quadros desenhados" in lines)
        assertTrue(text, "Bateria (cru): 0xB001 = 76% (0x4C) | lido: 76%" in lines)
        assertTrue(text, "Cartão SD (cru): GetStorageIDs: [0x00010001] | lido: 12.4 GB livres de 64.0 GB" in lines)
        assertTrue(text, "Capacidades: LIVE_VIEW, REC_ON_CAMERA" in lines)
        assertTrue(text, "Último erro PTP/USB: T900 GetObject: DeviceBusy (transitório)" in lines)
        assertTrue(text, "Última falha de conexão: nenhum" in lines)
        assertTrue(text, "Propriedades (GetAll (0x9999)): 0" in lines)
        assertEquals("(a câmera ainda não informou a lista)", lines.last())
    }

    @Test
    fun eachPropertyLineHasCodeTypeFlagsCurrentAndSupported() {
        val iso = RawProperty(0xD21E, "ISO", "400 (0x190)", writable = true, dataType = "UINT32 (0x0006)", getSet = 1, isEnabled = 1, supported = "lista 6: 0x64, 0xC8")
        val unknown = RawProperty(0xD2AB, "0xD2AB", "0x3", writable = false, dataType = "UINT8 (0x0002)", getSet = 0, isEnabled = 2, supported = "sem lista")
        val text = format(input(raw = listOf(iso, unknown)))
        val lines = text.lines()
        assertTrue(text, "Propriedades: 2" in lines)
        assertEquals("0xD21E ISO | tipo UINT32 (0x0006) | getSet=1 isEnabled=1 (RW) | atual 400 (0x190) | aceitos lista 6: 0x64, 0xC8", lines[lines.size - 2])
        assertEquals("0xD2AB | tipo UINT8 (0x0002) | getSet=0 isEnabled=2 | atual 0x3 | aceitos sem lista", lines.last())
    }

    @Test
    fun withoutDriverTheReportStillShowsTheConnectionFailure() {
        val text = format(
            input(
                status = ExternalCameraStatus.Failed("A câmera recusou o controle remoto"),
                identity = null,
                hubFailure = DriverError("Falha ao conectar: A câmera recusou o controle remoto", 500),
            ),
        )
        val lines = text.lines()
        assertTrue(text, "Câmera: nenhuma conectada" in lines)
        assertTrue(text, "Driver: nenhum ativo (registrados: driver-x)" in lines)
        assertTrue(text, "Conexão: falhou (A câmera recusou o controle remoto); driver ausente; captura READY" in lines)
        assertTrue(text, "Bateria (cru): não informado | lido: 76%" in lines)
        assertTrue(text, "Último erro PTP/USB: nenhum" in lines)
        assertTrue(text, "Última falha de conexão: T500 Falha ao conectar: A câmera recusou o controle remoto" in lines)
    }
}
