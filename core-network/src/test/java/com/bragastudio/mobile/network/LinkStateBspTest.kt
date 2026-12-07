package com.bragastudio.mobile.network

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** O BSP publica o próprio estado no LinkState, independente do NDI (Fase 3 do BSP v2). */
class LinkStateBspTest {

    @Test
    fun `bspStreamName sempre vai no JSON e vale null com o BSP desligado`() {
        val obj = LinkJson.instance.parseToJsonElement(LinkJson.instance.encodeToString(LinkState())).jsonObject
        assertTrue("campo ausente: bspStreamName", obj.containsKey("bspStreamName"))
        assertTrue(obj["bspStreamName"] is JsonNull)
    }

    @Test
    fun `bspStreamName publica o nome da fonte BSP`() {
        val text = LinkJson.instance.encodeToString(LinkState(bspStreamName = "Camera Palco"))
        assertEquals("Camera Palco", LinkJson.instance.parseToJsonElement(text).jsonObject["bspStreamName"]!!.jsonPrimitive.content)
    }

    @Test
    fun `telemetria do BSP e independente da do NDI`() {
        val t = LinkTelemetry()
        t.setBsp("Camera Palco")
        assertEquals("Camera Palco", t.snapshot.value.bspStreamName)
        assertNull(t.snapshot.value.ndiStreamName)

        t.setNdi("Nome NDI")
        t.setNdi(null)
        assertEquals("Camera Palco", t.snapshot.value.bspStreamName)

        t.setBsp(null)
        assertNull(t.snapshot.value.bspStreamName)
    }
}
