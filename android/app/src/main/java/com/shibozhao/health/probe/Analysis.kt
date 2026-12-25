package com.shibozhao.health.probe

import java.time.Duration
import java.time.Instant
import java.time.ZoneId

val zone: ZoneId = ZoneId.of("Asia/Shanghai")

data class Window(val start: Instant, val end: Instant) {
    operator fun contains(time: Instant) = time >= start && time < end
}

fun sevenDays(now: Instant): List<Window> {
    val today = now.atZone(zone).toLocalDate()
    return (0L..6L).map { offset ->
        val day = today.minusDays(offset)
        Window(day.atStartOfDay(zone).toInstant(), minOf(now, day.plusDays(1).atStartOfDay(zone).toInstant()))
    }
}

data class Key(val origin: String, val start: Instant)

data class IdComparison(
    val same: Int,
    val changed: Int,
    val ambiguous: Int,
    val onlyBefore: Int,
    val onlyNow: Int,
    val example: String?,
) {
    fun summary(): String {
        val result = when {
            changed > 0 -> "发现 ID 变化"
            same > 0 -> "可比项 ID 一致"
            else -> "无可比项"
        }
        return "$result · 相同 $same，变化 $changed，歧义或空 ID $ambiguous\n" +
            "仅上次 $onlyBefore，仅本次 $onlyNow" + (example?.let { "\n$it" } ?: "")
    }
}

// One index per record type. A corrected end time should not hide an ID change.
typealias IdIndex = Map<Key, List<String>>

fun compareIds(before: IdIndex, now: IdIndex): IdComparison {
    var same = 0
    var changed = 0
    var ambiguous = 0
    var onlyBefore = 0
    var example: String? = null
    for ((key, ids) in before) {
        val current = now[key]
        val old = ids.singleOrNull()
        val new = current?.singleOrNull()
        when {
            current == null -> onlyBefore++
            old.isNullOrBlank() || new.isNullOrBlank() -> ambiguous++
            old == new -> same++
            else -> {
                changed++
                if (example == null) example = "${key.origin} ${key.start}\n$old → $new"
            }
        }
    }
    return IdComparison(same, changed, ambiguous, onlyBefore, now.keys.count { it !in before }, example)
}

data class Density(val count: Int, val duplicates: Int, val intervalsMs: LongArray) {
    fun summary(): String {
        if (count == 0) return "无样本"
        val info = "$count 个样本，重复时间戳 $duplicates 个"
        if (intervalsMs.isEmpty()) return "$info，无法计算间隔"
        val middle = intervalsMs.size / 2
        val median = (intervalsMs[middle] + intervalsMs[(intervalsMs.size - 1) / 2]) / 2.0
        return "$info\n最短 / 中位 / 最长间隔 (秒)  " +
            "${intervalsMs.first() / 1000.0} / ${median / 1000.0} / ${intervalsMs.last() / 1000.0}"
    }
}

// Input is sorted within a single dataOrigin, across all record boundaries.
fun density(sorted: List<Instant>, window: Window): Density {
    var previous: Instant? = null
    var count = 0
    var duplicates = 0
    val gaps = mutableListOf<Long>()
    for (time in sorted) {
        if (time < window.start) continue
        if (time >= window.end) break
        count++
        if (time == previous) {
            duplicates++
        } else {
            if (previous != null) gaps += Duration.between(previous, time).toMillis()
            previous = time
        }
    }
    return Density(count, duplicates, gaps.toLongArray().apply { sort() })
}

fun compareSteps(total: Long?, entered: String): String {
    if (total == null) return "无聚合值，无法比较"
    if (entered.isBlank()) return "待填 Gadgetbridge 同日步数"
    val reference = entered.toLongOrNull()?.takeIf { it >= 0 } ?: return "请输入非负整数"
    return if (total == reference) "一致" else "不一致，HC − Gadgetbridge = ${total - reference}"
}
