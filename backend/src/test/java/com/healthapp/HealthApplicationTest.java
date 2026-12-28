package com.healthapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HealthApplicationTest extends PostgresTestSupport {

    @ParameterizedTest
    @ValueSource(strings = {"dev", "prod"})
    void startsWithPostgresAndExposesHealth(String profile) throws Exception {
        try (var app = start(profile, UUID.randomUUID().toString())) {
            var appJdbc = app.getBean(JdbcTemplate.class);
            assertThat(appJdbc.queryForObject("SELECT inet_server_port()", Integer.class))
                    .isEqualTo(postgres.getPort());
            assertThat(appJdbc.queryForObject("SHOW TIME ZONE", String.class)).isEqualTo("Asia/Shanghai");
            assertThat(jdbc.queryForObject("SHOW server_version", String.class)).startsWith("16.");
            assertThat(jdbc.queryForList("SELECT tablename FROM pg_tables WHERE schemaname = 'public'", String.class))
                    .containsExactlyInAnyOrder("sys_user", "refresh_token", "flyway_schema_history",
                            "sync_batch", "sync_window", "health_daily_metric", "sleep_session", "heart_rate_sample",
                            "exercise", "training_session", "training_set", "daily_checkin", "readiness_snapshot",
                            "login_attempt", "weight_record", "explanation_cache", "explanation_usage");

            int port = app.getWebServer().getPort();
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                    .timeout(Duration.ofSeconds(10)).build();
            try (var client = HttpClient.newHttpClient()) {
                var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(200);
                var health = app.getBean(ObjectMapper.class).readTree(response.body());
                assertThat(health.path("status").asText()).isEqualTo("UP");
                if (profile.equals("dev")) {
                    assertThat(health.at("/components/db/status").asText()).isEqualTo("UP");
                } else {
                    assertThat(health.size()).isEqualTo(1);
                }
            }
        }
    }

    @Test
    void migratesOnceAndNeverResetsOwnerOnRestart() {
        String password = UUID.randomUUID() + "${user.name}";
        String hash;
        try (var app = start("prod", password)) {
            var flyway = app.getBean(Flyway.class);
            flyway.validate();
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            hash = jdbc.queryForObject("SELECT password_hash FROM sys_user WHERE username = 'owner'", String.class);
            assertThat(new BCryptPasswordEncoder().matches(password, hash)).isTrue();
            assertThat(jdbc.queryForObject("SELECT timezone FROM sys_user", String.class)).isEqualTo("Asia/Shanghai");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token", Long.class)).isZero();
        }

        for (String nextPassword : new String[]{null, UUID.randomUUID().toString()}) {
            try (var app = start("prod", nextPassword)) {
                assertThat(app.isActive()).isTrue();
                assertThat(jdbc.queryForList("SELECT password_hash FROM sys_user", String.class)).containsExactly(hash);
                assertThat(jdbc.queryForList(
                        "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class))
                        .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9");
            }
        }
    }

    @Test
    void trainingMigrationPreservesSevenDaysOfExistingMetricsAndSeedsOnce() {
        var db = postgres.getPostgresDatabase();
        Flyway.configure().dataSource(db).target("3").load().migrate();
        jdbc.update("INSERT INTO sys_user (username, password_hash) VALUES ('owner', 'test')");
        jdbc.update("""
                INSERT INTO health_daily_metric (user_id, date, metric_type, source, value, unit)
                SELECT id, date '2026-12-01' + n, 'steps', 'test', 6000 + n, 'count'
                FROM sys_user CROSS JOIN generate_series(0, 6) AS days(n)
                """);
        String week = "SELECT * FROM health_daily_metric ORDER BY date";
        var before = jdbc.queryForList(week);
        assertThat(before).hasSize(7);

        var flyway = Flyway.configure().dataSource(db).load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(6);
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        flyway.validate();
        assertThat(jdbc.queryForList(week)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM exercise", Integer.class)).isEqualTo(27);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM training_session", Integer.class)).isZero();
    }

    @Test
    void refusesToStartWithoutValidJwtSecret() {
        for (String invalid : new String[]{"", "1234", "z".repeat(64)}) {
            assertThatThrownBy(() -> start("prod", UUID.randomUUID().toString(), invalid))
                    .rootCause().hasMessageContaining("JWT_SECRET");
        }
    }

    @Test
    void rejectsInvalidBootstrapPasswordsWithoutCreatingAnAccount() {
        for (String invalid : new String[]{null, " ", "密".repeat(25)}) {
            assertThatThrownBy(() -> start("prod", invalid))
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .rootCause().hasMessageContaining("INITIAL_USER_PASSWORD");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM sys_user", Long.class)).isZero();
        }
    }

    @Test
    void enforcesUniqueKeysAndTokenOwnership() {
        try (var app = start("prod", UUID.randomUUID().toString())) {
            assertThatThrownBy(() -> jdbc.update("""
                    INSERT INTO sys_user (username, password_hash)
                    SELECT username, password_hash FROM sys_user
                    """)).isInstanceOf(DuplicateKeyException.class);

            long userId = jdbc.queryForObject("SELECT id FROM sys_user", Long.class);
            String insert = "INSERT INTO refresh_token (user_id, token_hash, expires_at) "
                    + "VALUES (?, ?, now() + interval '1 day')";
            String tokenHash = UUID.randomUUID().toString();
            jdbc.update(insert, userId, tokenHash);
            assertThatThrownBy(() -> jdbc.update(insert, userId, tokenHash))
                    .isInstanceOf(DuplicateKeyException.class);
            assertThatThrownBy(() -> jdbc.update(insert, -1L, UUID.randomUUID().toString()))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .rootCause().hasMessageContaining("refresh_token_user_id_fkey");
            assertThat(jdbc.queryForObject("SELECT revoked_at IS NULL FROM refresh_token", Boolean.class)).isTrue();
            jdbc.update("UPDATE sys_user SET timezone = DEFAULT");
            assertThat(jdbc.queryForObject("SELECT updated_at > created_at FROM sys_user", Boolean.class)).isTrue();
        }
    }
}
