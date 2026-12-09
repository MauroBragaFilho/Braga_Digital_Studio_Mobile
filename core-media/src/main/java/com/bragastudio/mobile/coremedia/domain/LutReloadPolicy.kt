package com.bragastudio.mobile.coremedia.domain

import com.bragastudio.mobile.core.model.Lut

/**
 * Decide se uma nova emissão da LUT ativa (o Flow do Room reemite a cada escrita em `lut_table`)
 * exige reler o .cube e reenviá-lo ao GL.
 */
internal object LutReloadPolicy {
    /**
     * Falso só quando [next] é a MESMA LUT já carregada no monitor e o arquivo não mudou (mesmo id,
     * caminho, origem, tamanho e data): ex. o checksum preenchido pela sincronização ou um nome novo.
     * Na dúvida, relê (comportamento anterior).
     */
    fun needsReload(loaded: Lut?, next: Lut, lutLoaded: Boolean): Boolean = !lutLoaded ||
        loaded == null ||
        loaded.id != next.id ||
        loaded.filePath != next.filePath ||
        loaded.isBuiltIn != next.isBuiltIn ||
        loaded.sizeBytes != next.sizeBytes ||
        loaded.modificationDate != next.modificationDate
}
