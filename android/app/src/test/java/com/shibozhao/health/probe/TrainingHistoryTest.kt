package com.shibozhao.health.probe

import java.math.BigDecimal
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class TrainingHistoryTest {
    private val today = LocalDate.of(2024, 3, 1)
    private val work = SetDraft(18, "82.55", "8", "2")
    private val warmup = SetDraft(18, "40", "10", "5", warmup = true)

    private fun session(id: Long, date: LocalDate = today, start: String? = null) =
        RecordedSession(id, TrainingDraft(TrainingType.LEGS_ABS, date, listOf(work), startAt = start))

    @Test fun suggestionsStartAtPushAndFollowAllFourDays() {
        assertEquals(TrainingType.PUSH, suggestedType(null))
        assertEquals(TrainingType.PULL, suggestedType(TrainingType.PUSH))
        assertEquals(TrainingType.LEGS_ABS, suggestedType(TrainingType.PULL))
        assertEquals(TrainingType.REST, suggestedType(TrainingType.LEGS_ABS))
        assertEquals(TrainingType.PUSH, suggestedType(TrainingType.REST))
    }

    @Test fun includesTodayAndTwentyNinePreviousDatesEvenAcrossLeapDay() {
        assertEquals(LocalDate.of(2024, 2, 1), historyStart(today))
        val sessions = listOf(session(7, today.minusDays(30)), session(6, today.minusDays(29)),
            session(3), session(4, today.plusDays(1)), session(5, today.minusDays(1)))
        assertEquals(listOf(3L, 5L, 6L), trainingHistory(sessions, today).map { it.session.id })
        assertTrue(trainingHistory(emptyList(), today).isEmpty())
    }

    @Test fun sameDayUsesInstantsThenIdsAndUntimedSessionsComeLast() {
        val sessions = listOf(
            session(8), session(1, start = "2024-03-01T10:00:00Z"),
            session(4, start = "2024-03-01T17:30:00+08:00"), session(9),
            session(2, start = "2024-03-01T18:00:00+08:00"),
        )
        assertEquals(listOf(2L, 1L, 4L, 9L, 8L), trainingHistory(sessions, today).map { it.session.id })
    }

    @Test fun volumeAndCountExcludeWarmupsButDetailRetainsAllSets() {
        val sets = listOf(warmup, work, SetDraft(22, "25.01", "3", "1"), SetDraft(22, "0", "6", "0"))
        val session = RecordedSession(1, TrainingDraft(TrainingType.LEGS_ABS, today, sets))
        val summary = trainingHistory(listOf(session), today).single()
        assertEquals(3, summary.workingSets)
        assertEquals(BigDecimal("735.43"), summary.volumeKg)
        assertEquals(sets, summary.session.draft.sets)
    }

    @Test fun restAndWarmupOnlySessionsAreVisibleAtZeroVolume() {
        val rest = RecordedSession(1, TrainingDraft(TrainingType.REST, today))
        val light = RecordedSession(2, TrainingDraft(TrainingType.LEGS_ABS, today, listOf(warmup)))
        val rows = trainingHistory(listOf(rest, light), today)
        assertEquals(listOf(light, rest), rows.map { it.session })
        rows.forEach {
            assertEquals(0, it.workingSets)
            assertEquals("0", formatVolume(it.volumeKg))
        }
    }

    @Test fun volumeLabelsRemoveOnlyTrailingZerosAndNeverUseExponents() {
        assertEquals("12000", formatVolume(BigDecimal("12000.00")))
        assertEquals("1.2", formatVolume(BigDecimal("1.20")))
        assertEquals("0.01", formatVolume(BigDecimal("0.01")))
    }
}
