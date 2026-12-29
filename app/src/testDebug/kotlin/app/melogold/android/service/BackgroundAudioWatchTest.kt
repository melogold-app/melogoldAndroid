package app.melogold.android.service

import app.melogold.android.service.BackgroundAudioWatch.Action
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackgroundAudioWatchTest {
    private val watch = BackgroundAudioWatch()

    @Test
    fun advancingClockWithoutOutputRestoresTheLastActivePositionOnce() {
        assertNull(watch.sample(210_000, true))
        assertNull(watch.sample(212_000, false))
        assertNull(watch.sample(214_000, false))
        assertEquals(Action.Seek(210_000), watch.sample(216_000, false))
        assertFalse(watch.done)

        // The seek itself can cause POSITION_DISCONTINUITY, BUFFERING and READY.
        watch.reset()
        assertNull(watch.sample(211_000, true))
        repeat(5) { assertNull(watch.sample(213_000 + it * 2_000L, false)) }
        assertTrue(watch.done)
    }

    @Test
    fun persistentMuteAfterRecoveryPausesOnceInsteadOfSeekingAgain() {
        watch.sample(100_000, true)
        repeat(2) { watch.sample(102_000 + it * 2_000L, false) }
        assertEquals(Action.Seek(100_000), watch.sample(106_000, false))
        watch.reset()
        assertNull(watch.sample(102_000, false))
        assertNull(watch.sample(104_000, false))
        assertEquals(Action.Pause, watch.sample(106_000, false))
        assertTrue(watch.done)
        assertNull(watch.sample(108_000, false))
    }

    @Test
    fun userMuteDuringRecoveryCancelsTheAutomaticPause() {
        repeat(4) { watch.sample(10_000, true) }
        assertNull(watch.sample(12_000, false))
        assertNull(watch.sample(14_000, null))
        repeat(4) { assertNull(watch.sample(16_000 + it * 2_000L, false)) }
        assertTrue(watch.done)
    }

    @Test
    fun neverReportedOutputIsLeftAlone() {
        repeat(12) { assertNull(watch.sample(it * 2_000L, false)) }
        assertFalse(watch.done)
    }

    @Test
    fun briefRouteChangeAndUserMuteDoNotRewind() {
        assertNull(watch.sample(10_000, true))
        assertNull(watch.sample(12_000, false))
        assertNull(watch.sample(14_000, false))
        assertNull(watch.sample(16_000, true))
        assertNull(watch.sample(18_000, false))
        assertNull(watch.sample(20_000, null))
        repeat(5) { assertNull(watch.sample(22_000 + it * 2_000L, false)) }
        assertFalse(watch.done)
    }

    @Test
    fun seekOrInterruptionDiscardsPreviousPosition() {
        watch.sample(210_000, true)
        watch.sample(212_000, false)
        watch.sample(214_000, false)
        watch.reset()
        assertNull(watch.sample(15_000, false))
        assertNull(watch.sample(17_000, true))
        assertFalse(watch.done)
    }

    @Test
    fun stalledOutputSeeksToADifferentPositionAndNextSongCanRecover() {
        repeat(3) { assertNull(watch.sample(210_000, true)) }
        assertEquals(Action.Seek(209_900), watch.sample(210_000, true))
        watch.reset(newPlayback = true)
        assertFalse(watch.done)
        repeat(3) { assertNull(watch.sample(50, true)) }
        assertEquals(Action.Seek(0), watch.sample(50, true))
    }

    @Test
    fun activeMusicContinuesAndDelayedCheckLimitsRewind() {
        repeat(301) { assertNull(watch.sample(it * 2_000L, true)) }
        assertFalse(watch.done)
        watch.sample(602_000, false)
        watch.sample(604_000, false)
        assertEquals(Action.Seek(624_000), watch.sample(630_000, false))
    }
}
