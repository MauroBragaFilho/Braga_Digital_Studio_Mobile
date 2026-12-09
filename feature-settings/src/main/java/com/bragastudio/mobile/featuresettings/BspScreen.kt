package com.bragastudio.mobile.featuresettings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bragastudio.mobile.common.components.BdsmBigButton
import com.bragastudio.mobile.common.components.BdsmBottomSheet
import com.bragastudio.mobile.common.components.BdsmGroupedList
import com.bragastudio.mobile.common.components.BdsmScreen
import com.bragastudio.mobile.common.components.BdsmTextButton
import com.bragastudio.mobile.common.components.BigButtonTone
import com.bragastudio.mobile.common.components.ChoiceDialog
import com.bragastudio.mobile.common.components.DetailLine
import com.bragastudio.mobile.common.components.SettingsItem
import com.bragastudio.mobile.common.components.SettingsSwitchItem
import com.bragastudio.mobile.common.ui.theme.BdsmTheme
import com.bragastudio.mobile.common.ui.theme.bdsmIsShortLandscape
import com.bragastudio.mobile.core.domain.BSP_CODEC_HEVC
import com.bragastudio.mobile.coremedia.domain.BspReceiver
import com.bragastudio.mobile.coremedia.domain.BspStats

/**
 * BSP (Braga Stream Protocol) v2, fonte: o mesmo desenho simples da tela NDI. Um círculo de estado, o
 * nome da fonte (editável aqui, independente do NDI), os receptores conectados (SÓ nomes), as métricas
 * ao vivo (bitrate, NACKs, FEC) e UM botão grande no fundo. Detalhes (RTT, taxa, quadros, perda) ficam
 * uma camada abaixo. O vídeo só sai com o Monitor aberto: a nota é fixa na tela.
 */
@Composable
fun BspScreen(
    onNavigateUp: () -> Unit,
    viewModel: BspViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var detailsOpen by rememberSaveable { mutableStateOf(false) }
    var nameOpen by rememberSaveable { mutableStateOf(false) }
    var qualityOpen by rememberSaveable { mutableStateOf(false) }
    var codecOpen by rememberSaveable { mutableStateOf(false) }

    BdsmScreen(
        title = stringResource(R.string.module_bsp),
        onNavigateUp = onNavigateUp,
        // Aba da barra inferior (como o NDI): sem seta de voltar.
        showBack = false,
        scrollable = false,
    ) {
        val stateBlock: @Composable () -> Unit = { BspStateIndicator(state) }
        val bodyBlock: @Composable (Modifier) -> Unit = { modifier ->
            BspBody(
                state,
                onEditName = { nameOpen = true },
                onEditQuality = { qualityOpen = true },
                onEditCodec = { codecOpen = true },
                modifier = modifier,
            )
        }
        val actionsBlock: @Composable () -> Unit = {
            BdsmTextButton(
                onClick = { detailsOpen = true },
                modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = BdsmTheme.spacing.touchTarget),
            ) {
                Text(
                    text = stringResource(R.string.bsp_details),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            BspPrimaryActions(
                phase = state.phase,
                onStart = { viewModel.setEnabled(true) },
                onStop = { viewModel.setEnabled(false) },
                onRetry = viewModel::retry,
            )
        }
        if (bdsmIsShortLandscape()) {
            Row(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(BdsmTheme.spacing.xl),
            ) {
                Column(
                    modifier = Modifier.weight(0.45f).fillMaxHeight().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    stateBlock()
                    Column { actionsBlock() }
                }
                bodyBlock(Modifier.weight(0.55f).fillMaxHeight())
            }
        } else {
            stateBlock()
            bodyBlock(Modifier.weight(1f).fillMaxWidth())
            actionsBlock()
        }
    }

    if (nameOpen) {
        BspNameDialog(
            current = state.cameraName,
            deviceName = viewModel.deviceName,
            onConfirm = {
                viewModel.setCameraName(it)
                nameOpen = false
            },
            onDismiss = { nameOpen = false },
        )
    }

    if (qualityOpen) {
        val auto = stringResource(R.string.bsp_quality_auto)
        val autoDesc = stringResource(R.string.bsp_quality_auto_desc)
        val highDesc = stringResource(R.string.bsp_quality_high_desc)
        val lanDesc = stringResource(R.string.bsp_quality_lan_desc)
        val mbps = stringResource(R.string.bsp_quality_mbps)
        ChoiceDialog(
            title = stringResource(R.string.bsp_quality_title),
            options = BspScreenLogic.bitrateOptions,
            selected = state.maxBitrateMbps,
            label = { if (it <= 0) auto else mbps.format(it) },
            description = {
                when {
                    it <= 0 -> autoDesc
                    it >= LAN_BITRATE_MBPS -> lanDesc
                    it >= HIGH_BITRATE_MBPS -> highDesc
                    else -> null
                }
            },
            onSelect = {
                viewModel.setMaxBitrate(it)
                qualityOpen = false
            },
            onDismiss = { qualityOpen = false },
        )
    }

    if (codecOpen) {
        val hevc = stringResource(R.string.bsp_codec_hevc)
        val h264 = stringResource(R.string.bsp_codec_h264)
        val hevcDesc = stringResource(if (state.hevcSupported) R.string.bsp_codec_hevc_desc else R.string.bsp_codec_hevc_unsupported)
        val h264Desc = stringResource(R.string.bsp_codec_h264_desc)
        ChoiceDialog(
            title = stringResource(R.string.bsp_codec_title),
            options = BspScreenLogic.codecOptions,
            selected = BspScreenLogic.effectiveCodec(state.videoCodec, state.hevcSupported),
            label = { if (it == BSP_CODEC_HEVC) hevc else h264 },
            description = { if (it == BSP_CODEC_HEVC) hevcDesc else h264Desc },
            enabledOf = { it != BSP_CODEC_HEVC || state.hevcSupported },
            onSelect = {
                viewModel.setVideoCodec(it)
                codecOpen = false
            },
            onDismiss = { codecOpen = false },
        )
    }

    if (detailsOpen) {
        BspDetailsSheet(
            state = state,
            onAllowPlainChange = viewModel::setAllowPlainMedia,
            onDismiss = { detailsOpen = false },
        )
    }
}

/** Estado compacto no topo: círculo + rótulo + nome anunciado (nunca só cor: forma, texto e ícone mudam). */
@Composable
private fun BspStateIndicator(state: BspUiState) {
    val phase = state.phase
    val label = stringResource(
        when (phase) {
            BspScreenPhase.OFF -> R.string.bsp_state_off
            BspScreenPhase.STARTING -> R.string.bsp_state_starting
            BspScreenPhase.WAITING_RECEIVER -> R.string.bsp_state_waiting
            BspScreenPhase.WAITING_MONITOR -> R.string.bsp_state_waiting_monitor
            BspScreenPhase.STREAMING -> R.string.bsp_state_streaming
            BspScreenPhase.ERROR -> R.string.bsp_state_error
        },
    )
    val ring = when (phase) {
        BspScreenPhase.OFF -> MaterialTheme.colorScheme.outline
        BspScreenPhase.STARTING, BspScreenPhase.WAITING_RECEIVER, BspScreenPhase.WAITING_MONITOR -> BdsmTheme.colors.warning
        BspScreenPhase.STREAMING -> BdsmTheme.colors.success
        BspScreenPhase.ERROR -> MaterialTheme.colorScheme.error
    }
    val subtitle = when (phase) {
        BspScreenPhase.OFF -> stringResource(R.string.bsp_hint_off)
        BspScreenPhase.ERROR -> state.error ?: stringResource(R.string.bsp_hint_error)
        else -> state.announcedName
    }
    Row(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BdsmTheme.spacing.md),
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(ring.copy(alpha = 0.12f))
                .border(width = 3.dp, color = ring, shape = CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            when (phase) {
                BspScreenPhase.OFF -> Icon(Icons.Outlined.RadioButtonUnchecked, contentDescription = null, tint = ring, modifier = Modifier.size(26.dp))
                BspScreenPhase.STARTING -> CircularProgressIndicator(color = ring, strokeWidth = 3.dp, modifier = Modifier.size(24.dp))
                BspScreenPhase.WAITING_RECEIVER, BspScreenPhase.WAITING_MONITOR -> Icon(Icons.Outlined.RadioButtonUnchecked, contentDescription = null, tint = ring, modifier = Modifier.size(26.dp))
                BspScreenPhase.STREAMING -> Icon(Icons.Filled.FiberManualRecord, contentDescription = null, tint = ring, modifier = Modifier.size(26.dp))
                BspScreenPhase.ERROR -> Icon(Icons.Filled.Error, contentDescription = null, tint = ring, modifier = Modifier.size(26.dp))
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Centro da tela: o nome da fonte, a nota do Monitor (sempre visível), as métricas ao vivo e os receptores. */
@Composable
private fun BspBody(
    state: BspUiState,
    onEditName: () -> Unit,
    onEditQuality: () -> Unit,
    onEditCodec: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(BdsmTheme.spacing.lg),
    ) {
        Spacer(Modifier.size(BdsmTheme.spacing.xs))
        BdsmGroupedList {
            SettingsItem(
                icon = Icons.Filled.Edit,
                title = stringResource(R.string.bsp_name_title),
                subtitle = state.announcedName,
                onClick = onEditName,
            )
            SettingsItem(
                icon = Icons.Filled.Speed,
                title = stringResource(R.string.bsp_quality_title),
                subtitle = if (state.maxBitrateMbps <= 0) {
                    stringResource(R.string.bsp_quality_auto)
                } else {
                    stringResource(R.string.bsp_quality_mbps, state.maxBitrateMbps)
                },
                onClick = onEditQuality,
            )
            SettingsItem(
                icon = Icons.Filled.Movie,
                title = stringResource(R.string.bsp_codec_title),
                subtitle = when {
                    BspScreenLogic.codecFallsBack(state.videoCodec, state.hevcSupported) -> stringResource(R.string.bsp_codec_fallback)
                    state.videoCodec == BSP_CODEC_HEVC -> stringResource(R.string.bsp_codec_hevc)
                    else -> stringResource(R.string.bsp_codec_h264)
                },
                onClick = onEditCodec,
            )
        }
        MonitorNote()
        if (BspScreenLogic.showsLiveMetrics(state.phase)) {
            LiveMetrics(state.stats)
        }
        if (state.phase != BspScreenPhase.OFF && state.phase != BspScreenPhase.ERROR && state.phase != BspScreenPhase.STARTING) {
            ReceiversList(state.receivers)
        }
    }
}

/** Métricas da Fase 2 à vista: bitrate atual do codificador, NACKs e se o FEC está ligado. */
@Composable
private fun LiveMetrics(stats: BspStats) {
    BdsmGroupedList(label = stringResource(R.string.bsp_live_title)) {
        Column(modifier = Modifier.padding(horizontal = BdsmTheme.spacing.lg, vertical = BdsmTheme.spacing.xs)) {
            if (stats.videoCodec.isNotEmpty()) DetailLine(label = stringResource(R.string.bsp_line_codec), value = stats.videoCodec)
            DetailLine(label = stringResource(R.string.bsp_line_video_bitrate), value = BspScreenLogic.formatKbps(stats.videoBitrateKbps))
            DetailLine(label = stringResource(R.string.bsp_line_nacks), value = stats.nacksReceived.toString())
            DetailLine(label = stringResource(R.string.bsp_line_fec), value = fecText(stats))
        }
    }
}

@Composable
private fun fecText(stats: BspStats): String = if (BspScreenLogic.fecActive(stats)) {
    pluralStringResource(R.plurals.bsp_fec_on, stats.fecSessions, stats.fecSessions)
} else {
    stringResource(R.string.bsp_fec_off)
}

@Composable
private fun MonitorNote() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(BdsmTheme.shapes.item)
            .background(BdsmTheme.colors.card)
            .padding(BdsmTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BdsmTheme.spacing.md),
    ) {
        Icon(Icons.Filled.Videocam, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
        Text(
            text = stringResource(R.string.bsp_monitor_note),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun ReceiversList(receivers: List<BspReceiver>) {
    BdsmGroupedList(label = stringResource(R.string.bsp_receivers_title)) {
        if (receivers.isEmpty()) {
            Text(
                text = stringResource(R.string.bsp_receivers_none),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(BdsmTheme.spacing.lg),
            )
        } else {
            receivers.forEach { receiver ->
                DetailLine(
                    label = receiver.name,
                    value = if (receiver.streaming) BspScreenLogic.formatRtt(receiver.rttMs) else stringResource(R.string.bsp_receiver_paused),
                    modifier = Modifier.padding(horizontal = BdsmTheme.spacing.lg),
                )
            }
        }
    }
}

/** Botão grande de ação (um por estado; no erro, "Tentar novamente" + Cancelar). */
@Composable
private fun BspPrimaryActions(
    phase: BspScreenPhase,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRetry: () -> Unit,
) {
    Column(
        modifier = Modifier.padding(bottom = BdsmTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(BdsmTheme.spacing.sm),
    ) {
        when (phase) {
            BspScreenPhase.OFF -> BdsmBigButton(
                text = stringResource(R.string.bsp_start),
                icon = Icons.Filled.PlayArrow,
                onClick = onStart,
            )

            BspScreenPhase.STARTING -> BdsmBigButton(
                text = stringResource(R.string.bsp_cancel),
                tone = BigButtonTone.Neutral,
                onClick = onStop,
            )

            BspScreenPhase.WAITING_RECEIVER,
            BspScreenPhase.WAITING_MONITOR,
            BspScreenPhase.STREAMING,
            -> BdsmBigButton(
                text = stringResource(R.string.bsp_stop),
                icon = Icons.Filled.Stop,
                tone = BigButtonTone.Danger,
                onClick = onStop,
            )

            BspScreenPhase.ERROR -> {
                BdsmBigButton(
                    text = stringResource(R.string.bsp_retry),
                    icon = Icons.Filled.Refresh,
                    onClick = onRetry,
                )
                BdsmBigButton(
                    text = stringResource(R.string.bsp_cancel),
                    tone = BigButtonTone.Neutral,
                    onClick = onStop,
                )
            }
        }
    }
}

/** Segunda camada: o que a pessoa técnica precisa (nome, estado, receptores, RTT, taxa, quadros, perda). */
@Composable
private fun BspDetailsSheet(
    state: BspUiState,
    onAllowPlainChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val stats = state.stats
    val stateText = stringResource(
        when (state.phase) {
            BspScreenPhase.OFF -> R.string.bsp_state_off
            BspScreenPhase.STARTING -> R.string.bsp_state_starting
            BspScreenPhase.WAITING_RECEIVER -> R.string.bsp_state_waiting
            BspScreenPhase.WAITING_MONITOR -> R.string.bsp_state_waiting_monitor
            BspScreenPhase.STREAMING -> R.string.bsp_state_streaming
            BspScreenPhase.ERROR -> R.string.bsp_state_error
        },
    )
    val receiverNames = state.receivers.joinToString { it.name }.ifEmpty { "—" }
    BdsmBottomSheet(onDismiss = onDismiss, title = stringResource(R.string.bsp_details_title)) {
        DetailLine(label = stringResource(R.string.bsp_line_name), value = state.announcedName, mono = true)
        DetailLine(label = stringResource(R.string.bsp_line_state), value = stateText)
        DetailLine(label = stringResource(R.string.bsp_line_receivers), value = receiverNames)
        DetailLine(label = stringResource(R.string.bsp_line_rtt), value = BspScreenLogic.formatRtt(stats.rttMs))
        DetailLine(label = stringResource(R.string.bsp_line_bitrate), value = BspScreenLogic.formatBitrate(stats.bitrateMbps))
        DetailLine(label = stringResource(R.string.bsp_line_fps), value = BspScreenLogic.formatFps(stats.fps))
        DetailLine(label = stringResource(R.string.bsp_line_loss), value = BspScreenLogic.formatLoss(stats.lossPercent))
        DetailLine(label = stringResource(R.string.bsp_line_codec), value = stats.videoCodec.ifEmpty { "--" })
        DetailLine(label = stringResource(R.string.bsp_line_video_bitrate), value = BspScreenLogic.formatKbps(stats.videoBitrateKbps))
        DetailLine(label = stringResource(R.string.bsp_line_nacks), value = stats.nacksReceived.toString())
        DetailLine(label = stringResource(R.string.bsp_line_retransmitted), value = stats.packetsRetransmitted.toString())
        DetailLine(label = stringResource(R.string.bsp_line_nacks_capped), value = stats.nacksCapped.toString())
        DetailLine(label = stringResource(R.string.bsp_line_fec), value = fecText(stats))
        DetailLine(
            label = stringResource(R.string.bsp_line_security),
            value = stringResource(if (state.allowPlainMedia) R.string.bsp_security_optional else R.string.bsp_security_aead),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(BdsmTheme.spacing.sm),
        ) {
            Icon(Icons.Filled.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
            Text(
                text = stringResource(R.string.bsp_pairing_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        BdsmGroupedList {
            SettingsSwitchItem(
                icon = Icons.Filled.Warning,
                title = stringResource(R.string.bsp_plain_title),
                subtitle = stringResource(R.string.bsp_plain_sub),
                checked = state.allowPlainMedia,
                iconTint = BdsmTheme.colors.warning,
                onCheckedChange = onAllowPlainChange,
            )
        }
    }
}

/** A partir deste máximo (Mbps) o seletor avisa que precisa de Wi-Fi forte. */
private const val HIGH_BITRATE_MBPS = 20

/** A partir deste máximo (Mbps) o seletor avisa que é só para rede local forte em 5 GHz/6E. */
private const val LAN_BITRATE_MBPS = 35
