package com.bragastudio.mobile.coremedia.external

import com.bragastudio.mobile.camera.api.CameraControlDriver
import com.bragastudio.mobile.camera.api.CameraDriverFactory
import com.bragastudio.mobile.camera.api.CameraDriverMatcher
import com.bragastudio.mobile.camera.api.CameraIdentity
import com.bragastudio.mobile.camera.api.DriverError
import com.bragastudio.mobile.camera.api.DriverState
import com.bragastudio.mobile.camera.api.UsbDeviceInfo
import com.bragastudio.mobile.camera.usb.UsbCameraAccess
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Um dispositivo USB conectado e o driver que o atende. */
data class ExternalCameraCandidate(val device: UsbDeviceInfo, val driverId: String, val brand: String)

/** Situação da fonte "câmera externa" para a UI. */
sealed interface ExternalCameraStatus {
    /** Fonte fora de uso. */
    data object Idle : ExternalCameraStatus

    /** Esperando uma câmera compatível no USB. */
    data object Searching : ExternalCameraStatus

    data class Connecting(val name: String) : ExternalCameraStatus

    data class Connected(val identity: CameraIdentity) : ExternalCameraStatus

    data class Failed(val message: String) : ExternalCameraStatus
}

/** O que a fonte de captura precisa do hub (falso nos testes). */
interface ExternalCameraConnector {
    val activeDriver: StateFlow<CameraControlDriver?>

    /** Espera uma câmera compatível (o tempo que for), conecta e devolve o driver pronto. */
    suspend fun connect(): CameraControlDriver

    /** Fecha o driver ativo e para de procurar. */
    suspend fun disconnect()
}

/** Regras puras: quais dispositivos USB têm driver. */
object ExternalCameraMatching {
    fun candidates(devices: List<UsbDeviceInfo>, drivers: List<CameraDriverFactory>): List<ExternalCameraCandidate> = devices.mapNotNull { device ->
        CameraDriverMatcher.best(device, drivers)?.let { ExternalCameraCandidate(device, it.id, it.brand) }
    }

    /** Mensagem curta para uma falha de conexão. */
    fun failureMessage(error: Throwable): String = error.message?.takeIf { it.isNotBlank() } ?: "Falha ao conectar a câmera (${error.javaClass.simpleName})"
}

/**
 * Ponto único das câmeras externas por USB: acompanha o que está plugado, escolhe o driver (o de maior
 * nota entre os registrados), pede a permissão pelo porteiro do `:camera-usb`, abre e mantém UM driver
 * ativo. Se a conexão falhar, espera o dispositivo mudar (replugar, trocar o modo USB da câmera) ou um
 * [retry] antes de tentar de novo. Não conhece marca nenhuma.
 */
class ExternalCameraHub(
    private val usb: UsbCameraAccess,
    private val drivers: List<CameraDriverFactory>,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
) : ExternalCameraConnector {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutex = Mutex()
    private val retries = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var watchJob: Job? = null

    /** Ids dos drivers registrados (diagnóstico). */
    val driverIds: List<String> = drivers.map { it.id }

    /** Câmeras plugadas que algum driver atende. */
    val cameras: StateFlow<List<ExternalCameraCandidate>> = usb.devices
        .map { ExternalCameraMatching.candidates(it, drivers) }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _status = MutableStateFlow<ExternalCameraStatus>(ExternalCameraStatus.Idle)
    val status: StateFlow<ExternalCameraStatus> = _status.asStateFlow()

    private val _activeDriver = MutableStateFlow<CameraControlDriver?>(null)
    override val activeDriver: StateFlow<CameraControlDriver?> = _activeDriver.asStateFlow()

    private val _lastFailure = MutableStateFlow<DriverError?>(null)

    /** Última falha de conexão ou perda do driver (diagnóstico); continua depois que o driver é solto. */
    val lastFailure: StateFlow<DriverError?> = _lastFailure.asStateFlow()

    /** Pede uma nova tentativa (botão "Tentar novamente"). */
    fun retry() {
        usb.refresh()
        retries.tryEmit(Unit)
    }

    override suspend fun connect(): CameraControlDriver {
        usb.startWatching()
        usb.refresh()
        while (true) {
            _activeDriver.value?.takeIf { it.state.value !is DriverState.Lost }?.let { return it }
            val list = cameras.value
            if (list.isEmpty()) {
                _status.value = ExternalCameraStatus.Searching
                cameras.first { it.isNotEmpty() }
                continue
            }
            try {
                return open(list.first())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = ExternalCameraMatching.failureMessage(e)
                _status.value = ExternalCameraStatus.Failed(message)
                _lastFailure.value = DriverError("Falha ao conectar: $message", wallClockMs())
                // tenta de novo quando o USB mudar ou o usuário pedir
                merge(cameras.drop(1).map { }, retries).first()
            }
        }
    }

    private suspend fun open(candidate: ExternalCameraCandidate): CameraControlDriver = mutex.withLock {
        _activeDriver.value?.let { current ->
            if (current.state.value !is DriverState.Lost) return current
            // Perdido e ainda não solto pelo watch: fecha antes de abrir outro (a interface USB fica livre).
            watchJob?.cancel()
            watchJob = null
            _activeDriver.value = null
            runCatching { current.close() }
        }
        val factory = drivers.firstOrNull { it.id == candidate.driverId } ?: throw IOException("Driver ${candidate.driverId} sumiu")
        val usbInterface = factory.interfaceFor(candidate.device) ?: throw IOException("${candidate.device.displayName} sem interface de controle")
        _status.value = ExternalCameraStatus.Connecting(candidate.device.displayName)
        val pipe = usb.open(candidate.device, usbInterface)
        val driver = try {
            factory.open(candidate.device, pipe)
        } catch (e: CancellationException) {
            pipe.close()
            throw e
        } catch (e: Exception) {
            pipe.close()
            throw e
        }
        _activeDriver.value = driver
        _status.value = ExternalCameraStatus.Connected(driver.identity)
        watch(driver, candidate.device.key)
        driver
    }

    /** Solta o driver quando ele se perde ou quando o dispositivo some do USB. */
    private fun watch(driver: CameraControlDriver, key: String) {
        watchJob?.cancel()
        watchJob = scope.launch {
            merge(
                driver.state.map { it as? DriverState.Lost }.map { it?.reason },
                usb.devices.map { list -> if (list.none { it.key == key }) "Câmera desconectada do USB" else null },
            ).first { it != null }.let { reason -> release(driver, reason) }
        }
    }

    private suspend fun release(driver: CameraControlDriver, reason: String?) = mutex.withLock {
        if (_activeDriver.value !== driver) return@withLock
        _activeDriver.value = null
        runCatching { driver.close() }
        _status.value = if (reason != null) ExternalCameraStatus.Failed(reason) else ExternalCameraStatus.Idle
        if (reason != null) _lastFailure.value = DriverError("Câmera solta: $reason", wallClockMs())
    }

    override suspend fun disconnect() {
        mutex.withLock {
            watchJob?.cancel()
            watchJob = null
            val driver = _activeDriver.value
            _activeDriver.value = null
            driver?.let { runCatching { it.close() } }
            _status.value = ExternalCameraStatus.Idle
        }
    }
}
