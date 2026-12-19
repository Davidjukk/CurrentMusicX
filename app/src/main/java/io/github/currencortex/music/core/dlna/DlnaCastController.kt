package io.github.currencortex.music.core.dlna

import android.content.Context
import io.github.currencortex.music.data.song.Song
import java.io.Closeable
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

/**
 * Drives one DLNA cast session: discovery, publishing the resolved stream on [DlnaMediaServer],
 * UPnP AVTransport/RenderingControl commands and background transport polling.
 */
class DlnaCastController(
    context: Context,
    private val scope: CoroutineScope,
    private val client: OkHttpClient,
    private val resolveTrack: suspend (Song) -> DlnaResolvedTrack,
    private val pauseLocalPlayback: () -> Unit,
    private val mediaHeaders: (HttpUrl) -> Map<String, String> = { emptyMap() },
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : Closeable {
    // Control/discovery use short timeouts so a vanished renderer cannot hang the dialog.
    private val controlClient: OkHttpClient = client.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private val appContext: Context = context.applicationContext ?: context
    private val discovery = SsdpDiscovery(appContext, controlClient)
    private val deviceClient = DlnaDeviceClient(UpnpSoapClient(controlClient))
    // Media fetching keeps the original client (headers are supplied per request via mediaHeaders).
    // Bound lazily so merely reading cast state (e.g. the options row) does not open an HTTP port.
    private val mediaServerLazy = lazy { DlnaMediaServer(appContext, client, mediaHeaders) }
    private val mediaServer: DlnaMediaServer get() = mediaServerLazy.value

    private val _state = MutableStateFlow(DlnaCastState())
    val state: StateFlow<DlnaCastState> = _state.asStateFlow()

    private val _devices = MutableStateFlow<List<DlnaRenderer>>(emptyList())
    val devices: StateFlow<List<DlnaRenderer>> = _devices.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private var pollJob: Job? = null
    private var pollToken = 0L
    private var castSerial = 0L
    private var generation = 0L

    /** Discovers renderers; concurrent calls are ignored while a scan is already running. */
    suspend fun scan() {
        if (!_scanning.compareAndSet(expect = false, update = true)) return
        try {
            val found = try {
                discovery.discover()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("DLNA discovery failed", e)
                emptyList()
            }
            _devices.value = found
        } finally {
            _scanning.value = false
        }
    }

    /**
     * Resolves [song], publishes it on the local media server and starts playback on [renderer].
     * Failures keep the renderer selected (connected) so the dialog can retry or disconnect.
     */
    suspend fun castTo(renderer: DlnaRenderer, song: Song) {
        cancelPolling()
        val serial = ++castSerial
        val previous = _state.value
        // Re-selecting the same device keeps its last known volume until getVolume answers.
        val keptVolume = if (previous.connected?.udn == renderer.udn) previous.volume else null
        _state.value = DlnaCastState(
            connected = renderer,
            loading = true,
            playing = false,
            song = song,
            positionMs = 0L,
            durationMs = song.durationMs,
            volume = keptVolume,
            error = null,
        )
        mediaServer.clear()
        try {
            val track = resolveTrack(song)
            // A newer castTo / disconnect superseded this one while resolving.
            if (serial != castSerial) return
            val mediaId = "track-${++generation}"
            val title = track.title.ifBlank { song.name }
            val artist = track.artist.ifBlank { song.artists }
            val album = track.album.ifBlank { song.album }
            val mimeType = DlnaMime.guess(track.format, track.url)
            mediaServer.publish(mediaId, DlnaMedia(track.url, mimeType, title))
            val url = mediaServer.mediaUrl(mediaId)
                ?: throw DlnaException("没有可用的局域网地址，请先把手机连接到与播放设备相同的 Wi‑Fi")
            val metadata = DidlLite.metadata(title, artist, album, url, mimeType)
            deviceClient.setAvTransportUri(renderer, url, metadata)
            deviceClient.play(renderer)
            pauseLocalPlayback()
            // Volume is best-effort; renderers without RenderingControl keep the fallback value.
            val volume = try {
                deviceClient.getVolume(renderer)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("DLNA getVolume failed", e)
                keptVolume
            }
            val duration = if (song.durationMs > 0L) song.durationMs else track.durationMs
            _state.update { s ->
                if (serial != castSerial || s.connected?.udn != renderer.udn) s
                else s.copy(loading = false, playing = true, error = null, durationMs = duration, volume = volume)
            }
            if (serial == castSerial) startPolling(renderer)
        } catch (e: CancellationException) {
            // The dialog that launched castTo went away mid-flight; never leave the state stuck on "loading".
            if (serial == castSerial) {
                if (mediaServerLazy.isInitialized()) mediaServerLazy.value.clear()
                _state.update { s ->
                    if (serial != castSerial || s.connected?.udn != renderer.udn) s
                    else s.copy(loading = false, playing = false, error = s.error ?: "已取消投送")
                }
            }
            throw e
        } catch (e: Exception) {
            if (serial == castSerial) {
                mediaServer.clear()
                val message = e.message?.takeIf { it.isNotBlank() } ?: "投送失败"
                _state.update { s ->
                    if (serial != castSerial || s.connected?.udn != renderer.udn) s
                    else s.copy(loading = false, playing = false, error = message)
                }
                log("DLNA cast failed: $message", e)
            }
        }
    }

    suspend fun pause() {
        val renderer = _state.value.connected ?: return
        _state.update { s ->
            if (s.connected?.udn == renderer.udn) s.copy(playing = false, error = null) else s
        }
        runAction(renderer, "暂停失败") { deviceClient.pause(renderer) }
    }

    suspend fun resume() {
        val renderer = _state.value.connected ?: return
        _state.update { s ->
            if (s.connected?.udn == renderer.udn) s.copy(playing = true, error = null) else s
        }
        runAction(renderer, "继续播放失败") { deviceClient.play(renderer) }
    }

    suspend fun stop() {
        val renderer = _state.value.connected ?: return
        _state.update { s ->
            if (s.connected?.udn == renderer.udn) s.copy(playing = false, positionMs = 0L, error = null) else s
        }
        runAction(renderer, "停止播放失败") { deviceClient.stop(renderer) }
    }

    suspend fun seekTo(positionMs: Long) {
        val renderer = _state.value.connected ?: return
        val target = positionMs.coerceAtLeast(0L)
        _state.update { s ->
            if (s.connected?.udn == renderer.udn) s.copy(positionMs = target, error = null) else s
        }
        runAction(renderer, "跳转失败") { deviceClient.seek(renderer, target) }
    }

    suspend fun setVolume(volume: Int) {
        val renderer = _state.value.connected ?: return
        val target = volume.coerceIn(0, 100)
        _state.update { s ->
            if (s.connected?.udn == renderer.udn) s.copy(volume = target, error = null) else s
        }
        runAction(renderer, "音量调节失败") { deviceClient.setVolume(renderer, target) }
    }

    /** Best-effort stop on the renderer, then drops the session and all local state. */
    suspend fun disconnect() {
        val renderer = _state.value.connected
        castSerial++
        cancelPolling()
        try {
            if (renderer != null) {
                try {
                    deviceClient.stop(renderer)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("DLNA stop on disconnect failed", e)
                }
            }
        } finally {
            if (mediaServerLazy.isInitialized()) mediaServerLazy.value.clear()
            _state.value = DlnaCastState()
        }
    }

    override fun close() {
        castSerial++
        cancelPolling()
        if (mediaServerLazy.isInitialized()) {
            try {
                mediaServerLazy.value.close()
            } catch (e: Exception) {
                log("DLNA media server close failed", e)
            }
        }
        _state.value = DlnaCastState()
    }

    /** Runs a renderer command; failures are captured in [DlnaCastState.error]. */
    private suspend fun runAction(renderer: DlnaRenderer, fallback: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.message?.takeIf { it.isNotBlank() } ?: fallback
            _state.update { s -> if (s.connected?.udn == renderer.udn) s.copy(error = message) else s }
            log("DLNA action failed: $message", e)
        }
    }

    private fun cancelPolling() {
        pollToken++
        pollJob?.cancel()
        pollJob = null
    }

    private fun startPolling(renderer: DlnaRenderer) {
        pollJob?.cancel()
        val token = ++pollToken
        val udn = renderer.udn
        pollJob = scope.launch {
            var failures = 0
            var pollError: String? = null
            while (isActive) {
                delay(POLL_INTERVAL_MS)
                // Stop once the cast session moved on to another renderer or was cleared.
                if (token != pollToken || _state.value.connected?.udn != udn) return@launch
                try {
                    val transportState = deviceClient.getTransportState(renderer)
                    val position = deviceClient.getPosition(renderer)
                    // Drop results that arrived after a newer cast/disconnect started.
                    if (token != pollToken || _state.value.connected?.udn != udn) return@launch
                    failures = 0
                    val ownedError = pollError
                    pollError = null
                    _state.update { s ->
                        if (token != pollToken || s.connected?.udn != udn) s
                        else s.copy(
                            playing = when (transportState?.trim()?.uppercase(Locale.ROOT)) {
                                "PLAYING" -> true
                                "PAUSED_PLAYBACK", "STOPPED", "NO_MEDIA_PRESENT" -> false
                                else -> s.playing
                            },
                            positionMs = position.positionMs.coerceAtLeast(0L),
                            durationMs = if (position.durationMs > 0L) position.durationMs else s.durationMs,
                            // A healthy poll clears only the error polling itself set.
                            error = if (ownedError != null && s.error == ownedError) null else s.error,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures++
                    if (failures >= MAX_POLL_FAILURES && token == pollToken && _state.value.connected?.udn == udn) {
                        val message = e.message?.takeIf { it.isNotBlank() } ?: "与播放设备的连接已断开"
                        pollError = message
                        _state.update { s ->
                            if (token != pollToken || s.connected?.udn != udn) s else s.copy(error = message)
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val POLL_INTERVAL_MS = 1_500L
        const val MAX_POLL_FAILURES = 3
    }
}
