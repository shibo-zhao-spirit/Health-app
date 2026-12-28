package com.shibozhao.health.probe

import java.math.BigDecimal
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToInt
import org.json.JSONArray

data class TrendDay(
    val date: LocalDate,
    val sleepSeconds: Long? = null,
    val heart: Double? = null,
    val steps: Long? = null,
    val sessions: Int? = null,
    val volumeKg: BigDecimal? = null,
    val tier: Tier? = null,
) {
    val incomplete get() = sleepSeconds == null || sessions == null || volumeKg == null ||
        tier == null || tier == Tier.UNKNOWN
}

fun parseTrends(rows: JSONArray): List<TrendDay> {
    val records = List(rows.length()) { i ->
        val row = rows.getJSONObject(i)
        TrendDay(
            LocalDate.parse(row.getString("date")),
            if (row.isNull("sleepSeconds")) null else row.getLong("sleepSeconds"),
            if (row.isNull("heart")) null else row.getDouble("heart"),
            if (row.isNull("steps")) null else row.getLong("steps"),
            if (row.isNull("sessions")) null else row.getInt("sessions"),
            if (row.isNull("volumeKg")) null else row.get("volumeKg").toString().toBigDecimal(),
            if (row.isNull("tier")) null else Tier.valueOf(row.getString("tier")),
        )
    }.associateBy { it.date }
    require(records.size == rows.length())
    val today = records.keys.maxOrNull() ?: trainingToday()
    return List(14) { i ->
        val date = today.minusDays(13L - i)
        records[date] ?: TrendDay(date)
    }
}

data class Week(val days: List<TrendDay>) {
    private val sleep = days.mapNotNull { it.sleepSeconds }
    val meanMinutes = sleep.takeIf { it.isNotEmpty() }?.let { (it.average() / 60).roundToInt() }
    val sessions = days.mapNotNull { it.sessions }.takeIf { it.isNotEmpty() }?.sum()
    val volume = days.mapNotNull { it.volumeKg }.reduceOrNull(BigDecimal::add)
    val tiers = days.mapNotNull { it.tier }.groupingBy { it }.eachCount()
    val missing = days.count { it.incomplete }
}

class WeekComparison(days: List<TrendDay>) {
    init {
        require(days.size == 14 && days.zipWithNext().all { (a, b) -> a.date.plusDays(1) == b.date })
    }

    private val elapsed = days.last().date.dayOfWeek.value
    val current = Week(days.takeLast(elapsed))
    val previous = Week(days.dropLast(elapsed).takeLast(7))

    fun summary(): String {
        val matched = Week(previous.days.take(elapsed))
        val missing = current.missing + matched.missing
        if (missing > 0) return "两周同期还差 $missing 天完整记录，暂不比较。"
        val minutes = current.meanMinutes!! - matched.meanMinutes!!
        val sessions = current.sessions!! - matched.sessions!!
        fun change(value: Int, unit: String) = when {
            value == 0 -> "持平"
            value > 0 -> "多 $value $unit"
            else -> "少 ${abs(value)} $unit"
        }
        return "与上周前 $elapsed 天相比，本周平均睡眠${change(minutes, "分钟")}，训练${change(sessions, "次")}。"
    }
}
