package com.healthapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.context.support.StandardServletEnvironment;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HealthApplicationTest {

    private EmbeddedPostgres postgres;
    private JdbcTemplate jdbc;

    @BeforeEach
    void startPostgres() throws IOException {
        postgres = EmbeddedPostgres.builder().setServerConfig("listen_addresses", "127.0.0.1").start();
        jdbc = new JdbcTemplate(postgres.getPostgresDatabase());
    }

    @AfterEach
    void stopPostgres() throws IOException {
        if (postgres != null) {
            postgres.close();
        }
    }

    private ServletWebServerApplicationContext start(String profile, String password) {
        var application = new SpringApplication(HealthApplication.class);
        application.setEnvironment(new StandardServletEnvironment() {
            @Override
            public Map<String, Object> getSystemEnvironment() {
                return password == null ? Map.of() : Map.of("INITIAL_USER_PASSWORD", password);
            }
        });
        return (ServletWebServerApplicationContext) application.run(
                "--spring.profiles.active=" + profile,
                "--server.port=0",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + postgres.getPort() + "/postgres",
                "--spring.datasource.username=postgres",
                "--spring.datasource.password=");
    }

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
                    .containsExactlyInAnyOrder("sys_user", "refresh_token", "flyway_schema_history");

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
                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success", Long.class))
                        .isEqualTo(1);
            }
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
