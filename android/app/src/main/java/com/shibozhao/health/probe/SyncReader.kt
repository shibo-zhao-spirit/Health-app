package com.shibozhao.health.probe

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Duration
import java.time.Instant
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

val syncTypes = linkedMapOf(
    StepsRecord::class to "步数",
    DistanceRecord::class to "距离",
    ActiveCaloriesBurnedRecord::class to "活动消耗",
    BasalMetabolicRateRecord::class to "基础代谢",
    HeartRateRecord::class to "心率",
    SleepSessionRecord::class to "睡眠",
).mapKeys { HealthPermission.getReadPermission(it.key) }

private val origin = setOf(DataOrigin(GADGETBRIDGE))

fun canReplay(batch: Batch, granted: Set<String>): Boolean {
    fun has(type: KClass<out Record>) = HealthPermission.getReadPermission(type) in granted
    return batch.counts.all { (key, count) ->
        count == 0 || when (key.metric) {
            "steps" -> has(StepsRecord::class)
            "distance" -> has(DistanceRecord::class)
            "active_kcal" -> has(ActiveCaloriesBurnedRecord::class)
            "total_kcal" -> has(ActiveCaloriesBurnedRecord::class) && has(BasalMetabolicRateRecord::class)
            "hr_avg", "hr_max", "heart_rate_sample" -> has(HeartRateRecord::class)
            "sleep_session" -> has(SleepSessionRecord::class)
            else -> false
        }
    }
}

private suspend fun <T> readMetric(allowed: Boolean, block: suspend () -> T?): Reading<T> {
    if (!allowed) return Reading(null, ReadStatus.NO_PERMISSION)
    currentCoroutineContext().ensureActive()
    return try {
        Reading(block())
    } catch (e: CancellationException) {
        throw e
    } catch (_: SecurityException) {
        Reading(null, ReadStatus.NO_PERMISSION)
    } catch (_: Exception) {
        // A failed page invalidates the collection. Never replace a window with a prefix.
        Reading(null, ReadStatus.READ_FAILED)
    }
}

private suspend fun <T : Record> HealthConnectClient.records(type: KClass<T>, window: Window): List<T> {
    val records = mutableListOf<T>()
    var token: String? = null
    do {
        currentCoroutineContext().ensureActive()
        val page = readRecords(ReadRecordsRequest(type, TimeRangeFilter.between(window.start, window.end),
            dataOriginFilter = origin, pageToken = token))
        page.records.filterTo(records) { it.metadata.dataOrigin.packageName == GADGETBRIDGE }
        token = page.pageToken
    } while (!token.isNullOrEmpty())
    return records
}

private suspend fun <T : Any> HealthConnectClient.total(day: Window, metric: AggregateMetric<T>): T? {
    val result = aggregate(AggregateRequest(setOf(metric),
        TimeRangeFilter.between(day.start, day.end), dataOriginFilter = origin))
    if (result.dataOrigins.any { it.packageName != GADGETBRIDGE }) return null
    return result[metric]
}

fun uniqueSamples(samples: Sequence<HeartRateRecord.Sample>, window: Window): Map<Instant, Long> {
    val unique = sortedMapOf<Instant, Long>()
    for (sample in samples) {
        val key = sample.time.wireTime()
        if (key in window) unique[key] = sample.beatsPerMinute
    }
    return unique
}

fun stageSeconds(stages: List<SleepSessionRecord.Stage>, type: Int): Long? =
    stages.filter { it.stage == type }.takeIf { it.isNotEmpty() }
        ?.sumOf { Duration.between(it.startTime, it.endTime).toMillis() }?.div(1000)

private fun SleepSessionRecord.night() = Night(
    metadata.id, startTime, endTime,
    stageSeconds(stages, SleepSessionRecord.STAGE_TYPE_AWAKE),
    stageSeconds(stages, SleepSessionRecord.STAGE_TYPE_LIGHT),
    stageSeconds(stages, SleepSessionRecord.STAGE_TYPE_DEEP),
    stageSeconds(stages, SleepSessionRecord.STAGE_TYPE_REM),
)

private fun <T, R> Reading<T>.forDay(transform: (T) -> R): Reading<R> =
    Reading(value?.let(transform), status)

suspend fun HealthConnectClient.readSyncDays(): List<DayData> {
    val granted = permissionController.getGrantedPermissions()
    fun allowed(type: KClass<out Record>) = HealthPermission.getReadPermission(type) in granted
    val days = sevenDays(Instant.now().wireTime()).filter { it.start < it.end }
    val range = Window(days.last().start, days.first().end)
    // Include sessions starting the previous night, then assign by endAt only.
    val padded = Window(range.start.minus(Duration.ofDays(1)), range.end)
    val sleep = readMetric(allowed(SleepSessionRecord::class)) {
        records(SleepSessionRecord::class, padded).filter { it.endTime in range }.map { it.night() }
    }
    val heart = readMetric(allowed(HeartRateRecord::class)) {
        val series = records(HeartRateRecord::class, padded)
        uniqueSamples(series.asSequence().flatMap { it.samples.asSequence() }, range)
    }
    val bmr = readMetric(allowed(BasalMetabolicRateRecord::class)) {
        records(BasalMetabolicRateRecord::class, range)
    }
    val data = days.map { day ->
        val steps = readMetric(allowed(StepsRecord::class)) { total(day, StepsRecord.COUNT_TOTAL) }
        val distance = readMetric(allowed(DistanceRecord::class)) {
            total(day, DistanceRecord.DISTANCE_TOTAL)?.inMeters
        }
        val active = readMetric(allowed(ActiveCaloriesBurnedRecord::class)) {
            total(day, ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL)?.inKilocalories
        }
        // Only accept a provider total backed by this day's actual Gadgetbridge BMR.
        // A rate in kcal/day is not a full day's energy for a partial window.
        val basal: Reading<Double> = when {
            bmr.value == null -> Reading(null, bmr.status)
            bmr.value.none { it.time in day && it.basalMetabolicRate.inWatts > 0 } -> Reading(null)
            else -> readMetric(true) {
                total(day, BasalMetabolicRateRecord.BASAL_CALORIES_TOTAL)?.inKilocalories
                    ?.takeIf { it.isFinite() && it > 0 }
            }
        }
        DayData(day, steps, distance, active, basal,
            heart.forDay { samples -> samples.filterKeys { it in day } },
            sleep.forDay { nights -> nights.filter { it.end in day } })
    }
    val current = permissionController.getGrantedPermissions()
    return data.map { day ->
        fun <T> Reading<T>.checkPermission(type: KClass<out Record>): Reading<T> =
            if (HealthPermission.getReadPermission(type) in current) this else Reading(null, ReadStatus.NO_PERMISSION)
        day.copy(
            steps = day.steps.checkPermission(StepsRecord::class),
            distance = day.distance.checkPermission(DistanceRecord::class),
            active = day.active.checkPermission(ActiveCaloriesBurnedRecord::class),
            basal = day.basal.checkPermission(BasalMetabolicRateRecord::class),
            heart = day.heart.checkPermission(HeartRateRecord::class),
            sleep = day.sleep.checkPermission(SleepSessionRecord::class),
        )
    }
}
