package com.healthapp.readiness;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Component
class ExplanationModel {
    private static final String SYSTEM = """
            你是训练准备度规则的中文解释员。只解释给定规则结论，绝不改变档位或评分，
            不编造数据或因果关系，不把缺失项当零，不诊断疾病，不给医疗、用药或额外训练建议。
            只返回一个 JSON 对象，字段仅有 tier 和 text。tier 必须原样复制输入的 tier。
            text 是不超过 100 字的一段中文。以 opening 原文开头，结合分数和缺失项，
            从 facts 逐字选取最能解释结论的一至三句，按重要性自然串联。保留句号，不添加其他文字或换行。
            """;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ObjectMapper json;
    private final String key;
    private final URI endpoint;
    private final String model;
    private final boolean enabled;
    private final int limit;

    ExplanationModel(ConfigurableEnvironment env, ObjectMapper json) {
        this.json = json;
        var vars = env.getSystemEnvironment();
        key = (String) vars.getOrDefault("AI_API_KEY", "");
        model = (String) vars.getOrDefault("AI_MODEL", "");
        endpoint = endpoint((String) vars.getOrDefault("AI_ENDPOINT", ""));
        enabled = Boolean.parseBoolean((String) vars.getOrDefault("AI_ENABLED", "true"))
                && !key.isBlank() && !model.isBlank() && endpoint != null;
        limit = dailyLimit((String) vars.getOrDefault("AI_DAILY_LIMIT", "20"));
    }

    private static URI endpoint(String value) {
        try {
            URI uri = URI.create(value);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null &&
                    uri.getUserInfo() == null && uri.getFragment() == null && uri.getQuery() == null) return uri;
        } catch (IllegalArgumentException ignored) {
            // 错误配置只关闭解释功能，不影响今日页。
        }
        return null;
    }

    private static int dailyLimit(String value) {
        try {
            return Math.max(0, Integer.parseInt(value));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    boolean enabled() { return enabled; }
    int limit() { return limit; }

    String complete(String input) throws IOException, InterruptedException {
        var body = Map.of("model", model, "messages", List.of(
                Map.of("role", "system", "content", SYSTEM),
                Map.of("role", "user", "content", input)));
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        var future = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            var response = future.get(5, TimeUnit.SECONDS);
            if (response.statusCode() != 200) throw new IOException("Model unavailable");
            return json.readTree(response.body()).at("/choices/0/message/content").textValue();
        } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException failure) {
            throw new IOException("Model unavailable");
        } finally {
            future.cancel(true);
        }
    }
}
