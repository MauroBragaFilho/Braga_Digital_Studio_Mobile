package com.bragastudio.mobile.camera.driver.sony

import com.bragastudio.mobile.camera.api.CameraAction
import com.bragastudio.mobile.camera.api.CameraControlDriver
import com.bragastudio.mobile.camera.api.CameraEvent
import com.bragastudio.mobile.camera.api.CameraIdentity
import com.bragastudio.mobile.camera.api.Capability
import com.bragastudio.mobile.camera.api.DriverDiagnostics
import com.bragastudio.mobile.camera.api.DriverError
import com.bragastudio.mobile.camera.api.DriverState
import com.bragastudio.mobile.camera.api.LiveViewFormat
import com.bragastudio.mobile.camera.api.LiveViewFrame
import com.bragastudio.mobile.camera.api.LiveViewSink
import com.bragastudio.mobile.camera.api.LiveViewSource
import com.bragastudio.mobile.camera.api.PropertyId
import com.bragastudio.mobile.camera.api.PropertyState
import com.bragastudio.mobile.camera.api.PropertyValue
import com.bragastudio.mobile.camera.api.RawProperty
import com.bragastudio.mobile.camera.api.UsbDeviceInfo
import com.bragastudio.mobile.camera.usb.ptp.PtpDataType
import com.bragastudio.mobile.camera.usb.ptp.PtpIoException
import com.bragastudio.mobile.camera.usb.ptp.PtpProtocolException
import com.bragastudio.mobile.camera.usb.ptp.PtpResponseCode
import com.bragastudio.mobile.camera.usb.ptp.PtpResponseException
import com.bragastudio.mobile.camera.usb.ptp.PtpSession
import com.bragastudio.mobile.camera.usb.ptp.PtpStorageInfo
import com.bragastudio.mobile.camera.usb.ptp.PtpValues
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Driver Sony por USB (PTP + extensão SDIO do modo "PC Remote").
 *
 * Conexão: OpenSession, GetDeviceInfo (modelo), SDIOConnect fases 1 e 2, SDIOGetExtDeviceInfo (versão do
 * protocolo e códigos suportados), SDIOConnect fase 3 e leitura das propriedades (0x9209) até a câmera
 * informar a lista. Depois: leitura periódica das propriedades (e imediata quando chega o evento de
 * mudança), cartão a cada [Settings.storageIntervalMs] e, sob demanda, o live view (GetObject 0xFFFFC002).
 *
 * Todas as chamadas USB passam pela trava justa do [PtpSession]: o live view e os comandos se revezam.
 */
class SonyPtpDriver internal constructor(
    private val session: PtpSession,
    device: UsbDeviceInfo,
    private val settings: Settings = Settings(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : CameraControlDriver {

    data class Settings(
        val pollIntervalMs: Long = 500,
        val storageIntervalMs: Long = 10_000,
        /** Intervalo mínimo entre pedidos de quadro (≈ 60 fps no máximo). */
        val liveViewMinIntervalMs: Long = 15,
        val handshakeTries: Int = 30,
        val handshakeDelayMs: Long = 100,
        val clockNs: () -> Long = System::nanoTime,
        /** Relógio de parede, para a hora do último erro no diagnóstico. */
        val wallClockMs: () -> Long = System::currentTimeMillis,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val closed = AtomicBoolean(false)
    private val descs = AtomicReference<Map<Int, SonyPropDesc>>(emptyMap())
    private val storage = AtomicReference<PropertyValue.Storage?>(null)
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)
    private var sdioVersion = 0
    private var allPropParams: List<Int> = emptyList()

    override var identity: CameraIdentity = CameraIdentity(
        brand = "Sony",
        model = device.product?.removePrefix("Sony")?.trim()?.ifBlank { null } ?: "Câmera Sony",
        driverId = SonyPtpDriverFactory.ID,
        serial = device.serial,
    )
        private set

    private val _state = MutableStateFlow<DriverState>(DriverState.Connecting)
    override val state: StateFlow<DriverState> = _state.asStateFlow()

    private val _capabilities = MutableStateFlow<Set<Capability>>(emptySet())
    override val capabilities: StateFlow<Set<Capability>> = _capabilities.asStateFlow()

    private val _properties = MutableStateFlow<Map<PropertyId, PropertyState>>(emptyMap())
    override val properties: StateFlow<Map<PropertyId, PropertyState>> = _properties.asStateFlow()

    private val _recording = MutableStateFlow(false)
    override val recording: StateFlow<Boolean> = _recording.asStateFlow()

    private val _events = MutableSharedFlow<CameraEvent>(extraBufferCapacity = EVENT_BUFFER)
    override val events: SharedFlow<CameraEvent> = _events.asSharedFlow()

    private val _diagnostics = MutableStateFlow<List<RawProperty>>(emptyList())
    override val diagnostics: StateFlow<List<RawProperty>> = _diagnostics.asStateFlow()

    private val _driverDiagnostics = MutableStateFlow(DriverDiagnostics(propertiesSource = PROPERTIES_SOURCE))
    override val driverDiagnostics: StateFlow<DriverDiagnostics> = _driverDiagnostics.asStateFlow()

    private val liveView = SonyLiveView()

    /** Versão do protocolo SDIO informada pela câmera (ex.: 300). */
    val protocolVersion: Int get() = sdioVersion

    /** Faz o handshake e começa a acompanhar a câmera. Lança [IOException] com mensagem para o usuário. */
    suspend fun connect() {
        withContext(dispatcher) { connectBlocking() }
    }

    private suspend fun connectBlocking() {
        _state.value = DriverState.Connecting
        try {
            session.openSession()
            runCatching { session.getDeviceInfo() }.getOrNull()?.let { info ->
                identity = identity.copy(
                    model = info.model.ifBlank { identity.model },
                    firmware = info.deviceVersion.ifBlank { null },
                    serial = info.serialNumber.ifBlank { null } ?: identity.serial,
                )
            }
            handshake()
        } catch (e: PtpResponseException) {
            noteError("Conexão: " + e.message)
            throw IOException(
                "A câmera recusou o controle remoto (${PtpResponseCode.name(e.code)}). " +
                    "Na câmera, ajuste Conexão USB para \"PC Remote\" e reconecte o cabo.",
                e,
            )
        }
        refreshStorage()
        publish()
        _state.value = DriverState.Ready
        scope.launch { pollLoop() }
        if (session.supportsEvents) scope.launch { eventLoop() }
    }

    private suspend fun handshake() {
        sdioConnect(1)
        sdioConnect(2)
        val ext = requestExtInfo()
        sdioVersion = ext.version
        _driverDiagnostics.update { it.copy(protocol = "PTP com extensão SDIO " + versionText(ext.version)) }
        sdioConnect(3)
        _capabilities.value = capabilitiesFor(ext)
        repeat(settings.handshakeTries) { attempt ->
            if (refreshProperties()) return
            // algumas versões pedem o parâmetro 1 ("todas") no 0x9209
            if (attempt % 2 == 1) allPropParams = if (allPropParams.isEmpty()) listOf(1) else emptyList()
            delay(settings.handshakeDelayMs)
        }
    }

    private fun sdioConnect(phase: Int) {
        session.transaction(SonyPtp.OP_SDIO_CONNECT, listOf(phase, 0, 0)).requireOk()
    }

    private fun requestExtInfo(): SonyExtDeviceInfo {
        var lastCode = PtpResponseCode.OPERATION_NOT_SUPPORTED
        for (version in listOf(SonyPtp.SDIO_VERSION_300, SonyPtp.SDIO_VERSION_200)) {
            val response = session.transaction(SonyPtp.OP_SDIO_GET_EXT_DEVICE_INFO, listOf(version))
            val data = response.data
            if (response.isOk && data != null && data.size >= 2) return SonySdio.parseExtDeviceInfo(data)
            lastCode = response.code
        }
        throw PtpResponseException(SonyPtp.OP_SDIO_GET_EXT_DEVICE_INFO, lastCode)
    }

    private fun capabilitiesFor(ext: SonyExtDeviceInfo): Set<Capability> {
        val known = (ext.controls + ext.properties).toSet()
        fun has(code: Int) = known.isEmpty() || code in known
        return buildSet {
            add(Capability.LIVE_VIEW)
            add(Capability.PROPERTY_WRITE)
            if (has(SonyPtp.CONTROL_MOVIE_REC)) add(Capability.REC_ON_CAMERA)
            if (has(SonyPtp.CONTROL_S2_SHUTTER)) add(Capability.SHOOT)
            if (has(SonyPtp.CONTROL_S1_HALF_PRESS)) add(Capability.AUTO_FOCUS)
            if (has(SonyPtp.CONTROL_NEAR_FAR)) add(Capability.MANUAL_FOCUS_STEP)
        }
    }

    /** Lê todas as propriedades (0x9209). true se a câmera devolveu alguma. */
    private fun refreshProperties(): Boolean {
        val response = session.transaction(SonyPtp.OP_SDIO_GET_ALL_EXT_DEVICE_PROP_INFO, allPropParams)
        val data = response.data
        if (!response.isOk || data == null) {
            val detail = if (response.isOk) "OK sem dados" else PtpResponseCode.name(response.code)
            noteError("0x9209 respondeu $detail")
            return false
        }
        val list = try {
            SonySdio.parseAllPropInfo(data, sdioVersion)
        } catch (e: PtpProtocolException) {
            noteError("0x9209 com ${data.size} bytes ilegíveis: ${e.message}")
            return false
        }
        if (list.isEmpty()) return false
        descs.set(descs.get() + list.associateBy { it.code })
        publish()
        return true
    }

    private fun refreshStorage() {
        var raw: String
        val value = try {
            val all = session.getStorageIds()
            val ids = all.filter { (it and LOGICAL_STORAGE_MASK) != 0L }
            raw = "GetStorageIDs: " + all.joinToString(prefix = "[", postfix = "]") { SonyProperties.hex(it, digits = 8) }
            if (ids.isEmpty()) {
                raw += " (nenhum com mídia)"
                PropertyValue.Storage(present = false)
            } else {
                val results = ids.map { id -> id to runCatching { session.getStorageInfo(id) } }
                raw += results.joinToString(separator = "") { (id, result) -> "; " + SonyProperties.hex(id, digits = 8) + " " + storageInfoText(result) }
                val infos = results.mapNotNull { it.second.getOrNull() }
                PropertyValue.Storage(
                    present = infos.isNotEmpty(),
                    freeBytes = infos.sumOf { it.freeSpaceBytes }.takeIf { infos.isNotEmpty() },
                    capacityBytes = infos.sumOf { it.maxCapacityBytes }.takeIf { infos.isNotEmpty() },
                    label = infos.firstOrNull()?.let { it.volumeLabel.ifBlank { it.description } }?.ifBlank { null },
                )
            }
        } catch (e: PtpResponseException) {
            // no modo PC Remote algumas câmeras não expõem o cartão
            raw = "GetStorageIDs recusado: " + PtpResponseCode.name(e.code)
            null
        } catch (e: PtpProtocolException) {
            raw = "GetStorageIDs ilegível: " + e.message
            noteError(raw)
            null
        }
        storage.set(value)
        _driverDiagnostics.update { it.copy(storageRaw = raw) }
    }

    private fun storageInfoText(result: Result<PtpStorageInfo>): String = result.fold(
        onSuccess = { info ->
            "livre ${info.freeSpaceBytes} B de ${info.maxCapacityBytes} B, tipo ${SonyProperties.hex(info.storageType.toLong(), digits = 4)}, " +
                "acesso ${info.accessCapability}, rótulo \"${info.volumeLabel.ifBlank { info.description }}\""
        },
        onFailure = { "GetStorageInfo falhou: ${it.message}" },
    )

    private fun publish() {
        val all = descs.get()
        val list = all.values
        val next = SonyProperties.toNeutral(list).toMutableMap()
        storage.get()?.let { next[PropertyId.STORAGE] = PropertyState(PropertyId.STORAGE, it, emptyList(), writable = false) }
        val previous = _properties.value
        _properties.value = next
        _diagnostics.value = SonyProperties.diagnostics(list)
        _driverDiagnostics.update { it.copy(batteryRaw = batteryText(all[SonyPtp.PROP_BATTERY_LEVEL])) }
        next.forEach { (id, state) -> if (previous[id]?.value != state.value) _events.tryEmit(CameraEvent.PropertyChanged(id)) }
    }

    private fun batteryText(desc: SonyPropDesc?): String {
        val code = SonyProperties.hex(SonyPtp.PROP_BATTERY_LEVEL.toLong(), digits = 4)
        if (desc == null) return "$code não informada pela câmera"
        return "$code = " + SonyProperties.currentText(desc) + ", " + SonyProperties.typeText(desc.dataType) +
            ", getSet=${desc.getSet} isEnabled=${desc.isEnabled}"
    }

    /** Guarda o último erro de protocolo ou de USB (diagnóstico copiável). */
    private fun noteError(message: String) {
        _driverDiagnostics.update { it.copy(lastError = DriverError(message, settings.wallClockMs())) }
    }

    private suspend fun pollLoop() {
        var lastStorageNs = settings.clockNs()
        while (currentCoroutineContext().isActive) {
            withTimeoutOrNull(settings.pollIntervalMs) { refreshRequests.receive() }
            try {
                refreshProperties()
                val now = settings.clockNs()
                if (now - lastStorageNs >= settings.storageIntervalMs * NANOS_PER_MS) {
                    lastStorageNs = now
                    refreshStorage()
                    publish()
                }
            } catch (e: PtpIoException) {
                lost(e)
                return
            }
        }
    }

    private suspend fun eventLoop() {
        while (currentCoroutineContext().isActive && !session.isBroken) {
            val event = session.readEvent(EVENT_WAIT_MS)
            if (event == null) {
                delay(EVENT_IDLE_MS)
                continue
            }
            when (event.code) {
                SonyPtp.EVENT_PROPERTY_CHANGED -> refreshRequests.trySend(Unit)
                SonyPtp.EVENT_OBJECT_ADDED -> _events.tryEmit(CameraEvent.ObjectAdded)
                else -> _events.tryEmit(CameraEvent.Raw(event.code, event.params))
            }
        }
    }

    private fun lost(e: Exception) {
        noteError("Conexão perdida: " + (e.message ?: e.javaClass.simpleName))
        if (_state.value !is DriverState.Lost) _state.value = DriverState.Lost(e.message ?: "Câmera desconectada")
        scope.cancel()
    }

    override suspend fun set(id: PropertyId, value: PropertyValue): Result<Unit> = attempt { setInternal(id, value) }

    private suspend fun setInternal(id: PropertyId, value: PropertyValue) {
        val code = SonyProperties.codes[id] ?: throw UnsupportedOperationException("${PropertyFormatNames.of(id)} não é controlável nesta câmera")
        val desc = descs.get()[code] ?: error("A câmera não informou ${PropertyFormatNames.of(id)}")
        check(desc.writable) { "${PropertyFormatNames.of(id)} não pode ser alterado agora (confira o modo de exposição na câmera)" }
        val raw = requireNotNull(SonyProperties.encode(id, value)) { "Valor sem tradução para a Sony: $value" }
        if (desc.currentRaw == raw) return
        val absolute = desc.formFlag == SonyPropDesc.FORM_RANGE || raw in desc.allowedRaw
        if (absolute && PtpDataType.scalarSize(desc.dataType) != null) {
            val response = session.transaction(SonyPtp.OP_SDIO_SET_EXT_DEVICE_PROP_VALUE, listOf(code), PtpValues.encode(desc.dataType, raw))
            if (response.isOk) {
                refreshRequests.trySend(Unit)
                return
            }
        }
        stepToward(id, code, raw)
    }

    /** Propriedades de "dial" (obturador, abertura em alguns modelos): um clique por vez até chegar. */
    private suspend fun stepToward(id: PropertyId, code: Int, target: Long) {
        val first = descs.get()[code] ?: return
        val allowed = SonyProperties.steppable(id, first)
        val targetIndex = allowed.indexOf(target)
        require(targetIndex >= 0) { "Valor fora da lista da câmera" }
        repeat(abs(targetIndex - allowed.indexOf(first.currentRaw ?: -1)) + STEP_SLACK) {
            val current = descs.get()[code]?.currentRaw
            val index = allowed.indexOf(current)
            check(index >= 0) { "Valor atual fora da lista da câmera" }
            if (index == targetIndex) return
            sendStep(code, if (targetIndex > index) 1 else -1)
            delay(STEP_SETTLE_MS)
            refreshProperties()
        }
        check(descs.get()[code]?.currentRaw == target) { "A câmera não chegou ao valor pedido" }
    }

    private fun sendStep(code: Int, direction: Int) {
        val value = if (direction > 0) STEP_UP else STEP_DOWN
        session.transaction(SonyPtp.OP_SDIO_CONTROL_DEVICE, listOf(code), PtpValues.encode(PtpDataType.UINT8, value)).requireOk()
    }

    private fun control(code: Int, value: Long, type: Int = PtpDataType.UINT16) {
        session.transaction(SonyPtp.OP_SDIO_CONTROL_DEVICE, listOf(code), PtpValues.encode(type, value)).requireOk()
    }

    override suspend fun perform(action: CameraAction): Result<Unit> = attempt {
        when (action) {
            is CameraAction.Record -> {
                // 2 = começa, 1 = para (como o libgphoto2; a confirmar na ZV-E10)
                control(SonyPtp.CONTROL_MOVIE_REC, if (action.start) SonyPtp.BUTTON_DOWN else SonyPtp.BUTTON_UP)
                _recording.value = action.start
                _events.tryEmit(CameraEvent.RecordingChanged(action.start))
            }

            CameraAction.Shoot -> {
                control(SonyPtp.CONTROL_S1_HALF_PRESS, SonyPtp.BUTTON_DOWN)
                try {
                    delay(HALF_PRESS_MS)
                    control(SonyPtp.CONTROL_S2_SHUTTER, SonyPtp.BUTTON_DOWN)
                    delay(SHUTTER_HOLD_MS)
                    control(SonyPtp.CONTROL_S2_SHUTTER, SonyPtp.BUTTON_UP)
                } finally {
                    control(SonyPtp.CONTROL_S1_HALF_PRESS, SonyPtp.BUTTON_UP)
                }
            }

            CameraAction.AutoFocus -> {
                control(SonyPtp.CONTROL_S1_HALF_PRESS, SonyPtp.BUTTON_DOWN)
                try {
                    delay(AF_HOLD_MS)
                } finally {
                    control(SonyPtp.CONTROL_S1_HALF_PRESS, SonyPtp.BUTTON_UP)
                }
            }

            is CameraAction.ManualFocusStep -> {
                val steps = action.steps.coerceIn(-MAX_FOCUS_STEP, MAX_FOCUS_STEP)
                if (steps != 0) control(SonyPtp.CONTROL_NEAR_FAR, steps.toLong(), PtpDataType.INT16)
            }

            is CameraAction.StepProperty -> stepProperty(action.id, action.steps)
        }
    }

    private suspend fun stepProperty(id: PropertyId, steps: Int) {
        if (steps == 0) return
        val state = _properties.value[id]
        val target = state?.neighbor(steps)
        if (state != null && target != null) {
            if (target != state.value) setInternal(id, target)
            return
        }
        val code = SonyProperties.codes[id] ?: throw UnsupportedOperationException("${PropertyFormatNames.of(id)} não é controlável nesta câmera")
        repeat(abs(steps)) { sendStep(code, steps) }
        refreshRequests.trySend(Unit)
    }

    override fun liveView(): LiveViewSource = liveView

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        scope.cancel()
        session.close()
        if (_state.value !is DriverState.Lost) _state.value = DriverState.Lost("Desconectada")
    }

    private suspend fun <T> attempt(block: suspend () -> T): Result<T> = withContext(dispatcher) {
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (session.isBroken) lost(e) else noteError("Comando: " + (e.message ?: e.javaClass.simpleName))
            Result.failure(e)
        } catch (e: RuntimeException) {
            Result.failure(e)
        }
    }

    private inner class SonyLiveView : LiveViewSource {
        override val format: LiveViewFormat = LiveViewFormat.JPEG
        private val mutex = Mutex()
        private var job: Job? = null

        override suspend fun start(sink: LiveViewSink) = mutex.withLock {
            job?.cancelAndJoin()
            job = scope.launch { liveViewLoop(sink) }
        }

        override suspend fun stop() = mutex.withLock {
            job?.cancelAndJoin()
            job = null
        }
    }

    private suspend fun liveViewLoop(sink: LiveViewSink) {
        var lastCrc = -1L
        var failures = 0
        val crc = CRC32()
        while (true) {
            currentCoroutineContext().ensureActive()
            val startedNs = settings.clockNs()
            val response = try {
                session.getObject(SonyPtp.LIVE_VIEW_HANDLE, LIVE_VIEW_TIMEOUT_MS)
            } catch (e: PtpIoException) {
                lost(e)
                return
            }
            val data = response.data
            when {
                response.isOk && data != null -> {
                    failures = 0
                    val slice = SonySdio.extractLiveViewJpeg(data)
                    if (slice == null) {
                        noteLiveViewError("sem JPEG em ${data.size} bytes")
                    } else {
                        crc.reset()
                        crc.update(data, slice.offset, slice.length)
                        // a câmera devolve o mesmo quadro se for consultada antes do próximo: não conta duas vezes
                        if (crc.value != lastCrc) {
                            lastCrc = crc.value
                            sink.onFrame(LiveViewFrame(data, slice.offset, slice.length, LiveViewFormat.JPEG, settings.clockNs()))
                        }
                    }
                }

                PtpResponseCode.isTransient(response.code) -> {
                    noteLiveViewError(PtpResponseCode.name(response.code) + " (transitório)")
                    delay(LIVE_VIEW_RETRY_MS)
                }

                else -> {
                    failures++
                    noteLiveViewError(if (response.isOk) "OK sem dados" else PtpResponseCode.name(response.code))
                    delay((LIVE_VIEW_RETRY_MS * failures).coerceAtMost(LIVE_VIEW_MAX_BACKOFF_MS))
                }
            }
            val elapsedMs = (settings.clockNs() - startedNs) / NANOS_PER_MS
            if (elapsedMs < settings.liveViewMinIntervalMs) delay(settings.liveViewMinIntervalMs - elapsedMs)
        }
    }

    /** Erro do live view; o mesmo texto repetido (a câmera ocupada a 60 Hz) não reescreve a hora a cada quadro. */
    private fun noteLiveViewError(detail: String) {
        val message = "GetObject 0xFFFFC002 (live view): $detail"
        if (_driverDiagnostics.value.lastError?.message != message) noteError(message)
    }

    private fun versionText(version: Int): String = "%d.%02d".format(version / VERSION_DIVISOR, version % VERSION_DIVISOR)

    private companion object {
        const val EVENT_BUFFER = 32
        const val EVENT_WAIT_MS = 250
        const val EVENT_IDLE_MS = 20L
        const val NANOS_PER_MS = 1_000_000L
        const val LOGICAL_STORAGE_MASK = 0xFFFFL
        const val STEP_UP = 0x01L
        const val STEP_DOWN = 0xFFL
        const val STEP_SLACK = 3
        const val STEP_SETTLE_MS = 60L
        const val HALF_PRESS_MS = 300L
        const val SHUTTER_HOLD_MS = 100L
        const val AF_HOLD_MS = 600L
        const val MAX_FOCUS_STEP = 7
        const val LIVE_VIEW_TIMEOUT_MS = 2_000
        const val LIVE_VIEW_RETRY_MS = 30L
        const val LIVE_VIEW_MAX_BACKOFF_MS = 1_000L
        const val VERSION_DIVISOR = 100
        const val PROPERTIES_SOURCE = "SDIOGetAllExtDevicePropInfo (0x9209)"
    }
}

/** Nomes das propriedades em mensagens de erro. */
internal object PropertyFormatNames {
    fun of(id: PropertyId): String = when (id) {
        PropertyId.ISO -> "ISO"
        PropertyId.SHUTTER -> "O obturador"
        PropertyId.APERTURE -> "A abertura"
        PropertyId.WHITE_BALANCE -> "O balanço de branco"
        PropertyId.COLOR_TEMPERATURE -> "A temperatura de cor"
        PropertyId.EXPOSURE_BIAS -> "A compensação"
        PropertyId.FOCUS_MODE -> "O modo de foco"
        PropertyId.EXPOSURE_MODE -> "O modo de exposição"
        PropertyId.BATTERY -> "A bateria"
        PropertyId.STORAGE -> "O cartão"
    }
}
