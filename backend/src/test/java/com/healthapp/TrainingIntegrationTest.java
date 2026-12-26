package com.healthapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TrainingIntegrationTest extends PostgresTestSupport {

    private static final String SESSIONS = "training/sessions";
    private static final String RANGE = SESSIONS + "?from=2024-12-01&to=2024-12-03";
    private static final String ANY_LATEST = SESSIONS + "/latest";
    private static final String LATEST = ANY_LATEST + "?type=push";
    private static final String SUMMARY = "training/summary?date=2024-12-01";
    private static final String REST = """
            {"date":"2024-12-03","type":"rest","sets":[]}
            """;

    private final HttpClient client = HttpClient.newHttpClient();
    private final String password = UUID.randomUUID().toString();
    private ServletWebServerApplicationContext app;
    private ObjectMapper json;
    private URI base;
    private String owner;
    private String push;

    @BeforeEach
    void startServer() throws Exception {
        app = start("prod", password);
        json = app.getBean(ObjectMapper.class);
        base = URI.create("http://127.0.0.1:" + app.getWebServer().getPort() + "/api/v1/");
        owner = login("owner");
        push = """
                {"date":"2024-12-01","type":"push","startAt":"2024-12-01T18:00:00+08:00",
                 "endAt":"2024-12-01T19:00:00+08:00","notes":"卧推","sets":[
                  {"exerciseId":%1$d,"setOrder":2,"weightKg":62.25,"reps":8,"rir":0,"warmup":false},
                  {"exerciseId":%1$d,"setOrder":1,"weightKg":20,"reps":12,"rir":5,"warmup":true}]}
                """.formatted(exercise("杠铃卧推"));
    }

    @AfterEach
    void closeServer() {
        client.close();
        if (app != null) {
            app.close();
        }
    }

    @Test
    void catalogUsesOnlyConfirmedEquipmentAndRequiresAuthentication() throws Exception {
        call(null, "GET", "exercises", null, 401);
        var catalog = call(owner, "GET", "exercises", null, 200);
        var parts = new HashSet<String>();
        var equipment = new HashSet<String>();
        for (var item : catalog) {
            assertThat(item.get("id").asLong()).isPositive();
            assertThat(item.get("name").asText()).isNotBlank();
            parts.add(item.get("bodyPart").asText());
            equipment.add(item.get("equipmentType").asText());
        }
        assertThat(parts).containsExactlyInAnyOrder("push", "pull", "legs", "abs");
        assertThat(equipment).containsExactlyInAnyOrder("barbell", "dumbbell", "cable", "smith", "chest_press",
                "pec_deck", "lat_pulldown", "seated_row", "leg_press", "leg_extension", "leg_curl",
                "calf_raise", "ab_crunch");
    }

    @Test
    void eachBodyPartHasAtLeastSixExercisesAndFiltersExactly() throws Exception {
        var catalog = get("exercises");
        for (String part : List.of("push", "pull", "legs", "abs")) {
            var expected = json.createArrayNode();
            for (var item : catalog) {
                if (item.get("bodyPart").asText().equals(part)) {
                    expected.add(item);
                }
            }
            assertThat(expected.size()).as(part).isGreaterThanOrEqualTo(6);
            assertThat(get("exercises?bodyPart=" + part)).isEqualTo(expected);
        }
        call(owner, "GET", "exercises?bodyPart=legs_abs", null, 400);
    }

    @Test
    void createsReadsReplacesAndCascadesAllSetsIncludingLegsAndAbs() throws Exception {
        var created = create(push);
        String path = SESSIONS + "/" + created.get("id");
        assertThat(created.get("notes").asText()).isEqualTo("卧推");
        assertThat(Instant.parse(created.get("startAt").asText())).isEqualTo(Instant.parse("2024-12-01T10:00:00Z"));
        assertThat(created.at("/sets/0/warmup").booleanValue()).isTrue();
        assertThat(created.at("/sets/1/weightKg").doubleValue()).isEqualTo(62.25);
        assertThat(created.at("/sets/1/rir").intValue()).isZero();
        assertThat(get(path)).isEqualTo(created);

        String legs = """
                {"date":"2024-12-02","type":"legs_abs","sets":[
                  {"exerciseId":%d,"setOrder":1,"weightKg":500,"reps":1,"rir":2,"warmup":false},
                  {"exerciseId":%d,"setOrder":2,"weightKg":0,"reps":100,"rir":3,"warmup":false}]}
                """.formatted(exercise("腿举"), exercise("器械卷腹"));
        var changed = call(owner, "PUT", path, legs, 200);
        assertThat(changed.get("id")).isEqualTo(created.get("id"));
        assertThat(changed.get("sets")).isEqualTo(json.readTree(legs).get("sets"));
        assertThat(changed.get("notes").isNull()).isTrue();
        assertThat(get(path)).isEqualTo(changed);
        assertThat(get(SESSIONS + "/latest?type=legs_abs")).isEqualTo(changed);
        call(owner, "GET", LATEST, null, 404);

        call(owner, "DELETE", path, null, 204);
        call(owner, "GET", path, null, 404);
        call(owner, "PUT", path, push, 404);
        call(owner, "DELETE", path, null, 404);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM training_set", Integer.class)).isZero();
    }

    @Test
    void rangesIncludeBothDatesAndLatestUsesTrainingTimeNotInsertionOrder() throws Exception {
        var latest = create(push.replace("12-01", "12-02").replace("62.25", "65"));
        var earlier = create(push.replace("12-01", "12-02").replace("18:00", "08:00").replace("19:00", "09:00"));
        var first = create(push);
        var rest = create(REST);
        var pull = create("""
                {"date":"2024-12-04","type":"pull","sets":[
                  {"exerciseId":%d,"setOrder":1,"weightKg":40,"reps":10,"rir":2,"warmup":false}]}
                """.formatted(exercise("高位下拉")));
        assertThat(get(RANGE)).containsExactly(rest, latest, earlier, first);
        assertThat(rest.get("sets")).isEmpty();
        assertThat(get(SESSIONS + "?from=2024-12-02&to=2024-12-02")).containsExactly(latest, earlier);
        assertThat(get(LATEST)).isEqualTo(latest);
        assertThat(get(LATEST + "&before=2024-12-02")).isEqualTo(first);
        call(owner, "GET", LATEST + "&before=2024-12-01", null, 404);
        assertThat(get(SESSIONS + "/latest?type=pull")).isEqualTo(pull);
        assertThat(get(SESSIONS + "/latest?type=rest")).isEqualTo(rest);
    }

    @Test
    void latestWithoutTypeIncludesRestAndFallsBackAcrossTypes() throws Exception {
        call(null, "GET", ANY_LATEST, null, 401);
        call(owner, "GET", ANY_LATEST, null, 404);
        var rest = create(REST);
        var first = create(push);
        var pull = create("""
                {"date":"2024-12-02","type":"pull","sets":[
                  {"exerciseId":%d,"setOrder":1,"weightKg":40,"reps":10,"rir":2,"warmup":false}]}
                """.formatted(exercise("高位下拉")));
        assertThat(get(ANY_LATEST)).isEqualTo(rest);
        assertThat(get(ANY_LATEST + "?before=2024-12-03")).isEqualTo(pull);
        assertThat(get(ANY_LATEST + "?before=2024-12-02")).isEqualTo(first);
        call(owner, "GET", ANY_LATEST + "?before=2024-12-01", null, 404);
        call(owner, "GET", ANY_LATEST + "?type=", null, 400);
        call(owner, "DELETE", SESSIONS + "/" + rest.get("id"), null, 204);
        assertThat(get(ANY_LATEST)).isEqualTo(pull);
    }

    @Test
    void latestBreaksTiesOnTheShanghaiDateAndFallsBackAfterDeletion() throws Exception {
        String timed = push.replace("2024-12-01T18:00:00+08:00", "2024-11-30T16:30:00Z")
                .replace("2024-12-01T19:00:00+08:00", "2024-11-30T17:30:00Z");
        var first = create(timed);
        var second = create(timed.replace("62.25", "67.5"));
        var untimed = create("""
                {"date":"2024-12-01","type":"push","sets":[
                  {"exerciseId":%d,"setOrder":1,"weightKg":60,"reps":10,"rir":1,"warmup":false}]}
                """.formatted(exercise("杠铃卧推")));

        assertThat(get(RANGE)).containsExactly(second, first, untimed);
        var latest = get(LATEST);
        assertThat(latest).isEqualTo(second);
        assertThat(latest.get("sets")).hasSize(2);
        assertThat(latest.at("/sets/1/weightKg").doubleValue()).isEqualTo(67.5);
        call(owner, "DELETE", SESSIONS + "/" + second.get("id"), null, 204);
        assertThat(get(LATEST)).isEqualTo(first);
    }

    @Test
    void dailySummaryCountsOnlyWorkingSetsByPartAndReflectsEditsAndDeletes() throws Exception {
        call(null, "GET", SUMMARY, null, 401);
        call(owner, "GET", "training/summary", null, 400);
        call(owner, "GET", "training/summary?date=2024-02-30", null, 400);
        assertLoad(get(SUMMARY), 0, "0");
        create(push);
        create(push.replace("12-01", "12-02"));
        create(REST);
        assertLoad(get("training/summary?date=2024-12-03"), 0, "0");
        String legs = """
                {"date":"2024-12-01","type":"legs_abs","sets":[
                  {"exerciseId":%1$d,"setOrder":1,"weightKg":20,"reps":15,"rir":5,"warmup":true},
                  {"exerciseId":%1$d,"setOrder":2,"weightKg":80,"reps":10,"rir":2,"warmup":false},
                  {"exerciseId":%1$d,"setOrder":3,"weightKg":72.25,"reps":9,"rir":1,"warmup":false},
                  {"exerciseId":%2$d,"setOrder":4,"weightKg":25,"reps":10,"rir":2,"warmup":false}]}
                """.formatted(exercise("腿举"), exercise("器械卷腹"));
        var created = create(legs);
        var summary = get(SUMMARY);
        assertThat(summary.get("date").asText()).isEqualTo("2024-12-01");
        assertLoad(summary, 4, "2198.25");
        var parts = summary.get("byBodyPart");
        assertLoad(parts.get("push"), 1, "498");
        assertLoad(parts.get("pull"), 0, "0");
        assertLoad(parts.get("legs"), 2, "1450.25");
        assertLoad(parts.get("abs"), 1, "250");

        String path = SESSIONS + "/" + created.get("id");
        call(owner, "PUT", path, legs.replace("72.25", "70"), 200);
        assertLoad(get(SUMMARY), 4, "2178");
        call(owner, "DELETE", path, null, 204);
        assertLoad(get(SUMMARY), 1, "498");
    }

    private void assertLoad(JsonNode summary, int sets, String kg) {
        assertThat(summary.get("workingSets").intValue()).isEqualTo(sets);
        assertThat(summary.get("volumeKg").decimalValue()).isEqualByComparingTo(kg);
    }

    @Test
    void ignoresHeaderAndQueryIdentitiesAndHidesOtherUsersSessions() throws Exception {
        jdbc.update("""
                INSERT INTO sys_user (username, password_hash)
                SELECT 'second', password_hash FROM sys_user WHERE username = 'owner'
                """);
        String other = login("second");
        long ownerId = jdbc.queryForObject("SELECT id FROM sys_user WHERE username = 'owner'", Long.class);
        call(null, "POST", SESSIONS, push, 401);
        var original = create(push);
        String path = SESSIONS + "/" + original.get("id") + "?userId=" + ownerId;
        call(other, "GET", path, null, 404);
        call(other, "PUT", path, REST, 404);
        call(other, "DELETE", path, null, 404);
        call(other, "GET", LATEST + "&userId=" + ownerId, null, 404);
        call(other, "GET", ANY_LATEST + "?userId=" + ownerId, null, 404);
        var hidden = call(other, "GET", SUMMARY + "&userId=" + ownerId, null, 200);
        assertLoad(hidden, 0, "0");
        assertLoad(hidden.at("/byBodyPart/push"), 0, "0");
        assertThat(call(other, "GET", RANGE + "&userId=" + ownerId, null, 200)).isEmpty();
        call(other, "POST", SESSIONS, push.replace("\"date\"", "\"userId\":" + ownerId + ",\"date\""), 400);
        var theirs = call(other, "POST", SESSIONS + "?userId=" + ownerId, push.replace("12-01", "12-02"), 201);
        assertThat(call(other, "GET", LATEST, null, 200)).isEqualTo(theirs);
        assertThat(call(other, "GET", ANY_LATEST, null, 200)).isEqualTo(theirs);
        assertThat(get(ANY_LATEST)).isEqualTo(original);
        assertThat(get(RANGE)).containsExactly(original);
        assertThat(get(LATEST)).isEqualTo(original);
        call(owner, "GET", SESSIONS + "/" + theirs.get("id"), null, 404);
    }

    @Test
    void acceptsTodayButRejectsFutureTrainingAndRestDatesInShanghai() throws Exception {
        var today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        String tomorrow = today.plusDays(1).toString();
        var original = create(REST.replace("2024-12-03", today.toString()));
        String path = SESSIONS + "/" + original.get("id");
        for (String invalid : List.of(push.replace("2024-12-01", tomorrow), REST.replace("2024-12-03", tomorrow))) {
            call(owner, "POST", SESSIONS, invalid, 400);
            call(owner, "PUT", path, invalid, 400);
        }
        assertThat(get(path)).isEqualTo(original);
    }

    @Test
    void rejectsInvalidValuesWithoutChangingTheSession() throws Exception {
        var original = create(push);
        String path = SESSIONS + "/" + original.get("id");
        for (String invalid : List.of(
                "null", "{", push + "{}", push.replace("push", "legs"), push.replace("push", "rest"),
                REST.replace("rest", "push"), push.replace("19:00", "17:00"),
                push.replace("18:00:00+08:00", "18:00:00Z"), push.replace("12-01", "02-30"),
                push.replace("62.25", "-1"), push.replace("62.25", "500.01"), push.replace("62.25", "1.001"),
                push.replace("62.25", "\"60\""), push.replace("62.25", "null"),
                push.replace("\"reps\":8", "\"reps\":0"), push.replace("\"reps\":8,", ""),
                push.replace("\"reps\":8", "\"reps\":101"), push.replace("\"reps\":8", "\"reps\":1.5"),
                push.replace("\"rir\":0", "\"rir\":-1"), push.replace("\"rir\":0", "\"rir\":6"),
                push.replace("\"rir\":0", "\"rir\":0.1"), push.replace("\"rir\":0,", ""),
                push.replace("\"rir\":0", "\"rir\":null"), push.replace("\"rir\":0", "\"rir\":0,\"rir\":1"),
                push.replace(",\"warmup\":false", ""), push.replace("false", "1"),
                push.replace("\"setOrder\":2", "\"setOrder\":1"), push.replace("\"setOrder\":2", "\"setOrder\":0"),
                push.replace("\"exerciseId\":" + exercise("杠铃卧推"), "\"exerciseId\":999999"),
                push.replace("push", "pull"))) {
            call(owner, "PUT", path, invalid, 400);
            call(owner, "POST", SESSIONS, invalid, 400);
        }
        call(owner, "GET", SESSIONS + "?from=2024-12-03&to=2024-12-01", null, 400);
        call(owner, "GET", SESSIONS + "?from=2024-12-03", null, 400);
        call(owner, "GET", LATEST + "&before=2024-02-30", null, 400);
        call(owner, "GET", SESSIONS + "/latest?type=legs", null, 400);
        assertThat(get(RANGE)).containsExactly(original);
    }

    @Test
    void databaseRejectsInvalidLoadsAndRollsBackFailedReplacement() throws Exception {
        var original = create(push);
        for (String change : List.of("weight_kg = -1", "weight_kg = 0.001", "weight_kg = 500.01",
                "reps = 0", "reps = 101", "rir = 6")) {
            assertThatThrownBy(() -> jdbc.update("UPDATE training_set SET " + change))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
        jdbc.update("ALTER TABLE training_set ADD CHECK (weight_kg <> 25)");
        String replacement = push.replace("卧推", "修改").replace("20,\"reps", "25,\"reps");
        call(owner, "PUT", SESSIONS + "/" + original.get("id"), replacement, 500);
        call(owner, "POST", SESSIONS, replacement, 500);
        assertThat(get(RANGE)).containsExactly(original);
    }

    private long exercise(String name) {
        return jdbc.queryForObject("SELECT id FROM exercise WHERE name = ?", Long.class, name);
    }

    private String login(String username) throws Exception {
        String body = json.writeValueAsString(Map.of("username", username, "password", password));
        return call(null, "POST", "auth/login", body, 200).get("accessToken").asText();
    }

    private JsonNode get(String path) throws Exception {
        return call(owner, "GET", path, null, 200);
    }

    private JsonNode create(String body) throws Exception {
        return call(owner, "POST", SESSIONS, body, 201);
    }

    private JsonNode call(String token, String method, String path, String body, int status) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").header("X-User-Id", "1")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s %s", method, path, body).isEqualTo(status);
        return json.readTree(response.body());
    }
}
