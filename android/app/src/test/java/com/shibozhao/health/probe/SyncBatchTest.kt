package com.shibozhao.health.probe

import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SyncBatchTest {
    private val now = Instant.parse("2026-12-24T23:00:00.123456789Z")
    private val days = sevenDays(now.wireTime())
    private val today = days.first()
    private val start = today.start

    private fun fixture(day: Window = today) = DayData(
        day, Reading(6543L), Reading(5000.25), Reading(263.5), Reading(500.75),
        Reading(mapOf(day.start to 66L, day.start.plusSeconds(60) to 71L)),
        Reading(listOf(Night("hc-id", day.start.minusSeconds(3600), day.start.plusSeconds(3600),
            600, 3000, 3600, null))),
    )

    private fun scopes(day: DayData): Map<String, JSONObject> {
        val batch = buildBatch(listOf(day), "device") { 0 }
        val array = JSONObject(String(batch.bytes)).getJSONArray("scopes")
        return (0 until array.length()).map { array.getJSONObject(it) }.associateBy { it.getString("metric") }
    }

    @Test fun sevenDaysMatchContractWithNewIdAndScopedRevisions() {
        val key = ScopeKey("2026-12-25", "steps")
        val data = days.map { fixture(it) }
        val batch = buildBatch(data, "device") { if (it == key) 17 else 0 }
        val body = JSONObject(String(batch.bytes))
        assertEquals(GADGETBRIDGE, body.getString("source"))
        assertEquals("Asia/Shanghai", body.getString("timezone"))
        assertEquals("2026-12-24T23:00:00.123456Z", body.getString("windowEnd"))
        assertEquals(56, batch.counts.size)
        assertEquals(17, body.getJSONArray("scopes").getJSONObject(0).getInt("baseRevision"))
        assertEquals(0, body.getJSONArray("scopes").getJSONObject(8).getInt("baseRevision"))
        assertNotEquals(batch.id, buildBatch(data, "device") { 0 }.id)
        val restored = restoreBatch(batch.bytes.copyOf())
        assertEquals(batch.id, restored.id)
        assertEquals(batch.counts, restored.counts)
        assertArrayEquals(batch.bytes, restored.bytes)
    }

    @Test fun duplicateSampleKeepsLastAndFeedsAggregates() {
        val times = sequenceOf(
            HeartRateRecord.Sample(start.minusSeconds(1), 88),
            HeartRateRecord.Sample(start, 99),
            HeartRateRecord.Sample(start.plusSeconds(60), 63),
            HeartRateRecord.Sample(start, 57),
            HeartRateRecord.Sample(today.end, 101),
        )
        val heart = uniqueSamples(times, today)
        val result = scopes(fixture().copy(heart = Reading(heart)))
        val samples = result.getValue("heart_rate_sample").getJSONArray("records")
        assertEquals(2, samples.length())
        assertEquals(57, samples.getJSONObject(0).getInt("bpm"))
        assertEquals(60, result.getValue("hr_avg").getJSONArray("records").getJSONObject(0).getInt("value"))
        assertEquals(63, result.getValue("hr_max").getJSONArray("records").getJSONObject(0).getInt("value"))
    }

    @Test fun sleepKeepsMetadataIdAndStartBeforeMidnightWithUnknownRem() {
        val stages = listOf(
            SleepSessionRecord.Stage(start, start.plusSeconds(20), SleepSessionRecord.STAGE_TYPE_LIGHT),
            SleepSessionRecord.Stage(start.plusSeconds(30), start.plusSeconds(90), SleepSessionRecord.STAGE_TYPE_LIGHT),
        )
        assertEquals(80L, stageSeconds(stages, SleepSessionRecord.STAGE_TYPE_LIGHT))
        assertNull(stageSeconds(stages, SleepSessionRecord.STAGE_TYPE_REM))
        val sleep = scopes(fixture()).getValue("sleep_session")
        assertEquals("2026-12-25", sleep.getString("date"))
        val row = sleep.getJSONArray("records").getJSONObject(0)
        assertEquals("hc-id", row.getString("recordKey"))
        assertEquals(start.minusSeconds(3600), Instant.parse(row.getString("startAt")))
        assertTrue(row.has("remSeconds") && row.isNull("remSeconds"))
    }

    @Test fun missingBasalOrPartialPagesNeverInventRecords() {
        val data = fixture()
        val total = scopes(data).getValue("total_kcal").getJSONArray("records").getJSONObject(0)
        assertEquals(764.25, total.getDouble("value"), 0.0)
        val result = scopes(data.copy(basal = Reading(null), steps = Reading(null),
            sleep = Reading(null, ReadStatus.READ_FAILED), heart = Reading(null, ReadStatus.NO_PERMISSION)))
        for (metric in listOf("hr_avg", "hr_max", "heart_rate_sample", "sleep_session", "total_kcal")) {
            val row = result.getValue(metric)
            assertTrue(row.has("dataUntil") && row.isNull("dataUntil"))
            assertEquals(0, row.getJSONArray("records").length())
            val expected = when (metric) {
                "total_kcal" -> "PARTIAL"
                "sleep_session" -> "READ_FAILED"
                else -> "NO_PERMISSION"
            }
            assertEquals(expected, row.getString("readStatus"))
        }
        assertEquals("EMPTY", result.getValue("steps").getString("readStatus"))
        assertFalse(result.getValue("steps").isNull("dataUntil"))
        assertEquals("SUCCESS", result.getValue("distance").getString("readStatus"))
        assertEquals(ReadStatus.NO_PERMISSION, totalEnergy(data.active, Reading(null, ReadStatus.NO_PERMISSION)).status)
    }

    @Test fun badSleepIdDoesNotInvalidateOtherScopes() {
        val invalid = fixture().sleep.value!!.single().copy(id = "")
        val result = scopes(fixture().copy(sleep = Reading(listOf(invalid))))
        assertEquals("PARTIAL", result.getValue("sleep_session").getString("readStatus"))
        assertEquals("SUCCESS", result.getValue("steps").getString("readStatus"))
    }

    @Test fun replayChecksOnlyPermissionsForNonEmptyRecords() {
        val batch = buildBatch(listOf(fixture()), "device") { 0 }
        val withoutHeart = syncTypes.filterValues { it != "心率" }.keys
        assertTrue(canReplay(batch, syncTypes.keys))
        assertFalse(canReplay(batch, withoutHeart))
        assertFalse(canReplay(batch, syncTypes.filterValues { it != "基础代谢" }.keys))
        val denied = fixture().copy(heart = Reading(null, ReadStatus.NO_PERMISSION))
        assertTrue(canReplay(buildBatch(listOf(denied), "device") { 0 }, withoutHeart))
    }
}
