package com.shibozhao.health.probe

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

const val GADGETBRIDGE = "nodomain.freeyourgadget.gadgetbridge"

enum class ReadStatus { SUCCESS, EMPTY, NO_PERMISSION, READ_FAILED, PARTIAL }

data class Reading<T>(val value: T?, val status: ReadStatus = if (value == null) ReadStatus.EMPTY else ReadStatus.SUCCESS)

data class Night(
    val id: String, val start: Instant, val end: Instant,
    val awake: Long?, val light: Long?, val deep: Long?, val rem: Long?,
)

data class DayData(
    val day: Window,
    val steps: Reading<Long>,
    val distance: Reading<Double>,
    val active: Reading<Double>,
    val basal: Reading<Double>,
    val heart: Reading<Map<Instant, Long>>,
    val sleep: Reading<List<Night>>,
)

fun Instant.wireTime(): Instant = truncatedTo(ChronoUnit.MICROS)
data class ScopeKey(val date: String, val metric: String)
data class Batch(val id: String, val bytes: ByteArray, val counts: Map<ScopeKey, Int>)

fun totalEnergy(active: Reading<Double>, basal: Reading<Double>): Reading<Double> {
    if (active.status == ReadStatus.NO_PERMISSION || basal.status == ReadStatus.NO_PERMISSION) {
        return Reading(null, ReadStatus.NO_PERMISSION)
    }
    if (basal.value == null || active.value == null) return Reading(null, ReadStatus.PARTIAL)
    return Reading(active.value + basal.value)
}

private fun Night.json() = JSONObject()
    .put("recordKey", id)
    .put("startAt", start.wireTime().toString())
    .put("endAt", end.wireTime().toString())
    .put("awakeSeconds", awake ?: JSONObject.NULL)
    .put("lightSeconds", light ?: JSONObject.NULL)
    .put("deepSeconds", deep ?: JSONObject.NULL)
    .put("remSeconds", rem ?: JSONObject.NULL)

fun buildBatch(days: List<DayData>, deviceId: String, revision: (ScopeKey) -> Long): Batch {
    val scopes = JSONArray()
    val counts = mutableMapOf<ScopeKey, Int>()
    for (data in days) {
        val date = data.day.start.atZone(zone).toLocalDate().toString()
        fun append(metric: String, status: ReadStatus, records: JSONArray = JSONArray()) {
            val key = ScopeKey(date, metric)
            check(counts.put(key, records.length()) == null)
            val complete = status == ReadStatus.SUCCESS || status == ReadStatus.EMPTY
            scopes.put(JSONObject()
                .put("date", date).put("metric", metric)
                .put("readStatus", status.name).put("baseRevision", revision(key))
                .put("dataUntil", if (complete) data.day.end.wireTime().toString() else JSONObject.NULL)
                .put("records", records))
        }
        fun daily(metric: String, unit: String, reading: Reading<out Number>) {
            val value = reading.value
            when {
                value == null -> append(metric, reading.status)
                !value.toDouble().isFinite() || value.toDouble() < 0 -> append(metric, ReadStatus.PARTIAL)
                else -> append(metric, ReadStatus.SUCCESS,
                    JSONArray().put(JSONObject().put("value", value).put("unit", unit)))
            }
        }
        daily("steps", "count", data.steps)
        daily("distance", "m", data.distance)
        daily("active_kcal", "kcal", data.active)
        daily("total_kcal", "kcal", totalEnergy(data.active, data.basal))

        val samples = data.heart.value.orEmpty()
        val heartStatus = when {
            samples.isEmpty() && data.heart.value != null -> ReadStatus.EMPTY
            samples.any { (t, bpm) -> t !in data.day || bpm !in 1L..Int.MAX_VALUE } -> ReadStatus.PARTIAL
            else -> data.heart.status
        }
        if (heartStatus != ReadStatus.SUCCESS) {
            for (metric in listOf("hr_avg", "hr_max", "heart_rate_sample")) append(metric, heartStatus)
        } else {
            daily("hr_avg", "bpm", Reading(samples.values.average()))
            daily("hr_max", "bpm", Reading(samples.values.max()))
            val records = JSONArray()
            samples.forEach { (time, bpm) ->
                records.put(JSONObject().put("sampleAt", time.toString()).put("bpm", bpm))
            }
            append("heart_rate_sample", ReadStatus.SUCCESS, records)
        }

        val nights = data.sleep.value
        val ids = mutableSetOf<String>()
        when {
            nights == null -> append("sleep_session", data.sleep.status)
            nights.isEmpty() -> append("sleep_session", ReadStatus.EMPTY)
            nights.any { it.id.isBlank() || !ids.add(it.id) || it.end !in data.day ||
                it.start.wireTime() >= it.end.wireTime() } -> append("sleep_session", ReadStatus.PARTIAL)
            else -> append("sleep_session", ReadStatus.SUCCESS, JSONArray(nights.map { it.json() }))
        }
    }
    val id = UUID.randomUUID().toString()
    val json = JSONObject()
        .put("batchId", id).put("source", GADGETBRIDGE).put("deviceId", deviceId)
        .put("windowStart", days.minOf { it.day.start }.wireTime().toString())
        .put("windowEnd", days.maxOf { it.day.end }.wireTime().toString())
        .put("timezone", zone.id).put("readAt", Instant.now().wireTime().toString())
        .put("schemaVersion", 1).put("scopes", scopes)
    return Batch(id, json.toString().toByteArray(Charsets.UTF_8), counts)
}

private fun JSONObject.key() = ScopeKey(getString("date"), getString("metric"))

fun restoreBatch(bytes: ByteArray): Batch {
    val obj = JSONObject(bytes.toString(Charsets.UTF_8))
    require(obj.getString("source") == GADGETBRIDGE)
    val scopes = obj.getJSONArray("scopes")
    val counts = (0 until scopes.length()).associate {
        val scope = scopes.getJSONObject(it)
        scope.key() to scope.getJSONArray("records").length()
    }
    // Parsing restores display metadata only. Never re-encode a request for retry.
    return Batch(obj.getString("batchId"), bytes, counts)
}

data class ScopeResult(
    val key: ScopeKey, val status: String, val code: String, val revision: Long, val count: Int,
)

data class UploadResult(
    val batchId: String, val status: String, val duplicate: Boolean,
    val inserted: Int, val updated: Int, val deleted: Int, val skipped: Int,
    val results: List<ScopeResult>,
)

fun parseResult(batch: Batch, obj: JSONObject): UploadResult {
    val scopes = obj.getJSONArray("scopeResults")
    val remaining = batch.counts.toMutableMap()
    val results = (0 until scopes.length()).map {
        val scope = scopes.getJSONObject(it)
        val key = scope.key()
        val status = scope.getString("status")
        require(status == "APPLIED" || status == "SKIPPED")
        val revision = scope.getLong("revision")
        require(revision >= 0)
        ScopeResult(key, status, if (status == "SKIPPED") scope.getString("code") else "",
            revision, requireNotNull(remaining.remove(key)))
    }
    require(remaining.isEmpty())
    return UploadResult(batch.id, obj.getString("status"), obj.getBoolean("duplicate"),
        obj.getInt("inserted"), obj.getInt("updated"), obj.getInt("deleted"), obj.getInt("skipped"), results)
}
