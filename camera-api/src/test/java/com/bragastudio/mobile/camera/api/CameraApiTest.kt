package com.bragastudio.mobile.camera.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraApiTest {

    private class Factory(override val id: String, private val score: (UsbDeviceInfo) -> Int) : CameraDriverFactory {
        override val brand: String = id
        override fun match(device: UsbDeviceInfo): Int = score(device)
        override suspend fun open(device: UsbDeviceInfo, pipe: UsbPipe): CameraControlDriver = error("não usado")
    }

    private val ptp = UsbInterfaceInfo(index = 0, id = 0, interfaceClass = 6, subclass = 1, protocol = 1)
    private val sony = UsbDeviceInfo(key = "/dev/bus/usb/001/002", vendorId = 0x054C, productId = 0x0E00, interfaces = listOf(ptp))

    @Test
    fun interfacePtpEhClasse6Subclasse1Protocolo1() {
        assertTrue(ptp.isPtp)
        assertFalse(ptp.copy(protocol = 0).isPtp)
        assertFalse(ptp.copy(interfaceClass = 14).isPtp)
        assertEquals(ptp, sony.firstPtpInterface())
        assertNull(sony.copy(interfaces = emptyList()).firstPtpInterface())
    }

    @Test
    fun nomeDoDispositivoSemFabricanteUsaVidPid() {
        assertEquals("USB 054C:0E00", sony.displayName)
        assertEquals("Sony ZV-E10", sony.copy(manufacturer = "Sony", product = " ZV-E10 ").displayName)
    }

    @Test
    fun melhorFabricaEhAMaisEspecificaEIgnoraAsQueNaoServemOuFalham() {
        val generic = Factory("ptp-generico") { if (it.firstPtpInterface() != null) 10 else 0 }
        val brand = Factory("sony-ptp") { if (it.vendorId == 0x054C) 100 else 0 }
        val broken = Factory("quebrado") { error("falhou") }
        assertEquals("sony-ptp", CameraDriverMatcher.best(sony, listOf(generic, broken, brand))?.id)
        assertEquals("ptp-generico", CameraDriverMatcher.best(sony.copy(vendorId = 0x04A9), listOf(generic, brand))?.id)
        assertNull(CameraDriverMatcher.best(sony.copy(interfaces = emptyList(), vendorId = 1), listOf(generic, brand)))
    }

    @Test
    fun empateFicaComOMenorIdEJuncaoNaoRepeteId() {
        val b = Factory("b") { 5 }
        val a = Factory("a") { 5 }
        assertEquals("a", CameraDriverMatcher.best(sony, listOf(b, a))?.id)
        val merged = CameraDriverMatcher.merge(listOf(b), listOf(Factory("b") { 1 }, a))
        assertEquals(listOf("b", "a"), merged.map { it.id })
        assertEquals(5, merged.first().match(sony))
    }

    @Test
    fun vizinhoNaListaDePermitidosParaNasPontas() {
        val iso = PropertyState(
            id = PropertyId.ISO,
            value = PropertyValue.Iso(800),
            allowed = listOf(PropertyValue.Auto, PropertyValue.Iso(400), PropertyValue.Iso(800), PropertyValue.Iso(1600)),
            writable = true,
        )
        assertEquals(PropertyValue.Iso(1600), iso.neighbor(1))
        assertEquals(PropertyValue.Iso(1600), iso.neighbor(5))
        assertEquals(PropertyValue.Iso(400), iso.neighbor(-1))
        assertEquals(PropertyValue.Auto, iso.neighbor(-9))
        assertNull(iso.copy(value = PropertyValue.Iso(3200)).neighbor(1))
        assertNull(iso.copy(allowed = emptyList()).neighbor(1))
    }

    @Test
    fun obturadorComoACameraMostra() {
        assertEquals("1/250", PropertyFormat.text(PropertyValue.Shutter(1, 250)))
        assertEquals("2\"", PropertyFormat.text(PropertyValue.Shutter(2, 1)))
        assertEquals("0.4\"", PropertyFormat.text(PropertyValue.Shutter(4, 10)))
        assertEquals("1.3\"", PropertyFormat.text(PropertyValue.Shutter(13, 10)))
        assertEquals("--", PropertyFormat.text(PropertyValue.Shutter(0, 0)))
        assertEquals("BULB", PropertyFormat.text(PropertyValue.Bulb))
    }

    @Test
    fun aberturaEvBalancoEFoco() {
        assertEquals("f/2.8", PropertyFormat.text(PropertyValue.FNumber(280)))
        assertEquals("f/11", PropertyFormat.text(PropertyValue.FNumber(1100)))
        assertEquals("f/7.1", PropertyFormat.text(PropertyValue.FNumber(710)))
        assertEquals("+0.7 EV", PropertyFormat.text(PropertyValue.ExposureBias(700)))
        assertEquals("-1.3 EV", PropertyFormat.text(PropertyValue.ExposureBias(-1300)))
        assertEquals("0.0 EV", PropertyFormat.text(PropertyValue.ExposureBias(0)))
        assertEquals("-0.3 EV", PropertyFormat.text(PropertyValue.ExposureBias(-333)))
        assertEquals("5600K", PropertyFormat.text(PropertyValue.Kelvin(5600)))
        assertEquals("AWB", PropertyFormat.text(PropertyValue.WhiteBalance(WhiteBalanceMode.AUTO)))
        assertEquals("AF-C", PropertyFormat.text(PropertyValue.Focus(FocusMode.AF_CONTINUOUS)))
    }

    @Test
    fun cartaoMostraOLivreEmGbDecimal() {
        assertEquals("Sem cartão", PropertyFormat.text(PropertyValue.Storage(present = false)))
        assertEquals(
            "12.3 GB livres de 64.0 GB",
            PropertyFormat.text(PropertyValue.Storage(present = true, freeBytes = 12_300_000_000L, capacityBytes = 64_000_000_000L)),
        )
        assertEquals("512 MB livres", PropertyFormat.text(PropertyValue.Storage(present = true, freeBytes = 512_000_000L)))
    }

    @Test
    fun quadroDeLiveViewRecusaFaixaForaDoArray() {
        val ok = LiveViewFrame(ByteArray(10), offset = 2, length = 8, format = LiveViewFormat.JPEG, ptsNs = 1)
        assertEquals(8, ok.length)
        val failed = runCatching { LiveViewFrame(ByteArray(10), offset = 4, length = 8, format = LiveViewFormat.JPEG, ptsNs = 1) }
        assertTrue(failed.isFailure)
    }

    @Test
    fun nomeDaCameraNaoRepeteAMarca() {
        assertEquals("Sony ZV-E10", CameraIdentity(brand = "Sony", model = "ZV-E10", driverId = "sony-ptp").displayName)
        assertEquals("Sony ILCE-7M4", CameraIdentity(brand = "Sony", model = "Sony ILCE-7M4", driverId = "sony-ptp").displayName)
    }
}
