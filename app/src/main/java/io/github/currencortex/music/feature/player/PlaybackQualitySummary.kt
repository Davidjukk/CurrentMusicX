package io.github.currencortex.music.feature.player

/**
 * Quality label plus the audio file's bitrate, e.g. "Navidrome 原音质 · 1411 kbps".
 * Falls back to the plain label when no bitrate can be determined from the stream or file size.
 */
internal fun playbackQualitySummary(label: String, rawBitrate: Long?, fileSizeBytes: Long = 0L, durationMs: Long = 0L): String {
    val kbps = formatBitrateKbps(rawBitrate, fileSizeBytes, durationMs) ?: return label
    return if (label.isBlank()) "$kbps kbps" else "$label · $kbps kbps"
}
