package io.github.currencortex.music.core.dlna

import android.content.Context
import android.os.SystemClock
import io.github.currencortex.music.data.song.Song
import java.io.Closeable
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

/**
 * Drives one DLNA cast session: discovery, publishing the resolved stream on [DlnaMediaServer],
 * UPnP AVTransport commands and background transport polling.
 * The player-facing transport integration lives in [DlnaCastSession].
 */
class DlnaCastController(
    context: Context,
    private val scope: CoroutineScope,
    private val client: OkHttpClient,
    private val resolveTrack: suspend (Song) -> DlnaResolvedTrack,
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
    // The phone serves the media stream for a cast; keep Wi-Fi/CPU alive while the screen is off.
    private val playbackLocks = DlnaPlaybackLocks(appContext)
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

    private val _trackEnded = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Emits once whenever the renderer finishes the track of the current cast generation. */
    val trackEnded: SharedFlow<Unit> = _trackEnded.asSharedFlow()

    private var pollJob: Job? = null
    private var pollToken = 0L
    private var castSerial = 0L
    private var generation = 0L
    private var endDetector: DlnaTrackEndDetector? = null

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
     * Transient control-network failures (brief Wi‑Fi drop, renderer busy) are retried with backoff
     * for a short budget while [DlnaCastState.reconnecting] is set, instead of aborting an active
     * cast. Returns true once the renderer accepted the track; a final failure keeps the renderer
     * selected (connected) with [DlnaCastState.error] set so the caller can retry, disconnect or
     * switch track. [startPositionMs] resumes mid-track after a connection outage.
     */
    suspend fun castTo(renderer: DlnaRenderer, song: Song, startPositionMs: Long = 0L): Boolean {
        cancelPolling()
        playbackLocks.acquire()
        val serial = ++castSerial
        val resumeAt = startPositionMs.coerceAtLeast(0L)
        _state.value = DlnaCastState(
            connected = renderer,
            loading = true,
            playing = false,
            song = song,
            positionMs = resumeAt,
            durationMs = song.durationMs,
            error = null,
        )
        val deadline = SystemClock.elapsedRealtime() + CAST_RETRY_BUDGET_MS
        var attempt = 0
        while (true) {
            if (serial != castSerial) return false
            try {
                return castOnce(renderer, song, serial, resumeAt)
            } catch (e: CancellationException) {
                // The casting scope went away mid-flight; never leave the state stuck on "loading".
                if (serial == castSerial) {
                    playbackLocks.release()
                    if (mediaServerLazy.isInitialized()) mediaServerLazy.value.clear()
                    _state.update { s ->
                        if (serial != castSerial || s.connected?.udn != renderer.udn) s
                        else s.copy(loading = false, playing = false, reconnecting = false, error = s.error ?: "已取消投送")
                    }
                }
                throw e
            } catch (e: Exception) {
                if (serial != castSerial) return false
                val message = e.message?.takeIf { it.isNotBlank() } ?: "投送失败"
                val transient = (e as? DlnaException)?.transient == true
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (!transient || remaining <= 0L) {
                    playbackLocks.release()
                    mediaServer.clear()
                    _state.update { s ->
                        if (serial != castSerial || s.connected?.udn != renderer.udn) s
                        else s.copy(loading = false, playing = false, reconnecting = false, error = message)
                    }
                    log("DLNA cast failed: $message", e)
                    return false
                }
                attempt++
                val waitMs = minOf(remaining, CAST_RETRY_BASE_DELAY_MS shl (attempt - 1).coerceIn(0, 2))
                log("DLNA control hiccup, retrying cast in ${waitMs}ms: $message", e)
                _state.update { s ->
                    if (serial != castSerial || s.connected?.udn != renderer.udn) s
                    else s.copy(loading = true, playing = false, reconnecting = true, error = null)
                }
                delay(waitMs)
            }
        }
    }

    /** One casting attempt: resolve -> publish -> SetAVTransportURI -> Play (-> Seek for resume). */
    private suspend fun castOnce(renderer: DlnaRenderer, song: Song, serial: Long, startPositionMs: Long): Boolean {
        val track = resolveTrack(song)
        // A newer castTo / disconnect superseded this one while resolving.
        if (serial != castSerial) return false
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
        if (serial != castSerial) return false
        deviceClient.play(renderer)
        if (startPositionMs > 0L) deviceClient.seek(renderer, startPositionMs)
        if (serial != castSerial) return false
        val duration = if (song.durationMs > 0L) song.durationMs else track.durationMs
        _state.update { s ->
            if (serial != castSerial || s.connected?.udn != renderer.udn) s
            else s.copy(
                loading = false,
                playing = true,
                reconnecting = false,
                error = null,
                positionMs = startPositionMs,
                durationMs = duration,
            )
        }
        if (serial == castSerial) startPolling(renderer)
        return serial == castSerial
    }

    suspend fun pause() {
        val renderer = _state.value.connected ?: return
        endDetector?.onPauseRequested()
        _state.update { s ->
            if (s.connected?.udn == renderer.udn) s.copy(playing = false, error = null) else s
        }
        runAction(renderer, "暂停失败") { deviceClient.pause(renderer) }
    }

    suspend fun resume() {
        val renderer = _state.value.connected ?: return
        endDetector?.onResumeRequested()
        _state.update { s ->
            if (s.connected?.udn == renderer.udn) s.copy(playing = true, error = null, ended = false) else s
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
            if (s.connected?.udn == renderer.udn) s.copy(positionMs = target, error = null, ended = false) else s
        }
        runAction(renderer, "跳转失败") { deviceClient.seek(renderer, target) }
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
            playbackLocks.release()
            if (mediaServerLazy.isInitialized()) mediaServerLazy.value.clear()
            _state.value = DlnaCastState()
        }
    }

    override fun close() {
        castSerial++
        cancelPolling()
        playbackLocks.release()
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
        endDetector = null
    }

    private fun startPolling(renderer: DlnaRenderer) {
        pollJob?.cancel()
        val token = ++pollToken
        val udn = renderer.udn
        val detector = DlnaTrackEndDetector()
        endDetector = detector
        pollJob = scope.launch {
            var failures = 0
            var wasReconnecting = false
            var outageLogged = false
            var lastOkAtMs = SystemClock.elapsedRealtime()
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
                    outageLogged = false
                    val now = SystemClock.elapsedRealtime()
                    val normalized = transportState?.trim()?.uppercase(Locale.ROOT)
                    val before = _state.value
                    val recovering = wasReconnecting || before.reconnecting
                    if (recovering && before.playing && normalized != "PLAYING") {
                        val duration = position.durationMs.takeIf { it > 0L } ?: before.durationMs
                        val outageMs = (now - lastOkAtMs).coerceAtLeast(0L)
                        val nearEnd = duration > 0L && (
                            before.positionMs >= duration - RECONNECT_END_TOLERANCE_MS ||
                                before.positionMs + outageMs >= duration - RECONNECT_END_TOLERANCE_MS
                            )
                        val song = before.song
                        if (!nearEnd && song != null) {
                            // The renderer dropped the stream while the phone was offline: push the
                            // same song again and continue from the last known position.
                            val resumeAt = before.positionMs.coerceAtLeast(0L)
                            log("DLNA playback lost during outage; recasting from $resumeAt ms", null)
                            scope.launch {
                                if (token == pollToken && _state.value.connected?.udn == udn) {
                                    castTo(renderer, song, resumeAt)
                                }
                            }
                            return@launch
                        }
                    }
                    wasReconnecting = false
                    lastOkAtMs = now
                    val endedNow = detector.observe(transportState, position.positionMs, position.durationMs, now)
                    _state.update { s ->
                        if (token != pollToken || s.connected?.udn != udn) s
                        else s.copy(
                            playing = when (normalized) {
                                "PLAYING" -> true
                                "PAUSED_PLAYBACK", "STOPPED", "NO_MEDIA_PRESENT" -> false
                                else -> s.playing
                            },
                            positionMs = position.positionMs.coerceAtLeast(0L),
                            durationMs = if (position.durationMs > 0L) position.durationMs else s.durationMs,
                            reconnecting = false,
                            ended = endedNow || s.ended,
                        )
                    }
                    // Tell the session after the state reflects the stop so it can advance the queue.
                    if (endedNow) _trackEnded.tryEmit(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures++
                    if (failures >= MAX_POLL_FAILURES && token == pollToken && _state.value.connected?.udn == udn) {
                        wasReconnecting = true
                        if (!outageLogged) {
                            outageLogged = true
                            log("DLNA polling lost connection; reconnecting", e)
                        }
                        // Stay in the session and keep polling; the status line shows "重连中" without a toast.
                        _state.update { s ->
                            if (token != pollToken || s.connected?.udn != udn) s
                            else s.copy(reconnecting = true, loading = false)
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val POLL_INTERVAL_MS = 1_500L
        const val MAX_POLL_FAILURES = 2
        /** How long a track cast keeps retrying transient control-network failures. */
        const val CAST_RETRY_BUDGET_MS = 20_000L
        const val CAST_RETRY_BASE_DELAY_MS = 500L
        /** Slack allowed around the track end when deciding whether an outage finished the song. */
        const val RECONNECT_END_TOLERANCE_MS = 5_000L
    }
}
