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
class DlnaException(message: String, val errorCode: Int? = null) : Exception(message)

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
    val volume: Int? = null,
    val error: String? = null,
)

object DlnaProtocol {
    const val USER_AGENT = "Android/14 UPnP/1.0 CurrentMusicX/1.3"
    const val SSDP_ADDRESS = "239.255.255.250"
    const val SSDP_PORT = 1900
    const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport"
    const val RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl"
    const val MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer"
    const val DLNA_CONTENT_FEATURES = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
}
