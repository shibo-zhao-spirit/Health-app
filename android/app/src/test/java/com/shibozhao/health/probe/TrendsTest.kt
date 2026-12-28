package com.shibozhao.health.probe

import java.time.LocalDate
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class TrendsTest {
    private val sunday = LocalDate.parse("2027-01-03")
    private fun days(end: LocalDate) = List(14) { i ->
        TrendDay(end.minusDays(13L - i), 7 * 3600L, 60.0, 1200, 1, "12.50".toBigDecimal(), Tier.NORMAL)
    }

    @Test fun protectedTrendsRequestReadsDecimalsAndLatestTier() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""[
                {"date":"2027-01-03","sleepSeconds":25000,"heart":59.5,"steps":4500,
                 "sessions":2,"volumeKg":805.25,"tier":"REDUCE"}
            ]"""))
            val api = SyncApi(server.url("/").toString().replace("localhost", "127.0.0.1"))
            val day = api.trends(Tokens("valid", "refresh")) { fail() }.last()
            val request = server.takeRequest()
            assertEquals("/api/v1/trends", request.path)
            assertEquals("Bearer valid", request.getHeader("Authorization"))
            assertEquals("805.25".toBigDecimal(), day.volumeKg)
            assertEquals(Tier.REDUCE, day.tier)
            assertEquals(2, day.sessions)
        }
    }

    @Test fun missingDaysStayNullAndRealZeroSurvives() {
        val values = parseTrends(JSONArray("""[
            {"date":"2027-01-01","steps":0,"heart":61.25,"volumeKg":0,"sessions":0},
            {"date":"2027-01-03","steps":500,"sleepSeconds":null,"tier":"UNKNOWN"}
        ]"""))
        assertEquals(14, values.size)
        assertEquals(0L, values[11].steps)
        assertEquals(61.25, values[11].heart)
        assertEquals(TrendDay(sunday.minusDays(1)), values[12])
        assertNull(values.last().sleepSeconds)
        assertNull(values.last().volumeKg)
        assertEquals(Tier.UNKNOWN, values.last().tier)
    }

    @Test fun sundayUsesTwoWholeWeeksAndCountsRestWithoutInventingTraining() {
        val days = days(sunday).toMutableList()
        days[13] = days.last().copy(sessions = 0, volumeKg = "0.00".toBigDecimal(),
            sleepSeconds = 8 * 3600L, tier = Tier.REST)
        val report = WeekComparison(days)
        assertEquals(429, report.current.meanMinutes)
        assertEquals(420, report.previous.meanMinutes)
        assertEquals(6, report.current.sessions)
        assertEquals("75.00".toBigDecimal(), report.current.volume)
        assertEquals(mapOf(Tier.NORMAL to 6, Tier.REST to 1), report.current.tiers)
        assertTrue(report.summary().contains("少 1 次"))
    }

    @Test fun mondayComparesOnlyPreviousMondayAcrossYearBoundary() {
        val rows = days(sunday.plusDays(1)).toMutableList()
        rows[6] = rows[6].copy(sessions = 2)
        val report = WeekComparison(rows)
        assertEquals(1, report.current.days.size)
        assertEquals(LocalDate.parse("2026-12-28"), report.previous.days.first().date)
        assertEquals(8, report.previous.sessions)
        assertTrue(report.summary().contains("少 1 次"))
    }

    @Test fun incompleteDatesAreCountedOnceNoConclusionOrZeroTotals() {
        val rows = days(sunday).toMutableList()
        rows[2] = rows[2].copy(tier = Tier.UNKNOWN)
        for (i in 7..13) rows[i] = TrendDay(rows[i].date)
        val report = WeekComparison(rows)
        assertEquals(7, report.current.missing)
        assertNull(report.current.meanMinutes)
        assertNull(report.current.sessions)
        assertNull(report.current.volume)
        assertEquals("两周同期还差 8 天完整记录，暂不比较。", report.summary())
    }
}
