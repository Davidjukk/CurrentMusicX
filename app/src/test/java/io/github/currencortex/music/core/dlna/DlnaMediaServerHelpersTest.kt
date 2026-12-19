package io.github.currencortex.music.core.dlna

import org.junit.Assert.*
import org.junit.Test

/**
 * Pure-JVM tests for the helpers that live alongside [DlnaMediaServer]: HTTP Range parsing and MIME guessing.
 * Only the helper objects are exercised; [DlnaMediaServer] itself needs an Android Context and is not instantiated.
 */
class DlnaMediaServerHelpersTest {

    // ---------------------------------------------------------------------
    // ByteRange / HttpRange
    // ---------------------------------------------------------------------

    @Test
    fun byteRangeLengthCountsBothEndsInclusively() {
        assertEquals(1L, ByteRange(0L, 0L).length)
        assertEquals(1024L, ByteRange(0L, 1023L).length)
        assertEquals(5000L, ByteRange(0L, 4999L).length)
        assertEquals(7L, ByteRange(10L, 16L).length)
    }

    @Test
    fun httpRangeParsesClosedOpenAndSuffixRanges() {
        val first = HttpRange.parse("bytes=0-1023", 5000L)
        assertEquals(ByteRange(0L, 1023L), first)
        val range = first ?: throw AssertionError("bytes=0-1023 should parse")
        assertEquals(0L, range.start)
        assertEquals(1023L, range.endInclusive)
        assertEquals(1024L, range.length)

        // Open-ended range runs to the last byte of the known resource.
        assertEquals(ByteRange(1000L, 4999L), HttpRange.parse("bytes=1000-", 5000L))
        // Suffix range returns the last n bytes.
        assertEquals(ByteRange(4500L, 4999L), HttpRange.parse("bytes=-500", 5000L))
        // A single-byte range is valid.
        assertEquals(ByteRange(0L, 0L), HttpRange.parse("bytes=0-0", 5000L))
        assertEquals(1L, HttpRange.parse("bytes=0-0", 5000L)?.length)
        // A suffix larger than the resource covers the whole resource instead of underflowing.
        assertEquals(ByteRange(0L, 99L), HttpRange.parse("bytes=-500", 100L))
        // Without a known total an open-ended range stays open-ended.
        assertEquals(ByteRange(1000L, Long.MAX_VALUE), HttpRange.parse("bytes=1000-", null))
    }

    @Test
    fun httpRangeClampsEndToKnownTotal() {
        // Requested end beyond the resource is clamped to total - 1.
        assertEquals(ByteRange(4000L, 4999L), HttpRange.parse("bytes=4000-9999", 5000L))
        assertEquals(ByteRange(0L, 4999L), HttpRange.parse("bytes=0-999999999999", 5000L))
        // The very last byte is still addressable.
        assertEquals(ByteRange(4999L, 4999L), HttpRange.parse("bytes=4999-", 5000L))
        assertEquals(ByteRange(4900L, 4999L), HttpRange.parse("bytes=4900-", 5000L))
        // When the total is unknown there is nothing to clamp against.
        assertEquals(ByteRange(4000L, 9999L), HttpRange.parse("bytes=4000-9999", null))
    }

    @Test
    fun httpRangeRejectsUnsatisfiableMalformedAndMultiRanges() {
        // Absent or empty header.
        assertNull(HttpRange.parse(null, 5000L))
        assertNull(HttpRange.parse("", 5000L))
        assertNull(HttpRange.parse("   ", 5000L))
        // Malformed specs.
        assertNull(HttpRange.parse("bytes=abc", 5000L))
        assertNull(HttpRange.parse("bytes=", 5000L))
        assertNull(HttpRange.parse("bytes=0", 5000L))
        assertNull(HttpRange.parse("items=0-10", 5000L))
        assertNull(HttpRange.parse("bytes=-", 5000L))
        assertNull(HttpRange.parse("bytes=--5", 5000L))
        assertNull(HttpRange.parse("bytes=0--5", 5000L))
        assertNull(HttpRange.parse("bytes=0-5-9", 5000L))
        assertNull(HttpRange.parse("bytes=-0", 5000L))
        // Multi-range is never served as a single range.
        assertNull(HttpRange.parse("bytes=0-1,4-5", 5000L))
        assertNull(HttpRange.parse("bytes=0-1, 4-5", 5000L))
        // Unsatisfiable: start at or beyond the total.
        assertNull(HttpRange.parse("bytes=5000-", 5000L))
        assertNull(HttpRange.parse("bytes=5000-9999", 5000L))
        assertNull(HttpRange.parse("bytes=6000-", 5000L))
        // End before start.
        assertNull(HttpRange.parse("bytes=1023-1000", 5000L))
        // An empty resource satisfies no range at all.
        assertNull(HttpRange.parse("bytes=0-", 0L))
        assertNull(HttpRange.parse("bytes=0-0", 0L))
    }

    @Test
    fun httpRangeRejectsSuffixWithoutKnownTotal() {
        assertNull(HttpRange.parse("bytes=-500", null))
        assertNull(HttpRange.parse("bytes=-1", null))
    }

    // ---------------------------------------------------------------------
    // DlnaMime
    // ---------------------------------------------------------------------

    @Test
    fun dlnaMimePrefersFormatOverUrlExtension() {
        assertEquals("audio/flac", DlnaMime.guess("flac", ""))
        assertEquals("audio/flac", DlnaMime.guess("flac", "https://x/y.mp3?token=1"))
        assertEquals("audio/mpeg", DlnaMime.guess("mp3", ""))
        assertEquals("audio/mp4", DlnaMime.guess("m4a", ""))
        assertEquals("audio/mp4", DlnaMime.guess("mp4", ""))
        assertEquals("audio/aac", DlnaMime.guess("aac", ""))
        assertEquals("audio/ogg", DlnaMime.guess("ogg", ""))
        assertEquals("audio/ogg", DlnaMime.guess("oga", ""))
        assertEquals("audio/ogg", DlnaMime.guess("opus", ""))
        assertEquals("audio/wav", DlnaMime.guess("wav", ""))
        assertEquals("audio/ape", DlnaMime.guess("ape", ""))
        assertEquals("audio/x-ms-wma", DlnaMime.guess("wma", ""))
        assertEquals("audio/aiff", DlnaMime.guess("aiff", ""))
        assertEquals("audio/aiff", DlnaMime.guess("aif", ""))
        // Format names are matched case-insensitively and tolerate a leading dot.
        assertEquals("audio/flac", DlnaMime.guess("FLAC", ""))
        assertEquals("audio/flac", DlnaMime.guess(".flac", ""))
    }

    @Test
    fun dlnaMimeFallsBackToUrlExtensionAndIgnoresQuery() {
        assertEquals("audio/mpeg", DlnaMime.guess("", "https://x/y.mp3?token=1"))
        assertEquals("audio/mpeg", DlnaMime.guess("", "https://x/y.mp3"))
        assertEquals("audio/flac", DlnaMime.guess("", "https://x/y.flac"))
        // Extension matching is case-insensitive.
        assertEquals("audio/flac", DlnaMime.guess("", "https://x/y.FLAC?sig=abc"))
        // An extension that only shows up in the query string must be ignored.
        assertEquals("audio/flac", DlnaMime.guess("", "https://x/y.flac?token=1.mp3"))
        assertEquals("audio/mp4", DlnaMime.guess("", "https://x/y.m4a"))
        assertEquals("audio/ogg", DlnaMime.guess("", "https://x/y.ogg"))
        // An unrecognised format falls through to the URL extension.
        assertEquals("audio/flac", DlnaMime.guess("unknown", "https://x/y.flac"))
    }

    @Test
    fun dlnaMimeFallsBackToAudioMpeg() {
        assertEquals("audio/mpeg", DlnaMime.guess("", "https://x/noext"))
        assertEquals("audio/mpeg", DlnaMime.guess("", ""))
        assertEquals("audio/mpeg", DlnaMime.guess("", "https://x/y.unknown"))
        assertEquals("audio/mpeg", DlnaMime.guess("unknown", "https://x/noext"))
        // Dots in a directory name are not an extension.
        assertEquals("audio/mpeg", DlnaMime.guess("", "https://x/dir.with.dots/noext"))
        assertEquals("audio/mpeg", DlnaMime.guess("", "https://x/y."))
    }
}
