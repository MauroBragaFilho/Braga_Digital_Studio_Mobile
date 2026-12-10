package com.bragastudio.mobile.featurepreview

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.SdCard
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bragastudio.mobile.camera.api.Capability
import com.bragastudio.mobile.camera.api.PropertyId
import com.bragastudio.mobile.camera.api.PropertyState
import com.bragastudio.mobile.camera.api.RawProperty
import com.bragastudio.mobile.coremedia.external.ExternalCameraStatus
import kotlinx.coroutines.delay

/**
 * Chip da câmera digital por USB (qualquer marca com driver): modelo, bateria e cartão. Tocar abre o
 * painel com ISO, abertura, obturador, balanço de branco, compensação e foco (−/+), REC na câmera,
 * foco automático, disparo, foco manual e a lista crua de propriedades (diagnóstico do primeiro teste).
 */
@Composable
fun ExternalCameraChip(viewModel: ExternalCameraViewModel, maxPanelHeight: Dp, modifier: Modifier = Modifier) {
    val status by viewModel.status.collectAsStateWithLifecycle()
    val properties by viewModel.properties.collectAsStateWithLifecycle()
    var panelOpen by remember { mutableStateOf(false) }
    val gapPx = with(LocalDensity.current) { 6.dp.roundToPx() }
    val popupPosition = remember(gapPx) { HudPopupPositionProvider(HudPopupSide.BELOW, gapPx) }
    val connected = status is ExternalCameraStatus.Connected
    val battery = ExternalCameraMessages.battery(properties)
    val storage = ExternalCameraMessages.storageShort(properties)

    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .hudClickable(onClick = { panelOpen = !panelOpen }, onClickLabel = if (panelOpen) "Fechar painel da câmera" else "Abrir painel da câmera")
                .semantics(mergeDescendants = true) {
                    contentDescription = "${ExternalCameraMessages.chip(status)}, bateria $battery, cartão $storage"
                }
                .clip(RoundedCornerShape(16.dp))
                .background(Color.Black.copy(alpha = 0.6f))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Filled.CameraAlt, null, tint = if (connected) HudTheme.buttonActiveColor else Color.Gray, modifier = Modifier.size(16.dp))
            Text(ExternalCameraMessages.chip(status), color = Color.White, fontSize = HudTheme.fontSizeMin, fontWeight = FontWeight.Bold)
            if (connected) {
                Icon(Icons.Filled.BatteryFull, null, tint = Color.White, modifier = Modifier.size(14.dp))
                Text(battery, color = Color.White, fontSize = HudTheme.fontSizeMin, fontWeight = FontWeight.Bold)
                Icon(Icons.Filled.SdCard, null, tint = Color.White, modifier = Modifier.size(14.dp))
                Text(storage, color = Color.White, fontSize = HudTheme.fontSizeMin, fontWeight = FontWeight.Bold)
            }
        }
        if (panelOpen) {
            Popup(popupPositionProvider = popupPosition, onDismissRequest = { panelOpen = false }) {
                ExternalCameraPanel(viewModel, Modifier.heightIn(max = maxPanelHeight))
            }
        }
    }
}

@Composable
private fun ExternalCameraPanel(viewModel: ExternalCameraViewModel, modifier: Modifier = Modifier) {
    val status by viewModel.status.collectAsStateWithLifecycle()
    val identity by viewModel.identity.collectAsStateWithLifecycle()
    val properties by viewModel.properties.collectAsStateWithLifecycle()
    val capabilities by viewModel.capabilities.collectAsStateWithLifecycle()
    val recording by viewModel.recording.collectAsStateWithLifecycle()
    val diagnostics by viewModel.diagnostics.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    var showDiagnostics by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    val context = LocalContext.current

    LaunchedEffect(copied) {
        if (copied) {
            delay(COPIED_FEEDBACK_MS)
            copied = false
        }
    }

    Column(
        modifier = modifier
            .width(300.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(ModernHudTheme.panelBg)
            .border(1.dp, ModernHudTheme.panelBorder, RoundedCornerShape(18.dp))
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(identity?.displayName ?: ExternalCameraMessages.chip(status), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        identity?.firmware?.let { Text("Firmware $it", color = Color.Gray, fontSize = HudTheme.fontSizeMin) }
        Text(
            "Bateria ${ExternalCameraMessages.battery(properties)} · Cartão ${ExternalCameraMessages.storageShort(properties)} · Modo ${ExternalCameraMessages.value(properties, PropertyId.EXPOSURE_MODE)}",
            color = Color.White.copy(alpha = 0.8f),
            fontSize = HudTheme.fontSizeNormal,
        )
        HorizontalDivider(color = ModernHudTheme.panelBorder)
        ExternalCameraMessages.controls.forEach { (id, label) ->
            properties[id]?.let { state -> PropertyStepRow(label, state, onStep = { viewModel.step(id, it) }) }
        }
        if (properties.isEmpty()) Text("A câmera ainda não informou as propriedades.", color = Color.Gray, fontSize = HudTheme.fontSizeNormal)
        HorizontalDivider(color = ModernHudTheme.panelBorder)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (Capability.REC_ON_CAMERA in capabilities) {
                PanelButton(if (recording) "■ Parar" else "● REC", active = recording, onClick = viewModel::toggleRecord)
            }
            if (Capability.AUTO_FOCUS in capabilities) PanelButton("AF", onClick = viewModel::autoFocus)
            if (Capability.SHOOT in capabilities) PanelButton("Foto", onClick = viewModel::shoot)
        }
        if (Capability.MANUAL_FOCUS_STEP in capabilities) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Foco", color = Color.White, fontSize = HudTheme.fontSizeNormal, modifier = Modifier.width(72.dp))
                PanelButton("Perto", onClick = { viewModel.focusStep(-FOCUS_STEP) })
                PanelButton("Longe", onClick = { viewModel.focusStep(FOCUS_STEP) })
            }
        }
        message?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = HudTheme.fontSizeNormal) }
        Text(
            if (showDiagnostics) "Ocultar diagnóstico" else "Diagnóstico (${diagnostics.size} propriedades)",
            color = ModernHudTheme.accent,
            fontSize = HudTheme.fontSizeNormal,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .hudClickable(onClick = { showDiagnostics = !showDiagnostics }),
        )
        PanelButton(
            if (copied) "Diagnóstico copiado" else "Copiar diagnóstico",
            active = false,
            onClick = { copied = copyToClipboard(context, CLIP_LABEL, viewModel.diagnosticReport()) },
        )
        if (showDiagnostics) diagnostics.forEach { DiagnosticLine(it) }
    }
}

/** Copia [text] como texto plano; false se o serviço de área de transferência não estiver disponível. */
private fun copyToClipboard(context: Context, label: String, text: String): Boolean {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    return true
}

@Composable
private fun PropertyStepRow(label: String, state: PropertyState, onStep: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, color = Color.White.copy(alpha = 0.8f), fontSize = HudTheme.fontSizeNormal, modifier = Modifier.width(110.dp))
        if (state.writable) PanelButton("−", onClick = { onStep(-1) })
        Text(
            com.bragastudio.mobile.camera.api.PropertyFormat.text(state.value),
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f),
        )
        if (state.writable) PanelButton("+", onClick = { onStep(1) })
    }
}

@Composable
private fun PanelButton(label: String, active: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) Color(0xFFD32F2F) else Color.White.copy(alpha = 0.12f))
            .hudClickable(onClick = onClick, onClickLabel = label)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun DiagnosticLine(property: RawProperty) {
    Text(
        ExternalCameraDiagnosticsReport.property(property),
        color = Color.White.copy(alpha = 0.7f),
        fontSize = 10.sp,
    )
}

/** Overlay da fonte câmera digital USB enquanto não há imagem (procurando, conectando, falha). */
@Composable
internal fun ExternalCameraOverlay(overlay: ExternalCameraMessages.Overlay, onRetry: () -> Unit) {
    Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.8f)), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 24.dp)) {
            Text(
                overlay.title,
                color = if (overlay.isError) Color.Red else Color.White,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            overlay.detail?.let { Text(it, color = Color.White, fontSize = 16.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp)) }
            overlay.hint?.let { Text(it, color = Color.Gray, fontSize = 14.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp)) }
            if (overlay.showRetry) {
                Button(onClick = onRetry, modifier = Modifier.padding(top = 24.dp)) { Text("Tentar novamente") }
            }
        }
    }
}

private const val FOCUS_STEP = 3
private const val COPIED_FEEDBACK_MS = 2_000L
private const val CLIP_LABEL = "Diagnóstico da câmera USB"
