package com.bragastudio.mobile.camera.driver.sony

import com.bragastudio.mobile.camera.api.FocusMode
import com.bragastudio.mobile.camera.api.PropertyId
import com.bragastudio.mobile.camera.api.PropertyValue
import com.bragastudio.mobile.camera.api.UsbDeviceInfo
import com.bragastudio.mobile.camera.api.UsbInterfaceInfo
import com.bragastudio.mobile.camera.api.WhiteBalanceMode
import com.bragastudio.mobile.camera.usb.ptp.PtpDataType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SonySdioTest {

    @Test
    fun extDeviceInfoListsVersionPropertiesAndControls() {
        val info = SonySdio.parseExtDeviceInfo(SonyFixtures.extDeviceInfo(300, listOf(0xD21E, 0x5007), listOf(0xD2C8, 0xD2C1)))
        assertEquals(300, info.version)
        assertEquals(listOf(0xD21E, 0x5007), info.properties)
        assertEquals(listOf(0xD2C8, 0xD2C1), info.controls)
    }

    @Test
    fun parsesSingleEnumLayout() {
        val props = SonySdio.parseAllPropInfo(SonyFixtures.allProps(SonyFixtures.zvE10Props(), dual = false), version = 200)
        assertEquals(9, props.size)
        val iso = props.first { it.code == SonyPtp.PROP_ISO }
        assertEquals(PtpDataType.UINT32, iso.dataType)
        assertEquals(400L, iso.currentRaw)
        assertEquals(listOf(SonyPtp.ISO_AUTO, 100L, 200L, 400L, 800L, 1600L), iso.allowedRaw)
        assertTrue(iso.writable)
        val kelvin = props.first { it.code == SonyPtp.PROP_COLOR_TEMPERATURE }
        assertEquals(SonyPropDesc.Range(2500, 9900, 100), kelvin.range)
        val battery = props.first { it.code == SonyPtp.PROP_BATTERY_LEVEL }
        assertFalse(battery.writable)
        assertEquals(76L, battery.currentRaw)
    }

    @Test
    fun parsesDualEnumLayoutOfProtocol300() {
        val props = SonySdio.parseAllPropInfo(SonyFixtures.allProps(SonyFixtures.zvE10Props(), dual = true), version = 300)
        assertEquals(9, props.size)
        val aperture = props.first { it.code == SonyPtp.PROP_F_NUMBER }
        assertEquals(listOf(280L, 400L, 560L, 800L), aperture.allowedRaw)
        assertEquals(listOf(280L, 400L, 560L, 800L), aperture.setValues.map { it.asLong() })
    }

    @Test
    fun detectsTheLayoutWhenTheVersionDoesNotMatch() {
        // dados no layout de duas listas, mas a câmera disse 2.00: o parser acha o layout que fecha
        val dual = SonySdio.parseAllPropInfo(SonyFixtures.allProps(SonyFixtures.zvE10Props(), dual = true), version = 200)
        assertEquals(9, dual.size)
        assertEquals(-300L, dual.first { it.code == SonyPtp.PROP_EXPOSURE_BIAS }.currentRaw)
        val single = SonySdio.parseAllPropInfo(SonyFixtures.allProps(SonyFixtures.zvE10Props(), dual = false), version = 300)
        assertEquals(9, single.size)
        assertEquals(0x8004L, single.first { it.code == SonyPtp.PROP_FOCUS_MODE }.currentRaw)
    }

    @Test
    fun liveViewJpegUsesTheHeaderOffsetAndSize() {
        val jpeg = SonyFixtures.jpeg(7)
        val data = SonyFixtures.liveViewObject(jpeg)
        val slice = SonySdio.extractLiveViewJpeg(data)!!
        assertEquals(136, slice.offset)
        assertEquals(jpeg.size, slice.length)
        assertEquals(jpeg.toList(), data.copyOfRange(slice.offset, slice.offset + slice.length).toList())
    }

    @Test
    fun liveViewJpegFallsBackToScanningForMarkers() {
        val jpeg = SonyFixtures.jpeg(3)
        // cabeçalho inválido (deslocamento fora do buffer): procura SOI/EOI
        val data = byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F, 0, 0, 0, 0, 5, 5) + jpeg + byteArrayOf(1, 2)
        val slice = SonySdio.extractLiveViewJpeg(data)!!
        assertEquals(10, slice.offset)
        assertEquals(jpeg.size, slice.length)
        assertNull(SonySdio.extractLiveViewJpeg(ByteArray(64)))
    }

    @Test
    fun propertiesMapToNeutralUnits() {
        val props = SonySdio.parseAllPropInfo(SonyFixtures.allProps(SonyFixtures.zvE10Props(), dual = true), version = 300)
        val neutral = SonyProperties.toNeutral(props)
        assertEquals(PropertyValue.Iso(400), neutral.getValue(PropertyId.ISO).value)
        assertEquals(PropertyValue.FNumber(400), neutral.getValue(PropertyId.APERTURE).value)
        assertEquals(PropertyValue.Shutter(1, 50), neutral.getValue(PropertyId.SHUTTER).value)
        assertEquals(PropertyValue.WhiteBalance(WhiteBalanceMode.AUTO), neutral.getValue(PropertyId.WHITE_BALANCE).value)
        assertEquals(PropertyValue.Kelvin(5600), neutral.getValue(PropertyId.COLOR_TEMPERATURE).value)
        assertEquals(PropertyValue.ExposureBias(-300), neutral.getValue(PropertyId.EXPOSURE_BIAS).value)
        assertEquals(PropertyValue.Focus(FocusMode.AF_CONTINUOUS), neutral.getValue(PropertyId.FOCUS_MODE).value)
        assertEquals(PropertyValue.Text("Filme M"), neutral.getValue(PropertyId.EXPOSURE_MODE).value)
        assertEquals(PropertyValue.Percent(76), neutral.getValue(PropertyId.BATTERY).value)
        assertFalse(neutral.getValue(PropertyId.BATTERY).writable)
        // ISO: o automático entra na lista de passos
        assertEquals(PropertyValue.Auto, neutral.getValue(PropertyId.ISO).allowed.first())
        assertEquals(PropertyValue.Iso(800), neutral.getValue(PropertyId.ISO).neighbor(1))
        assertEquals(9, SonyProperties.diagnostics(props).size)
    }

    @Test
    fun diagnosticsSplitTypeFlagsCurrentAndSupportedValues() {
        val props = SonyFixtures.zvE10Props()
        props += SonyFixtures.Prop(0xD2AB, PtpDataType.UINT8, 3, (1L..10L).toList(), getSet = 0, enabled = 2)
        val diagnostics = SonyProperties.diagnostics(SonySdio.parseAllPropInfo(SonyFixtures.allProps(props, dual = true), version = 300)).associateBy { it.code }

        val iso = diagnostics.getValue(SonyPtp.PROP_ISO)
        assertEquals("ISO", iso.name)
        assertEquals("400 (0x190)", iso.value)
        assertEquals("UINT32 (0x0006)", iso.dataType)
        assertEquals(1, iso.getSet)
        assertEquals(1, iso.isEnabled)
        assertTrue(iso.writable)
        assertEquals("lista 6: 0xFFFFFF, 0x64, 0xC8, 0x190, 0x320, 0x640", iso.supported)

        val bias = diagnostics.getValue(SonyPtp.PROP_EXPOSURE_BIAS)
        assertEquals("-0.3 EV (0xFED4)", bias.value)
        assertEquals("INT16 (0x0003)", bias.dataType)

        assertEquals("faixa 2500..9900 passo 100", diagnostics.getValue(SonyPtp.PROP_COLOR_TEMPERATURE).supported)
        assertEquals("sem lista", diagnostics.getValue(SonyPtp.PROP_BATTERY_LEVEL).supported)

        // código desconhecido: só o cru; lista longa resumida (6 primeiros, "..." e o último)
        val unknown = diagnostics.getValue(0xD2AB)
        assertEquals("0xD2AB", unknown.name)
        assertEquals("0x3", unknown.value)
        assertEquals(2, unknown.isEnabled)
        assertFalse(unknown.writable)
        assertEquals("lista 10: 0x1, 0x2, 0x3, 0x4, 0x5, 0x6, ..., 0xA", unknown.supported)
        assertEquals("AUINT16", PtpDataType.name(PtpDataType.ARRAY_FLAG or PtpDataType.UINT16))
        assertEquals("STR", PtpDataType.name(PtpDataType.STRING))
    }

    @Test
    fun valueCodecsAreSymmetric() {
        assertEquals(PropertyValue.Auto, SonyProperties.decodeIso(SonyPtp.ISO_AUTO))
        assertEquals(PropertyValue.Text("3200 NR"), SonyProperties.decodeIso(0x01000C80))
        assertEquals(PropertyValue.Bulb, SonyProperties.decodeShutter(0))
        assertEquals(PropertyValue.Shutter(4, 10), SonyProperties.decodeShutter(SonyFixtures.shutter(4, 10)))
        assertEquals(SonyFixtures.shutter(1, 60), SonyProperties.encode(PropertyId.SHUTTER, PropertyValue.Shutter(1, 60)))
        assertEquals(SonyPtp.ISO_AUTO, SonyProperties.encode(PropertyId.ISO, PropertyValue.Auto))
        assertEquals(560L, SonyProperties.encode(PropertyId.APERTURE, PropertyValue.FNumber(560)))
        assertEquals(-700L, SonyProperties.encode(PropertyId.EXPOSURE_BIAS, PropertyValue.ExposureBias(-700)))
        assertEquals(0x8012L, SonyProperties.encode(PropertyId.WHITE_BALANCE, PropertyValue.WhiteBalance(WhiteBalanceMode.COLOR_TEMPERATURE)))
        assertNull(SonyProperties.encode(PropertyId.ISO, PropertyValue.Kelvin(5600)))
    }

    @Test
    fun factoryMatchesSonyWithAStillImageInterfaceOnly() {
        val ptp = UsbInterfaceInfo(index = 0, id = 0, interfaceClass = 6, subclass = 1, protocol = 1)
        val mass = UsbInterfaceInfo(index = 0, id = 0, interfaceClass = 8, subclass = 6, protocol = 80)
        val factory = SonyPtpDriverFactory()
        assertEquals(100, factory.match(UsbDeviceInfo("a", 0x054C, 0x0D9B, "Sony", "ZV-E10", null, listOf(ptp))))
        assertEquals(0, factory.match(UsbDeviceInfo("b", 0x054C, 0x0D9B, "Sony", "ZV-E10", null, listOf(mass))))
        assertEquals(0, factory.match(UsbDeviceInfo("c", 0x04A9, 0x1234, "Canon", "R50", null, listOf(ptp))))
    }
}
