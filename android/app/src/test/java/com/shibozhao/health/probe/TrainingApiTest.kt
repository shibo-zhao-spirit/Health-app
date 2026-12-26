package com.shibozhao.health.probe

import java.time.LocalDate
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TrainingApiTest {
    @get:Rule val server = MockWebServer()
    private val api get() = SyncApi(server.url("/").toString().replace("localhost", "127.0.0.1"))
    private val pair = Tokens("old", "once")
    private val refreshed = """{"tokenType":"Bearer","accessToken":"new","refreshToken":"next"}"""
    private val draft = TrainingDraft(
        TrainingType.LEGS_ABS, LocalDate.of(2024, 4, 5),
        listOf(SetDraft(18, "82.5", "8", "2"), SetDraft(22, "25", "10", "1")),
    )
    private val session = draft.toJson().put("id", 42).toString()

    @Test fun loadsCatalogAndLatestByTypeWithTheSameCredentials() {
        server.enqueue(MockResponse().setBody("""
            [{"id":18,"name":"腿举","bodyPart":"legs","equipmentType":"leg_press"},
             {"id":22,"name":"器械卷腹","bodyPart":"abs","equipmentType":"ab_crunch"}]
        """.trimIndent()))
        server.enqueue(MockResponse().setBody(session))
        val exercises = api.exercises(pair) { fail() }
        assertEquals(listOf("腿举", "器械卷腹"), exercises.map { it.name })
        val latest = requireNotNull(api.latest(TrainingType.LEGS_ABS, pair) { fail() })
        assertEquals(42L, latest.id)
        assertEquals(draft.sets, latest.draft.sets)
        for (path in listOf("/api/v1/exercises", "/api/v1/training/sessions/latest?type=legs_abs")) {
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals(path, request.path)
            assertEquals("Bearer old", request.getHeader("Authorization"))
        }
    }

    @Test fun onlyMissingLatestReturnsNoRecord() {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(500))
        assertNull(api.latest(TrainingType.PUSH, pair) { fail() })
        val error = assertThrows(HttpFailure::class.java) { api.latest(TrainingType.PUSH, pair) { fail() } }
        assertEquals(500, error.status)
        assertEquals(2, server.requestCount)
    }

    @Test fun creationRotatesOnceAndReplaysTheSameBodyAfterPersistingTokens() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody(refreshed))
        server.enqueue(MockResponse().setResponseCode(201).setBody(session))
        val saved = mutableListOf<Tokens>()
        val created = api.createTraining(draft, pair) {
            assertEquals(2, server.requestCount)
            saved.add(it)
        }
        assertEquals("next", saved.single().refresh)
        assertEquals(42L, created.id)
        assertEquals(draft.sets, created.draft.sets)
        val first = server.takeRequest()
        assertEquals("POST", first.method)
        assertEquals("/api/v1/training/sessions", first.path)
        assertEquals("Bearer old", first.getHeader("Authorization"))
        val refresh = server.takeRequest()
        assertEquals("/api/v1/auth/refresh", refresh.path)
        assertNull(refresh.getHeader("Authorization"))
        assertEquals("once", JSONObject(refresh.body.readUtf8()).getString("refreshToken"))
        val retry = server.takeRequest()
        assertEquals(first.path, retry.path)
        assertEquals("Bearer new", retry.getHeader("Authorization"))
        val bytes = first.body.readByteArray()
        assertArrayEquals(draft.toJson().toString().toByteArray(), bytes)
        assertArrayEquals(bytes, retry.body.readByteArray())
    }

    @Test fun creationFailureRequiresExplicitRetry() {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(201).setBody(session))
        val error = assertThrows(HttpFailure::class.java) { api.createTraining(draft, pair) { fail() } }
        assertEquals(500, error.status)
        assertEquals(1, server.requestCount)
        assertEquals(42L, api.createTraining(draft, pair) { fail() }.id)
        assertArrayEquals(server.takeRequest().body.readByteArray(), server.takeRequest().body.readByteArray())
    }

    @Test fun rejectedReplayReturnsToLoginWithoutAnotherRefresh() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody(refreshed))
        server.enqueue(MockResponse().setResponseCode(401))
        assertThrows(LoginRequired::class.java) { api.exercises(pair) {} }
        assertEquals(3, server.requestCount)
    }

    @Test fun rangeReturnsEverySetAndLatestOmitsTheTypeFilter() {
        val rest = TrainingDraft(TrainingType.REST, draft.date.plusDays(1))
        val restJson = rest.toJson().put("id", 43)
        server.enqueue(MockResponse().setBody("[$restJson,$session]"))
        server.enqueue(MockResponse().setBody(restJson.toString()))
        val history = api.trainingRange(rest.date.minusDays(29), rest.date, pair) { fail() }
        assertEquals(listOf(RecordedSession(43, rest), RecordedSession(42, draft)), history)
        assertEquals(history.first(), api.latest(null, pair) { fail() })
        for (path in listOf("?from=2024-03-08&to=2024-04-06", "/latest")) {
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("/api/v1/training/sessions$path", request.path)
            assertEquals("Bearer old", request.getHeader("Authorization"))
        }
    }

    @Test fun emptyMonthCanStillHaveAnEarlierLatestSession() {
        server.enqueue(MockResponse().setBody("[]"))
        server.enqueue(MockResponse().setBody(session))
        val history = api.trainingRange(draft.date.plusDays(1), draft.date.plusDays(30), pair) { fail() }
        assertTrue(history.isEmpty())
        assertEquals(RecordedSession(42, draft), api.latest(null, pair) { fail() })
    }

    @Test fun updateReplaysWholeReplacementOnceOnUnauthorized() {
        val changed = draft.copy(sets = listOf(draft.sets.last().copy(weightKg = "27.5")), notes = "已修正")
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody(refreshed))
        server.enqueue(MockResponse().setBody(changed.toJson().put("id", 42).toString()))
        var saved: Tokens? = null
        val result = api.updateTraining(42, changed, pair) { saved = it }
        assertEquals(RecordedSession(42, changed), result)
        assertEquals("next", saved!!.refresh)
        val first = server.takeRequest()
        assertEquals("PUT", first.method)
        assertEquals("/api/v1/training/sessions/42", first.path)
        assertEquals("Bearer old", first.getHeader("Authorization"))
        assertEquals("/api/v1/auth/refresh", server.takeRequest().path)
        val retry = server.takeRequest()
        assertEquals(first.method, retry.method)
        assertEquals(first.path, retry.path)
        assertEquals("Bearer new", retry.getHeader("Authorization"))
        val original = first.body.readByteArray()
        assertArrayEquals(changed.toJson().toString().toByteArray(), original)
        assertArrayEquals(original, retry.body.readByteArray())
    }

    @Test fun deleteAcceptsNoContentWithoutReadingJson() {
        server.enqueue(MockResponse().setResponseCode(204))
        api.deleteTraining(42, pair) { fail() }
        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/api/v1/training/sessions/42", request.path)
        assertEquals("Bearer old", request.getHeader("Authorization"))
        assertEquals(0L, request.bodySize)
    }

    @Test fun missingOrForeignSessionPropagatesNotFoundForBothWrites() {
        repeat(2) { server.enqueue(MockResponse().setResponseCode(404)) }
        val update = assertThrows(HttpFailure::class.java) { api.updateTraining(99, draft, pair) { fail() } }
        val delete = assertThrows(HttpFailure::class.java) { api.deleteTraining(99, pair) { fail() } }
        assertEquals(404, update.status)
        assertEquals(404, delete.status)
        assertEquals(2, server.requestCount)
    }
}
