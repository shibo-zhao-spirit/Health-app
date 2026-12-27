package com.healthapp;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.context.support.StandardServletEnvironment;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;

public abstract class PostgresTestSupport {

    protected EmbeddedPostgres postgres;
    protected JdbcTemplate jdbc;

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

    protected ServletWebServerApplicationContext start(String profile, String password) {
        return start(profile, password, HexFormat.of().formatHex(new SecureRandom().generateSeed(32)));
    }

    protected ServletWebServerApplicationContext start(String profile, String password, String secret) {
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
                "--JWT_SECRET=" + secret,
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + postgres.getPort() + "/postgres",
                "--spring.datasource.username=postgres",
                "--spring.datasource.password=");
    }
}
