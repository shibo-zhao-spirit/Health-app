package com.shibozhao.health.probe

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SyncApiTest {
    @get:Rule val server = MockWebServer()
    private val api get() = SyncApi(server.url("/").toString().replace("localhost", "127.0.0.1"))
    private val batch = Batch("example", """{ "batchId": "example", "deviceId":"测试" }""".toByteArray(),
        mapOf(ScopeKey("2026-12-25", "steps") to 1, ScopeKey("2026-12-25", "distance") to 0))
    private val tokenBody = """{"tokenType":"Bearer","accessToken":"new","refreshToken":"rotated"}"""
    private val response = """{
        "status":"PARTIAL","duplicate":true,"inserted":1,"updated":0,"deleted":0,"skipped":0,
        "scopeResults":[
            {"date":"2026-12-25","metric":"steps","status":"APPLIED","revision":5},
            {"date":"2026-12-25","metric":"distance","status":"SKIPPED","code":"REVISION_CONFLICT","revision":6}
        ]}"""

    @Test fun passwordFormChecksLengthComplexityAndConfirmation() {
        val valid = "a123456789"
        assertNull(passwordError("old", valid, valid))
        assertNotNull(passwordError("", valid, valid))
        assertNotNull(passwordError("old", valid, "mismatch"))
        for (weak in listOf("abc123456", "1234567890", "abcdefghij", "密".repeat(24) + "1")) {
            assertEquals(PASSWORD_RULE, passwordError("old", weak, weak))
        }
    }

    @Test fun passwordChangeUsesBearerAndDoesNotRefreshOnWrongOldPassword() {
        val pair = Tokens("active", "once")
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"code":"WRONG_PASSWORD"}"""))
        val error = assertThrows(HttpFailure::class.java) {
            api.changePassword("bad", "replacement1", pair) { fail() }
        }
        assertEquals("WRONG_PASSWORD", error.code)
        server.takeRequest()
        server.enqueue(MockResponse().setResponseCode(204))
        api.changePassword("old", "replacement1", pair) { fail() }
        val request = server.takeRequest()
        assertEquals("/api/v1/auth/password", request.path)
        assertEquals("Bearer active", request.getHeader("Authorization"))
        val body = JSONObject(request.body.readUtf8())
        assertEquals("old", body.getString("oldPassword"))
        assertEquals("replacement1", body.getString("newPassword"))
    }

    @Test fun originRulesAndAccountIsolation() {
        assertEquals("https://demo.cpolar.cn", serverAddress(" https://demo.cpolar.cn/ "))
        assertEquals("http://192.168.1.7:8080", serverAddress("http://192.168.1.7:8080"))
        for (input in listOf("", "http://public.example", "http://172.32.0.1", "https://user:p@host",
            "https://a/path", "https://a?s=1", "http://10.1.2.3.example")) {
            assertThrows(IllegalArgumentException::class.java) { serverAddress(input) }
        }
        val owner = Account("https://demo.cpolar.cn", "owner")
        assertNotEquals(owner.namespace, owner.copy(username = "other").namespace)
        assertNotEquals(owner.namespace, owner.copy(address = "https://other.cpolar.cn").namespace)
    }

    @Test fun loginAndSingleRotationResendExactBytes() {
        server.enqueue(MockResponse().setBody("""{"tokenType":"Bearer","accessToken":"old","refreshToken":"once"}"""))
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody(tokenBody))
        server.enqueue(MockResponse().setBody(response))
        val pair = api.login("owner", "test-password")
        var saved: Tokens? = null
        val result = api.upload(batch, pair) { saved = it }
        assertTrue(result.duplicate)
        assertEquals(listOf(5L, 6L), result.results.map { it.revision })
        assertEquals("REVISION_CONFLICT", result.results.last().code)
        assertEquals("rotated", saved!!.refresh)
        val login = server.takeRequest()
        assertEquals("/api/v1/auth/login", login.path)
        assertEquals("owner", JSONObject(login.body.readUtf8()).getString("username"))
        val first = server.takeRequest()
        assertEquals("Bearer old", first.getHeader("Authorization"))
        assertEquals("/api/v1/sync/batches", first.path)
        assertArrayEquals(batch.bytes, first.body.readByteArray())
        val refresh = server.takeRequest()
        assertEquals("/api/v1/auth/refresh", refresh.path)
        assertNull(refresh.getHeader("Authorization"))
        assertEquals("once", JSONObject(refresh.body.readUtf8()).getString("refreshToken"))
        val retry = server.takeRequest()
        assertEquals("Bearer new", retry.getHeader("Authorization"))
        assertArrayEquals(batch.bytes, retry.body.readByteArray())
    }

    @Test fun transientRefreshFailurePreservesSessionForRetry() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(503))
        val error = assertThrows(HttpFailure::class.java) { api.upload(batch, Tokens("old", "once")) { fail() } }
        assertEquals(503, error.status)
    }

    @Test fun failedRefreshRequiresLoginWithoutLoop() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        assertThrows(LoginRequired::class.java) { api.upload(batch, Tokens("old", "once")) { fail() } }
        assertEquals(2, server.requestCount)
    }

    @Test fun secondUnauthorizedResponseRequiresLogin() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody(tokenBody))
        server.enqueue(MockResponse().setResponseCode(401))
        assertThrows(LoginRequired::class.java) { api.upload(batch, Tokens("old", "once")) {} }
        assertEquals(3, server.requestCount)
    }

    @Test fun noRedirectOrAutomaticServerErrorRetry() {
        for (code in listOf(302, 500)) {
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", "/unexpected"))
            val error = assertThrows(HttpFailure::class.java) { api.upload(batch, Tokens("access", "refresh")) {} }
            assertEquals(code, error.status)
            assertArrayEquals(batch.bytes, server.takeRequest().body.readByteArray())
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun invalidOrIncompleteScopeReceiptCannotAdvanceRevisions() {
        val obj = JSONObject(response)
        obj.getJSONArray("scopeResults").remove(0)
        assertThrows(IllegalArgumentException::class.java) { parseResult(batch, obj) }
    }

    @Test fun manualRetryAfterServerErrorUsesTheOriginalRequest() {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setBody(response))
        val tokens = Tokens("token", "refresh")
        assertThrows(HttpFailure::class.java) { api.upload(batch, tokens) {} }
        val result = api.upload(batch, tokens) {}
        assertTrue(result.duplicate)
        assertEquals(batch.id, result.batchId)
        assertArrayEquals(server.takeRequest().body.readByteArray(), server.takeRequest().body.readByteArray())
    }
}
