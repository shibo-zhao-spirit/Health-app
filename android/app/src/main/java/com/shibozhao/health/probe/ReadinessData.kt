package com.shibozhao.health.probe

import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

private val clockFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.CHINA).withZone(zone)
fun Instant.shanghaiTime(): String = clockFormat.format(this)

val sorePartLabels = linkedMapOf("none" to "无", "push" to "推", "pull" to "拉", "legs" to "腿", "abs" to "腹")

data class CheckinDraft(
    val fatigue: Int? = null, val soreParts: Set<String> = emptySet(), val soreness: Int? = null,
    val sleepQuality: Int? = null, val notes: String = "",
) {
    val complete get() = listOf(fatigue, soreness, sleepQuality).all { it != null && it in 1..5 } &&
        soreParts.isNotEmpty() && soreParts.all { it in sorePartLabels } &&
        ("none" !in soreParts || soreParts.size == 1) && notes.length <= 1000

    fun toggle(part: String): CheckinDraft {
        val parts = when {
            part in soreParts -> soreParts - part
            part == "none" -> setOf("none")
            else -> soreParts - "none" + part
        }
        return copy(soreParts = parts)
    }

    fun json(): JSONObject {
        require(complete)
        return JSONObject().put("fatigue", fatigue).put("soreParts", JSONArray(soreParts.toList()))
            .put("soreness", soreness).put("sleepQuality", sleepQuality).put("notes", notes)
    }
}

private val dimensionLabels = linkedMapOf(
    "checkin" to "主观打卡", "sleep" to "睡眠时长", "heart" to "夜间心率偏离",
    "training" to "近 48 小时训练负荷", "activity" to "昨日活动量",
)

enum class Tier(val label: String) {
    NORMAL("可正常训练"), REDUCE("建议减量"), REST("建议休息"), UNKNOWN("暂无法判断")
}

data class Dimension(val name: String, val score: Int?, val weight: Double, val explanation: String)
data class ReadinessSnapshot(
    val id: Long, val date: LocalDate, val tier: Tier, val score: Int?, val confidence: String,
    val dimensions: List<Dimension>, val missing: List<String>, val rules: List<String>, val suggestion: String?,
    val version: String, val inputUntil: Instant, val generatedAt: Instant,
) {
    val scoreText get() = score?.let { "$it 分" } ?: "暂无总分"
}

private fun JSONObject.strings(key: String) = getJSONArray(key).let { rows ->
    List(rows.length()) { rows.getString(it) }
}

fun parseReadiness(json: JSONObject): ReadinessSnapshot {
    val tier = Tier.valueOf(json.getString("tier"))
    val dimensions = json.getJSONObject("dimensions")
    return ReadinessSnapshot(
        json.getLong("id"), LocalDate.parse(json.getString("date")), tier,
        if (tier == Tier.UNKNOWN) null else json.getInt("score"),
        when (json.getString("confidence")) {
            "HIGH" -> "高"
            "MEDIUM" -> "中"
            else -> "低"
        },
        dimensionLabels.map { (key, label) ->
            val d = dimensions.getJSONObject(key)
            Dimension(label, if (d.isNull("score")) null else d.getInt("score"),
                d.getDouble("weight"), d.getString("explanation"))
        },
        json.strings("missing").map { dimensionLabels.getValue(it) }, json.strings("hardRules"),
        if (json.isNull("suggestion")) null else json.getString("suggestion"),
        json.getString("ruleVersion"), Instant.parse(json.getString("inputUntil")), Instant.parse(json.getString("generatedAt")),
    )
}

enum class CoverageStatus(val label: String) {
    AVAILABLE(""), UNSYNCED("未同步"), NO_PERMISSION("未授权"), EMPTY("无数据")
}

data class TodayMetric(val name: String, val value: String?, val status: CoverageStatus, val until: Instant?) {
    fun display(granted: Boolean?): String {
        val state = when {
            granted == false -> CoverageStatus.NO_PERMISSION
            granted == true && status == CoverageStatus.NO_PERMISSION -> CoverageStatus.UNSYNCED
            else -> status
        }
        return when {
            value == null -> state.label.ifEmpty { "无数据" }
            state != CoverageStatus.AVAILABLE -> "${state.label} · 上次记录 $value"
            else -> value
        }
    }
}

data class TodayData(
    val date: LocalDate, val asOf: Instant, val sleep: TodayMetric, val heart: TodayMetric, val steps: TodayMetric,
    val recent: String, val next: String, val checkin: CheckinDraft?, val snapshot: ReadinessSnapshot?,
    val aiEnabled: Boolean = false,
)

fun parseToday(json: JSONObject): TodayData {
    val overview = json.getJSONObject("overview")
    fun metric(name: String, key: String, value: String?): TodayMetric {
        val coverage = overview.getJSONObject(key)
        return TodayMetric(name, value, CoverageStatus.valueOf(coverage.getString("status")),
            if (coverage.isNull("until")) null else Instant.parse(coverage.getString("until")))
    }
    val sleep = if (overview.isNull("sleepSeconds")) null else overview.getLong("sleepSeconds").let {
        "${it / 3600} 小时 ${it / 60 % 60} 分钟"
    }
    val heart = if (overview.isNull("heart")) null else {
        val mean = String.format(Locale.CHINA, "%.1f 次/分", overview.getDouble("heart"))
        if (overview.isNull("deviationPercent")) "$mean · 个人基线不足"
        else String.format(Locale.CHINA, "%s · 基线 %.1f（%+.1f%%）", mean,
            overview.getDouble("baseline"), overview.getDouble("deviationPercent"))
    }
    val steps = if (overview.isNull("yesterdaySteps")) null else "${overview.getLong("yesterdaySteps")} 步"
    val latest = overview.optJSONObject("latestTraining")
    val type = latest?.let { row -> TrainingType.entries.single { it.code == row.getString("type") } }
    val checkin = json.optJSONObject("checkin")?.let {
        CheckinDraft(it.getInt("fatigue"), it.strings("soreParts").toSet(), it.getInt("soreness"),
            it.getInt("sleepQuality"), if (it.isNull("notes")) "" else it.getString("notes"))
    }
    val snapshot = json.optJSONObject("snapshot")?.let(::parseReadiness)
    val next = suggestedType(type)
    val advice = when {
        snapshot?.tier == Tier.REST -> "休息或大幅减量"
        checkin != null && next.parts.any { it in checkin.soreParts } ->
            snapshot?.suggestion ?: "避开酸痛部位"
        else -> next.label
    }
    return TodayData(
        LocalDate.parse(json.getString("date")), Instant.parse(json.getString("asOf")),
        metric("昨夜睡眠", "sleepCoverage", sleep), metric("夜间心率均值 · 01:00–06:00", "heartCoverage", heart),
        metric("昨日步数", "stepsCoverage", steps),
        if (type == null) "无数据" else "${latest.getString("date")} · ${type.label}",
        advice, checkin, snapshot, json.optBoolean("aiEnabled", false),
    )
}
