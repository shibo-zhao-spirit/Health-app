package com.healthapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class HealthApplicationTest {

    @ParameterizedTest
    @ValueSource(strings = {"dev", "prod"})
    void startsWithPostgresAndExposesHealth(String profile) throws Exception {
        try (var postgres = EmbeddedPostgres.builder()
                .setServerConfig("listen_addresses", "127.0.0.1")
                .start();
             var app = (ServletWebServerApplicationContext) SpringApplication.run(
                     HealthApplication.class,
                     "--spring.profiles.active=" + profile,
                     "--server.port=0",
                     "--DB_URL=jdbc:postgresql://127.0.0.1:" + postgres.getPort() + "/postgres",
                     "--DB_USERNAME=postgres",
                     "--DB_PASSWORD=test")) {
            var jdbc = app.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("SELECT inet_server_port()", Integer.class))
                    .isEqualTo(postgres.getPort());
            assertThat(jdbc.queryForObject("SHOW TIME ZONE", String.class)).isEqualTo("Asia/Shanghai");
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM pg_tables WHERE schemaname = 'public'", Long.class)).isZero();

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
}
