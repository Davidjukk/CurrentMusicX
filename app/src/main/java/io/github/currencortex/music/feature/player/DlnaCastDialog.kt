package io.github.currencortex.music.feature.player

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.currencortex.music.core.dlna.DlnaCastState
import io.github.currencortex.music.core.dlna.DlnaRenderer
import io.github.currencortex.music.core.media.PlayerMode
import io.github.currencortex.music.data.song.Song
import io.github.currencortex.music.ui.component.*
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.theme.COUITheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One-line summary for the player OPTIONS row: current renderer while casting, otherwise a generic hint. */
@Composable internal fun dlnaCastSummary(vm: PlayerViewModel): String {
    val playback by vm.state.collectAsStateWithLifecycle()
    val cast by vm.container.dlnaCast.state.collectAsStateWithLifecycle()
    val device = cast.connected ?: return "DLNA 音箱、电视与播放器"
    val state = when {
        playback.mode != PlayerMode.CAST -> "已连接"
        cast.reconnecting -> "重连中"
        else -> "正在投送"
    }
    return "${device.displayName} · $state"
}

/**
 * Device picker and connection manager. Transport controls (play/pause, skip, seek) live on the
 * player screen while [PlayerMode.CAST] is active; picking a device returns there immediately.
 */
@Composable internal fun DlnaCastDialog(vm: PlayerViewModel, onDismiss: () -> Unit) {
    val controller = vm.container.dlnaCast
    val session = vm.container.dlnaSession
    val scope = rememberCoroutineScope()
    val state by controller.state.collectAsStateWithLifecycle()
    val devices by controller.devices.collectAsStateWithLifecycle()
    val scanning by controller.scanning.collectAsStateWithLifecycle()
    val queue by vm.queue.collectAsStateWithLifecycle()
    val playback by vm.state.collectAsStateWithLifecycle()
    val currentSong = queue.current
    val renderer = state.connected
    // Search whenever the picker is showing; scan() itself ignores re-entrant calls.
    LaunchedEffect(renderer == null) { if (renderer == null) controller.scan() }
    MusicDialog("投送到设备", onDismiss) {
        Column(Modifier.fillMaxWidth().testTag("dlna_cast_dialog"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (renderer == null) DlnaDevicePicker(devices, scanning, currentSong, blockedByRoom = playback.mode == PlayerMode.ROOM,
                onPick = { device -> session.start(device); onDismiss() },
                onScan = { scope.launch { controller.scan() } }, onClose = onDismiss)
            else DlnaConnectedPanel(state, renderer, currentSong,
                onDisconnect = { scope.launch { session.leave(); onDismiss() } }, onClose = onDismiss)
        }
    }
}

@Composable private fun DlnaDevicePicker(devices: List<DlnaRenderer>, scanning: Boolean, currentSong: Song?, blockedByRoom: Boolean,
    onPick: (DlnaRenderer) -> Unit, onScan: () -> Unit, onClose: () -> Unit) {
    val hint = COUITheme.colorScheme.labelSecondaryVariant
    Text("将当前播放的歌曲通过 DLNA 投送到同一 Wi-Fi 下的音箱、电视或播放器。", fontSize = 13.sp, color = hint)
    when {
        blockedByRoom -> Text("一起听进行中，退出后才能投送到 DLNA 设备。", fontSize = 13.sp, color = hint)
        scanning -> Text("正在搜索局域网内的播放设备…", fontSize = 13.sp, color = hint)
        devices.isEmpty() -> Text("未发现支持 DLNA 的设备。请确认手机与播放设备连接同一 Wi-Fi，并已开启设备的 DLNA / 投屏功能。",
            fontSize = 13.sp, color = hint)
        else -> {
            if (currentSong == null) Text("请先播放一首歌", fontSize = 12.sp, color = hint)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp).testTag("dlna_device_list")) {
                itemsIndexed(devices, key = { index, device -> device.udn.ifBlank { device.location } + index }) { index, device ->
                    MusicDestinationRow(title = device.displayName, summary = dlnaDeviceSummary(device),
                        onClick = { onPick(device) },
                        modifier = Modifier.testTag("dlna_device_$index"), enabled = currentSong != null && !blockedByRoom, chevron = false)
                }
            }
        }
    }
    MusicDialogActions(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MusicDialogButton(if (scanning) "搜索中…" else "重新搜索", onScan,
            Modifier.weight(1f).testTag("dlna_scan"), enabled = !scanning)
        MusicDialogButton("关闭", onClose, Modifier.weight(1f))
    }
}

@Composable private fun DlnaConnectedPanel(state: DlnaCastState, renderer: DlnaRenderer, currentSong: Song?,
    onDisconnect: () -> Unit, onClose: () -> Unit) {
    val secondary = COUITheme.colorScheme.labelSecondaryVariant
    Text(renderer.displayName, fontSize = 16.sp, color = COUITheme.colorScheme.labelPrimary, maxLines = 2)
    when {
        state.reconnecting -> Text("连接中断，正在自动重连…", fontSize = 13.sp, color = secondary)
        state.loading -> Text("正在连接并投送…", fontSize = 13.sp, color = secondary)
        state.error != null -> Text(state.error.orEmpty(), fontSize = 13.sp, color = COUITheme.colorScheme.error)
        state.playing -> Text("正在播放", fontSize = 13.sp, color = secondary)
        state.ended -> Text("播放结束", fontSize = 13.sp, color = secondary)
        else -> Text("已暂停", fontSize = 13.sp, color = secondary)
    }
    (state.song ?: currentSong)?.let { Text("${it.name} · ${it.artists}", fontSize = 13.sp, color = secondary, maxLines = 2) }
    Text("播放、切歌和进度都由播放页控制。", fontSize = 12.sp, color = secondary)

    MusicDialogActions(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MusicDialogButton("断开连接", onDisconnect, Modifier.weight(1f).testTag("dlna_disconnect"))
        MusicDialogButton("关闭", onClose, Modifier.weight(1f))
    }
}

private fun dlnaDeviceSummary(device: DlnaRenderer): String =
    listOf(device.manufacturer, device.modelName).filter { it.isNotBlank() && it != device.displayName }
        .distinct().joinToString(" · ").ifBlank { "DLNA 播放设备" }
