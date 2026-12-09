package com.bragastudio.mobile.coremedia.domain

import com.bragastudio.mobile.core.model.Lut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RecordedLutTest {

    private val root = "/storage/emulated/0/Android/data/com.bragastudio.mobile/files/luts"
    private val hash = "0123456789abcdef".repeat(4)

    private fun lut(
        filePath: String = "$root/cinema/Look.cube",
        displayName: String = "Look",
        isBuiltIn: Boolean = false,
        checksum: String? = hash,
    ) = Lut(
        id = "id-1",
        fileName = filePath.substringAfterLast('/'),
        displayName = displayName,
        filePath = filePath,
        type = "3D LUT",
        sizeBytes = 100,
        creationDate = 1,
        modificationDate = 2,
        isActive = true,
        isBuiltIn = isBuiltIn,
        checksumSha256 = checksum,
    )

    // ---- regras R3 ---------------------------------------------------------------------------

    @Test
    fun semLutAtiva_naoRegistra() {
        assertNull(RecordedLut.capture(null, monitorEnabled = true, intensity = 1f, lutsRootPath = root))
    }

    @Test
    fun lutDesligadaNoMonitor_naoRegistra() {
        assertNull(RecordedLut.capture(lut(), monitorEnabled = false, intensity = 1f, lutsRootPath = root))
    }

    @Test
    fun lutLigada_registraCaminhoHashNomeEIntensidade() {
        val r = RecordedLut.capture(lut(), monitorEnabled = true, intensity = 0.75f, lutsRootPath = root)
        assertEquals(RecordedLut("cinema/Look.cube", hash, "Look", 0.75f), r)
    }

    @Test
    fun intensidade_ficaEntreZeroEUm() {
        assertEquals(1f, RecordedLut.capture(lut(), true, 1.5f, root)!!.intensity)
        assertEquals(0f, RecordedLut.capture(lut(), true, -0.2f, root)!!.intensity)
        assertEquals(1f, RecordedLut.capture(lut(), true, Float.NaN, root)!!.intensity)
        assertEquals(0f, RecordedLut.capture(lut(), true, 0f, root)!!.intensity)
    }

    @Test
    fun nomeEmBranco_usaONomeDoArquivo() {
        assertEquals("Look.cube", RecordedLut.capture(lut(displayName = " "), true, 1f, root)!!.name)
    }

    @Test
    fun checksumAusenteOuForaDoFormato_ficaNull() {
        assertNull(RecordedLut.capture(lut(checksum = null), true, 1f, root)!!.sha256)
        assertNull(RecordedLut.capture(lut(checksum = ""), true, 1f, root)!!.sha256)
        assertNull(RecordedLut.capture(lut(checksum = hash.uppercase()), true, 1f, root)!!.sha256)
        assertNull(RecordedLut.capture(lut(checksum = "abc"), true, 1f, root)!!.sha256)
    }

    @Test
    fun lutEmbutida_registraNomeSemCaminho() {
        val r = RecordedLut.capture(lut(filePath = "luts/Rec709.cube", isBuiltIn = true), true, 1f, root)
        assertNotNull(r)
        assertNull(r!!.relativePath)
        assertEquals("Look", r.name)
    }

    @Test
    fun semRaizDeLuts_registraSemCaminho() {
        val r = RecordedLut.capture(lut(), true, 1f, lutsRootPath = null)
        assertNotNull(r)
        assertNull(r!!.relativePath)
    }

    // ---- relativePath (mesmas regras do resolveSafe do Link) ------------------------------------

    @Test
    fun relativePath_dentroDaRaiz() {
        assertEquals("a.cube", RecordedLut.relativePathOf("$root/a.cube", root))
        assertEquals("a/b/c/d.cube", RecordedLut.relativePathOf("$root/a/b/c/d.cube", root))
        assertEquals("a.CUBE", RecordedLut.relativePathOf("$root/a.CUBE", "$root/"))
    }

    @Test
    fun relativePath_barrasInvertidasViramBarras() {
        assertEquals("cinema/a.cube", RecordedLut.relativePathOf("C:\\x\\luts\\cinema\\a.cube", "C:\\x\\luts"))
    }

    @Test
    fun relativePath_foraDaRaizOuPrefixoParecido_eNull() {
        assertNull(RecordedLut.relativePathOf("/outro/a.cube", root))
        assertNull(RecordedLut.relativePathOf("${root}2/a.cube", root))
        assertNull(RecordedLut.relativePathOf(root, root))
        assertNull(RecordedLut.relativePathOf("$root/", root))
    }

    @Test
    fun relativePath_queOLinkRecusaria_eNull() {
        assertNull(RecordedLut.relativePathOf("$root/a/b/c/d/e.cube", root)) // 5 segmentos
        assertNull(RecordedLut.relativePathOf("$root/a.txt", root))
        assertNull(RecordedLut.relativePathOf("$root/a//b.cube", root))
        assertNull(RecordedLut.relativePathOf("$root/../a.cube", root))
        assertNull(RecordedLut.relativePathOf("$root/a/./b.cube", root))
        assertNull(RecordedLut.relativePathOf("$root/a\n.cube", root))
        assertNull(RecordedLut.relativePathOf("$root/" + "x".repeat(256) + ".cube", root))
    }

    @Test
    fun relativePath_raizVaziaOuNula_eNull() {
        assertNull(RecordedLut.relativePathOf("$root/a.cube", null))
        assertNull(RecordedLut.relativePathOf("$root/a.cube", ""))
        assertNull(RecordedLut.relativePathOf("/a.cube", "/"))
    }
}
