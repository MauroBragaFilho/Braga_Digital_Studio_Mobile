package com.bragastudio.mobile.featuresettings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bragastudio.mobile.core.domain.BspSettings
import com.bragastudio.mobile.core.domain.DeviceNaming
import com.bragastudio.mobile.core.domain.SettingsRepository
import com.bragastudio.mobile.coremedia.bsp.BspTxt
import com.bragastudio.mobile.coremedia.domain.BspManager
import com.bragastudio.mobile.coremedia.domain.BspReceiver
import com.bragastudio.mobile.coremedia.domain.BspStats
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Estado da tela BSP (um único objeto para a composição). */
data class BspUiState(
    val phase: BspScreenPhase = BspScreenPhase.OFF,
    /** Nome com que a fonte aparece na rede (`BDSM (nome)`); só o nome, nunca o IP. */
    val announcedName: String = "",
    /** Só o nome da fonte (a parte entre parênteses), para editar. */
    val cameraName: String = "",
    val receivers: List<BspReceiver> = emptyList(),
    val stats: BspStats = BspStats(),
    val allowPlainMedia: Boolean = false,
    /** Mensagem de erro legível (só em [BspScreenPhase.ERROR]). */
    val error: String? = null,
    /** Bitrate máximo escolhido (Mbps; 0 = automático). */
    val maxBitrateMbps: Int = 0,
    /** Codec preferido ("hevc" ou "h264"). */
    val videoCodec: String = "hevc",
    /** O aparelho tem HEVC por hardware. */
    val hevcSupported: Boolean = false,
)

/** ViewModel da tela BSP: liga/desliga a transmissão (persistido, como o NDI) e expõe estado e estatísticas. */
@HiltViewModel
class BspViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val settingsRepository: SettingsRepository,
    private val bspManager: BspManager,
) : ViewModel() {

    private fun <T> Flow<T>.share(initial: T): StateFlow<T> = stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), initial)

    private val bspSettings: StateFlow<BspSettings> = settingsRepository.bspSettings.share(BspSettings())

    private val failed = MutableStateFlow(false)
    private val lastError = MutableStateFlow<String?>(null)

    /** Nome do aparelho: o que vale quando o campo de nome fica vazio (dica do campo). */
    val deviceName: String = DeviceNaming.deviceName(appContext)

    /** HEVC por hardware no aparelho (consulta única ao MediaCodecList, feita pelo BspManager). */
    private val hevcSupported: Boolean = bspManager.hevcSupported

    /** Nome da fonte BSP na rede (`BDSM (nome)`), mesmo com o BSP desligado. Independe do NDI. */
    private val announcedName: StateFlow<String> = bspSettings
        .map { BspTxt.instanceName(DeviceNaming.MACHINE_NAME, it.cameraName) }
        .distinctUntilChanged()
        .share(BspTxt.instanceName(DeviceNaming.MACHINE_NAME, DeviceNaming.fallbackName()))

    val state: StateFlow<BspUiState> = combine(
        bspSettings,
        bspManager.isBspActive,
        failed,
        combine(bspManager.receivers, bspManager.captureFlowing, bspManager.stats) { r, f, s -> Triple(r, f, s) },
        combine(announcedName, lastError) { n, e -> n to e },
    ) { settings, active, hasFailed, live, meta ->
        val (receivers, flowing, stats) = live
        val phase = BspScreenLogic.phase(settings.isEnabled, active, hasFailed, receivers.count { it.streaming }, flowing)
        BspUiState(
            phase = phase,
            announcedName = meta.first,
            cameraName = settings.cameraName,
            receivers = receivers,
            stats = stats,
            allowPlainMedia = settings.allowPlainMedia,
            error = if (phase == BspScreenPhase.ERROR) BspScreenLogic.readableError(meta.second) else null,
            maxBitrateMbps = settings.maxBitrateMbps,
            videoCodec = settings.videoCodec,
            hevcSupported = hevcSupported,
        )
    }.distinctUntilChanged().share(BspUiState(announcedName = announcedName.value))

    init {
        // Erros da fonte enquanto o usuário quer a transmissão ligada.
        viewModelScope.launch {
            bspManager.errorEvents.collect {
                if (bspSettings.value.isEnabled) {
                    lastError.value = it
                    failed.value = true
                }
            }
        }
        // Cada vez que liga: se a fonte não subir a tempo, a tela mostra o erro com "Tentar novamente".
        viewModelScope.launch {
            bspSettings.map { it.isEnabled }.distinctUntilChanged().collectLatest { enabled ->
                failed.value = false
                lastError.value = null
                if (enabled) {
                    delay(BspScreenLogic.START_TIMEOUT_MS)
                    if (!bspManager.isBspActive.value) failed.value = true
                }
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setBspEnabled(enabled) }
    }

    /** "Tentar novamente": desliga e liga de novo com a mesma pausa usada no NDI. */
    fun retry() {
        viewModelScope.launch {
            failed.value = false
            lastError.value = null
            // NonCancellable: sair da tela no meio não pode deixar a transmissão desligada.
            withContext(NonCancellable) {
                settingsRepository.setBspEnabled(false)
                delay(RESTART_GAP_MS)
                settingsRepository.setBspEnabled(true)
            }
        }
    }

    /**
     * Renomeia a fonte BSP (vazio = nome do aparelho). Com o BSP no ar, o MediaGraph reinicia a fonte com o
     * nome novo; o OBS a reencontra pelo último IP conhecido.
     */
    fun setCameraName(typed: String) {
        viewModelScope.launch {
            if (!BspScreenLogic.nameChanged(typed, bspSettings.value.cameraName, deviceName)) return@launch
            // NonCancellable: fechar o diálogo e sair da tela no meio não pode perder o nome.
            withContext(NonCancellable) { settingsRepository.setBspCameraName(typed) }
        }
    }

    fun setAllowPlainMedia(allow: Boolean) {
        viewModelScope.launch { settingsRepository.setBspAllowPlainMedia(allow) }
    }

    /** Bitrate máximo (Mbps; 0 = automático). Com o BSP no ar vale na hora, sem reconectar. */
    fun setMaxBitrate(mbps: Int) {
        viewModelScope.launch { withContext(NonCancellable) { settingsRepository.setBspMaxBitrate(mbps) } }
    }

    /** Codec preferido. Com o BSP no ar, a fonte reinicia com o codec novo e o OBS reconecta sozinho. */
    fun setVideoCodec(codec: String) {
        if (codec == bspSettings.value.videoCodec) return
        viewModelScope.launch { withContext(NonCancellable) { settingsRepository.setBspVideoCodec(codec) } }
    }

    private companion object {
        const val RESTART_GAP_MS = 700L
    }
}
