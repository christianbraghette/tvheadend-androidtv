package tv.mochimochi.tvhinput

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioSyncTest {

    private val tracker = AudioGapTracker()

    /** Feeds [count] MP2 frames (24 ms) starting at [fromUs]; returns the corrections asked for. */
    private fun feed(fromUs: Long, count: Int) =
        (0 until count).map { tracker.onBuffer(fromUs + it * 24_000L, 1152, 48_000) }.filter { it != 0L }

    @Test fun continuousAudioIsLeftAlone() = assertEquals(emptyList<Long>(), feed(1_000_000, 10_000))

    @Test fun oneLostFrameIsTolerated() {
        feed(0, 10)
        assertEquals(emptyList<Long>(), feed(11 * 24_000L, 100))
    }

    @Test fun smallLossesAddUpAndAreCorrectedOnce() {
        feed(0, 10)
        feed(11 * 24_000L, 10)
        assertEquals(listOf(48_000L), feed(22 * 24_000L, 100))
    }

    @Test fun singleOddTimestampIsIgnored() {
        feed(0, 10)
        assertEquals(0L, tracker.onBuffer(10 * 24_000L + 90_000, 1152, 48_000))
        assertEquals(emptyList<Long>(), feed(11 * 24_000L, 100))
    }

    @Test fun bigJumpIsCorrectedAtOnce() {
        feed(0, 10)
        assertEquals(500_000L, tracker.onBuffer(10 * 24_000L + 500_000, 1152, 48_000))
    }

    @Test fun heardPosition() {
        // 1 s written, half of it played 100 ms ago: 400 ms are still to come before the next buffer.
        assertEquals(9_600_000L, heardPositionUs(10_000_000, 48_000, 48_000, 24_000, 0, 100_000_000))
        // The played-frame counter wrapped.
        assertEquals(9_500_000L, heardPositionUs(10_000_000, (1L shl 32) + 24_100, 48_000, 100, 0, 0))
        // Stale, or more played than written.
        assertNull(heardPositionUs(10_000_000, 48_000, 48_000, 24_000, 0, 3_000_000_000))
        assertNull(heardPositionUs(10_000_000, 48_000, 48_000, 50_000, 0, 0))
    }
}
