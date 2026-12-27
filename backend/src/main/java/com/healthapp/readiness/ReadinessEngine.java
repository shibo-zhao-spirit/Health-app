package com.healthapp.readiness;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class ReadinessEngine {
    static final String VERSION = "v1";

    // 历史仅含目标日前 14 天，每晚至多一条，按夜等权。
    record Night(long seconds, Double heart) {}
    record Input(Checkin checkin, Long sleepSeconds, Double heart, List<Night> previous,
                 Integer workingSets, Long yesterdaySteps) {
        Double baseline() {
            if (previous.size() < 10) return null;
            var means = previous.stream().filter(n -> n.heart != null).mapToDouble(Night::heart).summaryStatistics();
            return means.getCount() >= 7 ? means.getAverage() : null;
        }

        Double deviationPercent() {
            Double base = baseline();
            return heart == null || base == null ? null : (heart / base - 1) * 100;
        }
    }

    record Dimension(Integer score, double weight, String explanation) {}
    record Result(Integer score, String tier, String confidence, Map<String, Dimension> dimensions,
                  List<String> missing, List<String> hardRules, String suggestion, String ruleVersion) {}

    static Result evaluate(Input input, ReadinessWeights weights) {
        var parts = new LinkedHashMap<String, Dimension>();
        var rules = new ArrayList<String>();
        Checkin c = input.checkin;
        if (c == null) {
            parts.put("checkin", missing("未填写晨间打卡"));
        } else {
            int score = points((12 - (c.fatigue() - 1) - (c.soreness() - 1) - (5 - c.sleepQuality())) * 100.0 / 12);
            parts.put("checkin", new Dimension(score, weights.checkin(),
                    "疲劳 %d/5，酸痛 %d/5，睡眠质量 %d/5".formatted(c.fatigue(), c.soreness(), c.sleepQuality())));
            if (c.fatigue() == 5) rules.add("疲劳达到 5 级");
            if (c.soreness() == 5) rules.add("酸痛达到 5 级");
        }

        Long sleep = input.sleepSeconds;
        if (sleep == null) {
            parts.put("sleep", missing("缺少昨夜睡眠记录"));
        } else {
            parts.put("sleep", new Dimension(points((sleep / 3600.0 - 3) * 20), weights.sleep(),
                    "昨夜睡眠 %d 小时 %d 分钟，按时长计分".formatted(sleep / 3600, sleep / 60 % 60)));
            if (sleep < 5 * 3600) rules.add("昨夜睡眠不足 5 小时");
        }

        Double deviation = input.deviationPercent();
        if (input.heart == null) {
            parts.put("heart", missing("01:00–06:00 无心率样本"));
        } else if (deviation == null) {
            parts.put("heart", missing("个人基线尚不足，前 14 天需 10 晚睡眠且其中 7 晚有心率"));
        } else {
            parts.put("heart", new Dimension(points(100 - 5 * deviation), weights.heart(),
                    String.format(Locale.ROOT, "夜间心率相对个人基线 %+.1f%%，偏高时减分", deviation)));
        }

        Integer sets = input.workingSets;
        parts.put("training", sets == null ? missing("近 48 小时无训练或休息记录")
                : new Dimension(points(100 - 3.0 * sets), weights.training(), "近 48 小时共 " + sets + " 个正式组，不含热身"));
        Long steps = input.yesterdaySteps;
        parts.put("activity", steps == null ? missing("缺少昨日步数")
                : new Dimension(points(100 - Math.max(0, steps - 8000) / 150.0), weights.activity(),
                "昨日 " + steps + " 步，超过 8000 步的部分按活动负荷减分"));

        var missing = parts.keySet().stream().filter(key -> parts.get(key).score == null).toList();
        double available = parts.values().stream().mapToDouble(Dimension::weight).sum();
        parts.replaceAll((key, d) -> d.score == null ? d : new Dimension(d.score, d.weight / available, d.explanation));
        if (c == null && sleep == null) {
            return new Result(null, "UNKNOWN", "LOW", parts, missing, rules, null, VERSION);
        }

        int total = points(parts.values().stream().filter(d -> d.score != null).mapToDouble(d -> d.score * d.weight).sum());
        String tier = !rules.isEmpty() || total < 50 ? "REST" : total < 75 ? "REDUCE" : "NORMAL";
        String confidence = input.previous.size() < 7 || missing.size() >= 2 ? "LOW"
                : missing.isEmpty() ? "HIGH" : "MEDIUM";
        String suggestion = tier.equals("REST") ? "建议休息或大幅减量" : alternate(c);
        return new Result(total, tier, confidence, parts, missing, rules, suggestion, VERSION);
    }

    private static int points(double value) {
        return (int) Math.round(Math.clamp(value, 0, 100));
    }

    private static Dimension missing(String reason) {
        return new Dimension(null, 0, reason);
    }

    private static String alternate(Checkin c) {
        if (c == null || c.soreParts().contains("none")) return null;
        var alternatives = new ArrayList<String>();
        if (!c.soreParts().contains("push")) alternatives.add("推");
        if (!c.soreParts().contains("pull")) alternatives.add("拉");
        if (!c.soreParts().contains("legs") && !c.soreParts().contains("abs")) alternatives.add("腿腹");
        return alternatives.isEmpty() ? "避开酸痛部位，酌情减量" : "避开酸痛部位，可改练" + String.join("或", alternatives);
    }
}
