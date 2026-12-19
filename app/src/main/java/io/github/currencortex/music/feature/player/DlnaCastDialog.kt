package io.github.currencortex.music.feature.player

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.currencortex.music.core.dlna.DlnaCastController
import io.github.currencortex.music.core.dlna.DlnaCastState
import io.github.currencortex.music.core.dlna.DlnaRenderer
import io.github.currencortex.music.data.song.Song
import io.github.currencortex.music.ui.component.*
import io.github.suqi8.coui.kmp.basic.Slider
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.theme.COUITheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** One-line summary for the player OPTIONS row: current renderer while casting, otherwise a generic hint. */
@Composable internal fun dlnaCastSummary(vm: PlayerViewModel): String {
    val state by vm.container.dlnaCast.state.collectAsStateWithLifecycle()
    val device = state.connected
    return if (device == null) "DLNA 音箱、电视与播放器"
    else "${device.displayName}${if (state.playing) " · 正在播放" else " · 已连接"}"
}

@Composable internal fun DlnaCastDialog(vm: PlayerViewModel, onDismiss: () -> Unit) {
    val controller = vm.container.dlnaCast
    val scope = rememberCoroutineScope()
    val state by controller.state.collectAsStateWithLifecycle()
    val devices by controller.devices.collectAsStateWithLifecycle()
    val scanning by controller.scanning.collectAsStateWithLifecycle()
    val queue by vm.queue.collectAsStateWithLifecycle()
    val currentSong = queue.current
    // Every time the dialog opens we look for renderers again; scan() itself ignores re-entrant calls.
    LaunchedEffect(Unit) { controller.scan() }
    MusicDialog("投送到设备", onDismiss) {
        Column(Modifier.fillMaxWidth().testTag("dlna_cast_dialog"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val renderer = state.connected
            if (renderer == null) DlnaDevicePicker(devices, scanning, currentSong, controller, scope, onDismiss)
            else DlnaConnectedPanel(controller, state, renderer, currentSong, scope)
        }
    }
}

@Composable private fun DlnaDevicePicker(devices: List<DlnaRenderer>, scanning: Boolean, currentSong: Song?,
    controller: DlnaCastController, scope: CoroutineScope, onDismiss: () -> Unit) {
    val hint = COUITheme.colorScheme.labelSecondaryVariant
    Text("将当前播放的歌曲通过 DLNA 投送到同一 Wi-Fi 下的音箱、电视或播放器。", fontSize = 13.sp, color = hint)
    when {
        scanning -> Text("正在搜索局域网内的播放设备…", fontSize = 13.sp, color = hint)
        devices.isEmpty() -> Text("未发现支持 DLNA 的设备。请确认手机与播放设备连接同一 Wi-Fi，并已开启设备的 DLNA / 投屏功能。",
            fontSize = 13.sp, color = hint)
        else -> {
            if (currentSong == null) Text("请先播放一首歌", fontSize = 12.sp, color = hint)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp).testTag("dlna_device_list")) {
                itemsIndexed(devices, key = { index, device -> device.udn.ifBlank { device.location } + index }) { index, device ->
                    MusicDestinationRow(title = device.displayName, summary = dlnaDeviceSummary(device),
                        onClick = { currentSong?.let { song -> scope.launch { controller.castTo(device, song) } } },
                        modifier = Modifier.testTag("dlna_device_$index"), enabled = currentSong != null, chevron = false)
                }
            }
        }
    }
    MusicDialogActions(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MusicDialogButton(if (scanning) "搜索中…" else "重新搜索", { scope.launch { controller.scan() } },
            Modifier.weight(1f).testTag("dlna_scan"), enabled = !scanning)
        MusicDialogButton("关闭", onDismiss, Modifier.weight(1f))
    }
}

@Composable private fun DlnaConnectedPanel(controller: DlnaCastController, state: DlnaCastState, renderer: DlnaRenderer,
    currentSong: Song?, scope: CoroutineScope) {
    val secondary = COUITheme.colorScheme.labelSecondaryVariant
    Text(renderer.displayName, fontSize = 16.sp, color = COUITheme.colorScheme.labelPrimary, maxLines = 2)
    when {
        state.loading -> Text("正在连接并投送…", fontSize = 13.sp, color = secondary)
        state.error != null -> Text(state.error.orEmpty(), fontSize = 13.sp, color = COUITheme.colorScheme.error)
        state.playing -> Text("正在播放", fontSize = 13.sp, color = secondary)
        else -> Text("已暂停 / 已停止", fontSize = 13.sp, color = secondary)
    }
    state.song?.let { Text("${it.name} · ${it.artists}", fontSize = 13.sp, color = secondary, maxLines = 2) }

    val duration = state.durationMs
    var seekPreview by remember { mutableStateOf<Float?>(null) }
    val progress = seekPreview ?: if (duration > 0) (state.positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Slider(value = progress, onValueChange = { seekPreview = it }, valueRange = 0f..1f,
            enabled = duration > 0 && !state.loading,
            onValueChangeFinished = {
                seekPreview?.let { fraction -> scope.launch { controller.seekTo((fraction * duration).toLong()) } }
                seekPreview = null
            },
            modifier = Modifier.fillMaxWidth().testTag("dlna_seek"))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(formatPlayerTime(state.positionMs), fontSize = 11.sp, color = secondary)
            Text(formatPlayerTime(duration), fontSize = 11.sp, color = secondary)
        }
    }

    if (renderer.renderingControlControlUrl != null) {
        var volumePreview by remember { mutableStateOf<Float?>(null) }
        val volume = (volumePreview ?: ((state.volume ?: 0) / 100f)).coerceIn(0f, 1f)
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("音量 ${(volume * 100).roundToInt()}%", fontSize = 12.sp, color = secondary)
            Slider(value = volume, onValueChange = { volumePreview = it }, valueRange = 0f..1f,
                enabled = !state.loading,
                onValueChangeFinished = {
                    volumePreview?.let { fraction -> scope.launch { controller.setVolume((fraction * 100).roundToInt()) } }
                    volumePreview = null
                },
                modifier = Modifier.fillMaxWidth().testTag("dlna_volume"))
        }
    }

    MusicDialogActions(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MusicDialogButton(if (state.playing) "暂停" else "继续",
            { scope.launch { if (state.playing) controller.pause() else controller.resume() } },
            Modifier.weight(1f).testTag("dlna_toggle"), enabled = !state.loading)
        MusicDialogButton("停止", { scope.launch { controller.stop() } },
            Modifier.weight(1f).testTag("dlna_stop"), enabled = !state.loading)
        MusicDialogButton("断开", { scope.launch { controller.disconnect() } },
            Modifier.weight(1f).testTag("dlna_disconnect"), enabled = !state.loading)
    }

    // The phone queue may have moved on while the renderer kept playing its own track.
    val cast = state.song
    if (currentSong != null && !state.loading && (cast?.id != currentSong.id || cast?.musicSource != currentSong.musicSource ||
            cast?.privateIdentity != currentSong.privateIdentity))
        MusicDestinationRow(title = "投送当前歌曲",
            summary = "${currentSong.name}${if (currentSong.artists.isNotBlank()) " · ${currentSong.artists}" else ""}",
            onClick = { scope.launch { controller.castTo(renderer, currentSong) } },
            modifier = Modifier.testTag("dlna_cast_current"), chevron = false)
}

private fun dlnaDeviceSummary(device: DlnaRenderer): String =
    listOf(device.manufacturer, device.modelName).filter { it.isNotBlank() && it != device.displayName }
        .distinct().joinToString(" · ").ifBlank { "DLNA 播放设备" }
