package com.healthapp.account;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

@Component
@DependsOnDatabaseInitialization
class InitialUserInitializer {

    private final JdbcTemplate jdbc;
    private final ConfigurableEnvironment environment;
    private final BCryptPasswordEncoder passwordEncoder;

    InitialUserInitializer(JdbcTemplate jdbc, ConfigurableEnvironment environment, BCryptPasswordEncoder passwordEncoder) {
        this.jdbc = jdbc;
        this.environment = environment;
        this.passwordEncoder = passwordEncoder;
    }

    @PostConstruct
    void initialize() {
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM sys_user)", Boolean.class))) {
            return;
        }

        // 直接读取环境变量，避免把密码中的 ${...} 当成 Spring 配置占位符。
        String password = (String) environment.getSystemEnvironment().get("INITIAL_USER_PASSWORD");
        if (password == null || password.isBlank() || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalStateException("首次启动需设置 INITIAL_USER_PASSWORD，不能为空且不能超过 72 个 UTF-8 字节");
        }

        // 并发启动时只允许首个实例创建账号，其他实例不修改已有密码。
        String hash = passwordEncoder.encode(password);
        jdbc.update("INSERT INTO sys_user (username, password_hash) VALUES ('owner', ?) "
                + "ON CONFLICT (username) DO NOTHING", hash);
    }
}
