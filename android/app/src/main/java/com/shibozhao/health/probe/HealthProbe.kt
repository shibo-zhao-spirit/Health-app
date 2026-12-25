package com.shibozhao.health.probe

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.reflect.KClass

enum class Kind(val label: String, val type: KClass<out Record>) {
    STEPS("步数", StepsRecord::class),
    DISTANCE("距离", DistanceRecord::class),
    ACTIVE("活动消耗", ActiveCaloriesBurnedRecord::class),
    TOTAL("总消耗", TotalCaloriesBurnedRecord::class),
    HEART("心率", HeartRateRecord::class),
    SLEEP("睡眠", SleepSessionRecord::class);

    val permission = HealthPermission.getReadPermission(type)
}

val permissions = Kind.entries.map { it.permission }.toSet()

data class Row(val record: Record, val start: Instant, val end: Instant, val value: String) {
    val origin get() = record.metadata.dataOrigin.packageName
    val id get() = record.metadata.id
}

private fun Record.row() = when (this) {
    is StepsRecord -> Row(this, startTime, endTime, "count = $count 步")
    is DistanceRecord -> Row(this, startTime, endTime, "distance = ${distance.inMeters} m")
    is ActiveCaloriesBurnedRecord -> Row(this, startTime, endTime, "energy = ${energy.inKilocalories} kcal")
    is TotalCaloriesBurnedRecord -> Row(this, startTime, endTime, "energy = ${energy.inKilocalories} kcal")
    is HeartRateRecord -> Row(this, startTime, endTime, "samples = ${samples.size}")
    is SleepSessionRecord -> Row(this, startTime, endTime, "stages = ${stages.size}")
    else -> error("未支持的记录类型")
}

data class Section(
    val status: String,
    val rows: List<Row> = emptyList(),
    val index: IdIndex? = null,
)

data class DaySteps(val day: Window, val total: Long?, val error: String? = null)

data class Report(
    val range: Window,
    val sections: Map<Kind, Section>,
    val steps: List<DaySteps>,
    val heart: String,
    val nights: List<String>,
)

private fun Window.filter() = TimeRangeFilter.between(start, end)

fun Exception.description(): String {
    if (this is CancellationException) throw this
    return "${javaClass.simpleName} · ${message.orEmpty().take(240)}"
}

private suspend fun HealthConnectClient.section(
    kind: Kind,
    range: Window,
    allowed: Boolean,
    before: IdIndex?,
): Section {
    return try {
        if (!allowed) {
            // Explicit denial probe. Never render or retain a returned record.
            val page = readRecords(ReadRecordsRequest(kind.type, range.filter(), pageSize = 1))
            return Section("未授权 · readRecords 首页返回 ${page.records.size} 条（上限 1，内容已丢弃）")
        }
        val rows = mutableListOf<Row>()
        var token: String? = null
        do {
            currentCoroutineContext().ensureActive()
            val page = readRecords(ReadRecordsRequest(kind.type, range.filter(), pageToken = token))
            page.records.mapTo(rows) { it.row() }
            token = page.pageToken
        } while (!token.isNullOrEmpty())

        val index = rows.groupBy({ Key(it.origin, it.start) }, { it.id })
        val ids = before?.let { compareIds(it, index).summary() } ?: "首次读取，重读后比较 ID"
        val sources = rows.groupingBy { it.origin }.eachCount()
            .entries.joinToString("\n") { (pkg, n) -> "$pkg · $n 条" }
        Section(listOf("已授权 · ${rows.size} 条", sources, ids).filter { it.isNotEmpty() }.joinToString("\n"),
            rows, index)
    } catch (e: Exception) {
        val state = if (allowed) "已授权" else "未授权"
        Section("$state · readRecords 异常\n${e.description()}")
    }
}

private suspend fun HealthConnectClient.dailySteps(day: Window): DaySteps {
    if (day.start == day.end) return DaySteps(day, null)
    return try {
        val result = aggregate(AggregateRequest(setOf(StepsRecord.COUNT_TOTAL), day.filter()))
        DaySteps(day, result[StepsRecord.COUNT_TOTAL])
    } catch (e: Exception) {
        DaySteps(day, null, e.description())
    }
}

suspend fun HealthConnectClient.probe(
    granted: Set<String>,
    previous: Map<Kind, IdIndex>,
): Report {
    val days = sevenDays(Instant.now())
    val range = Window(days.last().start, days.first().end)
    val sections = Kind.entries.associateWith { kind ->
        section(kind, range, kind.permission in granted, previous[kind])
    }
    val steps = if (Kind.STEPS.permission in granted) days.map { dailySteps(it) } else emptyList()

    val heart = sections.getValue(Kind.HEART)
    val times = mutableMapOf<String, MutableList<Instant>>()
    for (row in heart.rows) {
        val list = times.getOrPut(row.origin) { mutableListOf() }
        for (sample in (row.record as HeartRateRecord).samples) {
            if (sample.time in range) list.add(sample.time)
        }
    }
    times.values.forEach { it.sort() }
    fun describe(window: Window): String = when {
        heart.index == null -> "心率不可读，无法判断"
        times.isEmpty() -> "无心率样本"
        else -> times.entries.joinToString("\n") { (pkg, samples) ->
            "$pkg\n${density(samples, window).summary()}"
        }
    }

    val nights = sections.getValue(Kind.SLEEP).rows.map { row ->
        val clipped = Window(maxOf(row.start, range.start), minOf(row.end, range.end))
        val stages = (row.record as SleepSessionRecord).stages
        val types = stages.groupingBy { it.stage }.eachCount().entries.joinToString { (code, n) ->
            "${stageName(code)} × $n"
        }
        "${row.origin}\n${row.start.atZone(zone).toLocalDateTime()} → ${row.end.atZone(zone).toLocalDateTime()}" +
            "\n${types.ifEmpty { "stages 为空" }}\n${describe(clipped)}"
    }
    return Report(range, sections, steps, describe(range), nights)
}

fun stageName(code: Int): String {
    val name = when (code) {
        SleepSessionRecord.STAGE_TYPE_UNKNOWN -> "UNKNOWN"
        SleepSessionRecord.STAGE_TYPE_AWAKE -> "AWAKE"
        SleepSessionRecord.STAGE_TYPE_SLEEPING -> "SLEEPING"
        SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> "OUT_OF_BED"
        SleepSessionRecord.STAGE_TYPE_LIGHT -> "LIGHT"
        SleepSessionRecord.STAGE_TYPE_DEEP -> "DEEP"
        SleepSessionRecord.STAGE_TYPE_REM -> "REM"
        SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED -> "AWAKE_IN_BED"
        else -> "未识别"
    }
    return "$code $name"
}
