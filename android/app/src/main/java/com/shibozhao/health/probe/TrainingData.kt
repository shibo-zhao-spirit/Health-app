package com.shibozhao.health.probe

import java.math.BigDecimal
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject

fun trainingToday(): LocalDate = LocalDate.now(zone)

enum class TrainingType(val code: String, val label: String, val parts: List<String>) {
    PUSH("push", "推", listOf("push")),
    PULL("pull", "拉", listOf("pull")),
    LEGS_ABS("legs_abs", "腿腹", listOf("legs", "abs")),
    REST("rest", "休息", emptyList()),
}

data class Exercise(val id: Long, val name: String, val bodyPart: String, val equipmentType: String)

// 编辑期间保留原始文本，避免输入小数点或暂时清空字段时被转换成 0。
data class SetDraft(
    val exerciseId: Long,
    val weightKg: String = "",
    val reps: String = "",
    val rir: String = "",
    val warmup: Boolean = false,
)

private val weightFormat = Regex("""[0-9]+(?:\.[0-9]{1,2})?|\.[0-9]{1,2}""")
private val maxWeight = BigDecimal("500")
private fun String.integerIn(range: IntRange) =
    all { it in '0'..'9' } && toIntOrNull()?.let { it in range } == true

data class TrainingDraft(
    val type: TrainingType,
    val date: LocalDate,
    val sets: List<SetDraft> = emptyList(),
    val startAt: String? = null,
    val endAt: String? = null,
    val notes: String? = null,
) {
    fun validationError(): String? {
        if (date.year !in 1..9999 || date > trainingToday()) return "请填写今天或更早的训练日期"
        if (notes?.contains('\u0000') == true) return "备注包含无效字符"
        if (type == TrainingType.REST && sets.isNotEmpty()) return "休息日不能记录训练组"
        if (type != TrainingType.REST && sets.isEmpty()) return "请添加至少一组训练"
        sets.forEachIndexed { index, set ->
            val label = "第 ${index + 1} 组"
            if (set.exerciseId <= 0) return "$label 请选择动作"
            if (!weightFormat.matches(set.weightKg) || set.weightKg.toBigDecimal() > maxWeight) {
                return "$label 重量应为 0–500 kg，最多两位小数"
            }
            if (!set.reps.integerIn(1..100)) return "$label 次数应为 1–100 的整数"
            if (!set.rir.integerIn(0..5)) return "$label RIR 应为 0–5 的整数"
        }
        return null
    }

    fun toJson(): JSONObject {
        validationError()?.let { throw IllegalArgumentException(it) }
        val rows = sets.mapIndexed { index, set ->
            JSONObject().put("exerciseId", set.exerciseId).put("setOrder", index + 1)
                .put("weightKg", set.weightKg.toBigDecimal()).put("reps", set.reps.toInt())
                .put("rir", set.rir.toInt()).put("warmup", set.warmup)
        }
        return JSONObject().put("date", date.toString()).put("type", type.code)
            .put("sets", JSONArray(rows)).apply {
                startAt?.let { put("startAt", it) }
                endAt?.let { put("endAt", it) }
                notes?.let { put("notes", it) }
            }
    }
}

data class RecordedSession(val id: Long, val draft: TrainingDraft)

fun parseExercises(json: JSONArray): List<Exercise> = List(json.length()) { i ->
    val row = json.getJSONObject(i)
    Exercise(row.getLong("id"), row.getString("name"), row.getString("bodyPart"), row.getString("equipmentType"))
}

private fun JSONObject.optionalText(key: String): String? = if (isNull(key)) null else getString(key)

fun parseSession(json: JSONObject) = RecordedSession(json.getLong("id"), parseTrainingDraft(json))

fun parseTrainingDraft(json: JSONObject): TrainingDraft {
    val type = TrainingType.entries.single { it.code == json.getString("type") }
    val rows = json.getJSONArray("sets")
    val sets = List(rows.length()) { rows.getJSONObject(it) }.sortedBy { it.getInt("setOrder") }.map { row ->
        SetDraft(
            exerciseId = row.getLong("exerciseId"),
            weightKg = row.get("weightKg").toString().toBigDecimal().stripTrailingZeros().toPlainString(),
            reps = row.getInt("reps").toString(),
            rir = row.getInt("rir").toString(),
            warmup = row.getBoolean("warmup"),
        )
    }
    return TrainingDraft(type, LocalDate.parse(json.getString("date")), sets,
        json.optionalText("startAt"), json.optionalText("endAt"), json.optionalText("notes"))
}
