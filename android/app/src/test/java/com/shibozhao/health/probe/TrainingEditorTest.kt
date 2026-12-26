package com.shibozhao.health.probe

import java.time.Instant
import java.time.LocalDate
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TrainingEditorTest {
    private val day = LocalDate.of(2024, 12, 3)
    private val row = SetDraft(18, "40", "12", "5", true)
    private val draft = TrainingDraft(TrainingType.LEGS_ABS, day, listOf(row, SetDraft(22, "20", "8", "2")))

    @Test fun insertCopyEditAndDeleteKeepTheOtherExercisesInOrder() {
        val editor = TrainingEditor(draft)
        editor.insertAfter(0, copy = false)
        assertEquals(SetDraft(18), editor.draft.sets[1])
        assertNull(editor.submission())
        assertTrue(editor.error.contains("第 2 组"))
        editor.remove(1)
        editor.insertAfter(0, copy = true)
        assertEquals(row, editor.draft.sets[1])
        editor.update(1, row.copy(weightKg = "80", warmup = false))
        editor.append(23)
        editor.remove(3)
        assertEquals(row, editor.draft.sets[0])
        val rows = editor.submission()!!.toJson().getJSONArray("sets")
        assertEquals(listOf(18L, 18L, 22L), List(3) { rows.getJSONObject(it).getLong("exerciseId") })
        assertEquals(listOf(1, 2, 3), List(3) { rows.getJSONObject(it).getInt("setOrder") })
        assertFalse(rows.getJSONObject(1).getBoolean("warmup"))
    }

    @Test fun failedSaveCanRetryTheSameSetsAndTimesEvenAcrossMidnight() {
        val editor = TrainingEditor(draft, Instant.parse("2024-12-03T15:51:11.123456789Z"))
        val pending = requireNotNull(editor.submission(Instant.parse("2024-12-03T16:15:01Z")))
        assertEquals("2024-12-03T15:51:11.123456Z", pending.startAt)
        assertEquals("2024-12-03T16:15:01Z", pending.endAt)
        assertEquals(day, pending.date)
        assertEquals(draft.sets, editor.draft.sets)
        assertEquals(pending.toJson().toString(), editor.submission()!!.toJson().toString())
        val restored = parseTrainingDraft(JSONObject(pending.toJson().toString()))
        assertEquals(pending, TrainingEditor(restored).submission())
    }

    @Test fun previousSetsAreSpecificToTheSelectedExercise() {
        assertEquals("上次无记录", exerciseReference(null, 18))
        assertEquals("上次无记录", exerciseReference(draft, 23))
        val ref = exerciseReference(draft.copy(sets = draft.sets + row.copy(weightKg = "100", warmup = false)), 18)
        assertTrue(ref.contains("40 kg × 12（热身）"))
        assertTrue(ref.contains("100 kg × 12"))
        assertFalse(ref.contains("20 kg"))
    }
}
