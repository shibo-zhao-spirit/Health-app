package com.shibozhao.health.probe

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class AnalysisTest {
    private val zero = Instant.parse("2026-12-23T16:00:00Z")

    @Test fun windowUsesShanghaiMidnightAndStopsAtReadTime() {
        val now = Instant.parse("2026-12-24T21:11:00Z")
        val days = sevenDays(now)
        assertEquals(7, days.size)
        assertEquals(now, days.first().end)
        assertEquals(Instant.parse("2026-12-18T16:00:00Z"), days.last().start)
        days.zipWithNext().forEach { (later, earlier) -> assertEquals(later.start, earlier.end) }
    }

    @Test fun sleepIntervalIsHalfOpenAndDuplicatesDoNotSkewGaps() {
        val times = listOf(-3L, 0, 15, 15, 75, 90).map { zero.plusSeconds(it) }
        val stats = density(times, Window(zero, zero.plusSeconds(90)))
        assertEquals(4, stats.count)
        assertEquals(1, stats.duplicates)
        assertArrayEquals(longArrayOf(15000, 60000), stats.intervalsMs)
        assertTrue(stats.summary().contains("37.5"))
    }

    @Test fun missingAndIsolatedSamplesDoNotImplyZeroSecondIntervals() {
        val window = Window(zero, zero.plusSeconds(1))
        assertEquals(0, density(emptyList(), window).count)
        val isolated = density(listOf(zero), window)
        assertEquals(1, isolated.count)
        assertTrue(isolated.intervalsMs.isEmpty())
    }

    @Test fun compareOnlyUniqueKeysOfSameOriginWithNonblankIds() {
        val old = mapOf(
            Key("a", zero) to listOf("a1"),
            Key("b", zero) to listOf("b1"),
            Key("c", zero) to listOf("c1", "c2"),
            Key("d", zero) to listOf(""),
            Key("e", zero) to listOf("e1"),
        )
        val current = mapOf(
            Key("a", zero) to listOf("a1"),
            Key("b", zero) to listOf("b2"),
            Key("c", zero) to listOf("c2"),
            Key("d", zero) to listOf(""),
            Key("e", zero.plusSeconds(1)) to listOf("e1"),
        )
        val result = compareIds(old, current)
        assertEquals(1, result.same)
        assertEquals(1, result.changed)
        assertEquals(2, result.ambiguous)
        assertEquals(1, result.onlyBefore)
        assertEquals(1, result.onlyNow)
        assertTrue(result.example!!.contains("b1 → b2"))
    }

    @Test fun stepComparisonRequiresBothValuesAndPreservesDifferenceSign() {
        assertTrue(compareSteps(null, "0").contains("无法比较"))
        assertTrue(compareSteps(0, "").contains("待填"))
        assertTrue(compareSteps(0, "-1").contains("非负"))
        assertEquals("一致", compareSteps(0, "0"))
        assertTrue(compareSteps(100, "143").endsWith("-43"))
    }
}
