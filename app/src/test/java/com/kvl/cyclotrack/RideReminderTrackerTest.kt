package com.kvl.cyclotrack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RideReminderTrackerTest {
    private val tracker = RideReminderTracker()

    @Test
    fun pausedMovementRemindsAfterThirtySecondsOnlyOnce() {
        assertNull(tracker.update(TimeStateEnum.PAUSE, true, 1_000L))
        assertNull(tracker.update(TimeStateEnum.PAUSE, true, 30_999L))
        assertEquals(
            RideReminderType.CONTINUE_RIDE,
            tracker.update(TimeStateEnum.PAUSE, true, 31_000L),
        )
        assertNull(tracker.update(TimeStateEnum.PAUSE, true, 60_000L))
    }

    @Test
    fun activeInactivityRemindsAfterFiveMinutesOnlyOnce() {
        assertNull(tracker.update(TimeStateEnum.START, false, 2_000L))
        assertNull(tracker.update(TimeStateEnum.START, false, 301_999L))
        assertEquals(
            RideReminderType.END_RIDE,
            tracker.update(TimeStateEnum.START, false, 302_000L),
        )
        assertNull(tracker.update(TimeStateEnum.START, false, 400_000L))
    }

    @Test
    fun movementResetsStationaryTimer() {
        assertNull(tracker.update(TimeStateEnum.RESUME, false, 0L))
        assertNull(tracker.update(TimeStateEnum.RESUME, false, 299_999L))
        assertNull(tracker.update(TimeStateEnum.RESUME, true, 300_000L))
        assertNull(tracker.update(TimeStateEnum.RESUME, false, 301_000L))
        assertEquals(
            RideReminderType.END_RIDE,
            tracker.update(TimeStateEnum.RESUME, false, 601_000L),
        )
    }

    @Test
    fun stoppingMovementResetsPausedTimer() {
        assertNull(tracker.update(TimeStateEnum.PAUSE, true, 0L))
        assertNull(tracker.update(TimeStateEnum.PAUSE, true, 29_999L))
        assertNull(tracker.update(TimeStateEnum.PAUSE, false, 30_000L))
        assertNull(tracker.update(TimeStateEnum.PAUSE, true, 31_000L))
        assertEquals(
            RideReminderType.CONTINUE_RIDE,
            tracker.update(TimeStateEnum.PAUSE, true, 61_000L),
        )
    }

    @Test
    fun inaccurateGpsSampleDoesNotChangeTimer() {
        assertNull(tracker.update(TimeStateEnum.PAUSE, true, 0L))
        assertNull(tracker.update(TimeStateEnum.PAUSE, null, 20_000L))
        assertEquals(
            RideReminderType.CONTINUE_RIDE,
            tracker.update(TimeStateEnum.PAUSE, true, 30_000L),
        )
    }

    @Test
    fun stateChangeStartsTheOtherTimerFromScratch() {
        assertNull(tracker.update(TimeStateEnum.PAUSE, true, 0L))
        assertNull(tracker.update(TimeStateEnum.START, false, 30_000L))
        assertNull(tracker.update(TimeStateEnum.START, false, 329_999L))
        assertEquals(
            RideReminderType.END_RIDE,
            tracker.update(TimeStateEnum.START, false, 330_000L),
        )
    }
}
