package com.healthapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuthIntegrationTest extends PostgresTestSupport {

    private final String password = UUID.randomUUID() + "密${user.name}";
    private final HttpClient client = HttpClient.newHttpClient();
    private ServletWebServerApplicationContext app;
    private ObjectMapper json;
    private String base;
    private String owner;
    private int requestNumber;

    @BeforeEach
    void startServer() {
        app = start("prod", password);
        json = app.getBean(ObjectMapper.class);
        base = "http://127.0.0.1:" + app.getWebServer().getPort() + "/api/v1/auth/";
        owner = jdbc.queryForObject("SELECT id::text FROM sys_user WHERE username = 'owner'", String.class);
    }

    @AfterEach
    void closeServer() {
        client.close();
        if (app != null) {
            app.close();
        }
    }

    @Test
    void loginIssuesShortLivedJwtAndOnlyStoresRefreshDigest() throws Exception {
        var tokens = login("owner");
        assertThat(tokens.path("tokenType").asText()).isEqualTo("Bearer");
        assertThat(tokens.path("expiresIn").asLong()).isEqualTo(900);
        var jwt = app.getBean(JwtDecoder.class).decode(tokens.get("accessToken").asText());
        assertThat(jwt.getSubject()).isEqualTo(owner);
        assertThat(Duration.between(jwt.getIssuedAt(), jwt.getExpiresAt())).isEqualTo(Duration.ofMinutes(15));
        assertThat(jwt.getClaims()).doesNotContainKeys("password", "password_hash", "refreshToken");

        String refresh = tokens.get("refreshToken").asText();
        assertThat(refresh).matches("[A-Za-z0-9_-]{43}");
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(refresh.getBytes(StandardCharsets.UTF_8)));
        assertThat(jdbc.queryForObject("""
                SELECT token_hash FROM refresh_token WHERE user_id::text = ? AND revoked_at IS NULL
                  AND expires_at - created_at = interval '30 days'
                """, String.class, owner)).isEqualTo(digest);
        post("refresh", Map.of("refreshToken", digest), null, 401);
    }

    @Test
    void loginFailureIsUniformAndRateLimitAppliesAcrossUsernames() throws Exception {
        var wrong = post("login", Map.of("username", "owner", "password", "wrong"), null, 401);
        var unknown = post("login", Map.of("username", "unknown", "password", password), null, 401);
        assertThat(wrong).isEqualTo(unknown).isEqualTo(json.readTree("{\"code\":\"INVALID_CREDENTIALS\"}"));
        for (int i = 0; i < 8; i++) {
            assertThat(post("login", Map.of("username", "other" + i, "password", "密".repeat(25)), null, 401))
                    .isEqualTo(wrong);
        }
        var denied = post("login", Map.of("username", "owner", "password", password), null, 429);
        assertThat(denied.path("code").asText()).isEqualTo("LOGIN_RATE_LIMITED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token", Long.class)).isZero();
    }

    @Test
    void refreshRotatesOnceAndLogoutRevokesOnlyTheSubmittedToken() throws Exception {
        var first = login("owner");
        var otherSession = login("owner");
        var next = post("refresh", body(first), null, 200);
        assertThat(next.get("refreshToken")).isNotEqualTo(first.get("refreshToken"));
        assertThat(next.get("accessToken")).isNotEqualTo(first.get("accessToken"));
        post("refresh", body(first), null, 401);
        String access = next.get("accessToken").asText();
        post("logout", body(next), null, 401);
        post("logout", body(next), access, 204);
        post("logout", body(next), access, 204);
        post("refresh", body(next), null, 401);
        post("refresh", body(otherSession), null, 200);
    }

    @Test
    void concurrentRefreshHasOnlyOneWinner() throws Exception {
        var request = request("refresh", body(login("owner")), null);
        var first = client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        var second = client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        assertThat(new int[]{first.join().statusCode(), second.join().statusCode()})
                .containsExactlyInAnyOrder(200, 401);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token WHERE revoked_at IS NULL", Long.class))
                .isEqualTo(1);
    }

    @Test
    void failedInsertRollsBackRefreshRevocation() throws Exception {
        var token = body(login("owner"));
        jdbc.execute("ALTER TABLE refresh_token ADD CONSTRAINT reject_new CHECK (revoked_at IS NOT NULL) NOT VALID");
        post("refresh", token, null, 500);
        jdbc.execute("ALTER TABLE refresh_token DROP CONSTRAINT reject_new");
        post("refresh", token, null, 200);
    }

    @Test
    void ignoresClientSuppliedIdentityAndEnforcesJwtOwner() throws Exception {
        jdbc.update("""
                INSERT INTO sys_user (username, password_hash)
                SELECT 'second', password_hash FROM sys_user WHERE username = 'owner'
                """);
        var second = login("second");
        var first = login("owner");
        String otherAccess = second.get("accessToken").asText();
        var forged = Map.of("userId", owner, "refreshToken", first.get("refreshToken").asText());
        post("logout", forged, otherAccess, 204);
        post("refresh", forged, otherAccess, 401);
        var rotated = post("refresh", Map.of("userId", "999", "refreshToken", first.get("refreshToken").asText()),
                null, 200);
        assertThat(app.getBean(JwtDecoder.class).decode(rotated.get("accessToken").asText()).getSubject())
                .isEqualTo(owner);
        post("refresh", body(second), otherAccess, 200);
    }

    @Test
    void rejectsSignedTokensMissingExpiryOrWithInvalidIdentity() throws Exception {
        var token = body(login("owner"));
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        var expiry = Instant.now().plusSeconds(60);
        for (var claims : new JwtClaimsSet[]{
                JwtClaimsSet.builder().issuer("health-app").subject(owner).build(),
                JwtClaimsSet.builder().issuer("other").subject(owner).expiresAt(expiry).build(),
                JwtClaimsSet.builder().issuer("health-app").subject("owner").expiresAt(expiry).build()
        }) {
            String invalid = app.getBean(JwtEncoder.class).encode(JwtEncoderParameters.from(header, claims))
                    .getTokenValue();
            post("logout", token, invalid, 401);
        }
        post("refresh", token, null, 200);
    }

    @Test
    void expiredAndInvalidTokensCannotAuthorizeRequests() throws Exception {
        var tokens = login("owner");
        JwtClaimsSet expired = JwtClaimsSet.builder().issuer("health-app").subject(owner)
                .issuedAt(Instant.now().minusSeconds(901)).expiresAt(Instant.now().minusSeconds(1)).build();
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        String expiredJwt = app.getBean(JwtEncoder.class).encode(JwtEncoderParameters.from(header, expired))
                .getTokenValue();
        assertThatThrownBy(() -> app.getBean(JwtDecoder.class).decode(expiredJwt))
                .isInstanceOf(JwtValidationException.class).hasMessageContaining("expired");
        post("logout", body(tokens), expiredJwt, 401);
        String access = tokens.get("accessToken").asText();
        int signature = access.lastIndexOf('.') + 1;
        String tampered = access.substring(0, signature) + (access.charAt(signature) == 'a' ? 'b' : 'a')
                + access.substring(signature + 1);
        post("logout", body(tokens), tampered, 401);
        post("logout", body(tokens), tokens.get("refreshToken").asText(), 401);
        assertThat(jdbc.update("UPDATE refresh_token SET expires_at = now() - interval '1 second' "
                + "WHERE revoked_at IS NULL")).isEqualTo(1);
        post("refresh", body(tokens), null, 401);
    }

    @Test
    void changeRevokesAllSessionsButKeepsCurrentAccessUntilExpiry() throws Exception {
        var first = login("owner");
        var second = login("owner");
        jdbc.update("""
                INSERT INTO sys_user (username, password_hash)
                SELECT 'second', password_hash FROM sys_user WHERE username = 'owner'
                """);
        var other = login("second");
        var next = UUID.randomUUID() + "a1";
        String access = first.get("accessToken").asText();
        var payload = Map.of("oldPassword", password, "newPassword", next);
        post("password", payload, null, 401);
        post("password", payload, access, 204);
        post("refresh", body(first), null, 401);
        post("refresh", body(second), null, 401);
        post("refresh", body(other), null, 200);
        post("logout", body(first), access, 204);
        post("login", Map.of("username", "owner", "password", password), null, 401);
        post("login", Map.of("username", "owner", "password", next), null, 200);
    }

    @Test
    void concurrentRotationCannotEscapePasswordChange() throws Exception {
        var session = login("owner");
        var rotation = client.sendAsync(request("refresh", body(session), null), HttpResponse.BodyHandlers.ofString());
        post("password", Map.of("oldPassword", password, "newPassword", UUID.randomUUID() + "b2"),
                session.get("accessToken").asText(), 204);
        var response = rotation.join();
        assertThat(response.statusCode()).isIn(200, 401);
        if (response.statusCode() == 200) {
            post("refresh", body(json.readTree(response.body())), null, 401);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token WHERE revoked_at IS NULL", Long.class))
                .isZero();
    }

    @Test
    void rejectsWrongOldPasswordAndWeakReplacementsWithoutRevoking() throws Exception {
        var tokens = login("owner");
        String access = tokens.get("accessToken").asText();
        assertThat(post("password", Map.of("oldPassword", "wrong", "newPassword", password), access, 400)
                .path("code").asText()).isEqualTo("WRONG_PASSWORD");
        for (String weak : new String[]{"abc123456", "1234567890", "abcdefghij", "密".repeat(24) + "1"}) {
            assertThat(post("password", Map.of("oldPassword", password, "newPassword", weak), access, 400)
                    .path("code").asText()).isEqualTo("WEAK_PASSWORD");
        }
        post("refresh", body(tokens), null, 200);
        login("owner");
    }

    @Test
    void fifthFailureLocksEvenCorrectPasswordUntilDeadline() throws Exception {
        var bad = Map.of("username", "owner", "password", "bad");
        for (int i = 0; i < 4; i++) post("login", bad, null, 401);
        var locked = post("login", bad, null, 423);
        assertThat(locked.path("code").asText()).isEqualTo("LOGIN_LOCKED");
        assertThat(post("login", Map.of("username", "owner", "password", password), null, 423)).isEqualTo(locked);
        assertThat(jdbc.queryForObject("""
                SELECT locked_until BETWEEN now() + interval '14 minutes' AND now() + interval '15 minutes'
                FROM login_attempt WHERE username = 'owner'
                """, Boolean.class)).isTrue();
        jdbc.update("UPDATE login_attempt SET locked_until = now() - interval '1 second'");
        post("login", bad, null, 401);
        login("owner");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM login_attempt", Integer.class)).isZero();
    }

    @Test
    void nonexistentUserGetsIdenticalLock() throws Exception {
        var bad = Map.of("username", "unknown", "password", password);
        for (int i = 0; i < 4; i++) post("login", bad, null, 401);
        for (int i = 0; i < 2; i++) {
            assertThat(post("login", bad, null, 423).path("code").asText()).isEqualTo("LOGIN_LOCKED");
        }
        login("owner");
    }

    private JsonNode login(String username) throws Exception {
        return post("login", Map.of("username", username, "password", password, "userId", "999"), null, 200);
    }

    private Map<String, String> body(JsonNode tokens) {
        return Map.of("refreshToken", tokens.get("refreshToken").asText());
    }

    private HttpRequest request(String path, Map<String, String> body, String access) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("X-User-Id", owner)
                .header("X-Forwarded-For", "192.0.2." + ++requestNumber)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (access != null) {
            request.header("Authorization", "Bearer " + access);
        }
        return request.build();
    }

    private JsonNode post(String path, Map<String, String> body, String access, int status) throws Exception {
        var response = client.send(request(path, body, access), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("POST " + path).isEqualTo(status);
        if (status == 200) {
            assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        }
        return json.readTree(response.body());
    }
}
