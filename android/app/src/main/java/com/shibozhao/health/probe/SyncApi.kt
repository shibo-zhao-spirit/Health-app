package com.shibozhao.health.probe

import java.io.IOException
import java.net.Proxy
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

fun serverAddress(input: String): String {
    val url = requireNotNull(input.trim().toHttpUrlOrNull())
    require(url.username.isEmpty() && url.password.isEmpty() && url.encodedPath == "/" &&
        url.query == null && url.fragment == null)
    if (!url.isHttps) {
        val ip = url.host.split(".").map { part ->
            val n = part.toInt()
            require(n in 0..255 && n.toString() == part)
            n
        }
        require(ip.size == 4 && (ip[0] == 10 || ip[0] == 192 && ip[1] == 168 ||
            ip[0] == 172 && ip[1] in 16..31 || ip == listOf(127, 0, 0, 1)))
    }
    return url.toString().removeSuffix("/")
}

data class Account(val address: String, val username: String) {
    val namespace get() = JSONArray(listOf(address, username, GADGETBRIDGE)).toString()
}

class Tokens(val access: String, val refresh: String) {
    init { require(access.isNotBlank() && refresh.isNotBlank()) }
}

class HttpFailure(val status: Int, val code: String? = null) : IOException()
class LoginRequired : IOException()

class SyncApi(address: String, private val timeoutSeconds: Long = 90) {
    private val root = serverAddress(address) + "/api/v1"

    private companion object {
        const val SESSIONS = "/training/sessions"
        val json = "application/json; charset=utf-8".toMediaType()
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .proxy(Proxy.NO_PROXY)
            .callTimeout(90, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(75, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    private fun request(
        path: String, method: String, bytes: ByteArray?, bearer: String? = null, expected: Int = 200,
    ): String {
        val request = Request.Builder().url(root + path)
            .method(method, bytes?.toRequestBody(json))
            .apply { if (bearer != null) header("Authorization", "Bearer $bearer") }
            .build()
        return client.newCall(request).apply { timeout().timeout(timeoutSeconds, TimeUnit.SECONDS) }.execute().use { response ->
            if (response.code != expected) {
                val code = runCatching { JSONObject(response.peekBody(1024).string()).optString("code") }.getOrNull()
                throw HttpFailure(response.code, code)
            }
            if (expected == 204) "" else requireNotNull(response.body).string()
        }
    }

    private fun authenticate(path: String, body: JSONObject): Tokens {
        val obj = JSONObject(request(path, "POST", body.toString().toByteArray(Charsets.UTF_8)))
        require(obj.getString("tokenType").equals("Bearer", ignoreCase = true))
        return Tokens(obj.getString("accessToken"), obj.getString("refreshToken"))
    }

    fun login(username: String, password: String): Tokens =
        authenticate("/auth/login", JSONObject().put("username", username).put("password", password))

    fun changePassword(old: String, next: String, tokens: Tokens, saveRotated: (Tokens) -> Unit) {
        val bytes = JSONObject().put("oldPassword", old).put("newPassword", next).toString().toByteArray()
        authorized("/auth/password", tokens, saveRotated, "POST", bytes, expected = 204)
    }

    fun upload(batch: Batch, tokens: Tokens, saveRotated: (Tokens) -> Unit): UploadResult {
        val body = authorized("/sync/batches", tokens, saveRotated, "POST", batch.bytes)
        return parseResult(batch, JSONObject(body))
    }

    fun today(tokens: Tokens, saveRotated: (Tokens) -> Unit, generate: Boolean = false): TodayData {
        val path = "/readiness/today"
        val body = if (generate) authorized(path, tokens, saveRotated, "POST", byteArrayOf())
            else authorized(path, tokens, saveRotated)
        return parseToday(JSONObject(body))
    }

    internal fun explain(id: Long, access: String): String? {
        val result = JSONObject(request("/readiness/today/$id/explanation", "POST", byteArrayOf(), access))
        return when (result.getString("source")) {
            "AI" -> result.getString("text").also { require(it.isNotBlank() && it.codePointCount(0, it.length) <= 100) }
            "DISABLED" -> null
            else -> ""
        }
    }

    fun submitCheckin(draft: CheckinDraft, tokens: Tokens, saveRotated: (Tokens) -> Unit): TodayData {
        val bytes = draft.json().toString().toByteArray(Charsets.UTF_8)
        return parseToday(JSONObject(authorized("/checkin/today", tokens, saveRotated, "PUT", bytes)))
    }

    fun weights(tokens: Tokens, saveRotated: (Tokens) -> Unit): Map<LocalDate, java.math.BigDecimal> {
        val rows = JSONArray(authorized("/weights", tokens, saveRotated))
        return (0 until rows.length()).associate { i ->
            val row = rows.getJSONObject(i)
            LocalDate.parse(row.getString("date")) to row.get("weightKg").toString().toBigDecimal()
        }
    }

    fun saveWeight(date: LocalDate, kg: java.math.BigDecimal, tokens: Tokens, saveRotated: (Tokens) -> Unit) {
        val bytes = JSONObject().put("weightKg", kg).toString().toByteArray()
        authorized("/weights/$date", tokens, saveRotated, "PUT", bytes)
    }

    fun deleteWeight(date: LocalDate, tokens: Tokens, saveRotated: (Tokens) -> Unit) {
        authorized("/weights/$date", tokens, saveRotated, "DELETE", expected = 204)
    }

    fun trends(tokens: Tokens, saveRotated: (Tokens) -> Unit): List<TrendDay> =
        parseTrends(JSONArray(authorized("/trends", tokens, saveRotated)))

    fun readinessHistory(today: LocalDate, tokens: Tokens, saveRotated: (Tokens) -> Unit): List<ReadinessSnapshot> {
        val path = "/readiness/history?from=${today.minusDays(13)}&to=$today"
        val rows = JSONArray(authorized(path, tokens, saveRotated))
        return List(rows.length()) { parseReadiness(rows.getJSONObject(it)) }
    }

    fun recalculate(date: LocalDate, tokens: Tokens, saveRotated: (Tokens) -> Unit): ReadinessSnapshot {
        val body = authorized("/readiness/recalculate?date=$date", tokens, saveRotated, "POST", byteArrayOf())
        return parseReadiness(JSONObject(body)).also { require(it.date == date) }
    }

    fun exercises(tokens: Tokens, saveRotated: (Tokens) -> Unit): List<Exercise> =
        parseExercises(JSONArray(authorized("/exercises", tokens, saveRotated)))

    fun latest(type: TrainingType?, tokens: Tokens, saveRotated: (Tokens) -> Unit): RecordedSession? {
        val filter = type?.let { "?type=${it.code}" }.orEmpty()
        val body = try {
            authorized("$SESSIONS/latest$filter", tokens, saveRotated)
        } catch (e: HttpFailure) {
            if (e.status == 404) return null
            throw e
        }
        return parseSession(JSONObject(body))
    }

    fun createTraining(draft: TrainingDraft, tokens: Tokens, saveRotated: (Tokens) -> Unit): RecordedSession {
        val bytes = draft.toJson().toString().toByteArray(Charsets.UTF_8)
        val body = authorized(SESSIONS, tokens, saveRotated, "POST", bytes, expected = 201)
        return parseSession(JSONObject(body))
    }

    fun trainingRange(
        from: LocalDate, to: LocalDate, tokens: Tokens, saveRotated: (Tokens) -> Unit,
    ): List<RecordedSession> {
        require(from <= to)
        val rows = JSONArray(authorized("$SESSIONS?from=$from&to=$to", tokens, saveRotated))
        return List(rows.length()) { parseSession(rows.getJSONObject(it)) }
    }

    fun updateTraining(
        id: Long, draft: TrainingDraft, tokens: Tokens, saveRotated: (Tokens) -> Unit,
    ): RecordedSession {
        val bytes = draft.toJson().toString().toByteArray(Charsets.UTF_8)
        val body = authorized("$SESSIONS/$id", tokens, saveRotated, "PUT", bytes)
        return parseSession(JSONObject(body)).also { require(it.id == id) }
    }

    fun deleteTraining(id: Long, tokens: Tokens, saveRotated: (Tokens) -> Unit) {
        authorized("$SESSIONS/$id", tokens, saveRotated, "DELETE", expected = 204)
    }

    internal fun rotate(tokens: Tokens, saveRotated: (Tokens) -> Unit): Tokens = try {
        authenticate("/auth/refresh", JSONObject().put("refreshToken", tokens.refresh)).also(saveRotated)
    } catch (e: HttpFailure) {
        if (e.status == 401 || e.status == 403) throw LoginRequired()
        throw e
    }

    private fun authorized(
        path: String, tokens: Tokens, saveRotated: (Tokens) -> Unit,
        method: String = "GET", bytes: ByteArray? = null, expected: Int = 200,
    ): String {
        fun send(pair: Tokens) = request(path, method, bytes, pair.access, expected)
        try {
            return send(tokens)
        } catch (e: HttpFailure) {
            if (e.status != 401) throw e
        }
        // Never send the expired access token to refresh. Persist the new pair before replay.
        val rotated = rotate(tokens, saveRotated)
        try {
            return send(rotated)
        } catch (e: HttpFailure) {
            if (e.status == 401) throw LoginRequired()
            throw e
        }
    }
}
