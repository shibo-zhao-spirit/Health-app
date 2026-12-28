package com.healthapp;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SyncSchemaTest extends PostgresTestSupport {

    private long owner;
    private long other;

    @BeforeEach
    void upgradeExistingDatabase() {
        var db = postgres.getPostgresDatabase();
        Flyway.configure().dataSource(db).target("1").load().migrate();
        owner = createUser("owner");
        other = createUser("other");
        jdbc.update("""
                INSERT INTO refresh_token (user_id, token_hash, expires_at)
                VALUES (?, 'existing-token-hash', now() + interval '1 day')
                """, owner);

        Flyway.configure().dataSource(db).target("2").load().migrate();
        jdbc.update("""
                INSERT INTO heart_rate_sample (user_id, source, sample_at, bpm)
                VALUES (?, 'before-v3', '2026-01-01T02:00:00+08:00', 61)
                """, owner);
        Flyway.configure().dataSource(db).target("3").load().migrate();
        var flyway = Flyway.configure().dataSource(db).load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(6);
        flyway.validate();
        assertThat(jdbc.queryForObject("""
                SELECT bpm FROM heart_rate_sample WHERE user_id = ? AND source = 'before-v3' AND deleted_at IS NULL
                """, Integer.class, owner)).isEqualTo(61);
        assertThat(jdbc.queryForObject("""
                SELECT username FROM sys_user JOIN refresh_token ON sys_user.id = refresh_token.user_id
                WHERE token_hash = 'existing-token-hash'
                """, String.class)).isEqualTo("owner");
    }

    private long createUser(String name) {
        return jdbc.queryForObject("INSERT INTO sys_user (username, password_hash) VALUES (?, 'test') RETURNING id",
                Long.class, name);
    }

    @Test
    void batchIdIsGloballyUniqueAndReferencesAUser() {
        String sql = """
                INSERT INTO sync_batch (batch_id, user_id, payload_hash, status)
                VALUES (?, ?, repeat('a', 64), 'SUCCESS')
                """;
        UUID id = UUID.randomUUID();
        jdbc.update(sql, id, owner);
        assertThat(jdbc.queryForObject("""
                SELECT inserted + updated + deleted + skipped = 0 AND scope_results = '[]'::jsonb
                  AND created_at IS NOT NULL FROM sync_batch
                """, Boolean.class)).isTrue();
        assertThatThrownBy(() -> jdbc.update(sql, id, other)).isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update(sql, UUID.randomUUID(), -1L))
                .isInstanceOf(DataIntegrityViolationException.class)
                .rootCause().extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("23503");
        rejectsCheck("UPDATE sync_batch SET skipped = -1");
    }

    @Test
    void windowHasIndependentRevisionsPerUserDayMetricAndSource() {
        String sql = """
                INSERT INTO sync_window (user_id, date, metric, source, updated_at)
                VALUES (?, date '2026-01-01' + ?, ?, ?, '2000-01-01T00:00:00Z')
                """;
        jdbc.update(sql, owner, 0, "steps", "a");
        assertThatThrownBy(() -> jdbc.update(sql, owner, 0, "steps", "a"))
                .isInstanceOf(DuplicateKeyException.class);
        jdbc.update(sql, owner, 1, "steps", "a");
        jdbc.update(sql, owner, 0, "distance", "a");
        jdbc.update(sql, owner, 0, "steps", "b");
        jdbc.update(sql, other, 0, "steps", "a");
        jdbc.update(sql, owner, 0, "sleep_session", "a");
        jdbc.update(sql, owner, 0, "heart_rate_sample", "a");
        assertThat(jdbc.update("""
                UPDATE sync_window SET revision = 1, data_until = '2026-01-01T08:00:00+08:00'
                WHERE user_id = ? AND date = '2026-01-01' AND metric = 'steps' AND source = 'a'
                """, owner)).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT updated_at > '2000-01-01T00:00:00Z' AND data_until = '2026-01-01T00:00:00Z'
                FROM sync_window WHERE revision = 1
                """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM sync_window WHERE revision = 0", Integer.class))
                .isEqualTo(6);
        rejectsCheck("UPDATE sync_window SET revision = -1");
        rejectsCheck(sql, owner, 0, "hrv", "a");
    }

    @Test
    void dailyMetricsEnforceTypesAndKeepTheKeyAfterSoftDeletion() {
        String sql = """
                INSERT INTO health_daily_metric (user_id, date, metric_type, source, value, unit)
                VALUES (?, date '2026-01-01' + ?, ?, ?, ?, ?)
                """;
        jdbc.update(sql, owner, 0, "steps", "a", 100, "count");
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NULL FROM health_daily_metric", Boolean.class)).isTrue();
        jdbc.update("UPDATE health_daily_metric SET deleted_at = now()");
        assertThat(jdbc.queryForObject("SELECT value FROM health_daily_metric WHERE deleted_at IS NOT NULL",
                Integer.class)).isEqualTo(100);
        assertThatThrownBy(() -> jdbc.update(sql, owner, 0, "steps", "a", 105, "count"))
                .isInstanceOf(DuplicateKeyException.class);
        assertThat(jdbc.update("UPDATE health_daily_metric SET deleted_at = NULL, value = 105 "
                + "WHERE deleted_at IS NOT NULL")).isOne();
        jdbc.update(sql, owner, 1, "steps", "a", 10, "count");
        jdbc.update(sql, owner, 0, "steps", "b", 20, "count");
        jdbc.update(sql, other, 0, "steps", "a", 30, "count");
        jdbc.update(sql, owner, 0, "distance", "a", 125.5, "m");
        jdbc.update(sql, owner, 0, "active_kcal", "a", 50, "kcal");
        jdbc.update(sql, owner, 0, "total_kcal", "a", 200, "kcal");
        jdbc.update(sql, owner, 0, "hr_avg", "a", 70.5, "bpm");
        jdbc.update(sql, owner, 0, "hr_max", "a", 120, "bpm");
        for (String metric : new String[]{"resting_hr", "spo2", "stress", "hrv", "sleep_session", "heart_rate_sample"}) {
            rejectsCheck(sql, owner, 0, metric, "a", 1, "bpm");
        }
        rejectsCheck(sql, owner, 2, "steps", "a", 1.5, "count");
        rejectsCheck(sql, owner, 2, "distance", "a", 1, "kcal");
    }

    @Test
    void sleepKeySurvivesSoftDeletionAndUnknownStagesDifferFromZero() {
        String sql = """
                INSERT INTO sleep_session (user_id, source, record_key, start_at, end_at, deep_seconds)
                VALUES (?, ?, ?, '2026-01-01T23:00:00+08:00', '2026-01-02T07:00:00+08:00', 0)
                """;
        jdbc.update(sql, owner, "a", "night");
        assertThat(jdbc.queryForObject("""
                SELECT deep_seconds = 0 AND rem_seconds IS NULL AND deleted_at IS NULL FROM sleep_session
                """, Boolean.class)).isTrue();
        jdbc.update("UPDATE sleep_session SET deleted_at = now()");
        assertThatThrownBy(() -> jdbc.update(sql, owner, "a", "night")).isInstanceOf(DuplicateKeyException.class);
        assertThat(jdbc.update("UPDATE sleep_session SET deleted_at = NULL WHERE deleted_at IS NOT NULL")).isOne();
        jdbc.update(sql, owner, "b", "night");
        jdbc.update(sql, owner, "a", "nap");
        jdbc.update(sql, other, "a", "night");
        rejectsCheck("UPDATE sleep_session SET deep_seconds = -1");
        rejectsCheck("UPDATE sleep_session SET end_at = start_at");
    }

    @Test
    void sampleKeyUsesTheInstantRegardlessOfOffset() {
        String sql = """
                INSERT INTO heart_rate_sample (user_id, source, sample_at, bpm)
                VALUES (?, ?, ?::timestamptz, ?)
                """;
        String instant = "2026-01-01T01:00:00+08:00";
        jdbc.update(sql, owner, "a", instant, 65);
        assertThatThrownBy(() -> jdbc.update(sql, owner, "a", "2025-12-31T17:00:00Z", 68))
                .isInstanceOf(DuplicateKeyException.class);
        jdbc.update(sql, owner, "a", "2026-01-01T01:00:01+08:00", 65);
        jdbc.update(sql, owner, "b", instant, 66);
        jdbc.update(sql, other, "a", instant, 67);
        rejectsCheck(sql, owner, "c", instant, 0);
    }

    private void rejectsCheck(String sql, Object... params) {
        assertThatThrownBy(() -> jdbc.update(sql, params))
                .isInstanceOf(DataIntegrityViolationException.class)
                .rootCause().extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("23514");
    }
}
