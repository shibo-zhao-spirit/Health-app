package com.healthapp;

import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootApplication
public class HealthApplication {

    public static void main(String[] args) {
        SpringApplication.run(HealthApplication.class, args);
    }

    @Bean
    ApplicationRunner verifyDatabaseConnection(JdbcTemplate jdbc) {
        return args -> jdbc.queryForObject("SELECT 1", Integer.class);
    }
}
