package com.healthapp.sync;

import com.healthapp.sync.SyncBatch.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.ZoneOffset;

@Repository
class SyncRecords {

    private final JdbcTemplate jdbc;

    SyncRecords(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // PostgreSQL 同一语句的外层查询看到写入前的快照。用 RETURNING 的键与原表相交，
    // 得到更新数（含恢复），其余为新增。明细按范围一次写入，避免逐条往返。
    int upsert(long user, String source, Scope scope) {
        return switch (scope.metric()) {
            case "sleep_session" -> jdbc.queryForObject("""
                    WITH written AS (
                        INSERT INTO sleep_session (user_id, source, record_key, start_at, end_at,
                                                   awake_seconds, light_seconds, deep_seconds, rem_seconds)
                        SELECT ?, ?, "recordKey", "startAt", "endAt",
                               "awakeSeconds", "lightSeconds", "deepSeconds", "remSeconds"
                        FROM jsonb_to_recordset(?::jsonb) AS r(
                            "recordKey" text, "startAt" timestamptz, "endAt" timestamptz,
                            "awakeSeconds" integer, "lightSeconds" integer, "deepSeconds" integer, "remSeconds" integer)
                        ON CONFLICT (user_id, source, record_key) DO UPDATE SET
                            start_at = EXCLUDED.start_at, end_at = EXCLUDED.end_at,
                            awake_seconds = EXCLUDED.awake_seconds, light_seconds = EXCLUDED.light_seconds,
                            deep_seconds = EXCLUDED.deep_seconds, rem_seconds = EXCLUDED.rem_seconds,
                            deleted_at = NULL
                        RETURNING user_id, source, record_key
                    )
                    SELECT count(*) FROM written JOIN sleep_session USING (user_id, source, record_key)
                    """, Integer.class, user, source, scope.records().toString());
            case "heart_rate_sample" -> jdbc.queryForObject("""
                    WITH written AS (
                        INSERT INTO heart_rate_sample (user_id, source, sample_at, bpm)
                        SELECT ?, ?, "sampleAt", bpm
                        FROM jsonb_to_recordset(?::jsonb) AS r("sampleAt" timestamptz, bpm integer)
                        ON CONFLICT (user_id, source, sample_at) DO UPDATE SET bpm = EXCLUDED.bpm, deleted_at = NULL
                        RETURNING user_id, source, sample_at
                    )
                    SELECT count(*) FROM written JOIN heart_rate_sample USING (user_id, source, sample_at)
                    """, Integer.class, user, source, scope.records().toString());
            default -> {
                var row = scope.records().get(0);
                yield jdbc.queryForObject("""
                        WITH written AS (
                            INSERT INTO health_daily_metric (user_id, date, metric_type, source, value, unit)
                            VALUES (?, ?, ?, ?, ?, ?)
                            ON CONFLICT (user_id, date, metric_type, source) DO UPDATE SET
                                value = EXCLUDED.value, unit = EXCLUDED.unit, deleted_at = NULL
                            RETURNING user_id, date, metric_type, source
                        )
                        SELECT count(*) FROM written JOIN health_daily_metric USING (user_id, date, metric_type, source)
                        """, Integer.class, user, scope.date(), scope.metric(), source,
                        row.get("value").decimalValue(), row.get("unit").textValue());
            }
        };
    }

    int softDeleteMissing(long user, String source, Scope scope) {
        // 空集合会使 NOT EXISTS 对整窗成立，禁止用它执行差集更新。
        if (scope.records().isEmpty() || !scope.readStatus().equals("SUCCESS")) {
            return 0;
        }
        String sql = switch (scope.metric()) {
            case "sleep_session" -> """
                    UPDATE sleep_session s SET deleted_at = statement_timestamp()
                    WHERE s.user_id = ? AND s.source = ? AND s.deleted_at IS NULL
                      AND s.end_at >= ? AND s.end_at < ?
                      AND NOT EXISTS (
                          SELECT 1 FROM jsonb_to_recordset(?::jsonb) AS r("recordKey" text)
                          WHERE r."recordKey" = s.record_key
                      )
                    """;
            case "heart_rate_sample" -> """
                    UPDATE heart_rate_sample h SET deleted_at = statement_timestamp()
                    WHERE h.user_id = ? AND h.source = ? AND h.deleted_at IS NULL
                      AND h.sample_at >= ? AND h.sample_at < ?
                      AND NOT EXISTS (
                          SELECT 1 FROM jsonb_to_recordset(?::jsonb) AS r("sampleAt" timestamptz)
                          WHERE r."sampleAt" = h.sample_at
                      )
                    """;
            default -> null;
        };
        if (sql == null) {
            return 0;
        }
        return jdbc.update(sql, user, source, scope.windowStart().atOffset(ZoneOffset.UTC),
                scope.dataUntil().atOffset(ZoneOffset.UTC), scope.records().toString());
    }
}
