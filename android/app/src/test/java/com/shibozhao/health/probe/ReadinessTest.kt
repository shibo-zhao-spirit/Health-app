package com.shibozhao.health.probe

import java.time.LocalDate
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ReadinessTest {
    @get:Rule val server = MockWebServer()
    private val api get() = SyncApi(server.url("/").toString().replace("localhost", "127.0.0.1"))
    private val tokens = Tokens("old", "refresh")
    private val valid = CheckinDraft(2, setOf("legs", "abs"), 3, 4, "打卡")
    private val today = JSONObject("""
        {"date":"2026-04-02","asOf":"2026-04-02T00:32:00Z","checkin":null,"snapshot":null,
         "overview":{"sleepSeconds":26100,"heart":63,"baseline":60.0,"deviationPercent":5,
          "yesterdaySteps":0,"latestTraining":{"date":"2026-04-01","type":"push"},
          "sleepCoverage":{"status":"AVAILABLE","until":"2026-04-02T00:00:00Z"},
          "heartCoverage":{"status":"AVAILABLE","until":"2026-04-01T22:00:00Z"},
          "stepsCoverage":{"status":"AVAILABLE","until":"2026-04-01T16:00:00Z"}}}
    """)
    private val overview = today.getJSONObject("overview")
    private val snapshot = JSONObject("""
        {"id":8,"date":"2026-04-02","score":88,"tier":"REST","confidence":"MEDIUM","dimensions":{
          "sleep":{"score":90,"weight":0.30,"explanation":"昨夜睡眠"},
          "training":{"score":0,"weight":0.10,"explanation":"正式组"},
          "checkin":{"score":88,"weight":0.40,"explanation":"主观打卡"},
          "heart":{"score":null,"weight":0,"explanation":"个人基线不足"},
          "activity":{"score":100,"weight":0.20,"explanation":"昨天步数"}},
         "missing":["heart"],"hardRules":["疲劳达到 5 级"],"suggestion":"建议休息或大幅减量",
         "ruleVersion":"v1","inputUntil":"2026-04-01T23:00:00Z","generatedAt":"2026-04-01T23:01:00Z"}
    """)

    @Test fun explanationIsOptInAndTargetsOnlyTheRequestedSnapshot() {
        assertFalse(parseToday(today).aiEnabled)
        assertTrue(parseToday(today.put("aiEnabled", true)).aiEnabled)
        server.enqueue(MockResponse().setBody("""{"source":"AI","text":"今日准备度暂无法判断。"}"""))
        assertEquals("今日准备度暂无法判断。", api.explain(8, tokens.access))
        val request = server.takeRequest()
        assertEquals("/api/v1/readiness/today/8/explanation", request.path)
        assertEquals("Bearer old", request.getHeader("Authorization"))
        assertEquals(0L, request.bodySize)
        server.enqueue(MockResponse().setBody("""{"source":"RULE","text":"规则原文"}"""))
        assertEquals("", api.explain(8, tokens.access))
        server.enqueue(MockResponse().setBody("""{"source":"DISABLED","text":"未启用"}"""))
        assertNull(api.explain(8, tokens.access))
    }

    @Test fun overviewHasLocalTimeAndKeepsRealZero() {
        val state = parseToday(today)
        assertEquals(LocalDate.of(2026, 4, 2), state.date)
        assertEquals("04-02 08:32", state.asOf.shanghaiTime())
        assertEquals("7 小时 15 分钟", state.sleep.display(true))
        assertEquals("63.0 次/分 · 基线 60.0（+5.0%）", state.heart.display(true))
        assertEquals("04-02 06:00", state.heart.until?.shanghaiTime())
        assertEquals("0 步", state.steps.display(true))
        assertEquals("04-02 00:00", state.steps.until?.shanghaiTime())
        assertEquals("2026-04-01 · 推", state.recent)
        assertEquals("拉", state.next)
        assertNull(state.snapshot)
    }

    @Test fun separatesAllThreeMissingStates() {
        for (key in listOf("sleepSeconds", "heart", "yesterdaySteps", "latestTraining")) overview.put(key, JSONObject.NULL)
        overview.put("heartCoverage", JSONObject("""{"status":"NO_PERMISSION","until":null}"""))
        overview.put("sleepCoverage", JSONObject("""{"status":"EMPTY","until":null}"""))
        overview.put("stepsCoverage", JSONObject("""{"status":"UNSYNCED","until":null}"""))
        val state = parseToday(today)
        assertEquals("未授权", state.heart.display(null))
        assertEquals("未同步", state.heart.display(true))
        assertEquals("无数据", state.sleep.display(true))
        assertEquals("未同步", state.steps.display(true))
        assertEquals("未授权", state.steps.display(false))
        assertEquals("无数据", state.recent)
        assertEquals("推", state.next)
        assertNull(state.heart.until)
    }

    @Test fun revokedPermissionLabelsCachedData() {
        assertEquals("未授权 · 上次记录 7 小时 15 分钟", parseToday(today).sleep.display(false))
    }

    @Test fun heartMeanStillVisibleWithoutBaseline() {
        overview.put("baseline", JSONObject.NULL).put("deviationPercent", JSONObject.NULL)
        assertEquals("63.0 次/分 · 个人基线不足", parseToday(today).heart.display(true))
    }

    @Test fun highScoreDoesNotOverrideRest() {
        val state = parseToday(today.put("snapshot", snapshot))
        val result = requireNotNull(state.snapshot)
        assertEquals("建议休息", result.tier.label)
        assertEquals("88 分", result.scoreText)
        assertEquals("中", result.confidence)
        assertEquals("休息或大幅减量", state.next)
        assertEquals(listOf("疲劳达到 5 级"), result.rules)
        assertEquals("建议休息或大幅减量", result.suggestion)
        assertEquals("04-02 07:00", result.inputUntil.shanghaiTime())
    }

    @Test fun rendersAllTiersAndSuppressesMissingScore() {
        assertEquals(listOf("可正常训练", "建议减量", "建议休息", "暂无法判断"), Tier.entries.map { it.label })
        val result = parseReadiness(snapshot.put("tier", "UNKNOWN").put("score", JSONObject.NULL))
        assertNull(result.score)
        assertEquals("暂无总分", result.scoreText)
    }

    @Test fun dimensionsRemainOrderedAndMissingIsNotZero() {
        val result = parseReadiness(snapshot)
        assertEquals(listOf(88, 90, null, 0, 100), result.dimensions.map { it.score })
        assertEquals("个人基线不足", result.dimensions[2].explanation)
        assertEquals(0.4, result.dimensions.first().weight, 1e-6)
        assertEquals(listOf("夜间心率偏离"), result.missing)
    }

    @Test fun localSorenessChangesConflictingRotation() {
        overview.getJSONObject("latestTraining").put("type", "pull")
        snapshot.put("tier", "NORMAL").put("hardRules", JSONArray()).put("suggestion", "避开酸痛部位，可改练推或拉")
        val result = parseToday(today.put("snapshot", snapshot).put("checkin", valid.json()))
        assertEquals("避开酸痛部位，可改练推或拉", result.next)
        assertEquals(valid, result.checkin)
    }

    @Test fun noneIsExclusiveAndInvalidFormsCannotSubmit() {
        val draft = valid.toggle("none")
        assertEquals(setOf("none"), draft.soreParts)
        assertEquals(setOf("push", "pull"), draft.toggle("push").toggle("pull").soreParts)
        assertFalse(draft.toggle("none").complete)
        assertFalse(valid.copy(fatigue = 6).complete)
        assertFalse(valid.copy(sleepQuality = null).complete)
        assertFalse(valid.copy(soreParts = setOf("none", "pull")).complete)
        assertThrows(IllegalArgumentException::class.java) { CheckinDraft().json() }
    }

    @Test fun readsDoNotGenerateSnapshots() {
        repeat(2) { server.enqueue(MockResponse().setBody(today.toString())) }
        api.today(tokens, { fail() })
        api.today(tokens, { fail() }, generate = true)
        for (method in listOf("GET", "POST")) {
            val request = server.takeRequest()
            assertEquals(method, request.method)
            assertEquals("/api/v1/readiness/today", request.path)
            assertEquals("Bearer old", request.getHeader("Authorization"))
        }
    }

    @Test fun trendUsesLatestIdPerDayAndPreservesGapsAndOlderVersions() {
        val day = LocalDate.of(2026, 4, 2)
        val first = parseReadiness(snapshot)
        val last = first.copy(id = 12, tier = Tier.NORMAL, score = 93)
        val boundary = first.copy(id = 2, date = day.minusDays(13), score = null, tier = Tier.UNKNOWN)
        val trend = readinessTrend(listOf(first, boundary, last,
            first.copy(date = day.plusDays(1)), first.copy(date = day.minusDays(14))), day)
        assertEquals((0L..13L).map { day.minusDays(it) }, trend.map { it.date })
        assertEquals(listOf(last, first), trend.first().versions)
        assertEquals(93, trend.first().latest?.score)
        assertNull(trend[1].latest)
        assertEquals(Tier.UNKNOWN, trend.last().latest?.tier)
        assertEquals(3, trend.sumOf { it.versions.size })
    }

    @Test fun historyRequestsFourteenInclusiveDaysWithJwt() {
        server.enqueue(MockResponse().setBody(JSONArray().put(snapshot).toString()))
        val history = api.readinessHistory(LocalDate.of(2026, 4, 2), tokens) { fail() }
        val get = server.takeRequest()
        assertEquals("GET", get.method)
        assertEquals("/api/v1/readiness/history?from=2026-03-20&to=2026-04-02", get.path)
        assertEquals("Bearer old", get.getHeader("Authorization"))
        assertEquals(parseReadiness(snapshot), history.single())
    }

    @Test fun recalculationRotatesAndKeepsSelectedDate() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody("""{"tokenType":"Bearer","accessToken":"new","refreshToken":"next"}"""))
        server.enqueue(MockResponse().setBody(snapshot.toString()))
        val fresh = api.recalculate(LocalDate.of(2026, 4, 2), tokens) { assertEquals("next", it.refresh) }
        val original = server.takeRequest()
        assertEquals("POST", original.method)
        assertEquals("/api/v1/readiness/recalculate?date=2026-04-02", original.path)
        assertEquals("/api/v1/auth/refresh", server.takeRequest().path)
        val replay = server.takeRequest()
        assertEquals(original.path, replay.path)
        assertEquals("Bearer new", replay.getHeader("Authorization"))
        assertEquals(parseReadiness(snapshot), fresh)
    }

    @Test fun wrongDayCannotReplaceTheCurrentHistoryEntry() {
        server.enqueue(MockResponse().setBody(snapshot.toString()))
        assertThrows(IllegalArgumentException::class.java) {
            api.recalculate(LocalDate.of(2026, 4, 1), tokens) { fail() }
        }
    }

    @Test fun checkinRotatesOnceAndReplaysTheExactForm() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody("""{"tokenType":"Bearer","accessToken":"new","refreshToken":"next"}"""))
        server.enqueue(MockResponse().setBody(today.put("checkin", valid.json()).put("snapshot", snapshot).toString()))
        val result = api.submitCheckin(valid, tokens) {
            assertEquals(2, server.requestCount)
            assertEquals("next", it.refresh)
        }
        assertEquals(valid, result.checkin)
        assertEquals(8L, result.snapshot?.id)
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/api/v1/checkin/today", put.path)
        assertEquals("/api/v1/auth/refresh", server.takeRequest().path)
        val retry = server.takeRequest()
        assertEquals("Bearer new", retry.getHeader("Authorization"))
        val original = put.body.readUtf8()
        assertEquals(original, retry.body.readUtf8())
        assertFalse(JSONObject(original).has("userId"))
    }
}
