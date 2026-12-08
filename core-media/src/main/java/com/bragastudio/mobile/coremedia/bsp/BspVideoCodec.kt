package com.bragastudio.mobile.coremedia.bsp

/**
 * Codec de vídeo do BSP (5.2): [wire] é o nome no protocolo (`vc` do TXT, `caps.video` do HELLO,
 * `codec` do WELCOME) e [mime] o tipo do `MediaCodec`.
 */
enum class BspVideoCodec(val wire: String, val mime: String) {
    H264("h264", "video/avc"),
    HEVC("hevc", "video/hevc"),
    ;

    companion object {
        /** Nome do protocolo (ou da preferência) para o codec; aceita "h265" como HEVC. Desconhecido: null. */
        fun fromWire(name: String?): BspVideoCodec? {
            val n = name?.trim()?.lowercase() ?: return null
            if (n == "h265") return HEVC
            return entries.firstOrNull { it.wire == n }
        }
    }
}

/**
 * Cruza o codec do fluxo com o `caps.video` do HELLO (5.2). A fonte tem UM encoder para todos os
 * receptores, então não escolhe codec por sessão:
 *
 * - o receptor aceita o codec do fluxo: [Outcome.ACCEPT];
 * - o fluxo é HEVC e o receptor só aceita H.264 (ou não declarou nada): [Outcome.NEEDS_H264]. A sessão
 *   é recusada com `CODEC` e a fonte reinicia em H.264; o receptor entra na reconexão seguinte;
 * - sem codec em comum: [Outcome.REJECT].
 */
object BspCodecNegotiation {
    enum class Outcome { ACCEPT, NEEDS_H264, REJECT }

    fun negotiate(active: BspVideoCodec, offered: List<String>): Outcome {
        val codecs = offered.mapNotNull { BspVideoCodec.fromWire(it) }.toSet()
        // sem `caps.video`: receptor antigo, entende H.264
        val accepted = if (offered.isEmpty()) setOf(BspVideoCodec.H264) else codecs
        return when {
            active in accepted -> Outcome.ACCEPT
            BspVideoCodec.H264 in accepted -> Outcome.NEEDS_H264
            else -> Outcome.REJECT
        }
    }
}

/** Perfil e nível declarados pelo encoder (`MediaCodecInfo.CodecProfileLevel`), sem depender do Android. */
data class BspProfileLevel(val profile: Int, val level: Int)

/**
 * Uma tentativa de configurar o encoder. [profile] e [level] nulos deixam a escolha com o encoder;
 * [cbr] false é VBR (alguns encoders recusam CBR no `configure`).
 */
data class BspEncoderAttempt(val codec: BspVideoCodec, val profile: Int?, val level: Int?, val cbr: Boolean)

/**
 * Ordem das tentativas de `configure` do encoder de vídeo, da melhor qualidade à mais compatível:
 *
 * - **H.264:** High (CABAC e transformada 8x8: menos artefato no mesmo bitrate), depois Main, depois
 *   sem perfil (o que o encoder escolher, como antes).
 * - **HEVC:** Main, depois sem perfil.
 *
 * Cada perfil vai com o MENOR nível que comporta resolução, fps e bitrate (alguns encoders recusam
 * perfil sem nível), limitado ao maior nível que o encoder declara para aquele perfil. Perfil que o
 * encoder não declara é pulado (com a lista desconhecida, tenta todos). Cada um tenta CBR e depois
 * VBR. Puro: os valores das constantes do Android estão repetidos aqui para rodar na JVM.
 */
object BspEncoderPlanner {
    // MediaCodecInfo.CodecProfileLevel
    const val AVC_PROFILE_MAIN = 0x02
    const val AVC_PROFILE_HIGH = 0x08
    const val HEVC_PROFILE_MAIN = 0x01

    /** Um nível: constante do Android e limites de taxa de amostras, tamanho de quadro e bitrate (kbps, fator 1000). */
    private class Level(val id: Int, val maxRate: Long, val maxFrame: Long, val maxKbps: Long)

    // H.264 (tabela A-1): macroblocos/s, macroblocos por quadro e MaxBR do perfil Main
    private val AVC_LEVELS = listOf(
        Level(0x100, 40_500, 1_620, 10_000), // 3
        Level(0x200, 108_000, 3_600, 14_000), // 3.1
        Level(0x400, 216_000, 5_120, 20_000), // 3.2
        Level(0x800, 245_760, 8_192, 20_000), // 4
        Level(0x1000, 245_760, 8_192, 50_000), // 4.1
        Level(0x2000, 522_240, 8_704, 50_000), // 4.2
        Level(0x4000, 589_824, 22_080, 135_000), // 5
        Level(0x8000, 983_040, 36_864, 240_000), // 5.1
        Level(0x10000, 2_073_600, 36_864, 240_000), // 5.2
    )

    // HEVC tier Main (tabela A.8): amostras de luma/s, amostras de luma por quadro e MaxBR
    private val HEVC_LEVELS = listOf(
        Level(0x40, 16_588_800, 552_960, 6_000), // 3
        Level(0x100, 33_177_600, 983_040, 10_000), // 3.1
        Level(0x400, 66_846_720, 2_228_224, 12_000), // 4
        Level(0x1000, 133_693_440, 2_228_224, 20_000), // 4.1
        Level(0x4000, 267_386_880, 8_912_896, 25_000), // 5
        Level(0x10000, 534_773_760, 8_912_896, 40_000), // 5.1
        Level(0x40000, 1_069_547_520, 8_912_896, 60_000), // 5.2
    )

    /** O High do H.264 aceita 1,25x o MaxBR do Main (cpbBrVclFactor 1250). */
    private const val AVC_HIGH_BITRATE_NUM = 5L
    private const val AVC_HIGH_BITRATE_DEN = 4L

    /**
     * Tentativas em ordem. [supported] = perfis e níveis que o encoder declara (null = desconhecido,
     * tenta todos os perfis com o nível calculado).
     */
    fun attempts(codec: BspVideoCodec, supported: List<BspProfileLevel>?, width: Int, height: Int, fps: Int, bitrateBps: Int): List<BspEncoderAttempt> {
        val profiles = when (codec) {
            BspVideoCodec.H264 -> listOf(AVC_PROFILE_HIGH, AVC_PROFILE_MAIN)
            BspVideoCodec.HEVC -> listOf(HEVC_PROFILE_MAIN)
        }
        val out = ArrayList<BspEncoderAttempt>()
        for (profile in profiles) {
            val declared = supported?.filter { it.profile == profile }
            if (declared != null && declared.isEmpty()) continue
            var level = levelFor(codec, profile, width, height, fps, bitrateBps)
            val maxDeclared = declared?.maxOf { it.level }
            if (maxDeclared != null && maxDeclared < level) level = maxDeclared
            out += BspEncoderAttempt(codec, profile, level, cbr = true)
            out += BspEncoderAttempt(codec, profile, level, cbr = false)
        }
        out += BspEncoderAttempt(codec, null, null, cbr = true)
        out += BspEncoderAttempt(codec, null, null, cbr = false)
        return out
    }

    /** Rótulo curto da tentativa para log e tela: "High 4.2 CBR", "Main 4.1 VBR", "padrão CBR". */
    fun describe(attempt: BspEncoderAttempt): String {
        val mode = if (attempt.cbr) "CBR" else "VBR"
        val profile = attempt.profile ?: return "padrão $mode"
        val name = when (attempt.codec) {
            BspVideoCodec.H264 -> when (profile) {
                AVC_PROFILE_HIGH -> "High"
                AVC_PROFILE_MAIN -> "Main"
                else -> "perfil $profile"
            }

            BspVideoCodec.HEVC -> if (profile == HEVC_PROFILE_MAIN) "Main" else "perfil $profile"
        }
        val levels = if (attempt.codec == BspVideoCodec.H264) AVC_LEVEL_NAMES else HEVC_LEVEL_NAMES
        val level = attempt.level?.let { levels[it] } ?: ""
        return listOf(name, level, mode).filter { it.isNotEmpty() }.joinToString(" ")
    }

    private val AVC_LEVEL_NAMES = mapOf(
        0x100 to "3",
        0x200 to "3.1",
        0x400 to "3.2",
        0x800 to "4",
        0x1000 to "4.1",
        0x2000 to "4.2",
        0x4000 to "5",
        0x8000 to "5.1",
        0x10000 to "5.2",
    )
    private val HEVC_LEVEL_NAMES = mapOf(
        0x40 to "3",
        0x100 to "3.1",
        0x400 to "4",
        0x1000 to "4.1",
        0x4000 to "5",
        0x10000 to "5.1",
        0x40000 to "5.2",
    )

    /** Menor nível que comporta o modo; acima do maior da tabela, o maior. */
    fun levelFor(codec: BspVideoCodec, profile: Int, width: Int, height: Int, fps: Int, bitrateBps: Int): Int {
        val rateFps = fps.coerceAtLeast(1).toLong()
        val kbps = bitrateBps.coerceAtLeast(0) / 1000L
        return when (codec) {
            BspVideoCodec.H264 -> {
                val mbs = ((width + 15) / 16).toLong() * ((height + 15) / 16).toLong()
                val high = profile == AVC_PROFILE_HIGH
                AVC_LEVELS.firstOrNull {
                    val maxKbps = if (high) it.maxKbps * AVC_HIGH_BITRATE_NUM / AVC_HIGH_BITRATE_DEN else it.maxKbps
                    mbs <= it.maxFrame && mbs * rateFps <= it.maxRate && kbps <= maxKbps
                }?.id ?: AVC_LEVELS.last().id
            }

            BspVideoCodec.HEVC -> {
                val samples = width.toLong() * height.toLong()
                HEVC_LEVELS.firstOrNull { samples <= it.maxFrame && samples * rateFps <= it.maxRate && kbps <= it.maxKbps }?.id
                    ?: HEVC_LEVELS.last().id
            }
        }
    }
}
