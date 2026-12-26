package com.healthapp.training;

import com.healthapp.training.TrainingSession.TrainingSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
class TrainingService {

    private static final List<String> BODY_PARTS = List.of("push", "pull", "legs", "abs");
    private final JdbcTemplate jdbc;

    TrainingService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Exercise(long id, String name, String bodyPart, String equipmentType) {}

    List<Exercise> exercises(String bodyPart) {
        TrainingSession.require(bodyPart == null || BODY_PARTS.contains(bodyPart));
        return jdbc.query("""
                SELECT id, name, body_part, equipment_type FROM exercise
                WHERE body_part = COALESCE(?, body_part) ORDER BY id
                """,
                (rs, row) -> new Exercise(rs.getLong("id"), rs.getString("name"),
                        rs.getString("body_part"), rs.getString("equipment_type")), bodyPart);
    }

    record Load(long workingSets, BigDecimal volumeKg) {}
    record DailySummary(LocalDate date, long workingSets, BigDecimal volumeKg, Map<String, Load> byBodyPart) {}

    DailySummary summary(long user, LocalDate date) {
        TrainingSession.checkDate(date);
        return jdbc.query("""
                SELECT e.body_part, count(*) AS working_sets, sum(t.weight_kg * t.reps) AS volume_kg
                FROM training_session s
                JOIN training_set t ON t.session_id = s.id
                JOIN exercise e ON e.id = t.exercise_id
                WHERE s.user_id = ? AND s.date = ? AND NOT t.warmup
                GROUP BY e.body_part
                """, rs -> {
            var parts = new LinkedHashMap<String, Load>();
            BODY_PARTS.forEach(part -> parts.put(part, new Load(0, BigDecimal.ZERO)));
            long count = 0;
            var volume = BigDecimal.ZERO;
            while (rs.next()) {
                var load = new Load(rs.getLong("working_sets"), rs.getBigDecimal("volume_kg"));
                parts.put(rs.getString("body_part"), load);
                count += load.workingSets();
                volume = volume.add(load.volumeKg());
            }
            return new DailySummary(date, count, volume, parts);
        }, user, date);
    }

    @Transactional
    public TrainingSession create(long user, TrainingSession input) {
        validate(input);
        long id = jdbc.queryForObject("""
                INSERT INTO training_session (user_id, date, type, start_at, end_at, notes)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, user, input.date(), input.type(), input.startAt(), input.endAt(), input.notes());
        insertSets(id, input.sets());
        return get(user, id);
    }

    @Transactional
    public TrainingSession replace(long user, long id, TrainingSession input) {
        validate(input);
        // 先按归属更新并锁定父行，再替换组。并发编辑同一条记录时不会混入另一版的组。
        int updated = jdbc.update("""
                UPDATE training_session SET date = ?, type = ?, start_at = ?, end_at = ?, notes = ?
                WHERE user_id = ? AND id = ?
                """, input.date(), input.type(), input.startAt(), input.endAt(), input.notes(), user, id);
        if (updated == 0) {
            throw new TrainingSession.NotFound();
        }
        jdbc.update("DELETE FROM training_set WHERE session_id = ?", id);
        insertSets(id, input.sets());
        return get(user, id);
    }

    private void validate(TrainingSession input) {
        input.validate();
        if (input.sets().isEmpty()) {
            return;
        }
        var allowed = Set.copyOf(jdbc.queryForList("""
                SELECT id FROM exercise WHERE body_part = ? OR (? = 'legs_abs' AND body_part IN ('legs', 'abs'))
                """, Long.class, input.type(), input.type()));
        for (var set : input.sets()) {
            TrainingSession.require(allowed.contains(set.exerciseId()));
        }
    }

    private void insertSets(long sessionId, List<TrainingSet> sets) {
        if (sets.isEmpty()) {
            return;
        }
        jdbc.batchUpdate("""
                INSERT INTO training_set (session_id, exercise_id, set_order, weight_kg, reps, rir, warmup)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, sets, sets.size(), (ps, set) -> {
            ps.setLong(1, sessionId);
            ps.setLong(2, set.exerciseId());
            ps.setInt(3, set.setOrder());
            ps.setBigDecimal(4, set.weightKg());
            ps.setInt(5, set.reps());
            ps.setInt(6, set.rir());
            ps.setBoolean(7, set.warmup());
        });
    }

    void delete(long user, long id) {
        if (jdbc.update("DELETE FROM training_session WHERE user_id = ? AND id = ?", user, id) == 0) {
            throw new TrainingSession.NotFound();
        }
    }

    TrainingSession get(long user, long id) {
        return one(sessions(user, "AND id = ?", id));
    }

    List<TrainingSession> range(long user, LocalDate from, LocalDate to) {
        TrainingSession.checkDate(from);
        TrainingSession.checkDate(to);
        TrainingSession.require(!from.isAfter(to));
        return sessions(user, "AND date BETWEEN ? AND ?", from, to);
    }

    TrainingSession latest(long user, String type, LocalDate before) {
        if (type != null) {
            TrainingSession.checkType(type);
        }
        if (before != null) {
            TrainingSession.checkDate(before);
        }
        // LIMIT 必须在关联训练组之前生效，保留最近一次训练的全部组。
        return one(sessions(user, """
                AND type = COALESCE(?, type) AND date < COALESCE(?::date, 'infinity'::date)
                ORDER BY date DESC, start_at DESC NULLS LAST, id DESC LIMIT 1
                """, type, before));
    }

    private TrainingSession one(List<TrainingSession> rows) {
        if (rows.isEmpty()) {
            throw new TrainingSession.NotFound();
        }
        return rows.getFirst();
    }

    private List<TrainingSession> sessions(long user, String filter, Object... args) {
        String sql = """
                SELECT s.*, t.exercise_id, t.set_order, t.weight_kg, t.reps, t.rir, t.warmup
                FROM (SELECT id, date, type, start_at, end_at, notes FROM training_session WHERE user_id = ? %s) s
                LEFT JOIN training_set t ON t.session_id = s.id
                ORDER BY s.date DESC, s.start_at DESC NULLS LAST, s.id DESC, t.set_order
                """.formatted(filter);
        var params = new Object[args.length + 1];
        params[0] = user;
        System.arraycopy(args, 0, params, 1, args.length);
        return jdbc.query(sql, rs -> {
            var result = new ArrayList<TrainingSession>();
            while (rs.next()) {
                long id = rs.getLong("id");
                if (result.isEmpty() || result.getLast().id() != id) {
                    result.add(new TrainingSession(id, rs.getObject("date", LocalDate.class), rs.getString("type"),
                            rs.getObject("start_at", OffsetDateTime.class), rs.getObject("end_at", OffsetDateTime.class),
                            rs.getString("notes"), new ArrayList<>()));
                }
                if (rs.getObject("set_order") != null) {
                    result.getLast().sets().add(new TrainingSet(rs.getLong("exercise_id"), rs.getInt("set_order"),
                            rs.getBigDecimal("weight_kg"), rs.getInt("reps"), rs.getInt("rir"), rs.getBoolean("warmup")));
                }
            }
            return result;
        }, params);
    }
}
