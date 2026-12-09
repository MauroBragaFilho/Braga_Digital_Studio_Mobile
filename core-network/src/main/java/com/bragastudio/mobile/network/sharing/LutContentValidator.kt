package com.bragastudio.mobile.network.sharing

/**
 * Confere o CONTEÚDO de um .cube recebido pelo Link (`POST /api/luts/upload`) antes de gravá-lo.
 *
 * Fica aqui como interface porque o parser de LUT (`LutParser`) mora em `core-media`, que depende
 * deste módulo; a implementação real é injetada pelo Hilt a partir de `core-media`. Assim o
 * celular só aceita o que ele mesmo consegue aplicar no monitor (LUT 3D, 2..65, até 16 MB).
 */
fun interface LutContentValidator {
    /** @return null se [content] é uma LUT utilizável; senão o motivo (pt-BR), só para o log. */
    fun problemWith(content: ByteArray): String?
}
