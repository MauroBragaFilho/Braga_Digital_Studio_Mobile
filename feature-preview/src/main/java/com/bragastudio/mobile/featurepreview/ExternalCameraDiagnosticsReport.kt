package com.bragastudio.mobile.featurepreview

import com.bragastudio.mobile.camera.api.CameraIdentity
import com.bragastudio.mobile.camera.api.Capability
import com.bragastudio.mobile.camera.api.DriverDiagnostics
import com.bragastudio.mobile.camera.api.DriverError
import com.bragastudio.mobile.camera.api.DriverState
import com.bragastudio.mobile.camera.api.PropertyFormat
import com.bragastudio.mobile.camera.api.PropertyId
import com.bragastudio.mobile.camera.api.PropertyState
import com.bragastudio.mobile.camera.api.RawProperty
import com.bragastudio.mobile.corecapture.domain.CaptureState
import com.bragastudio.mobile.coremedia.external.ExternalCameraStatus
import com.bragastudio.mobile.coremedia.external.LiveViewStats
import java.util.Locale

/**
 * Texto plano do diagnóstico da câmera digital por USB, para copiar e colar numa conversa (lógica pura,
 * testada em JVM). Os textos crus (bateria, cartão, propriedades, erros) vêm prontos do driver pelo
 * contrato do `:camera-api`; aqui só se juntam, sem conhecer marca nem código de fabricante.
 */
internal object ExternalCameraDiagnosticsReport {

    /** Tudo o que entra no texto, lido no instante da cópia. */
    data class Input(
        val generatedAtMs: Long,
        val status: ExternalCameraStatus,
        val identity: CameraIdentity?,
        val driverState: DriverState?,
        val captureState: CaptureState,
        val liveView: LiveViewStats,
        val capabilities: Set<Capability>,
        val properties: Map<PropertyId, PropertyState>,
        val driver: DriverDiagnostics,
        val rawProperties: List<RawProperty>,
        val hubFailure: DriverError?,
        val registeredDrivers: List<String>,
    )

    private const val NONE = "nenhum"

    /** [time] formata uma hora do relógio de parede (ex.: "2026-12-13 14:05:22"). */
    fun format(input: Input, time: (Long) -> String): String = buildString {
        appendLine("Diagnóstico da câmera digital USB")
        appendLine("Gerado em " + time(input.generatedAtMs))
        appendLine()
        appendLine("Câmera: " + camera(input.identity))
        appendLine("Driver: " + (input.identity?.driverId ?: "nenhum ativo") + " (registrados: " + input.registeredDrivers.joinToString().ifEmpty { NONE } + ")")
        appendLine("Protocolo: " + (input.driver.protocol ?: "não informado"))
        appendLine("Conexão: " + status(input.status) + "; driver " + driverState(input.driverState) + "; captura " + input.captureState.name)
        appendLine("Live view: " + liveView(input.liveView))
        appendLine("Bateria (cru): " + (input.driver.batteryRaw ?: "não informado") + " | lido: " + ExternalCameraMessages.battery(input.properties))
        appendLine("Cartão SD (cru): " + (input.driver.storageRaw ?: "não informado") + " | lido: " + storageRead(input.properties))
        appendLine("Capacidades: " + input.capabilities.map { it.name }.sorted().joinToString().ifEmpty { NONE })
        appendLine("Último erro PTP/USB: " + error(input.driver.lastError, time))
        appendLine("Última falha de conexão: " + error(input.hubFailure, time))
        appendLine()
        val source = input.driver.propertiesSource?.let { " ($it)" }.orEmpty()
        appendLine("Propriedades$source: ${input.rawProperties.size}")
        if (input.rawProperties.isEmpty()) appendLine("(a câmera ainda não informou a lista)")
        input.rawProperties.forEach { appendLine(property(it)) }
    }.trimEnd()

    /** Uma linha por propriedade: código, nome, tipo, flags, valor atual e valores aceitos. */
    fun property(p: RawProperty): String {
        val code = "0x%04X".format(p.code)
        val name = if (p.name.equals(code, ignoreCase = true)) "" else " " + p.name
        val writable = if (p.writable) " (RW)" else ""
        val parts = listOf(
            code + name,
            "tipo " + (p.dataType ?: "?"),
            "getSet=" + (p.getSet?.toString() ?: "?") + " isEnabled=" + (p.isEnabled?.toString() ?: "?") + writable,
            "atual " + p.value,
            "aceitos " + (p.supported ?: "?"),
        )
        return parts.joinToString(" | ")
    }

    private fun camera(identity: CameraIdentity?): String {
        if (identity == null) return "nenhuma conectada"
        val extras = listOfNotNull(identity.firmware?.let { "firmware $it" }, identity.serial?.let { "série $it" })
        val suffix = if (extras.isEmpty()) "" else " (" + extras.joinToString() + ")"
        return identity.displayName + suffix
    }

    private fun status(status: ExternalCameraStatus): String = when (status) {
        ExternalCameraStatus.Idle -> "fonte fora de uso"
        ExternalCameraStatus.Searching -> "procurando câmera no USB"
        is ExternalCameraStatus.Connecting -> "conectando a " + status.name
        is ExternalCameraStatus.Connected -> "conectada"
        is ExternalCameraStatus.Failed -> "falhou (" + status.message + ")"
    }

    private fun driverState(state: DriverState?): String = when (state) {
        null -> "ausente"
        DriverState.Connecting -> "conectando"
        DriverState.Ready -> "pronto"
        is DriverState.Busy -> "ocupado (" + state.reason + ")"
        is DriverState.Lost -> "perdido (" + state.reason + ")"
    }

    private fun liveView(stats: LiveViewStats): String = if (stats.framesDrawn == 0L && stats.measuredFps <= 0.0) {
        "sem quadros"
    } else {
        String.format(Locale.US, "%.1f fps medidos, %d fps publicados, %d quadros desenhados", stats.measuredFps, stats.publishedFps, stats.framesDrawn)
    }

    private fun storageRead(properties: Map<PropertyId, PropertyState>): String = properties[PropertyId.STORAGE]?.value?.let(PropertyFormat::text) ?: "--"

    private fun error(error: DriverError?, time: (Long) -> String): String = error?.let { time(it.atEpochMs) + " " + it.message } ?: NONE
}
