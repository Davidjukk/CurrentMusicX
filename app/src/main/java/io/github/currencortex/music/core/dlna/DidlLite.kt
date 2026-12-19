package io.github.currencortex.music.core.dlna

/**
 * Builds the DIDL-Lite metadata document passed as CurrentURIMetaData in AVTransport.SetAVTransportURI.
 * Renderers use it to show title/artist/album and to decide which transport protocol to speak.
 */
object DidlLite {
    private const val DIDL_LITE_NS = "urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
    private const val DC_NS = "http://purl.org/dc/elements/1.1/"
    private const val UPNP_NS = "urn:schemas-upnp-org:metadata-1-0/upnp/"
    private const val MUSIC_TRACK_CLASS = "object.item.audioItem.musicTrack"

    /** Build a single-item DIDL-Lite document; every user-supplied value is XML-escaped. */
    fun metadata(title: String, artist: String, album: String, url: String, mimeType: String): String = buildString {
        append("<DIDL-Lite xmlns=\"").append(DIDL_LITE_NS)
        append("\" xmlns:dc=\"").append(DC_NS)
        append("\" xmlns:upnp=\"").append(UPNP_NS).append("\">")
        append("<item id=\"dlna-cast\" parentID=\"0\" restricted=\"1\">")
        append("<dc:title>").append(XmlDocuments.escapeText(title)).append("</dc:title>")
        append("<dc:creator>").append(XmlDocuments.escapeText(artist)).append("</dc:creator>")
        // upnp:album is optional; omit it entirely when unknown rather than sending an empty element.
        if (album.isNotBlank()) {
            append("<upnp:album>").append(XmlDocuments.escapeText(album)).append("</upnp:album>")
        }
        append("<upnp:class>").append(MUSIC_TRACK_CLASS).append("</upnp:class>")
        // protocolInfo: http-get:*:<mime>:* (no DLNA profile, let the renderer sniff the stream).
        append("<res protocolInfo=\"http-get:*:").append(XmlDocuments.escapeText(mimeType)).append(":*\">")
        append(XmlDocuments.escapeText(url))
        append("</res>")
        append("</item></DIDL-Lite>")
    }
}
