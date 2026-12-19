package io.github.currencortex.music.feature.player

/**
 * Quality label plus the audio file's sample rate and bitrate,
 * e.g. "Navi 原音质 · 44.1 kHz · 1411 kbps".
 * Each extra part is omitted when unknown, falling back to the plain label.
 */
internal fun playbackQualitySummary(
    label: String,
    rawBitrate: Long?,
    fileSizeBytes: Long = 0L,
    durationMs: Long = 0L,
    sampleRateHz: Int? = null,
): String {
    val sampleRate = formatSampleRateKhz(sampleRateHz)?.let { "$it kHz" }
    val bitrate = formatBitrateKbps(rawBitrate, fileSizeBytes, durationMs)?.let { "$it kbps" }
    val details = listOfNotNull(sampleRate, bitrate)
    if (details.isEmpty()) return label
    return (listOf(label.takeIf(String::isNotBlank)).filterNotNull() + details).joinToString(" · ")
}
