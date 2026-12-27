package com.healthapp.readiness;

import com.healthapp.readiness.ReadinessEngine.Input;
import com.healthapp.readiness.ReadinessEngine.Night;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Repository
class ReadinessInputs {
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;

    ReadinessInputs(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Training(LocalDate date, String type) {}
    record Coverage(String status, Instant until) {}
    record Overview(Long sleepSeconds, Double heart, Double baseline, Double deviationPercent,
                    Long yesterdaySteps, Training latestTraining, Coverage sleepCoverage,
                    Coverage heartCoverage, Coverage stepsCoverage) {}

    Checkin checkin(long user, LocalDate date) {
        return jdbc.query("""
                SELECT fatigue, sore_parts, soreness, sleep_quality, notes FROM daily_checkin
                WHERE user_id = ? AND date = ?
                """, (rs, row) -> new Checkin(rs.getInt(1), List.of((String[]) rs.getArray(2).getArray()),
                rs.getInt(3), rs.getInt(4), rs.getString(5)), user, date).stream().findFirst().orElse(null);
    }

    Input load(long user, LocalDate date, OffsetDateTime until) {
        LocalDate first = date.minusDays(14);
        var from = first.atStartOfDay(ZONE).toOffsetDateTime();
        // 使用连接的上海时区按结束日分组。取覆盖凌晨的最长一段，排除午睡及多个来源的重复记录。
        var nights = jdbc.query("""
                WITH sleep AS (
                    SELECT end_at::date AS day, floor(max(extract(epoch FROM end_at - start_at)))::bigint AS seconds
                    FROM sleep_session
                    WHERE user_id = ? AND deleted_at IS NULL AND end_at >= ? AND end_at < ?
                      AND start_at < end_at::date + time '06:00'
                    GROUP BY 1
                ), hr AS (
                    SELECT sample_at::date AS day, avg(bpm)::float8 AS mean
                    FROM heart_rate_sample
                    WHERE user_id = ? AND deleted_at IS NULL AND sample_at >= ? AND sample_at < ?
                      AND sample_at::time >= time '01:00' AND sample_at::time < time '06:00'
                    GROUP BY 1
                )
                SELECT day, seconds, mean FROM sleep FULL JOIN hr USING (day)
                """, rs -> {
            var result = new HashMap<LocalDate, Night>();
            while (rs.next()) {
                result.put(rs.getObject(1, LocalDate.class), new Night(rs.getLong(2), rs.getObject(3, Double.class)));
            }
            return result;
        }, user, from, until, user, from, until);
        Night last = nights.getOrDefault(date, new Night(0, null));
        var previous = nights.entrySet().stream().filter(e -> e.getKey().isBefore(date) && e.getValue().seconds() > 0)
                .map(Map.Entry::getValue).toList();

        Long steps = jdbc.queryForObject("""
                SELECT max(value) FROM health_daily_metric
                WHERE user_id = ? AND date = ? AND metric_type = 'steps' AND deleted_at IS NULL
                """, Long.class, user, date.minusDays(1));

        // 无精确时间的旧记录按前两个完整自然日计。显式休息为零组，未记录则缺失。
        Integer sets = jdbc.queryForObject("""
                SELECT CASE WHEN count(s.id) > 0 THEN count(t.session_id) END
                FROM training_session s LEFT JOIN training_set t ON t.session_id = s.id AND NOT t.warmup
                WHERE s.user_id = ? AND ((s.end_at > ? AND s.end_at <= ?) OR
                    (s.end_at IS NULL AND s.date >= ? AND s.date < ?))
                """, Integer.class, user, until.minusHours(48), until, date.minusDays(2), date);
        return new Input(checkin(user, date), last.seconds() > 0 ? last.seconds() : null, last.heart(),
                previous, sets, steps);
    }

    Overview overview(long user, LocalDate date, OffsetDateTime until, Input input) {
        var latest = jdbc.query("""
                SELECT date, type FROM training_session WHERE user_id = ? AND date <= ?
                  AND (end_at IS NULL OR end_at <= ?)
                ORDER BY date DESC, start_at DESC NULLS LAST, id DESC LIMIT 1
                """, (rs, row) -> new Training(rs.getObject(1, LocalDate.class), rs.getString(2)),
                user, date, until).stream().findFirst().orElse(null);
        return new Overview(input.sleepSeconds(), input.heart(), input.baseline(), input.deviationPercent(),
                input.yesterdaySteps(), latest,
                coverage(user, date, "sleep_session", input.sleepSeconds()),
                coverage(user, date, "heart_rate_sample", input.heart()),
                coverage(user, date.minusDays(1), "steps", input.yesterdaySteps()));
    }

    private Coverage coverage(long user, LocalDate day, String metric, Number value) {
        var until = jdbc.queryForObject("""
                SELECT max(data_until) FROM sync_window WHERE user_id = ? AND date = ? AND metric = ?
                """, OffsetDateTime.class, user, day, metric);
        // 空读和权限不足不推进 sync_window，需要从最后一次涉及该范围的批次区分状态。
        var code = jdbc.query("""
                SELECT coalesce(s->>'code', s->>'status') FROM sync_batch b,
                    LATERAL jsonb_array_elements(b.scope_results) s
                WHERE b.user_id = ? AND s->>'date' = ? AND s->>'metric' = ?
                ORDER BY b.created_at DESC LIMIT 1
                """, (rs, row) -> rs.getString(1), user, day.toString(), metric).stream().findFirst().orElse("");
        String status = switch (code) {
            case "NO_PERMISSION" -> "NO_PERMISSION";
            case "READ_FAILED", "PARTIAL", "REVISION_CONFLICT" -> "UNSYNCED";
            default -> value != null ? "AVAILABLE"
                    : until != null || code.equals("EMPTY") || code.equals("APPLIED") ? "EMPTY" : "UNSYNCED";
        };
        return new Coverage(status, until == null ? null : until.toInstant());
    }
}
