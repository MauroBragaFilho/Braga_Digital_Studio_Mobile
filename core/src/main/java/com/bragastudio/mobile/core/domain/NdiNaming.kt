package com.bragastudio.mobile.core.domain

/**
 * Parte do nome que só o NDI usa. Na rede o NDI mostra `MÁQUINA (nome do sender)`. A "máquina" vem
 * do sistema (no Android seria sempre "localhost"), então o BDSM a fixa em [DeviceNaming.MACHINE_NAME]
 * pelo arquivo `ndi-config.v1.json` (chave `ndi.machinename`, pasta em `NDI_CONFIG_DIR`). O nome do
 * sender e o do aparelho são os de [DeviceNaming], comuns ao BSP.
 */
object NdiNaming {
    /** Conteúdo do `ndi-config.v1.json` que fixa o nome da máquina. */
    fun configJson(machineName: String = DeviceNaming.MACHINE_NAME): String {
        val escaped = buildString {
            for (c in machineName) {
                if (c == '\\' || c == '"') append('\\')
                append(c)
            }
        }
        return "{\"ndi\":{\"machinename\":\"$escaped\"}}"
    }
}
