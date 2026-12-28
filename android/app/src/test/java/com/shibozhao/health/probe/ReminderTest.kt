package com.shibozhao.health.probe

import java.time.LocalTime
import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class ReminderTest {
    private val morning = ZonedDateTime.of(2026, 12, 31, 7, 30, 0, 0, zone)
    private val target = morning.toInstant().toEpochMilli()
    private val plan = ReminderPlan()

    @Test fun schedulesNextShanghaiMorningIncludingYearBoundary() {
        assertEquals(morning, plan.next(morning.minusSeconds(1)))
        assertEquals(morning.plusDays(1), plan.next(morning))
        assertEquals(morning.plusHours(1), plan.copy(time = LocalTime.of(8, 30)).next(morning))
    }

    @Test fun skipsCheckedAndAlreadySentDays() {
        assertTrue(plan.due(morning.plusMinutes(3), target, "2026-12-30", null))
        assertFalse(plan.due(morning, target, "2026-12-31", null))
        assertFalse(plan.due(morning, target, null, "2026-12-31"))
    }

    @Test fun disablingOrChangingTimeInvalidatesQueuedReminder() {
        val disabled = plan.copy(enabled = false)
        assertNull(disabled.next(morning))
        assertFalse(disabled.due(morning, target, null, null))
        assertFalse(plan.copy(time = LocalTime.NOON).due(morning, target, null, null))
        assertFalse(plan.due(morning.plusDays(1), target, null, null))
    }
}
