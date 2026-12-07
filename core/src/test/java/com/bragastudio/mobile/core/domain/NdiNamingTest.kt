package com.bragastudio.mobile.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NdiNamingTest {
    @Test
    fun `config fixa a maquina em BDSM`() {
        assertEquals("{\"ndi\":{\"machinename\":\"BDSM\"}}", NdiNaming.configJson())
        assertTrue(NdiNaming.configJson("A\"B").contains("A\\\"B"))
    }
}
