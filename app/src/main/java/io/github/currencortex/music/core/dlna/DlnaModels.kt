package io.github.currencortex.music.core.dlna

import io.github.currencortex.music.data.song.Song

/** A DLNA/UPnP MediaRenderer discovered on the local network. */
data class DlnaRenderer(
    val udn: String,
    val friendlyName: String,
    val manufacturer: String = "",
    val modelName: String = "",
    val location: String,
    val avTransportControlUrl: String,
    val avTransportServiceType: String = "${DlnaProtocol.AV_TRANSPORT}:1",
    val renderingControlControlUrl: String? = null,
    val renderingControlServiceType: String? = "${DlnaProtocol.RENDERING_CONTROL}:1",
) {
    val displayName: String get() = friendlyName.ifBlank { modelName.ifBlank { "DLNA 播放设备" } }
}

/** User-facing failure from discovery, SOAP control or media publishing. */
class DlnaException(
    message: String,
    val errorCode: Int? = null,
    /** Transport hiccup worth retrying (connect refused/timeout, socket drop) rather than a device fault. */
    val transient: Boolean = false,
    cause: Throwable? = null,
) : Exception(message, cause)

/** A media resource published by [DlnaMediaServer]; the renderer pulls [url] from this device. */
data class DlnaMedia(val url: String, val mimeType: String, val title: String)

/** A playable stream resolved for casting, before it is published on the local proxy. */
data class DlnaResolvedTrack(
    val url: String,
    val format: String = "",
    val title: String,
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0,
)

/** State observed by the cast dialog; a null [connected] means no renderer is selected. */
data class DlnaCastState(
    val connected: DlnaRenderer? = null,
    val loading: Boolean = false,
    val playing: Boolean = false,
    val song: Song? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val error: String? = null,
    /** The control connection dropped during an active cast; the controller is retrying automatically. */
    val reconnecting: Boolean = false,
    /** The renderer stopped the current track after playing it; the session may advance the queue. */
    val ended: Boolean = false,
)

/**
 * Detects when the renderer reaches the end of the cast track.
 *
 * Renderers end a track in different ways: some report STOPPED / NO_MEDIA_PRESENT, others
 * (like UAPP) switch from PLAYING to PAUSED_PLAYBACK with the position reset to zero. Playback
 * must have been observed first, a pause requested by the app itself is never treated as an end,
 * and a PAUSED transition only counts when the previous poll was near the end of the track.
 * Reports at most once per cast generation.
 */
internal class DlnaTrackEndDetector {
    private var sawPlayback = false
    private var reported = false
    private var userPaused = false
    private var lastState: String? = null
    private var lastPositionMs = 0L
    private var lastDurationMs = 0L
    private var lastPollAtMs = 0L

    fun onPauseRequested() { userPaused = true }

    fun onResumeRequested() { userPaused = false }

    fun observe(transportState: String?, positionMs: Long, durationMs: Long = 0L, nowMs: Long = 0L): Boolean {
        val state = transportState?.trim()?.uppercase(java.util.Locale.ROOT)
        val position = positionMs.coerceAtLeast(0L)
        val duration = durationMs.takeIf { it > 0L } ?: lastDurationMs
        if (state == "PLAYING" || position > 0L) sawPlayback = true
        var ended = false
        if (!reported && sawPlayback) {
            ended = when (state) {
                "STOPPED", "NO_MEDIA_PRESENT" -> !userPaused
                "PAUSED_PLAYBACK" -> !userPaused && lastState == "PLAYING" && (
                    duration <= 0L ||
                        lastPositionMs >= duration - END_TOLERANCE_MS ||
                        (lastPollAtMs > 0L && nowMs >= lastPollAtMs &&
                            lastPositionMs + (nowMs - lastPollAtMs) >= duration - END_TOLERANCE_MS)
                    )
                else -> false
            }
        }
        lastState = state
        if (position > 0L) lastPositionMs = position
        if (duration > 0L) lastDurationMs = duration
        if (nowMs > 0L) lastPollAtMs = nowMs
        if (ended) reported = true
        return ended
    }

    private companion object {
        /** Polling slack plus renderer clock rounding when comparing the last position with the end. */
        const val END_TOLERANCE_MS = 5_000L
    }
}

object DlnaProtocol {
    const val USER_AGENT = "Android/14 UPnP/1.0 CurrentMusicX/1.3"
    const val SSDP_ADDRESS = "239.255.255.250"
    const val SSDP_PORT = 1900
    const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport"
    const val RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl"
    const val MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer"
    const val DLNA_CONTENT_FEATURES = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
}
