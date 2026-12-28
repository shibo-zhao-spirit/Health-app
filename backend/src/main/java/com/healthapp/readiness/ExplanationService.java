package com.healthapp.readiness;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.healthapp.readiness.ReadinessService.Snapshot;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

@Service
class ExplanationService {
    private static final Map<String, String> TIERS = Map.of(
            "NORMAL", "可正常训练", "REDUCE", "建议减量", "REST", "建议休息", "UNKNOWN", "暂无法判断");
    private static final Map<String, String> NAMES = Map.of(
            "checkin", "主观打卡", "sleep", "睡眠时长", "heart", "夜间心率偏离",
            "training", "近 48 小时训练负荷", "activity", "昨日活动量");

    private final ExplanationModel model;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;

    ExplanationService(ExplanationModel model, JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager tx) {
        this.model = model;
        this.jdbc = jdbc;
        this.json = json;
        this.transactions = new TransactionTemplate(tx);
    }

    record Result(String source, String text) {}

    Result explain(Snapshot snapshot) {
        if (!model.enabled()) return new Result("DISABLED", "未启用");
        var original = new StringJoiner("。", "", "。");
        snapshot.hardRules().forEach(rule -> original.add(rule.asText()));
        snapshot.dimensions().forEach(d -> original.add(d.path("explanation").asText()));
        var fallback = new Result("RULE", original.toString());
        try {
            // 先提交占位和额度，再请求模型。并发请求、重启和超时均不会重复扣费。
            boolean reserved = Boolean.TRUE.equals(transactions.execute(status -> reserve(snapshot.id())));
            if (!reserved) {
                String cached = jdbc.queryForObject("SELECT summary FROM explanation_cache WHERE snapshot_id = ?",
                        String.class, snapshot.id());
                return cached == null ? fallback : new Result("AI", cached);
            }
            var opening = opening(snapshot);
            var facts = facts(snapshot);
            var input = json.createObjectNode().put("tier", snapshot.tier()).put("score", snapshot.score())
                    .put("opening", opening);
            input.set("dimensions", snapshot.dimensions());
            input.set("missing", snapshot.missing());
            input.set("hardRules", snapshot.hardRules());
            input.set("facts", json.valueToTree(facts));
            String reply = model.complete(input.toString());
            String summary = validate(reply, snapshot.tier(), opening, facts);
            if (summary == null) return fallback;
            jdbc.update("UPDATE explanation_cache SET summary = ? WHERE snapshot_id = ?", summary, snapshot.id());
            return new Result("AI", summary);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return fallback;
        } catch (IOException | RuntimeException unavailable) {
            return fallback;
        }
    }

    private boolean reserve(long id) {
        int inserted = jdbc.update("""
                INSERT INTO explanation_cache(snapshot_id) VALUES (?) ON CONFLICT DO NOTHING
                """, id);
        if (inserted == 0 || model.limit() <= 0) return false;
        return jdbc.update("""
                INSERT INTO explanation_usage(date, calls) VALUES (?, 1)
                ON CONFLICT (date) DO UPDATE SET calls = explanation_usage.calls + 1
                WHERE explanation_usage.calls < ?
                """, LocalDate.now(ReadinessInputs.ZONE), model.limit()) == 1;
    }

    private static String opening(Snapshot s) {
        if (s.score() == null) return "晨间打卡和昨夜睡眠均缺失，今日准备度暂无法判断。";
        String score = "今日准备度为" + s.score() + "分，";
        if (s.hardRules().isEmpty()) return score + TIERS.get(s.tier()) + "。";
        var reasons = new StringJoiner("、");
        s.hardRules().forEach(rule -> reasons.add(rule.asText()));
        return score + "因" + reasons + "，" + TIERS.get(s.tier()) + "。";
    }

    private static List<String> facts(Snapshot s) {
        var facts = new ArrayList<String>();
        s.dimensions().fields().forEachRemaining(entry -> {
            var dimension = entry.getValue();
            facts.add(dimension.path("explanation").asText() + "。");
            if (dimension.path("score").isNumber()) {
                facts.add(NAMES.get(entry.getKey()) + "这一项得了" + dimension.get("score").asInt() + "分。");
            }
        });
        if (!s.missing().isEmpty()) {
            var missing = new StringJoiner("、");
            s.missing().forEach(key -> missing.add(NAMES.get(key.asText())));
            facts.add(missing + "未计入评分。");
        }
        return facts;
    }

    // 只接受本次快照能逐句验证的文字，档位字段和正文均需匹配。
    private String validate(String reply, String tier, String opening, List<String> facts) throws IOException {
        if (reply == null || reply.length() > 2048) return null;
        var output = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(reply);
        if (output == null || !output.isObject() || output.size() != 2 ||
                !tier.equals(output.path("tier").textValue())) return null;
        String text = output.path("text").textValue();
        if (text == null || !text.startsWith(opening) || text.codePointCount(0, text.length()) > 100) return null;
        String rest = text.substring(opening.length());
        var unused = new HashSet<>(facts);
        for (int i = 0; i < 3; i++) {
            int end = rest.indexOf('。');
            if (end < 0 || !unused.remove(rest.substring(0, end + 1))) return null;
            rest = rest.substring(end + 1);
            if (rest.isEmpty()) return text;
        }
        return null;
    }
}
