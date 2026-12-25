package com.healthapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class SyncIntegrationTest extends PostgresTestSupport {

    private static final String UNTIL = "2026-01-03T00:00:00+08:00";
    private static final String SLEEP = """
            {"recordKey":"night","startAt":"2026-01-01T23:00:00+08:00","endAt":"2026-01-02T07:00:00+08:00",
             "awakeSeconds":0,"deepSeconds":4200,"remSeconds":null}
            """;
    private static final String NAP = """
            {"recordKey":"nap","startAt":"2026-01-02T12:00:00+08:00","endAt":"2026-01-02T14:00:00+08:00"}
            """;
    private static final String SAMPLE = """
            {"sampleAt":"2026-01-01T17:00:00Z","bpm":62}
            """;
    private static final String NEXT_SAMPLE = """
            {"sampleAt":"2026-01-02T01:01:00+08:00","bpm":68}
            """;

    private final HttpClient client = HttpClient.newHttpClient();
    private final String password = UUID.randomUUID().toString();
    private ServletWebServerApplicationContext app;
    private ObjectMapper json;
    private URI base;
    private String owner;

    @BeforeEach
    void startServer() throws Exception {
        app = start("prod", password);
        json = app.getBean(ObjectMapper.class);
        base = URI.create("http://127.0.0.1:" + app.getWebServer().getPort() + "/api/v1/");
        owner = login("owner");
    }

    @AfterEach
    void closeServer() {
        client.close();
        if (app != null) {
            app.close();
        }
    }

    @Test
    void correctsStepsAndReplaysOriginalResultOnlyForIdenticalBytes() throws Exception {
        String first = batch(steps(0, 2358));
        var result = upload(first);
        assertCounts(result, "SUCCESS", 1, 0, 0);
        assertThat(result.get("duplicate").booleanValue()).isFalse();
        assertThat(Instant.parse(result.get("serverTime").textValue())).isBeforeOrEqualTo(Instant.now());
        assertThat(result.get("scopeResults")).isEqualTo(json.readTree("""
                [{"date":"2026-01-02","metric":"steps","status":"APPLIED","revision":1,
                  "dataUntil":"2026-01-03T00:00:00+08:00"}]
                """));
        assertThat(number("SELECT value FROM health_daily_metric")).isEqualTo(2358);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(first.getBytes(StandardCharsets.UTF_8)));
        assertThat(jdbc.queryForObject("SELECT payload_hash FROM sync_batch", String.class)).isEqualTo(digest);

        var correction = upload(batch(steps(1, 3101)));
        assertCounts(correction, "SUCCESS", 0, 1, 0);
        assertThat(correction.at("/scopeResults/0/revision").asInt()).isEqualTo(2);
        var replay = upload(first);
        assertCounts(replay, "SUCCESS", 1, 0, 0);
        assertThat(replay.get("duplicate").booleanValue()).isTrue();
        assertThat(replay.get("scopeResults")).isEqualTo(result.get("scopeResults"));
        for (String changed : List.of(first + " ", first.replace("2358", "100"))) {
            assertThat(send(request(changed, owner), 409)).isEqualTo(json.readTree("""
                    {"code":"BATCH_ID_CONFLICT"}
                    """));
        }
        assertThat(number("SELECT count(*) FROM sync_batch")).isEqualTo(2);
        assertThat(number("SELECT revision FROM sync_window")).isEqualTo(2);
        assertThat(number("SELECT value FROM health_daily_metric")).isEqualTo(3101);
    }

    @Test
    void revisionsAreIndependentByDayAndSourceButNotDevice() throws Exception {
        String distance = success("distance", 0, "{\"value\":123.4567890123456789,\"unit\":\"m\"}");
        String nextDay = steps(0, 900).replace("2026-01-02", "2026-01-03")
                .replace(UNTIL, "2026-01-03T04:00:00.123456Z");
        String body = batch(steps(0, 2358), distance, nextDay)
                .replace("\"windowEnd\":\"" + UNTIL, "\"windowEnd\":\"2026-01-03T14:00:00+08:00");
        var result = upload(body);
        assertCounts(result, "SUCCESS", 3, 0, 0);
        assertThat(result.at("/scopeResults/2/dataUntil").textValue()).isEqualTo("2026-01-03T12:00:00.123456+08:00");
        assertThat(number("SELECT count(*) FROM health_daily_metric WHERE value = 123.4567890123456789")).isOne();
        assertCounts(upload(batch(steps(0, 10)).replace("example.watch", "phone")), "SUCCESS", 1, 0, 0);
        assertCounts(upload(batch(steps(1, 3101)).replace("设备甲", "设备乙")), "SUCCESS", 0, 1, 0);
        assertThat(number("SELECT count(*) FROM sync_window WHERE revision = 1")).isEqualTo(3);
        assertThat(number("""
                SELECT value FROM health_daily_metric WHERE date = '2026-01-02'
                  AND source = 'example.watch' AND metric_type = 'steps'
                """)).isEqualTo(3101);
    }

    @Test
    void restoresSoftDeletedRowsAndDeletesMissingSleepOnlyOnce() throws Exception {
        var first = upload(batch(steps(0, 2358), success("sleep_session", 0, SLEEP + "," + NAP),
                success("heart_rate_sample", 0, SAMPLE)));
        assertCounts(first, "SUCCESS", 4, 0, 0);
        assertThat(number("""
                SELECT count(*) FROM sleep_session WHERE awake_seconds = 0
                  AND light_seconds IS NULL AND rem_seconds IS NULL AND deep_seconds = 4200
                """)).isOne();
        jdbc.update("UPDATE health_daily_metric SET deleted_at = now()");
        jdbc.update("UPDATE sleep_session SET deleted_at = now() WHERE record_key = 'night'");
        String modified = SLEEP.replace("T07", "T08").replace("4200", "null").replace("0,", "600,");
        String samples = SAMPLE.replace("17:00", "17:01") + "," +
                SAMPLE.replace("2026-01-01T17:00:00Z", "2026-01-02T01:00:00+08:00").replace("62", "69");
        String correction = batch(steps(1, 3101), success("sleep_session", 1, modified),
                success("heart_rate_sample", 1, samples));
        var result = upload(correction);
        assertCounts(result, "SUCCESS", 1, 3, 1, 0);
        assertThat(number("SELECT value FROM health_daily_metric WHERE deleted_at IS NULL")).isEqualTo(3101);
        assertThat(number("SELECT count(*) FROM sleep_session WHERE record_key = 'nap' AND deleted_at IS NOT NULL")).isOne();
        assertThat(number("""
                SELECT awake_seconds FROM sleep_session WHERE record_key = 'night' AND deep_seconds IS NULL
                  AND end_at = '2026-01-02T08:00:00+08:00' AND deleted_at IS NULL
                """)).isEqualTo(600);
        assertThat(number("SELECT bpm FROM heart_rate_sample WHERE sample_at = '2026-01-01T17:00:00Z'"))
                .isEqualTo(69);
        assertThat(number("SELECT count(*) FROM heart_rate_sample")).isEqualTo(2);

        assertCounts(upload(batch(success("sleep_session", 2, modified))), "SUCCESS", 0, 1, 0);
        assertCounts(upload(batch(success("sleep_session", 3, modified + "," + NAP))), "SUCCESS", 0, 2, 0);
        var replay = upload(correction);
        assertCounts(replay, "SUCCESS", 1, 3, 1, 0);
        assertThat(replay.get("duplicate").booleanValue()).isTrue();
        assertThat(replay.get("scopeResults")).isEqualTo(result.get("scopeResults"));
        assertThat(number("SELECT count(*) FROM sleep_session WHERE deleted_at IS NULL")).isEqualTo(2);
        assertThat(number("SELECT revision FROM sync_window WHERE metric = 'sleep_session'")).isEqualTo(4);
    }

    private String fullDetails(int revision) {
        return batch(success("sleep_session", revision, SLEEP + "," + NAP),
                success("heart_rate_sample", revision, SAMPLE + "," + NEXT_SAMPLE));
    }

    @Test
    void protectedReadsAndConflictsLeaveBothDetailWindowsIntact() throws Exception {
        upload(fullDetails(0));
        var windows = jdbc.queryForList("SELECT * FROM sync_window ORDER BY metric");
        for (String status : List.of("SUCCESS", "EMPTY", "NO_PERMISSION", "READ_FAILED", "PARTIAL")) {
            String until = switch (status) {
                case "NO_PERMISSION", "READ_FAILED" -> "null";
                default -> "\"" + UNTIL + "\"";
            };
            boolean partial = status.equals("PARTIAL");
            var result = upload(batch(
                    scope("sleep_session", status, 1, until, partial ? SLEEP : ""),
                    scope("heart_rate_sample", status, 1, until, partial ? SAMPLE : "")));
            assertCounts(result, "FAILED", 0, 0, partial ? 2 : 0);
            assertThat(result.get("scopeResults").size()).isEqualTo(2);
            for (var item : result.get("scopeResults")) {
                assertThat(item.get("status").textValue()).isEqualTo("SKIPPED");
                assertThat(item.get("code").textValue()).isEqualTo(status.equals("SUCCESS") ? "EMPTY" : status);
                assertThat(item.get("revision").intValue()).isOne();
                assertThat(item.get("dataUntil").textValue()).isEqualTo(UNTIL);
            }
        }
        var stale = upload(batch(success("sleep_session", 0, NAP), success("heart_rate_sample", 0, SAMPLE),
                steps(0, 2358)));
        assertCounts(stale, "PARTIAL", 1, 0, 2);
        for (int i = 0; i < 2; i++) {
            assertThat(stale.get("scopeResults").get(i).get("code").textValue()).isEqualTo("REVISION_CONFLICT");
        }
        assertThat(jdbc.queryForList("SELECT * FROM sync_window WHERE metric <> 'steps' ORDER BY metric"))
                .isEqualTo(windows);
        assertThat(number("SELECT count(*) FROM sleep_session WHERE deleted_at IS NULL")).isEqualTo(2);
        assertThat(number("SELECT count(*) FROM heart_rate_sample WHERE deleted_at IS NULL")).isEqualTo(2);
    }

    @Test
    void replacementIsIsolatedByJwtUserAndSourceAndComparesSampleInstants() throws Exception {
        jdbc.update("""
                INSERT INTO sys_user (username, password_hash)
                SELECT 'second', password_hash FROM sys_user WHERE username = 'owner'
                """);
        upload(fullDetails(0));
        upload(fullDetails(0).replace("example.watch", "phone"));
        send(request(fullDetails(0), login("second")), 200);

        String sameInstant = SAMPLE.replace("2026-01-01T17:00:00Z", "2026-01-02T01:00:00+08:00");
        var result = upload(batch(success("sleep_session", 1, NAP), success("heart_rate_sample", 1, sameInstant)));
        assertCounts(result, "SUCCESS", 0, 2, 2, 0);
        assertThat(jdbc.queryForList("""
                SELECT username, source, record_key FROM sleep_session s JOIN sys_user u ON u.id = s.user_id
                WHERE deleted_at IS NOT NULL
                """)).containsExactly(Map.of("username", "owner", "source", "example.watch", "record_key", "night"));
        assertThat(jdbc.queryForList("""
                SELECT username, source, bpm FROM heart_rate_sample h JOIN sys_user u ON u.id = h.user_id
                WHERE deleted_at IS NOT NULL
                """)).containsExactly(Map.of("username", "owner", "source", "example.watch", "bpm", 68));
        assertThat(number("SELECT count(*) FROM heart_rate_sample WHERE deleted_at IS NULL")).isEqualTo(5);
        assertThat(number("SELECT count(*) FROM sleep_session WHERE deleted_at IS NULL")).isEqualTo(5);

        assertCounts(upload(fullDetails(2).replace("\"bpm\":68", "\"bpm\":71")), "SUCCESS", 0, 4, 0);
        assertThat(number("SELECT count(*) FROM heart_rate_sample WHERE deleted_at IS NULL")).isEqualTo(6);
        assertThat(number("SELECT count(*) FROM heart_rate_sample WHERE bpm = 71")).isOne();
    }

    @Test
    void differenceUsesInclusiveWindowStartAndExclusiveDataUntil() throws Exception {
        String before = SAMPLE.replace("17:00:00", "16:59:59.999999");
        String boundary = NEXT_SAMPLE.replace("01:01", "01:02");
        upload(batch(success("sleep_session", 0, SLEEP + "," + NAP),
                success("heart_rate_sample", 0, String.join(",", before, SAMPLE, NEXT_SAMPLE, boundary))));
        String body = batch(
                scope("sleep_session", "SUCCESS", 1, "\"2026-01-02T14:00:00+08:00\"", SLEEP),
                scope("heart_rate_sample", "SUCCESS", 1, "\"2026-01-02T01:02:00+08:00\"", NEXT_SAMPLE))
                .replace("2026-01-02T00:00:00+08:00", "2026-01-02T01:00:00+08:00");
        assertCounts(upload(body), "SUCCESS", 0, 2, 1, 0);
        assertThat(number("SELECT count(*) FROM sleep_session WHERE deleted_at IS NULL")).isEqualTo(2);
        assertThat(number("SELECT count(*) FROM heart_rate_sample WHERE deleted_at IS NULL")).isEqualTo(3);
        assertThat(number("""
                SELECT count(*) FROM heart_rate_sample WHERE deleted_at IS NOT NULL
                    AND sample_at = '2026-01-02T01:00:00+08:00'
                """)).isOne();
    }

    @Test
    void multiDayCorrectionMovesSleepWithoutCountingADeletionOrTouchingAdjacentDay() throws Exception {
        upload(fullDetails(0));
        String tomorrow = "2026-01-04T00:00:00+08:00";
        String moved = SLEEP.replace("2026-01-02T07", "2026-01-03T07").replace("2026-01-01T23", "2026-01-02T23");
        String nextSleep = success("sleep_session", 0, moved).replace(UNTIL, tomorrow)
                .replace("\"date\":\"2026-01-02\"", "\"date\":\"2026-01-03\"");
        String nextSample = success("heart_rate_sample", 0, NEXT_SAMPLE).replace(UNTIL, tomorrow)
                .replace("2026-01-02", "2026-01-03");
        String correction = batch(success("sleep_session", 1, NAP), nextSleep, nextSample)
                .replace("\"windowEnd\":\"" + UNTIL, "\"windowEnd\":\"" + tomorrow);
        assertCounts(upload(correction), "SUCCESS", 1, 2, 0);
        assertCounts(upload(batch(success("sleep_session", 2, NAP), success("heart_rate_sample", 1, SAMPLE))),
                "SUCCESS", 0, 2, 1, 0);
        assertThat(number("SELECT count(*) FROM sleep_session WHERE deleted_at IS NULL")).isEqualTo(2);
        assertThat(number("""
                SELECT count(*) FROM heart_rate_sample WHERE deleted_at IS NULL AND sample_at = '2026-01-03T01:01:00+08:00'
                """)).isOne();
    }

    @Test
    void failedSecondDifferenceRollsBackEarlierDeletionAndCanRetry() throws Exception {
        upload(fullDetails(0));
        String body = batch(success("sleep_session", 1, NAP), success("heart_rate_sample", 1, SAMPLE));
        jdbc.execute("ALTER TABLE heart_rate_sample ADD CONSTRAINT reject_delete CHECK (deleted_at IS NULL)");
        send(request(body, owner), 500);
        assertThat(number("SELECT count(*) FROM sleep_session WHERE deleted_at IS NULL")).isEqualTo(2);
        assertThat(number("SELECT count(*) FROM heart_rate_sample WHERE deleted_at IS NULL")).isEqualTo(2);
        assertThat(number("SELECT count(*) FROM sync_window WHERE revision = 1")).isEqualTo(2);
        assertThat(number("SELECT count(*) FROM sync_batch")).isOne();
        jdbc.execute("ALTER TABLE heart_rate_sample DROP CONSTRAINT reject_delete");
        assertCounts(upload(body), "SUCCESS", 0, 2, 2, 0);
        assertThat(number("SELECT sum(deleted) FROM sync_batch")).isEqualTo(2);
    }

    @Test
    void reportsStaleVersionAndAcceptsRereadUnderNewBatchId() throws Exception {
        upload(batch(steps(0, 3101)));
        String stale = batch(steps(0, 2358), success("sleep_session", 0, SLEEP));
        var conflict = upload(stale);
        assertCounts(conflict, "PARTIAL", 1, 0, 1);
        assertThat(conflict.at("/scopeResults/0")).isEqualTo(json.readTree("""
                {"date":"2026-01-02","metric":"steps","status":"SKIPPED","code":"REVISION_CONFLICT",
                 "revision":1,"dataUntil":"2026-01-03T00:00:00+08:00"}
                """));
        assertThat(number("SELECT value FROM health_daily_metric")).isEqualTo(3101);
        assertCounts(upload(batch(steps(1, 3200))), "SUCCESS", 0, 1, 0);
        assertThat(upload(stale).get("scopeResults")).isEqualTo(conflict.get("scopeResults"));
        var future = upload(batch(success("heart_rate_sample", 9, SAMPLE)));
        assertCounts(future, "FAILED", 0, 0, 1);
        assertThat(future.at("/scopeResults/0/revision").intValue()).isZero();
        assertThat(future.at("/scopeResults/0/dataUntil").isNull()).isTrue();
        assertThat(number("SELECT count(*) FROM sync_window")).isEqualTo(2);
    }

    @Test
    void repeatedEmptyAndUnreliableReadsNeverChangeDataOrWindows() throws Exception {
        upload(batch(steps(0, 2358), success("sleep_session", 0, SLEEP)));
        var windows = jdbc.queryForList("SELECT * FROM sync_window ORDER BY metric");
        for (String status : List.of("EMPTY", "EMPTY", "NO_PERMISSION", "READ_FAILED", "PARTIAL")) {
            String until = switch (status) {
                case "EMPTY", "PARTIAL" -> "\"2026-01-02T12:00:00+08:00\"";
                default -> "null";
            };
            boolean partial = status.equals("PARTIAL");
            String body = batch(scope("steps", status, 1, until, partial ? daily(0) : ""),
                    scope("sleep_session", status, 1, until, partial ? SLEEP.replace("4200", "10") : ""));
            var result = upload(body);
            assertCounts(result, "FAILED", 0, 0, partial ? 2 : 0);
            assertThat(result.get("scopeResults").size()).isEqualTo(2);
            for (var item : result.get("scopeResults")) {
                assertThat(item.get("status").asText()).isEqualTo("SKIPPED");
                assertThat(item.get("code").asText()).isEqualTo(status);
                assertThat(item.get("revision").asInt()).isEqualTo(1);
                assertThat(item.get("dataUntil").asText()).isEqualTo(UNTIL);
            }
            assertThat(jdbc.queryForList("SELECT * FROM sync_window ORDER BY metric")).isEqualTo(windows);
            assertThat(number("SELECT value FROM health_daily_metric WHERE deleted_at IS NULL")).isEqualTo(2358);
            assertThat(number("SELECT deep_seconds FROM sleep_session WHERE deleted_at IS NULL")).isEqualTo(4200);
        }
        var mixed = upload(batch(steps(1, 3101), scope("distance", "NO_PERMISSION", 0, "null", "")));
        assertCounts(mixed, "PARTIAL", 0, 1, 0);
        assertThat(number("SELECT count(*) FROM sync_window")).isEqualTo(2);
    }

    @Test
    void onlyJwtDeterminesOwnershipAndBatchIdIsGlobal() throws Exception {
        jdbc.update("""
                INSERT INTO sys_user (username, password_hash)
                SELECT 'second', password_hash FROM sys_user WHERE username = 'owner'
                """);
        String other = login("second");
        String first = batch(steps(0, 2358), success("sleep_session", 0, SLEEP));
        send(request(first, null), 401);
        send(request(first, "invalid"), 401);
        for (String field : List.of("deviceId", "metric", "value", "recordKey")) {
            send(request(first.replace("\"" + field + "\"", "\"userId\":2,\"" + field + "\""), owner), 400);
        }
        assertThat(number("SELECT count(*) FROM sync_batch")).isZero();
        upload(first);
        assertThat(send(request(first, other), 409)).isEqualTo(json.readTree("""
                {"code":"BATCH_ID_CONFLICT"}
                """));
        String second = batch(steps(0, 900), success("sleep_session", 0, SLEEP.replace("4200", "60")));
        assertCounts(send(request(second, other), 200), "SUCCESS", 2, 0, 0);
        assertCounts(upload(batch(steps(1, 3101))), "SUCCESS", 0, 1, 0);
        assertThat(jdbc.queryForList("""
                SELECT username, value::int, revision, deep_seconds FROM sys_user u
                JOIN health_daily_metric d ON d.user_id = u.id
                JOIN sync_window w ON w.user_id = u.id AND w.metric = 'steps'
                JOIN sleep_session s ON s.user_id = u.id ORDER BY username
                """)).containsExactly(
                Map.of("username", "owner", "value", 3101, "revision", 2L, "deep_seconds", 4200),
                Map.of("username", "second", "value", 900, "revision", 1L, "deep_seconds", 60));
    }

    @Test
    void secondScopeFailureRollsBackDataWindowAndBatchAndAllowsRetry() throws Exception {
        upload(batch(steps(0, 2358)));
        String body = batch(steps(1, 3101), success("sleep_session", 0, SLEEP));
        jdbc.execute("ALTER TABLE sleep_session ADD CONSTRAINT reject_insert CHECK (false)");
        assertThat(send(request(body, owner), 500)).isEqualTo(json.readTree("""
                {"code":"BATCH_WRITE_FAILED"}
                """));
        assertThat(number("SELECT value FROM health_daily_metric")).isEqualTo(2358);
        assertThat(number("SELECT revision FROM sync_window")).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM sync_batch")).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM sleep_session")).isZero();
        jdbc.execute("ALTER TABLE sleep_session DROP CONSTRAINT reject_insert");
        var retry = upload(body);
        assertCounts(retry, "SUCCESS", 1, 1, 0);
        assertThat(retry.get("duplicate").booleanValue()).isFalse();
    }

    @Test
    void concurrentRetriesAndCompetingFirstWritesHaveOneWinner() throws Exception {
        String body = batch(steps(0, 2358));
        var replies = race(body, body);
        assertThat(replies).extracting(r -> r.get("duplicate").booleanValue()).containsExactlyInAnyOrder(true, false);
        assertThat(replies.getFirst().get("scopeResults")).isEqualTo(replies.getLast().get("scopeResults"));
        assertThat(number("SELECT count(*) FROM sync_batch")).isEqualTo(1);
        assertThat(number("SELECT revision FROM sync_window")).isEqualTo(1);

        var competing = race(batch(success("sleep_session", 0, SLEEP)),
                batch(success("sleep_session", 0, SLEEP.replace("4200", "60"))));
        assertThat(competing).extracting(r -> r.at("/scopeResults/0/status").asText())
                .containsExactlyInAnyOrder("APPLIED", "SKIPPED");
        assertThat(competing).extracting(r -> r.at("/scopeResults/0/code").asText())
                .containsExactlyInAnyOrder("", "REVISION_CONFLICT");
        assertThat(number("SELECT revision FROM sync_window WHERE metric = 'sleep_session'")).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM sleep_session")).isEqualTo(1);
    }

    private List<JsonNode> race(String a, String b) throws Exception {
        var first = client.sendAsync(request(a, owner), HttpResponse.BodyHandlers.ofString());
        var second = client.sendAsync(request(b, owner), HttpResponse.BodyHandlers.ofString());
        assertThat(first.join().statusCode()).isEqualTo(200);
        assertThat(second.join().statusCode()).isEqualTo(200);
        return List.of(json.readTree(first.join().body()), json.readTree(second.join().body()));
    }

    @Test
    void rejectsInvalidHeadersWindowsAndRecordsWithoutWriting() throws Exception {
        String valid = batch(steps(0, 2358));
        String sameInstant = SAMPLE.replace("2026-01-01T17:00:00Z", "2026-01-02T01:00:00+08:00");
        for (String invalid : List.of(
                "null", "{", valid + "{}", valid.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
                valid.replace("\"deviceId\"", "\"deviceId\":\"x\",\"deviceId\""),
                valid.replace("Asia/Shanghai", "UTC"), valid.replace("T08:30:00", "T08:30:00.1234567"),
                valid.replace("2026-01-02T00", "2026-01-03T00"), valid.replace("2026-01-02\"", "2026-01-03\""),
                valid.replace("2358", "2.5"), valid.replace("2358", "\"2358\""), valid.replace("count", "m"),
                batch(), batch(steps(-1, 1)), batch(steps(0, 1), steps(0, 2)), batch(success("steps", 0, "")),
                batch(steps(0, 1), success("sleep_session", 0, SLEEP.replace("4200", "-1"))),
                batch(success("sleep_session", 0, SLEEP + "," + SLEEP)),
                batch(success("heart_rate_sample", 0, SAMPLE + "," + sameInstant)),
                batch(success("heart_rate_sample", 0, SAMPLE.replace("2026-01-01T17:00:00Z", UNTIL))),
                batch(scope("steps", "PARTIAL", 0, "null", daily(2))),
                batch(scope("steps", "EMPTY", 0, "null", "")),
                batch(scope("steps", "READ_FAILED", 0, "null", daily(2))),
                batch(scope("steps", "SUCCESS", 0, "\"2026-01-03T00:00:01+08:00\"", daily(2))))) {
            send(request(invalid, owner), 400);
        }
        assertThat(number("SELECT count(*) FROM sync_batch")).isZero();
        assertThat(number("SELECT count(*) FROM sync_window")).isZero();
        assertThat(number("SELECT count(*) FROM health_daily_metric")).isZero();
    }

    private String batch(String... scopes) {
        return """
                {"batchId":"%s","source":"example.watch","deviceId":"设备甲",
                 "windowStart":"2026-01-02T00:00:00+08:00","windowEnd":"2026-01-03T00:00:00+08:00",
                 "timezone":"Asia/Shanghai","readAt":"2026-01-03T08:30:00+08:00","schemaVersion":1,
                 "scopes":[%s]}
                """.formatted(UUID.randomUUID(), String.join(",", scopes));
    }

    private String steps(int revision, int steps) {
        return success("steps", revision, daily(steps));
    }

    private String daily(int steps) {
        return "{\"value\":" + steps + ",\"unit\":\"count\"}";
    }

    private String success(String metric, int revision, String records) {
        return scope(metric, "SUCCESS", revision, "\"" + UNTIL + "\"", records);
    }

    private String scope(String metric, String status, int revision, String until, String records) {
        return """
                {"date":"2026-01-02","metric":"%s","readStatus":"%s","baseRevision":%d,
                 "dataUntil":%s,"records":[%s]}
                """.formatted(metric, status, revision, until, records);
    }

    private void assertCounts(JsonNode result, String status, int inserted, int updated, int skipped) {
        assertCounts(result, status, inserted, updated, 0, skipped);
    }

    private void assertCounts(JsonNode result, String status, int inserted, int updated, int deleted, int skipped) {
        assertThat(result.get("status").asText()).isEqualTo(status);
        assertThat(result.get("inserted").intValue()).isEqualTo(inserted);
        assertThat(result.get("updated").intValue()).isEqualTo(updated);
        assertThat(result.get("deleted").intValue()).isEqualTo(deleted);
        assertThat(result.get("skipped").intValue()).isEqualTo(skipped);
    }

    private int number(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    private String login(String username) throws Exception {
        String body = json.writeValueAsString(Map.of("username", username, "password", password));
        var request = HttpRequest.newBuilder(base.resolve("auth/login")).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return send(request, 200).get("accessToken").textValue();
    }

    private HttpRequest request(String body, String token) {
        var builder = HttpRequest.newBuilder(base.resolve("sync/batches")).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return builder.build();
    }

    private JsonNode send(HttpRequest request, int expected) throws Exception {
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(expected);
        return json.readTree(response.body());
    }

    private JsonNode upload(String body) throws Exception {
        return send(request(body, owner), 200);
    }
}
