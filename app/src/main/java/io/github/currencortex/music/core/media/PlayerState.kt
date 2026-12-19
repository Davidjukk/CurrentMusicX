package io.github.currencortex.music.core.media

import io.github.currencortex.music.data.song.*

enum class PlayerMode {
    LOCAL, ROOM,
    /** The song is played by a DLNA renderer on the local network; the phone only controls and relays it. */
    CAST;
}

/** Shown when a local-only action is attempted while another mode owns the transport. */
val PlayerMode.exitHint: String
    get() = when (this) {
        PlayerMode.CAST -> "请先断开 DLNA 投送"
        PlayerMode.ROOM -> "请先退出一起听"
        PlayerMode.LOCAL -> ""
    }

/** True while picking songs or tapping play-all may start local playback or re-target a DLNA cast. */
val PlayerMode.acceptsPlaybackSelection: Boolean get() = this != PlayerMode.ROOM
data class ListenTogetherParticipant(val userId: Long, val nickname: String, val avatarUrl: String)
data class ListenTogetherPair(val participants: List<ListenTogetherParticipant>)
data class PlayerState(val song: Song? = null, val playing: Boolean = false, val loading: Boolean = false,
                       val resolving: Boolean = false,
                       val positionMs: Long = 0, val durationMs: Long = 0, val error: String? = null,
                       /** DLNA cast lost its control connection and is auto-reconnecting; shown as status, not an error toast. */
                       val reconnecting: Boolean = false,
                       val mode: PlayerMode = PlayerMode.LOCAL,
                       val canControlPlayback: Boolean = true, val playRequested: Boolean = false,
                       val playbackSpeed: Float = 1f, val bufferedPositionMs: Long = 0,
                       val audioFullyCached: Boolean = false,
                       val anchorRealtimeMs: Long = 0, val timelineRevision: Long = 0,
                       val listenTogether: ListenTogetherPair? = null, val audioInfo: AudioStreamInfo? = null,
                       val mvCroppedAspectRatio: Float = 0f) {
    val showPause get() = playing || playRequested
    fun bufferedProgress(duration: Long = durationMs): Float =
        if (resolving || duration <= 0) 0f
        else if (mode == PlayerMode.LOCAL && audioFullyCached) 1f
        else (bufferedPositionMs.coerceAtLeast(0).toDouble() / duration).coerceIn(0.0, 1.0).toFloat()
}
