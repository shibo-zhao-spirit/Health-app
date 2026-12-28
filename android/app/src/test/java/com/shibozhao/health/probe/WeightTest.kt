package com.shibozhao.health.probe

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class WeightTest {
    private val today = LocalDate.of(2026, 1, 3)

    @Test fun countsOnlyRecordedDaysAcrossYearBoundary() {
        val summary = WeightSummary(today, mapOf(
            today to "67.5".toBigDecimal(), today.minusDays(6) to "68.0".toBigDecimal(),
            today.minusDays(7) to "68.5".toBigDecimal(), today.minusDays(13) to "69.0".toBigDecimal(),
            today.minusDays(14) to "99.0".toBigDecimal(),
        ))
        assertEquals(2, summary.count)
        assertEquals(2, summary.previousCount)
        assertEquals("67.8".toBigDecimal(), summary.average)
        assertEquals("-1.0".toBigDecimal(), summary.difference)
    }

    @Test fun missingWeekHasNeitherInventedMeanNorDelta() {
        assertNull(WeightSummary(today, emptyMap()).average)
        assertNull(WeightSummary(today, mapOf(today to 60.toBigDecimal())).difference)
        val priorOnly = WeightSummary(today, mapOf(today.minusDays(8) to 60.toBigDecimal()))
        assertNull(priorOnly.average)
        assertNull(priorOnly.difference)
    }

    @Test fun inputRangeIncludesBothEndpointsAndRejectsExtraPrecision() {
        assertEquals("30.0".toBigDecimal(), parseWeight("30"))
        assertEquals("200.0".toBigDecimal(), parseWeight("200.0"))
        listOf("29.9", "200.1", "62.51", "NaN", "").forEach { assertNull(parseWeight(it)) }
    }
}
