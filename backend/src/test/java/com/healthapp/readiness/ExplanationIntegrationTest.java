package com.healthapp.readiness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.healthapp.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ExplanationIntegrationTest extends PostgresTestSupport {
    private ServletWebServerApplicationContext app;
    private ExplanationService service;
    private ObjectMapper json;
    private final ExplanationModel model = mock(ExplanationModel.class);

    @BeforeEach
    void prepare() {
        app = start("prod", UUID.randomUUID().toString());
        jdbc = app.getBean(JdbcTemplate.class);
        json = app.getBean(ObjectMapper.class);
        when(model.enabled()).thenReturn(true);
        when(model.limit()).thenReturn(20);
        service = new ExplanationService(model, jdbc, json, app.getBean(PlatformTransactionManager.class));
    }

    @AfterEach
    void close() {
        if (app != null) app.close();
    }

    private ReadinessService.Snapshot snapshot() {
        var checkin = new Checkin(5, List.of("none"), 1, 5, "不应发给模型的备注");
        return app.getBean(ReadinessService.class).today(1, checkin, true).snapshot();
    }

    @Test
    void sendsOnlySnapshotFactsAndCachesVerifiedExplanation() throws Exception {
        var snapshot = snapshot();
        when(model.complete(anyString())).thenAnswer(call -> {
            String body = call.getArgument(0);
            var input = json.readTree(body);
            assertThat(body).doesNotContain("备注", "userId", "weightKg", "password", "notes");
            assertThat(input.path("score").asInt()).isEqualTo(snapshot.score());
            assertThat(input.path("dimensions")).isEqualTo(snapshot.dimensions());
            assertThat(input.path("missing")).isEqualTo(snapshot.missing());
            return json.writeValueAsString(Map.of("tier", "REST", "text",
                    input.get("opening").asText() + input.at("/facts/0").asText()));
        });
        var result = service.explain(snapshot);
        assertThat(result.source()).isEqualTo("AI");
        assertThat(result.text()).contains("建议休息", "疲劳达到 5 级").hasSizeLessThanOrEqualTo(100);
        assertThat(service.explain(snapshot)).isEqualTo(result);
        verify(model, times(1)).complete(anyString());
    }

    @Test
    void timeoutFallsBackToOriginalWithoutRetry() throws Exception {
        var snapshot = snapshot();
        when(model.complete(anyString())).thenThrow(new HttpTimeoutException("timeout"));
        var result = service.explain(snapshot);
        assertThat(result.source()).isEqualTo("RULE");
        assertThat(result.text()).contains(snapshot.dimensions().at("/checkin/explanation").asText());
        assertThat(service.explain(snapshot)).isEqualTo(result);
        verify(model, times(1)).complete(anyString());
    }

    @Test
    void rejectsTierChangesFabricationMedicalAdviceAndOversizedText() throws Exception {
        for (String addition : List.of("改档", "可正常训练。", "昨日跑了十公里。", "请服药。", "长".repeat(101))) {
            var snapshot = snapshot();
            doAnswer(call -> {
                String body = call.getArgument(0);
                var input = json.readTree(body);
                boolean altered = addition.equals("改档");
                return json.writeValueAsString(Map.of("tier", altered ? "NORMAL" : "REST",
                        "text", input.get("opening").asText() + (altered ? input.at("/facts/0").asText() : addition)));
            }).when(model).complete(anyString());
            assertThat(service.explain(snapshot).source()).isEqualTo("RULE");
        }
    }

    @Test
    void failuresConsumeBudgetAndNextShanghaiDayGetsFreshQuota() throws Exception {
        when(model.limit()).thenReturn(1);
        when(model.complete(anyString())).thenReturn("invalid");
        assertThat(service.explain(snapshot()).source()).isEqualTo("RULE");
        assertThat(service.explain(snapshot()).source()).isEqualTo("RULE");
        verify(model, times(1)).complete(anyString());
        jdbc.update("UPDATE explanation_usage SET date = date - 1");
        service.explain(snapshot());
        verify(model, times(2)).complete(anyString());
    }
}
