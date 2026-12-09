package com.bragastudio.mobile.featurepreview

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bragastudio.mobile.camera.api.CameraAction
import com.bragastudio.mobile.camera.api.CameraControlDriver
import com.bragastudio.mobile.camera.api.CameraIdentity
import com.bragastudio.mobile.camera.api.Capability
import com.bragastudio.mobile.camera.api.PropertyId
import com.bragastudio.mobile.camera.api.PropertyState
import com.bragastudio.mobile.camera.api.RawProperty
import com.bragastudio.mobile.coremedia.external.ExternalCameraHub
import com.bragastudio.mobile.coremedia.external.ExternalCameraStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Estado e comandos da câmera digital por USB para o painel do Monitor (qualquer driver). */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ExternalCameraViewModel @Inject constructor(private val hub: ExternalCameraHub) : ViewModel() {

    val status: StateFlow<ExternalCameraStatus> = hub.status

    val identity: StateFlow<CameraIdentity?> = hub.activeDriver.map { it?.identity }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MS), null)

    val properties: StateFlow<Map<PropertyId, PropertyState>> = fromDriver(emptyMap()) { it.properties }

    val capabilities: StateFlow<Set<Capability>> = fromDriver(emptySet()) { it.capabilities }

    val recording: StateFlow<Boolean> = fromDriver(false) { it.recording }

    val diagnostics: StateFlow<List<RawProperty>> = fromDriver(emptyList()) { it.diagnostics }

    private val _message = MutableStateFlow<String?>(null)

    /** Última falha de comando (ex.: "O obturador não pode ser alterado agora"). */
    val message: StateFlow<String?> = _message.asStateFlow()

    private fun <T> fromDriver(initial: T, pick: (CameraControlDriver) -> Flow<T>): StateFlow<T> = hub.activeDriver
        .flatMapLatest { driver -> driver?.let(pick) ?: flowOf(initial) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MS), initial)

    fun step(id: PropertyId, steps: Int) = act { it.perform(CameraAction.StepProperty(id, steps)) }

    fun toggleRecord() = act { it.perform(CameraAction.Record(start = !it.recording.value)) }

    fun shoot() = act { it.perform(CameraAction.Shoot) }

    fun autoFocus() = act { it.perform(CameraAction.AutoFocus) }

    fun focusStep(steps: Int) = act { it.perform(CameraAction.ManualFocusStep(steps)) }

    fun retry() = hub.retry()

    private fun act(command: suspend (CameraControlDriver) -> Result<Unit>) {
        val driver = hub.activeDriver.value ?: return
        viewModelScope.launch {
            _message.value = command(driver).exceptionOrNull()?.let { it.message ?: "Comando recusado pela câmera" }
        }
    }

    private companion object {
        const val STOP_MS = 5_000L
    }
}
