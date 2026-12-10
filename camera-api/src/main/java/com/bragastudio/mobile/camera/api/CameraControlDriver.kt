package com.bragastudio.mobile.camera.api

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Quem é a câmera conectada. */
data class CameraIdentity(
    val brand: String,
    val model: String,
    val driverId: String,
    val firmware: String? = null,
    val serial: String? = null,
) {
    val displayName: String get() = if (model.startsWith(brand, ignoreCase = true)) model else "$brand $model"
}

/** Situação da conexão de controle. */
sealed interface DriverState {
    data object Connecting : DriverState

    data object Ready : DriverState

    /** A câmera recusou por ora (ocupada gravando no cartão, menu aberto...). */
    data class Busy(val reason: String) : DriverState

    /** Conexão perdida (cabo, câmera desligada, erro de protocolo). O driver precisa ser reaberto. */
    data class Lost(val reason: String) : DriverState
}

/** O que o driver sabe fazer com esta câmera. */
enum class Capability {
    LIVE_VIEW,
    REC_ON_CAMERA,
    SHOOT,
    AUTO_FOCUS,
    MANUAL_FOCUS_STEP,
    PROPERTY_WRITE,
}

/** Comandos de uma vez só (não são propriedades). */
sealed interface CameraAction {
    /** Liga ou desliga a gravação no cartão da câmera. */
    data class Record(val start: Boolean) : CameraAction

    /** Foto (meio-clique, clique e soltar). */
    data object Shoot : CameraAction

    /** Foco automático uma vez (meio-clique). */
    data object AutoFocus : CameraAction

    /** Foco manual em passos: negativo aproxima (perto), positivo afasta (longe). Exige MF ou DMF. */
    data class ManualFocusStep(val steps: Int) : CameraAction

    /**
     * Anda [steps] posições na lista de valores da propriedade (ex.: ISO 800 -> 1000). O driver usa a lista
     * de permitidos quando a câmera a informa, ou o comando de passo do próprio fabricante.
     */
    data class StepProperty(val id: PropertyId, val steps: Int) : CameraAction
}

/** Avisos vindos da câmera. */
sealed interface CameraEvent {
    data class PropertyChanged(val id: PropertyId?) : CameraEvent

    data class RecordingChanged(val recording: Boolean) : CameraEvent

    data object ObjectAdded : CameraEvent

    /** Evento do fabricante ainda sem tradução (diagnóstico). */
    data class Raw(val code: Int, val params: List<Int>) : CameraEvent
}

/** Propriedade crua do fabricante, para a tela de diagnóstico. */
data class RawProperty(
    val code: Int,
    val name: String,
    /** Valor atual legível; quando há tradução, o valor cru vem junto entre parênteses. */
    val value: String,
    val writable: Boolean,
    /** Tipo de dado do protocolo (ex.: "UINT16 (0x0004)"); null se o driver não informa. */
    val dataType: String? = null,
    /** Flag crua de leitura/escrita informada pela câmera. */
    val getSet: Int? = null,
    /** Flag crua de habilitação informada pela câmera (isEnabled). */
    val isEnabled: Int? = null,
    /** Valores aceitos, resumidos (ex.: "lista 31: 0x64, 0x7D, ..., 0x6400" ou "faixa 2500..9900 passo 100"). */
    val supported: String? = null,
)

/** Falha de protocolo ou de USB registrada pelo driver ou pelo hub. [atEpochMs] é a hora do relógio de parede. */
data class DriverError(val message: String, val atEpochMs: Long)

/**
 * Estado cru do driver para o diagnóstico copiável, sem tradução para a UI. Os textos vêm prontos do
 * driver (o app só os junta), para o app não conhecer códigos de fabricante.
 */
data class DriverDiagnostics(
    /** Protocolo e versão (ex.: "PTP com extensão 3.00"). */
    val protocol: String? = null,
    /** De onde vem a lista de propriedades cruas (operação e código). */
    val propertiesSource: String? = null,
    /** Bateria como a câmera informa (código, valor cru, tipo e flags). */
    val batteryRaw: String? = null,
    /** Cartão como a câmera informa (ids, bytes livres e capacidade) ou a recusa dela. */
    val storageRaw: String? = null,
    /** Último erro de protocolo ou de USB. */
    val lastError: DriverError? = null,
)

private val NO_DRIVER_DIAGNOSTICS: StateFlow<DriverDiagnostics> = MutableStateFlow(DriverDiagnostics()).asStateFlow()

/**
 * Controle de uma câmera conectada. Fica ao lado do `CaptureDevice` do app: o controle (propriedades,
 * comandos) é independente do vídeo, que sai por [liveView] quando o modelo oferece live view pelo USB.
 */
interface CameraControlDriver : AutoCloseable {
    val identity: CameraIdentity
    val state: StateFlow<DriverState>
    val capabilities: StateFlow<Set<Capability>>

    /** Valor atual, valores permitidos e se dá para mudar, por propriedade neutra. */
    val properties: StateFlow<Map<PropertyId, PropertyState>>

    /** Gravação no cartão em andamento (pelo que o driver sabe). */
    val recording: StateFlow<Boolean>

    val events: SharedFlow<CameraEvent>

    /** Todas as propriedades cruas do fabricante (diagnóstico); vazio se o driver não expõe. */
    val diagnostics: StateFlow<List<RawProperty>>

    /** Bateria, cartão e último erro em forma crua (diagnóstico); vazio se o driver não expõe. */
    val driverDiagnostics: StateFlow<DriverDiagnostics> get() = NO_DRIVER_DIAGNOSTICS

    suspend fun set(id: PropertyId, value: PropertyValue): Result<Unit>

    suspend fun perform(action: CameraAction): Result<Unit>

    /** null se o modelo não tem live view pelo USB. */
    fun liveView(): LiveViewSource?

    /** Encerra a sessão e fecha o canal USB. Idempotente. */
    override fun close()
}
