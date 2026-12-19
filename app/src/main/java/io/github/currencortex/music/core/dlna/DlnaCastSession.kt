package io.github.currencortex.music.core.dlna

import io.github.currencortex.music.core.media.ExternalPlayback
import io.github.currencortex.music.core.media.PlayerController
import io.github.currencortex.music.core.media.PlayerMode
import io.github.currencortex.music.core.media.exitHint
import io.github.currencortex.music.data.song.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Binds one [DlnaCastController] to the shared [PlayerController] as its [ExternalPlayback].
 *
 * While [PlayerMode.CAST] is active the player screen owns every control: play/pause, previous/next
 * and seeking all arrive here and are forwarded to the renderer. Renderer state (polling,
 * command errors) is mirrored back into the shared player state so the progress bar, buttons and
 * status line follow what the DLNA device is actually doing.
 */
class DlnaCastSession(
    private val player: PlayerController,
    private val scope: CoroutineScope,
    val controller: DlnaCastController,
    /** Automatic skipping policy consulted when a cast track ends and the queue advances. */
    private val canSkip: (Song) -> Boolean = { false },
    private val onError: (String) -> Unit = {},
) : ExternalPlayback {
    init {
        scope.launch {
            controller.state.collect { cast ->
                if (isActive()) {
                    player.castPlayback(
                        cast.song, cast.playing, cast.loading, cast.positionMs, cast.durationMs, cast.error,
                        reconnecting = cast.reconnecting,
                    )
                }
            }
        }
        scope.launch {
            controller.trackEnded.collect { advanceAfterEnd() }
        }
    }

    /** True while this session owns the shared player's transport. */
    private fun isActive(): Boolean = player.external === this && player.state.value.mode == PlayerMode.CAST

    /**
     * Connects [renderer] and casts the song currently playing. Fire-and-forget on the player scope so
     * the dialog can close immediately and return to the player screen, which shows the progress.
     */
    fun start(renderer: DlnaRenderer) {
        scope.launch { startInternal(renderer) }
    }

    private suspend fun startInternal(renderer: DlnaRenderer): Boolean {
        val song = player.queue.state.value.current
        if (song == null) { onError("请先播放一首歌"); return false }
        if (isActive()) {
            // Already casting (e.g. re-picked the same device): swap the renderer for the current track.
            val ok = controller.castTo(renderer, song)
            if (!ok && isActive()) onError(controller.state.value.error?.takeIf { it.isNotBlank() } ?: "投送失败")
            return ok
        }
        if (song.video) { onError("视频不支持投送到 DLNA 设备"); return false }
        if (!player.beginExternal(PlayerMode.CAST, this)) {
            onError(player.state.value.mode.exitHint.ifBlank { "当前无法切换到 DLNA 投送" })
            return false
        }
        val ok = controller.castTo(renderer, song)
        if (!ok) {
            // A failed first connection must not strand the player in CAST mode with nothing playing.
            // Unless the user already disconnected while the connect attempts were still running.
            if (!isActive()) return false
            val message = controller.state.value.error?.takeIf { it.isNotBlank() } ?: "投送失败"
            controller.disconnect()
            player.endExternal(this)
            onError(message)
        }
        return ok
    }

    /** Stops the renderer and hands playback back to the phone at the position saved before casting. */
    fun disconnect() {
        scope.launch { leave() }
    }

    suspend fun leave() {
        if (!isActive()) { controller.disconnect(); return }
        controller.disconnect()
        player.endExternal(this)
    }

    override fun play(playing: Boolean) {
        scope.launch {
            val cast = controller.state.value
            if (!isActive() || cast.loading || cast.connected == null) return@launch
            if (!playing) { controller.pause(); return@launch }
            // A renderer sitting on STOPPED after the last track ignores Play; restart that track instead.
            // After a final cast error, pressing Play retries pushing the current song.
            if (cast.ended || cast.error != null) { castCurrent(); return@launch }
            controller.resume()
        }
    }

    override fun seek(position: Long) {
        scope.launch {
            val cast = controller.state.value
            if (!isActive() || cast.loading || cast.connected == null) return@launch
            controller.seekTo(position)
        }
    }

    override fun next() { scope.launch { step(forward = true) } }

    override fun previous() { scope.launch { step(forward = false) } }

    private suspend fun step(forward: Boolean) {
        if (!isActive()) return
        // Stepping by hand skips nothing: a short track on the renderer should still play through.
        val moved = if (forward) player.queue.nextSkipping(skip = { false }) else player.queue.previousSkipping(skip = { false })
        if (moved) castCurrent()
    }

    override fun request(song: Song) {
        scope.launch {
            if (!isActive()) return@launch
            player.queue.playSong(song)
            castCurrent()
        }
    }

    /**
     * A renderer track finished: advance the shared queue with the same semantics as local playback
     * (repeat-one replays, list wraps, shuffle follows its order, auto-skip rejects short tracks) and
     * push the next song to the renderer. Radio queues refill asynchronously, so wait for the newly
     * appended recommendation before casting it.
     */
    private suspend fun advanceAfterEnd() {
        if (!isActive()) return
        val cast = controller.state.value
        val renderer = cast.connected ?: return
        if (cast.loading) return
        val ended = cast.song ?: player.queue.state.value.current
        if (player.queue.nextSkipping(canSkip, automatic = true)) {
            castCurrent()
            return
        }
        val radio = player.queue.state.value.radioSession ?: return
        player.onRadioBoundary?.invoke()
        withTimeoutOrNull(RADIO_REFILL_TIMEOUT_MS) {
            player.queue.state.first { q ->
                q.radioSession == radio && q.current?.let { song ->
                    ended == null || song.id != ended.id || song.musicSource != ended.musicSource ||
                        song.privateIdentity != ended.privateIdentity
                } == true
            }
        } ?: return
        if (isActive() && controller.state.value.connected?.udn == renderer.udn) castCurrent()
    }

    private suspend fun castCurrent() {
        val renderer = controller.state.value.connected ?: return
        val song = player.queue.state.value.current ?: return
        // Failures are mirrored into the player status line through the state collector.
        controller.castTo(renderer, song)
    }

    override fun stop() {
        scope.launch { leave() }
    }

    private companion object {
        const val RADIO_REFILL_TIMEOUT_MS = 20_000L
    }
}
