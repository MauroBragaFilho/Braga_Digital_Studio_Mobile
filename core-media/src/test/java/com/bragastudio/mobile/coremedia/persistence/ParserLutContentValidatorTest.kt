package com.bragastudio.mobile.coremedia.persistence

import com.bragastudio.mobile.coremedia.domain.LutParser
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ParserLutContentValidatorTest {

    private val validator = ParserLutContentValidator()

    private fun identityCube(n: Int): String = buildString {
        append("TITLE \"identidade\"\n")
        append("LUT_3D_SIZE $n\n")
        val d = (n - 1).toFloat()
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) append("${r / d} ${g / d} ${b / d}\n")
    }

    @Test
    fun lut3dValida_passa() {
        assertNull(validator.problemWith(identityCube(2).toByteArray()))
        assertNull(validator.problemWith(identityCube(17).toByteArray()))
    }

    @Test
    fun vazio_eRecusado() {
        assertNotNull(validator.problemWith(ByteArray(0)))
    }

    @Test
    fun lut1d_eRecusada() {
        assertNotNull(validator.problemWith("LUT_1D_SIZE 2\n0 0 0\n1 1 1\n".toByteArray()))
    }

    @Test
    fun soOCabecalho_ouTruncada_eRecusada() {
        assertNotNull(validator.problemWith("LUT_3D_SIZE 2".toByteArray()))
        val truncated = identityCube(2).lines().dropLast(3).joinToString("\n")
        assertNotNull(validator.problemWith(truncated.toByteArray()))
    }

    @Test
    fun lixoOuBinario_eRecusado() {
        assertNotNull(validator.problemWith("isto nao e uma lut".toByteArray()))
        assertNotNull(validator.problemWith(ByteArray(64) { (it * 37).toByte() }))
    }

    @Test
    fun acimaDoTeto_eRecusadoSemParsear() {
        assertNotNull(validator.problemWith(ByteArray((LutParser.MAX_FILE_BYTES + 1).toInt())))
    }
}
