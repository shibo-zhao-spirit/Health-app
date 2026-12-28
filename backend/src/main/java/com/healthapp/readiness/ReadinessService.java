package com.healthapp.readiness;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import static com.healthapp.readiness.ReadinessInputs.ZONE;

@Service
@EnableConfigurationProperties(ReadinessWeights.class)
class ReadinessService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ReadinessInputs inputs;
    private final ReadinessWeights weights;
    private final ExplanationModel model;

    ReadinessService(JdbcTemplate jdbc, ObjectMapper json, ReadinessInputs inputs, ReadinessWeights weights, ExplanationModel model) {
        this.jdbc = jdbc;
        this.json = json;
        this.inputs = inputs;
        this.weights = weights;
        this.model = model;
    }

    record Snapshot(long id, LocalDate date, Integer score, String tier, String confidence,
                    JsonNode dimensions, JsonNode missing, JsonNode hardRules, String suggestion,
                    String ruleVersion, Instant inputUntil, Instant generatedAt) {}
    record Today(LocalDate date, Instant asOf, Checkin checkin, ReadinessInputs.Overview overview, Snapshot snapshot, boolean aiEnabled) {}

    Checkin checkin(long user) {
        return inputs.checkin(user, LocalDate.now(ZONE));
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Today today(long user, Checkin submission, boolean generate) {
        var now = OffsetDateTime.now(ZONE);
        var date = now.toLocalDate();
        if (submission != null) {
            jdbc.update("""
                    INSERT INTO daily_checkin (user_id, date, fatigue, sore_parts, soreness, sleep_quality, notes)
                    VALUES (?, ?, ?, string_to_array(?, ','), ?, ?, ?)
                    ON CONFLICT (user_id, date) DO UPDATE SET fatigue = excluded.fatigue,
                        sore_parts = excluded.sore_parts, soreness = excluded.soreness,
                        sleep_quality = excluded.sleep_quality, notes = excluded.notes
                    """, user, date, submission.fatigue(), String.join(",", submission.soreParts()),
                    submission.soreness(), submission.sleepQuality(), submission.notes());
        }
        var input = inputs.load(user, date, now);
        var snapshot = generate ? append(user, date, now, input)
                : jdbc.query("""
                        SELECT * FROM readiness_snapshot WHERE user_id = ? AND date = ? ORDER BY id DESC LIMIT 1
                        """, this::snapshot, user, date).stream().findFirst().orElse(null);
        return new Today(date, now.toInstant(), input.checkin(), inputs.overview(user, date, now, input), snapshot, model.enabled());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<ReadinessInputs.TrendDay> trends(long user) {
        return inputs.trends(user, OffsetDateTime.now(ZONE));
    }

    java.util.Optional<Snapshot> todaySnapshot(long user, long id) {
        return jdbc.query("""
                SELECT * FROM readiness_snapshot WHERE user_id = ? AND id = ? AND date = ?
                """, this::snapshot, user, id, LocalDate.now(ZONE)).stream().findFirst();
    }

    List<Snapshot> history(long user, LocalDate from, LocalDate to) {
        if (from.getYear() < 1 || to.getYear() > 9999 || to.isBefore(from) || to.isAfter(from.plusDays(365))) {
            throw new IllegalArgumentException("日期范围无效");
        }
        return jdbc.query("""
                SELECT * FROM readiness_snapshot WHERE user_id = ? AND date BETWEEN ? AND ?
                ORDER BY date DESC, id DESC
                """, this::snapshot, user, from, to);
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Snapshot recalculate(long user, LocalDate date) {
        var now = OffsetDateTime.now(ZONE);
        if (date.getYear() < 1 || date.isAfter(now.toLocalDate())) {
            throw new IllegalArgumentException("重算日期无效");
        }
        // 历史重算沿用上次观察时刻，避免把打卡后的训练算到晨间。无快照时以当日中午为界。
        var until = date.equals(now.toLocalDate()) ? now : jdbc.query("""
                SELECT input_until FROM readiness_snapshot WHERE user_id = ? AND date = ? ORDER BY id DESC LIMIT 1
                """, (rs, row) -> rs.getObject(1, OffsetDateTime.class), user, date).stream().findFirst()
                .orElseGet(() -> date.atTime(12, 0).atZone(ZONE).toOffsetDateTime());
        return append(user, date, until, inputs.load(user, date, until));
    }

    private Snapshot append(long user, LocalDate date, OffsetDateTime until, ReadinessEngine.Input input) {
        var result = ReadinessEngine.evaluate(input, weights);
        return jdbc.queryForObject("""
                INSERT INTO readiness_snapshot (user_id, date, score, tier, confidence, dimensions, missing,
                    hard_rules, suggestion, rule_version, input_until)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?) RETURNING *
                """, this::snapshot, user, date, result.score(), result.tier(), result.confidence(),
                json.valueToTree(result.dimensions()).toString(), json.valueToTree(result.missing()).toString(),
                json.valueToTree(result.hardRules()).toString(), result.suggestion(), result.ruleVersion(), until);
    }

    private Snapshot snapshot(ResultSet rs, int row) throws SQLException {
        try {
            return new Snapshot(rs.getLong("id"), rs.getObject("date", LocalDate.class),
                    rs.getObject("score", Integer.class), rs.getString("tier"), rs.getString("confidence"),
                    json.readTree(rs.getString("dimensions")), json.readTree(rs.getString("missing")),
                    json.readTree(rs.getString("hard_rules")), rs.getString("suggestion"), rs.getString("rule_version"),
                    rs.getTimestamp("input_until").toInstant(), rs.getTimestamp("generated_at").toInstant());
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException(invalid);
        }
    }
}
