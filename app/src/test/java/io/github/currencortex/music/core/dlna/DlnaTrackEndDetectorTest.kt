package io.github.currencortex.music.core.dlna

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaTrackEndDetectorTest {

    @Test
    fun stoppedBeforePlaybackIsIgnoredThenEndIsReportedOnce() {
        val detector = DlnaTrackEndDetector()
        // A renderer that has not started playing yet may briefly report STOPPED after SetAVTransportURI.
        assertFalse(detector.observe("STOPPED", 0L))
        assertFalse(detector.observe("PLAYING", 0L))
        assertTrue(detector.observe("STOPPED", 0L))
        // Repeated STOPPED polls for the same cast generation do not fire again.
        assertFalse(detector.observe("STOPPED", 0L))
        assertFalse(detector.observe("NO_MEDIA_PRESENT", 0L))
    }

    @Test
    fun pauseDoesNotCountAsTrackEnd() {
        val detector = DlnaTrackEndDetector()
        detector.onPauseRequested()
        assertFalse(detector.observe("PLAYING", 12_000L, 285_000L, 1_000L))
        assertFalse(detector.observe("PAUSED_PLAYBACK", 12_000L, 285_000L, 2_500L))
        assertFalse(detector.observe("PAUSED_PLAYBACK", 12_000L, 285_000L, 4_000L))
        // Resuming and finishing later still advances.
        detector.onResumeRequested()
        assertFalse(detector.observe("PAUSED_PLAYBACK", 12_000L, 285_000L, 5_500L))
        assertFalse(detector.observe("PLAYING", 12_500L, 285_000L, 7_000L))
        assertTrue(detector.observe("NO_MEDIA_PRESENT", 0L, 0L, 8_500L))
    }

    @Test
    fun rendererPausingAtNaturalEndIsTrackEnd() {
        // UAPP ends a track by switching to PAUSED_PLAYBACK with RelTime reset to zero.
        val detector = DlnaTrackEndDetector()
        assertFalse(detector.observe("PLAYING", 283_600L, 285_000L, 10_000L))
        assertTrue(detector.observe("PAUSED_PLAYBACK", 0L, 285_000L, 11_500L))
        assertFalse(detector.observe("PAUSED_PLAYBACK", 0L, 285_000L, 13_000L))
    }

    @Test
    fun rendererSelfPauseMidTrackIsNotTrackEnd() {
        val detector = DlnaTrackEndDetector()
        assertFalse(detector.observe("PLAYING", 60_000L, 285_000L, 10_000L))
        assertFalse(detector.observe("PAUSED_PLAYBACK", 0L, 285_000L, 11_500L))
        // Once the renderer reports playback again it can still finish normally.
        assertFalse(detector.observe("PLAYING", 60_500L, 285_000L, 13_000L))
        assertFalse(detector.observe("PLAYING", 283_800L, 285_000L, 14_500L))
        assertTrue(detector.observe("PAUSED_PLAYBACK", 0L, 285_000L, 16_000L))
    }

    @Test
    fun rendererPauseAfterLongPollGapStillCountsAsEnd() {
        val detector = DlnaTrackEndDetector()
        // Process was suspended in the background: the next poll arrives long after the track ended.
        assertFalse(detector.observe("PLAYING", 200_000L, 285_000L, 10_000L))
        assertTrue(detector.observe("PAUSED_PLAYBACK", 0L, 285_000L, 100_000L))
    }

    @Test
    fun stoppedAfterUserPauseIsNotTrackEnd() {
        val detector = DlnaTrackEndDetector()
        assertFalse(detector.observe("PLAYING", 60_000L, 285_000L, 10_000L))
        detector.onPauseRequested()
        assertFalse(detector.observe("PAUSED_PLAYBACK", 60_000L, 285_000L, 11_500L))
        // A renderer that reports STOPPED while the user paused (e.g. after a connection outage) must not advance.
        assertFalse(detector.observe("STOPPED", 0L, 0L, 13_000L))
    }

    @Test
    fun nonZeroPositionMarksPlaybackEvenIfStateWasNotPlayed() {
        val detector = DlnaTrackEndDetector()
        assertFalse(detector.observe("PAUSED_PLAYBACK", 5_000L, 285_000L, 1_000L))
        assertFalse(detector.observe("PLAYING", 5_500L, 285_000L, 2_500L))
        assertTrue(detector.observe("stopped", 0L, 0L, 4_000L))
    }
}
