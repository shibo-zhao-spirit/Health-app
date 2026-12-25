package com.healthapp.sync;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.regex.Pattern;

record SyncBatch(String source, List<Scope> scopes) {

    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Pattern TIMESTAMP = Pattern.compile(
            "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(:\\d{2}(\\.\\d{1,6})?)?(Z|[+-]\\d{2}:\\d{2})");
    private static final Map<String, String> UNITS = Map.of(
            "steps", "count", "distance", "m", "active_kcal", "kcal",
            "total_kcal", "kcal", "hr_avg", "bpm", "hr_max", "bpm");
    private static final Set<String> BATCH_FIELDS = Set.of("batchId", "source", "deviceId", "windowStart",
            "windowEnd", "timezone", "readAt", "schemaVersion", "scopes");
    private static final Set<String> SCOPE_FIELDS = Set.of("date", "metric", "readStatus",
            "baseRevision", "dataUntil", "records");
    private static final Set<String> SLEEP_FIELDS = Set.of("recordKey", "startAt", "endAt",
            "awakeSeconds", "lightSeconds", "deepSeconds", "remSeconds");
    private static final Set<String> DAILY_FIELDS = Set.of("value", "unit");
    private static final Set<String> SAMPLE_FIELDS = Set.of("sampleAt", "bpm");

    record Scope(LocalDate date, String metric, String readStatus, long baseRevision,
                 Instant windowStart, Instant dataUntil, JsonNode records) {}
    private record ScopeKey(LocalDate date, String metric) {}
    static class Invalid extends RuntimeException {}

    static UUID idOf(JsonNode root) {
        String value = text(root, "batchId");
        try {
            UUID id = UUID.fromString(value);
            require(id.toString().equalsIgnoreCase(value));
            return id;
        } catch (IllegalArgumentException invalid) {
            throw new Invalid();
        }
    }

    static SyncBatch parse(JsonNode root) {
        checkFields(root, BATCH_FIELDS);
        String source = text(root, "source");
        text(root, "deviceId");
        require(ZONE.getId().equals(text(root, "timezone")));
        require(number(root.path("schemaVersion")) == 1);
        Instant start = time(root, "windowStart");
        Instant end = time(root, "windowEnd");
        require(start.isBefore(end));
        time(root, "readAt");

        JsonNode items = root.path("scopes");
        require(items.isArray() && !items.isEmpty());
        var keys = new HashSet<ScopeKey>();
        var scopes = new ArrayList<Scope>();
        for (JsonNode item : items) {
            Scope scope = parseScope(item, start, end);
            require(keys.add(new ScopeKey(scope.date(), scope.metric())));
            scopes.add(scope);
        }
        return new SyncBatch(source, scopes);
    }

    private static Scope parseScope(JsonNode item, Instant start, Instant end) {
        checkFields(item, SCOPE_FIELDS);
        LocalDate date;
        try {
            date = LocalDate.parse(text(item, "date"));
            require(date.getYear() >= 1 && date.getYear() <= 9999);
        } catch (DateTimeException invalid) {
            throw new Invalid();
        }
        String metric = text(item, "metric");
        require(UNITS.containsKey(metric) || metric.equals("sleep_session") || metric.equals("heart_rate_sample"));
        String status = text(item, "readStatus");
        long base = number(item.path("baseRevision"));
        JsonNode records = item.path("records");
        require(records.isArray());

        Instant midnight = date.atStartOfDay(ZONE).toInstant();
        Instant tomorrow = date.plusDays(1).atStartOfDay(ZONE).toInstant();
        Instant lower = start.isAfter(midnight) ? start : midnight;
        Instant upper = end.isBefore(tomorrow) ? end : tomorrow;
        require(lower.isBefore(upper));
        Instant until = item.path("dataUntil").isNull() ? null : time(item, "dataUntil");
        if (until != null) {
            require(until.isAfter(lower) && !until.isAfter(upper));
        }
        switch (status) {
            case "SUCCESS" -> {
                require(until != null);
                if (records.isEmpty()) {
                    require(!UNITS.containsKey(metric));
                    // 明细完整空读与 EMPTY 共用保护逻辑，不推进服务端窗口。
                    status = "EMPTY";
                }
            }
            case "EMPTY" -> require(until != null && records.isEmpty());
            case "NO_PERMISSION", "READ_FAILED" -> require(until == null && records.isEmpty());
            case "PARTIAL" -> require(until != null || records.isEmpty());
            default -> throw new Invalid();
        }

        if (!records.isEmpty()) {
            validateRecords(metric, records, lower, until);
        }
        return new Scope(date, metric, status, base, lower, until, records);
    }

    private static void validateRecords(String metric, JsonNode records, Instant lower, Instant until) {
        if (UNITS.containsKey(metric)) {
            require(records.size() == 1);
            JsonNode row = records.get(0);
            checkFields(row, DAILY_FIELDS);
            require(UNITS.get(metric).equals(text(row, "unit")));
            JsonNode value = row.path("value");
            require((value.isIntegralNumber() || value.isBigDecimal()) && value.decimalValue().signum() >= 0);
            require(!metric.equals("steps") || value.decimalValue().stripTrailingZeros().scale() <= 0);
            return;
        }

        var keys = new HashSet<String>();
        var samples = new HashSet<Instant>();
        for (JsonNode row : records) {
            Instant at;
            if (metric.equals("sleep_session")) {
                checkFields(row, SLEEP_FIELDS);
                require(keys.add(text(row, "recordKey")));
                at = time(row, "endAt");
                require(time(row, "startAt").isBefore(at));
                for (String stage : List.of("awakeSeconds", "lightSeconds", "deepSeconds", "remSeconds")) {
                    if (row.hasNonNull(stage)) {
                        require(number(row.get(stage)) <= Integer.MAX_VALUE);
                    }
                }
            } else {
                checkFields(row, SAMPLE_FIELDS);
                at = time(row, "sampleAt");
                long bpm = number(row.path("bpm"));
                require(bpm > 0 && bpm <= Integer.MAX_VALUE && samples.add(at));
            }
            require(!at.isBefore(lower) && at.isBefore(until));
        }
    }

    private static void checkFields(JsonNode node, Set<String> allowed) {
        require(node.isObject());
        node.fieldNames().forEachRemaining(name -> require(allowed.contains(name)));
    }

    private static Instant time(JsonNode node, String field) {
        String value = text(node, field);
        require(TIMESTAMP.matcher(value).matches());
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeException invalid) {
            throw new Invalid();
        }
    }

    private static long number(JsonNode value) {
        require(value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0);
        return value.longValue();
    }

    private static String text(JsonNode node, String field) {
        String value = node.path(field).textValue();
        require(value != null && !value.isBlank() && !value.contains("\0"));
        return value;
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new Invalid();
        }
    }
}
