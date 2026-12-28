package com.healthapp.readiness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.healthapp.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class ReadinessIntegrationTest extends PostgresTestSupport {
    private static final String TODAY = "readiness/today";
    private static final String CHECKIN = "checkin/today";
    private static final String VALID = """
            {"fatigue":2,"soreParts":["legs","abs"],"soreness":3,"sleepQuality":4,"notes":"早上"}
            """;
    private final String password = UUID.randomUUID().toString();
    private final HttpClient client = HttpClient.newHttpClient();
    private ServletWebServerApplicationContext app;
    private ObjectMapper json;
    private URI base;
    private String owner;
    private LocalDate today;
    private String history;

    @BeforeEach
    void serve() throws Exception {
        app = start("prod", password);
        json = app.getBean(ObjectMapper.class);
        jdbc = app.getBean(JdbcTemplate.class);
        base = URI.create("http://127.0.0.1:" + app.getWebServer().getPort() + "/api/v1/");
        owner = login("owner");
        today = LocalDate.now(ReadinessInputs.ZONE);
        history = "readiness/history?from=" + today.minusDays(13) + "&to=" + today;
    }

    @AfterEach
    void close() {
        client.close();
        if (app != null) app.close();
    }

    @Test
    void trendsUseShanghaiDatesRealZeroesAndLatestTierOnly() throws Exception {
        jdbc.update("""
                INSERT INTO sleep_session (user_id,source,record_key,start_at,end_at) VALUES
                (1,'w','main',current_date - interval '25 hours',current_date - interval '17 hours'),
                (1,'w','nap',current_date - interval '14 hours',current_date - interval '2 hours')
                """);
        jdbc.update("""
                INSERT INTO heart_rate_sample (user_id,source,sample_at,bpm,deleted_at) VALUES
                (1,'w',current_date - interval '23 hours',50,null),
                (1,'w',current_date - interval '22 hours',60,null),
                (1,'w',current_date - interval '21 hours',99,now()),
                (1,'w',current_date - interval '18 hours',90,null)
                """);
        jdbc.update("""
                INSERT INTO health_daily_metric (user_id,date,metric_type,source,value,unit) VALUES
                (1,current_date-13,'steps','w',0,'count'), (1,current_date-1,'steps','w',100,'count'),
                (1,current_date-1,'steps','x',300,'count')
                """);
        jdbc.update("""
                INSERT INTO training_session (user_id,date,type) VALUES
                (1,current_date-1,'push'), (1,current_date-1,'pull'), (1,current_date-2,'rest')
                """);
        jdbc.update("""
                INSERT INTO training_set (session_id,exercise_id,set_order,weight_kg,reps,rir,warmup) VALUES
                (1,1,1,50,10,1,false),(1,1,2,40,5,1,false),(1,1,3,20,3,1,true),(2,9,1,20.5,10,1,false)
                """);
        call(owner, "PUT", CHECKIN, VALID, 200);
        call(owner, "PUT", CHECKIN, VALID.replace(":2", ":5"), 200);
        var rows = get("trends");
        assertThat(rows).hasSize(14);
        assertThat(rows.at("/0/date").asText()).isEqualTo(today.minusDays(13).toString());
        assertThat(rows.at("/0/steps").isNumber()).isTrue();
        assertThat(rows.at("/0/steps").longValue()).isZero();
        assertThat(rows.at("/1/steps").isNull()).isTrue();
        assertThat(rows.at("/1/volumeKg").isNull()).isTrue();
        assertThat(rows.at("/11/volumeKg").isNumber()).isTrue();
        assertThat(rows.at("/11/sessions").longValue()).isZero();
        assertThat(rows.at("/12/sleepSeconds").intValue()).isEqualTo(28800);
        assertThat(rows.at("/12/heart").doubleValue()).isEqualTo(55);
        assertThat(rows.at("/12/steps").intValue()).isEqualTo(300);
        assertThat(rows.at("/12/sessions").longValue()).isEqualTo(2);
        assertThat(rows.at("/12/volumeKg").doubleValue()).isEqualTo(905);
        assertThat(rows.at("/13/tier").asText()).isEqualTo("REST");
    }

    @Test
    void trendsRejectAnonymousAndIgnoreRequestedUser() throws Exception {
        call(null, "GET", "trends", null, 401);
        call(owner, "PUT", CHECKIN, VALID, 200);
        jdbc.update("INSERT INTO training_session (user_id,date,type) VALUES (1,current_date,'rest')");
        jdbc.update("INSERT INTO sys_user (username,password_hash) SELECT 'other',password_hash FROM sys_user");
        var rows = call(login("other"), "GET", "trends?userId=1", null, 200);
        assertThat(rows).hasSize(14);
        for (var day : rows) {
            for (String key : List.of("sleepSeconds", "heart", "steps", "sessions", "volumeKg", "tier")) {
                assertThat(day.path(key).isNull()).isTrue();
            }
        }
    }

    @Test
    void upsertAppendsAndOnlyJwtOwnerCanRead() throws Exception {
        call(null, "GET", TODAY, null, 401);
        call(null, "PUT", CHECKIN, VALID, 401);
        call(owner, "GET", CHECKIN, null, 204);
        assertThat(get(TODAY).get("snapshot").isNull()).isTrue();
        var empty = call(owner, "POST", TODAY, null, 200).get("snapshot");
        assertThat(empty.path("tier").asText()).isEqualTo("UNKNOWN");
        assertThat(empty.path("score").isNull()).isTrue();

        var first = call(owner, "PUT", CHECKIN, VALID, 200).get("snapshot");
        assertThat(get(CHECKIN)).isEqualTo(json.readTree(VALID));
        assertThat(first.path("suggestion").asText()).contains("推或拉");
        assertThat(first.at("/dimensions/checkin/weight").doubleValue()).isEqualTo(1);
        var last = call(owner, "PUT", CHECKIN, VALID.replace(":2", ":5"), 200).get("snapshot");
        assertThat(last.path("tier").asText()).isEqualTo("REST");
        assertThat(last.path("hardRules")).hasSize(1);
        assertThat(get(TODAY).get("snapshot")).isEqualTo(last);
        assertThat(get(history)).containsExactly(last, first, empty);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM daily_checkin", Integer.class)).isOne();

        jdbc.update("INSERT INTO sys_user (username, password_hash) SELECT 'other', password_hash FROM sys_user");
        String other = login("other");
        call(other, "GET", CHECKIN, null, 204);
        assertThat(call(other, "GET", history + "&userId=1", null, 200)).isEmpty();
        assertThat(call(other, "GET", TODAY, null, 200).get("snapshot").isNull()).isTrue();
        call(other, "PUT", CHECKIN, VALID, 200);
        assertThat(get(CHECKIN).get("fatigue").intValue()).isEqualTo(5);
        assertThat(get(history)).hasSize(3);
    }

    @Test
    void invalidInputsAreRejectedBeforeWriting() throws Exception {
        for (String bad : List.of("null", "{}", VALID.replace(":2", ":0"), VALID.replace(":2", ":2.5"),
                VALID.replace(":3", ":6"), VALID.replace(":4", ":null"), VALID.replace("legs", "none"),
                VALID.replace("legs", "abs"), VALID.replace("legs", "other"), VALID.replace("\"legs\",\"abs\"", ""),
                VALID.replace("{", "{\"userId\":1,"), VALID.replace("{", "{\"date\":\"2024-01-01\","))) {
            call(owner, "PUT", CHECKIN, bad, 400);
        }
        call(owner, "GET", "readiness/history?from=2025-01-02&to=2025-01-01", null, 400);
        call(owner, "GET", CHECKIN, null, 204);
        assertThat(get(history)).isEmpty();
    }

    @Test
    void preservesOldCheckinIfAppendingFails() throws Exception {
        var first = call(owner, "PUT", CHECKIN, VALID, 200).get("snapshot");
        jdbc.update("ALTER TABLE readiness_snapshot ADD CHECK (tier <> 'REST')");
        call(owner, "PUT", CHECKIN, VALID.replace(":2", ":5"), 500);
        assertThat(get(CHECKIN)).isEqualTo(json.readTree(VALID));
        assertThat(get(history)).containsExactly(first);
    }

    @Test
    void respectsSyncCoverageAndAppendsNewScoresAfterCorrections() throws Exception {
        jdbc.update("""
                INSERT INTO sync_window (user_id, date, metric, source, revision, data_until)
                VALUES (1, current_date - 1, 'steps', 'watch', 1, current_date)
                """);
        jdbc.update("""
                INSERT INTO health_daily_metric (user_id, date, metric_type, source, value, unit)
                VALUES (1, current_date - 1, 'steps', 'watch', 5000, 'count')
                """);
        jdbc.update("INSERT INTO training_session (user_id, date, type) VALUES (1, current_date - 1, 'rest')");
        var submitted = call(owner, "PUT", CHECKIN, VALID, 200);
        assertThat(submitted.at("/overview/stepsCoverage/status").asText()).isEqualTo("AVAILABLE");
        assertThat(submitted.at("/overview/stepsCoverage/until").asText())
                .isEqualTo(today.atStartOfDay(ReadinessInputs.ZONE).toInstant().toString());
        var first = submitted.path("snapshot");
        assertThat(first.at("/dimensions/training/score").intValue()).isEqualTo(100);
        assertThat(first.at("/dimensions/activity/score").intValue()).isEqualTo(100);
        jdbc.update("UPDATE health_daily_metric SET value = 23000");
        var revised = call(owner, "POST", TODAY, null, 200).get("snapshot");
        assertThat(revised.at("/dimensions/activity/score").intValue()).isZero();
        assertThat(revised.path("score").intValue()).isLessThan(first.path("score").intValue());
        assertThat(get(history)).containsExactly(revised, first);
    }

    @Test
    void distinguishesMissingPermissionEmptyAndUnsynced() throws Exception {
        jdbc.update("""
                INSERT INTO sync_batch (user_id, batch_id, payload_hash, status, scope_results)
                VALUES (1, ?, repeat('a', 64), 'FAILED', ?::jsonb)
                """, UUID.randomUUID(), """
                [{"date":"%s","metric":"sleep_session","code":"EMPTY"},
                 {"date":"%s","metric":"heart_rate_sample","code":"NO_PERMISSION"}]
                """.formatted(today, today));
        var overview = get(TODAY).get("overview");
        assertThat(overview.at("/sleepCoverage/status").asText()).isEqualTo("EMPTY");
        assertThat(overview.at("/heartCoverage/status").asText()).isEqualTo("NO_PERMISSION");
        assertThat(overview.at("/stepsCoverage/status").asText()).isEqualTo("UNSYNCED");
    }

    @Test
    void recalculationUsesTargetDayAndKeepsEveryVersionPrivate() throws Exception {
        String day = "2025-05-19";
        String path = "readiness/recalculate?date=" + day;
        String range = "readiness/history?from=" + day + "&to=" + day;
        jdbc.update("""
                INSERT INTO daily_checkin (user_id, date, fatigue, sore_parts, soreness, sleep_quality)
                VALUES (1, '2025-05-19', 1, ARRAY['none'], 1, 5)
                """);
        jdbc.update("""
                INSERT INTO sleep_session (user_id, source, record_key, start_at, end_at) VALUES
                (1,'watch','early','2025-05-19 01:00+08','2025-05-19 05:30+08'),
                (1,'watch','later','2025-05-20 01:00+08','2025-05-20 10:00+08')
                """);
        jdbc.update("""
                INSERT INTO training_session (user_id, date, type, start_at, end_at) VALUES
                (1,'2025-05-19','push','2025-05-19 15:00+08','2025-05-19 16:00+08')
                """);
        var early = call(owner, "POST", path, null, 200);
        assertThat(early.path("date").asText()).isEqualTo(day);
        assertThat(early.path("inputUntil").asText()).isEqualTo("2025-05-19T04:00:00Z");
        assertThat(early.path("tier").asText()).isEqualTo("REST");
        assertThat(early.at("/dimensions/checkin/score").intValue()).isEqualTo(100);
        assertThat(early.at("/dimensions/training/score").isNull()).isTrue();
        jdbc.update("UPDATE sleep_session SET start_at = '2025-05-18 21:30+08' WHERE record_key = 'early'");
        var revised = call(owner, "POST", path, null, 200);
        assertThat(revised.path("score").intValue()).isEqualTo(100);
        assertThat(revised.path("tier").asText()).isEqualTo("NORMAL");
        assertThat(revised.path("inputUntil")).isEqualTo(early.path("inputUntil"));
        assertThat(revised.path("id").longValue()).isGreaterThan(early.path("id").longValue());
        assertThat(get(range)).containsExactly(revised, early);
        assertThat(get(TODAY).path("snapshot").isNull()).isTrue();

        jdbc.update("INSERT INTO sys_user (username, password_hash) SELECT 'other', password_hash FROM sys_user");
        var other = login("other");
        var separate = call(other, "POST", path + "&userId=1", null, 200);
        assertThat(separate.path("tier").asText()).isEqualTo("UNKNOWN");
        assertThat(call(other, "GET", range, null, 200)).containsExactly(separate);
        assertThat(get(range)).containsExactly(revised, early);
    }

    @Test
    void recalculationRequiresJwtAndRejectsInvalidOrFutureDays() throws Exception {
        String path = "readiness/recalculate";
        call(null, "POST", path + "?date=" + today, null, 401);
        call(owner, "POST", path, null, 400);
        for (String invalid : List.of(today.plusDays(1).toString(), "2026-02-30", "0000-01-01")) {
            call(owner, "POST", path + "?date=" + invalid, null, 400);
        }
        assertThat(get(history)).isEmpty();
        var current = call(owner, "POST", path + "?date=" + today, null, 200);
        assertThat(get(TODAY).path("snapshot")).isEqualTo(current);
    }

    @Test
    void usesShanghaiNightWindowsPriorBaselineAndOnlyYesterdaySteps() {
        var until = OffsetDateTime.parse("2026-02-20T10:00:00+08:00");
        jdbc.update("""
                INSERT INTO sleep_session (user_id, source, record_key, start_at, end_at, deep_seconds)
                SELECT 1, 'watch', n::text, timestamp '2026-02-19 23:00' - n * interval '1 day',
                        timestamp '2026-02-20 07:00' - n * interval '1 day', n * 60
                FROM generate_series(0, 15) n
                """);
        jdbc.update("""
                INSERT INTO heart_rate_sample (user_id, source, sample_at, bpm)
                SELECT 1, 'watch', timestamp '2026-02-20 01:00' - n * interval '1 day',
                       CASE WHEN n = 0 THEN 64 WHEN n = 15 THEN 120 ELSE 60 END FROM generate_series(0,15) n
                """);
        jdbc.update("""
                INSERT INTO heart_rate_sample (user_id, source, sample_at, bpm, deleted_at) VALUES
                (1, 'watch', '2026-02-20 00:59:59+08', 100, null), (1, 'watch', '2026-02-20 05:59:59+08', 68, null),
                (1, 'watch', '2026-02-20 06:00+08', 120, null), (1, 'watch', '2026-02-20 03:00+08', 100, now())
                """);
        jdbc.update("""
                INSERT INTO health_daily_metric (user_id, date, metric_type, source, value, unit) VALUES
                (1, '2026-02-20', 'steps', 'watch', 12345, 'count'), (1, '2026-02-19', 'steps', 'watch', 5678, 'count')
                """);
        jdbc.update("""
                INSERT INTO training_session (user_id, date, type, start_at, end_at) VALUES
                (1, '2026-02-18', 'push', '2026-02-18 09:00+08', '2026-02-18 09:59+08'),
                (1, '2026-02-18', 'push', '2026-02-18 10:00+08', '2026-02-18 10:01+08')
                """);
        jdbc.update("""
                INSERT INTO training_set (session_id, exercise_id, set_order, weight_kg, reps, rir, warmup)
                VALUES (1,1,1,50,10,2,false), (2,1,1,30,10,3,true), (2,1,2,50,10,2,false)
                """);
        var inputs = app.getBean(ReadinessInputs.class);
        var input = inputs.load(1, until.toLocalDate(), until);
        assertThat(input.heart()).isEqualTo(66.0);
        assertThat(input.previous()).hasSize(14);
        assertThat(input.baseline()).isEqualTo(60.0);
        assertThat(input.deviationPercent()).isCloseTo(10.0, within(1e-6));
        assertThat(input.sleepSeconds()).isEqualTo(28800);
        assertThat(input.yesterdaySteps()).isEqualTo(5678);
        assertThat(input.workingSets()).isOne();
        jdbc.update("INSERT INTO sys_user (username, password_hash) VALUES ('other', 'test')");
        var other = inputs.load(2, until.toLocalDate(), until);
        assertThat(other.previous()).isEmpty();
        assertThat(other.sleepSeconds()).isNull();
        assertThat(other.heart()).isNull();
        assertThat(other.workingSets()).isNull();
        assertThat(other.yesterdaySteps()).isNull();
    }

    @Test
    void weightsUpsertAndDeleteWithinJwtAccountAndQueryLastNinetyDays() throws Exception {
        var path = "weights/" + today;
        jdbc.update("INSERT INTO sys_user (username,password_hash) SELECT 'other',password_hash FROM sys_user");
        var other = login("other");
        call(null, "GET", "weights", null, 401);
        call(null, "PUT", path, "{\"weightKg\":50}", 401);
        call(null, "DELETE", path, null, 401);
        call(owner, "PUT", "weights/" + today.minusDays(90), "{\"weightKg\":50}", 200);
        call(owner, "PUT", "weights/" + today.minusDays(89), "{\"weightKg\":30}", 200);
        call(owner, "PUT", path, "{\"weightKg\":200}", 200);
        var fixed = call(owner, "PUT", path, "{\"weightKg\":65.4}", 200);
        assertThat(fixed.path("weightKg").doubleValue()).isEqualTo(65.4);
        var rows = get("weights");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(1)).isEqualTo(fixed);
        assertThat(call(other, "GET", "weights?userId=1", null, 200)).isEmpty();
        call(other, "PUT", path, "{\"weightKg\":72}", 200);
        call(other, "DELETE", path + "?userId=1", null, 204);
        assertThat(get("weights")).isEqualTo(rows);
        call(owner, "DELETE", path, null, 204);
        assertThat(get("weights")).hasSize(1);
    }

    @Test
    void rejectsInvalidWeightWithoutRoundingOrAcceptingUserId() throws Exception {
        for (var value : List.of("29.9", "200.1", "70.01", "null", "\"60\"", "60,\"userId\":2")) {
            call(owner, "PUT", "weights/" + today, "{\"weightKg\":" + value + "}", 400);
        }
        call(owner, "PUT", "weights/" + today.plusDays(1), "{\"weightKg\":70}", 400);
        assertThat(get("weights")).isEmpty();
    }

    @Test
    void disabledExplanationIsHiddenAndOnlyTodayOwnerCanRequestIt() throws Exception {
        var data = call(owner, "PUT", CHECKIN, VALID, 200);
        assertThat(data.get("aiEnabled").booleanValue()).isFalse();
        String path = TODAY + "/" + data.at("/snapshot/id").asLong() + "/explanation";
        call(null, "POST", path, null, 401);
        assertThat(call(owner, "POST", path, null, 200).path("source").asText()).isEqualTo("DISABLED");
        jdbc.update("INSERT INTO sys_user (username,password_hash) SELECT 'other', password_hash FROM sys_user");
        call(login("other"), "POST", path, null, 404);
        jdbc.update("UPDATE readiness_snapshot SET date = date - 1");
        call(owner, "POST", path, null, 404);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM explanation_cache", Integer.class)).isZero();
    }

    private String login(String name) throws Exception {
        return call(null, "POST", "auth/login",
                json.writeValueAsString(Map.of("username", name, "password", password)), 200).get("accessToken").asText();
    }

    private JsonNode get(String path) throws Exception {
        return call(owner, "GET", path, null, 200);
    }

    private JsonNode call(String token, String method, String path, String body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).header("Content-Type", "application/json")
                .header("X-User-Id", "1")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s %s", method, path, response.body()).isEqualTo(expected);
        return json.readTree(response.body());
    }
}
