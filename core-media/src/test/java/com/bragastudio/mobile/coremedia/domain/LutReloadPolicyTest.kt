package com.bragastudio.mobile.coremedia.domain

import com.bragastudio.mobile.core.model.Lut
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LutReloadPolicyTest {

    private val loaded = Lut(
        id = "id-1",
        fileName = "a.cube",
        displayName = "A",
        filePath = "/luts/a.cube",
        type = "3D LUT",
        sizeBytes = 100,
        creationDate = 1,
        modificationDate = 2,
        isActive = true,
        isBuiltIn = false,
        checksumSha256 = null,
    )

    @Test
    fun soOChecksumOuONomeMudaram_naoRele() {
        assertFalse(LutReloadPolicy.needsReload(loaded, loaded.copy(checksumSha256 = "a".repeat(64)), lutLoaded = true))
        assertFalse(LutReloadPolicy.needsReload(loaded, loaded.copy(displayName = "Outro nome"), lutLoaded = true))
        assertFalse(LutReloadPolicy.needsReload(loaded, loaded, lutLoaded = true))
    }

    @Test
    fun outraLutOuArquivoAlterado_rele() {
        assertTrue(LutReloadPolicy.needsReload(loaded, loaded.copy(id = "id-2"), lutLoaded = true))
        assertTrue(LutReloadPolicy.needsReload(loaded, loaded.copy(filePath = "/luts/b.cube"), lutLoaded = true))
        assertTrue(LutReloadPolicy.needsReload(loaded, loaded.copy(isBuiltIn = true), lutLoaded = true))
        assertTrue(LutReloadPolicy.needsReload(loaded, loaded.copy(sizeBytes = 101), lutLoaded = true))
        assertTrue(LutReloadPolicy.needsReload(loaded, loaded.copy(modificationDate = 3), lutLoaded = true))
    }

    @Test
    fun nadaCarregadoNoMonitor_rele() {
        assertTrue(LutReloadPolicy.needsReload(loaded, loaded, lutLoaded = false))
        assertTrue(LutReloadPolicy.needsReload(null, loaded, lutLoaded = true))
    }
}
