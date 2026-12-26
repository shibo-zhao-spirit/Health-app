package com.shibozhao.health.probe

import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TrainingDataTest {
    private val date = LocalDate.of(2024, 12, 3)
    private val leg = SetDraft(18, "82.55", "8", "2")
    private val abs = SetDraft(22, "25", "10", "1")
    private val draft = TrainingDraft(TrainingType.LEGS_ABS, date, listOf(leg, abs))

    @Test fun catalogKeepsServerIdsAndCombinesLegsWithAbs() {
        val exercises = parseExercises(JSONArray("""[
            {"id":18,"name":"腿举","bodyPart":"legs","equipmentType":"leg_press"},
            {"id":22,"name":"器械卷腹","bodyPart":"abs","equipmentType":"ab_crunch"},
            {"id":1,"name":"杠铃卧推","bodyPart":"push","equipmentType":"barbell"}
        ]"""))
        assertEquals(Exercise(18, "腿举", "legs", "leg_press"), exercises.first())
        assertEquals(listOf(18L, 22L), exercises.filter { it.bodyPart in draft.type.parts }.map { it.id })
        assertTrue(TrainingType.REST.parts.isEmpty())
    }

    @Test fun requestUsesOneGlobalSequenceAndTypedFieldsWithoutIdentity() {
        val warmup = leg.copy(weightKg = "40", warmup = true)
        val body = JSONObject(draft.copy(sets = listOf(warmup, leg, abs, leg)).toJson().toString())
        assertEquals(setOf("date", "type", "sets"), body.keys().asSequence().toSet())
        assertEquals("2024-12-03", body.getString("date"))
        assertEquals("legs_abs", body.getString("type"))
        val rows = body.getJSONArray("sets")
        assertEquals(listOf(1, 2, 3, 4), List(rows.length()) { rows.getJSONObject(it).getInt("setOrder") })
        assertEquals(listOf(18L, 18L, 22L, 18L), List(rows.length()) { rows.getJSONObject(it).getLong("exerciseId") })
        assertEquals(true, rows.getJSONObject(0).get("warmup"))
        val second = rows.getJSONObject(1)
        assertEquals(setOf("exerciseId", "setOrder", "weightKg", "reps", "rir", "warmup"),
            second.keys().asSequence().toSet())
        assertEquals("82.55", (second.get("weightKg") as Number).toString())
        assertEquals(8, second.get("reps"))
        assertEquals(2, second.get("rir"))
        assertEquals(false, second.get("warmup"))
    }

    @Test fun restOnlyAcceptsAnEmptyListAndMayBeSavedToday() {
        val rest = TrainingDraft(TrainingType.REST, trainingToday())
        val body = rest.toJson()
        assertEquals("rest", body.getString("type"))
        assertEquals(0, body.getJSONArray("sets").length())
        assertNotNull(rest.copy(sets = listOf(leg)).validationError())
        assertNotNull(draft.copy(sets = emptyList()).validationError())
        assertNotNull(rest.copy(date = trainingToday().plusDays(1)).validationError())
        assertNotNull(draft.copy(date = trainingToday().plusDays(1)).validationError())
    }

    @Test fun inclusiveLimitsAndDecimalWeightsAreValid() {
        val limits = listOf(SetDraft(18, "0", "1", "0"), SetDraft(22, "500.00", "100", "5"))
        assertNull(draft.copy(sets = limits).validationError())
        assertNull(draft.copy(sets = listOf(leg.copy(weightKg = "0.01"))).validationError())
    }

    @Test fun invalidOrIncompleteSecondSetPreventsTheWholeSubmission() {
        val invalid = listOf(leg.copy(exerciseId = 0), SetDraft(22)) +
            listOf("", "-1", "500.01", "2.001", "1e2", "NaN").map { leg.copy(weightKg = it) } +
            listOf("", "-1", "0", "101", "1.5").map { leg.copy(reps = it) } +
            listOf("", "-1", "6", "0.1").map { leg.copy(rir = it) }
        for (set in invalid) {
            val bad = draft.copy(sets = listOf(leg, set))
            assertTrue(set.toString(), bad.validationError()?.contains("第 2 组") == true)
            assertThrows(IllegalArgumentException::class.java) { bad.toJson() }
        }
    }

    @Test fun responseReordersSetsAndPreservesSessionMetadata() {
        val timed = draft.copy(startAt = "2024-12-03T18:00:00+08:00", endAt = "2024-12-03T19:00:00+08:00",
            notes = "训练记录", sets = listOf(leg.copy(warmup = true), abs))
        val response = timed.toJson().put("id", 42)
        val rows = response.getJSONArray("sets")
        response.put("sets", JSONArray().put(rows.getJSONObject(1)).put(rows.getJSONObject(0)))
        val recorded = parseSession(JSONObject(response.toString()))
        assertEquals(RecordedSession(42, timed), recorded)
        assertFalse(recorded.draft.toJson().has("id"))
    }

    @Test fun omittedAndNullMetadataStayAbsent() {
        val response = draft.toJson().put("id", 7).put("notes", JSONObject.NULL).put("startAt", JSONObject.NULL)
        val parsed = parseSession(response)
        assertEquals(RecordedSession(7, draft), parsed)
        assertFalse(parsed.draft.toJson().has("notes"))
    }
}
