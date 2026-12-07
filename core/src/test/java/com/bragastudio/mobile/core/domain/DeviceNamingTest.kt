package com.bragastudio.mobile.core.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceNamingTest {
    @Test
    fun `nome vazio cai no nome do aparelho`() {
        assertEquals("Galaxy S20 FE", DeviceNaming.sourceName("", "Galaxy S20 FE"))
        assertEquals("Galaxy S20 FE", DeviceNaming.sourceName("   ", "Galaxy S20 FE"))
        assertEquals("Galaxy S20 FE", DeviceNaming.sourceName(null, "Galaxy S20 FE"))
    }

    @Test
    fun `prefixo antigo BDSM e removido`() {
        assertEquals("SM-G780G", DeviceNaming.sourceName("BDSM - SM-G780G", "x"))
        assertEquals("CAM A", DeviceNaming.sourceName("bdsm-CAM A", "x"))
        assertEquals("x", DeviceNaming.sourceName("BDSM - ", "x"))
    }

    @Test
    fun `nome definido pelo usuario e preservado`() {
        assertEquals("Camera Palco", DeviceNaming.sourceName("Camera Palco", "x"))
        assertEquals("BDSM Studio Cam", DeviceNaming.sourceName("BDSM Studio Cam", "x"))
    }

    @Test
    fun `controle e tamanho sao saneados`() {
        assertEquals("AB", DeviceNaming.sourceName("A\u0000B", "x"))
        assertEquals(64, DeviceNaming.sourceName("a".repeat(200), "x").length)
    }

    @Test
    fun `maquina comum e BDSM`() {
        assertEquals("BDSM", DeviceNaming.MACHINE_NAME)
    }

    @Test
    fun `BSP usa o proprio nome quando gravado`() {
        assertEquals("Camera Palco", DeviceNaming.bspSourceName("Camera Palco", "Nome NDI", "Galaxy A51"))
        // o padrão antigo do BSP ("BDSM - MODELO") perde o prefixo, como no NDI
        assertEquals("SM-A515F", DeviceNaming.bspSourceName("BDSM - SM-A515F", "Nome NDI", "Galaxy A51"))
    }

    @Test
    fun `BSP sem nome proprio herda o nome legado para o OBS continuar achando o celular`() {
        assertEquals("Nome NDI", DeviceNaming.bspSourceName(null, "Nome NDI", "Galaxy A51"))
        assertEquals("Nome NDI", DeviceNaming.bspSourceName("  ", "Nome NDI", "Galaxy A51"))
    }

    @Test
    fun `BSP sem nenhum nome usa o nome do aparelho`() {
        assertEquals("Galaxy A51", DeviceNaming.bspSourceName(null, null, "Galaxy A51"))
        assertEquals("Galaxy A51", DeviceNaming.bspSourceName(null, "BDSM - ", "Galaxy A51"))
    }
}
