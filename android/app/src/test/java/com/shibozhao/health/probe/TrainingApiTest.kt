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
}
