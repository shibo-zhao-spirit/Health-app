package com.healthapp.readiness;

import com.healthapp.readiness.ReadinessEngine.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.List;

import static com.healthapp.readiness.ReadinessEngine.evaluate;
import static org.assertj.core.api.Assertions.*;

class ReadinessEngineTest {
    private static final ReadinessWeights WEIGHTS = new ReadinessWeights(35, 25, 20, 12, 8);
    private static final Checkin FRESH = new Checkin(1, List.of("none"), 1, 5, null);
    private static final long FULL = 8 * 3600;
    private static final List<Night> HISTORY = Collections.nCopies(10, new Night(FULL, 60.0));

    private Result score(Checkin c, Long sleep, Double heart) {
        return evaluate(new Input(c, sleep, heart, HISTORY, 0, 6000L), WEIGHTS);
    }

    @Test
    void allInputsAvailable() {
        var result = score(FRESH, FULL, 60.0);
        assertThat(result.score()).isEqualTo(100);
        assertThat(result.tier()).isEqualTo("NORMAL");
        assertThat(result.confidence()).isEqualTo("HIGH");
        assertThat(result.dimensions().get("checkin").weight()).isEqualTo(0.35);
        assertThat(result.missing()).isEmpty();
        assertThat(result.suggestion()).isNull();
    }

    @Test
    void missingSleepDoesNotCountAsZeroOrTriggerRest() {
        var result = score(FRESH, null, 60.0);
        assertThat(result.score()).isEqualTo(100);
        assertThat(result.missing()).containsExactly("sleep");
        assertThat(result.confidence()).isEqualTo("MEDIUM");
        assertThat(result.hardRules()).isEmpty();
    }

    @Test
    void missingCheckin() {
        var result = score(null, FULL, 60.0);
        assertThat(result.missing()).containsExactly("checkin");
        assertThat(result.tier()).isEqualTo("NORMAL");
        assertThat(result.dimensions().get("checkin").score()).isNull();
    }

    @Test
    void bothMissingSuppressesOtherwisePerfectScore() {
        var result = score(null, null, 60.0);
        assertThat(result.score()).isNull();
        assertThat(result.tier()).isEqualTo("UNKNOWN");
        assertThat(result.confidence()).isEqualTo("LOW");
    }

    @Test
    void noInputsAvoidsDivisionByZero() {
        var result = evaluate(new Input(null, null, null, List.of(), null, null), WEIGHTS);
        assertThat(result.missing()).hasSize(5);
        assertThat(result.dimensions().values()).allMatch(d -> d.score() == null && d.weight() == 0);
        assertThat(result.score()).isNull();
    }

    @Test
    void fatigueOverridesHighTotal() {
        var result = score(new Checkin(5, List.of("none"), 1, 5, null), FULL, 60.0);
        assertThat(result.score()).isGreaterThan(75);
        assertThat(result.tier()).isEqualTo("REST");
        assertThat(result.suggestion()).isEqualTo("建议休息或大幅减量");
    }

    @Test
    void severeSorenessOverridesLocalSuggestion() {
        var result = score(new Checkin(1, List.of("legs"), 5, 5, null), FULL, 60.0);
        assertThat(result.tier()).isEqualTo("REST");
        assertThat(result.hardRules()).containsExactly("酸痛达到 5 级");
    }

    @Test
    void shortNightEvenWithoutCheckin() {
        var result = score(null, 17999L, 60.0);
        assertThat(result.tier()).isEqualTo("REST");
        assertThat(result.hardRules()).hasSize(1);
    }

    @Test
    void boundaryIsStrict() {
        var result = score(FRESH, 18000L, 60.0);
        assertThat(result.hardRules()).isEmpty();
        assertThat(result.tier()).isEqualTo("NORMAL");
    }

    @Test
    void triggersAreCumulative() {
        assertThat(score(new Checkin(5, List.of("push"), 5, 1, null), 14000L, 60.0).hardRules()).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 6, 7, 9, 10, 14})
    void coldStartAndBaselineGates(int nights) {
        var history = Collections.nCopies(nights, new Night(FULL, 60.0));
        var result = evaluate(new Input(FRESH, FULL, 80.0, history, 0, 500L), WEIGHTS);
        assertThat(result.confidence()).isEqualTo(nights < 7 ? "LOW" : nights < 10 ? "MEDIUM" : "HIGH");
        assertThat(result.missing().contains("heart")).isEqualTo(nights < 10);
    }

    @Test
    void sleepWithoutHeartHistoryCannotEstablishBaseline() {
        var history = Collections.nCopies(14, new Night(FULL, null));
        assertThat(evaluate(new Input(FRESH, FULL, 65.0, history, null, null), WEIGHTS).missing()).contains("heart");
    }

    @Test
    void highDeviationLowersHeartScore() {
        assertThat(score(FRESH, FULL, 66.0).dimensions().get("heart").score()).isEqualTo(50);
    }

    @Test
    void lowDeviationIsCapped() {
        assertThat(score(FRESH, FULL, 55.0).dimensions().get("heart").score()).isEqualTo(100);
    }

    @Test
    void noAbsoluteHeartRateThreshold() {
        var other = Collections.nCopies(14, new Night(FULL, 90.0));
        var input = new Input(FRESH, FULL, 90.0, other, 0, 6000L);
        assertThat(evaluate(input, WEIGHTS).score()).isEqualTo(score(FRESH, FULL, 60.0).score());
    }

    @Test
    void suggestAlternateBodyParts() {
        var result = score(new Checkin(1, List.of("legs"), 3, 5, null), FULL, 60.0);
        assertThat(result.tier()).isEqualTo("NORMAL");
        assertThat(result.suggestion()).contains("推或拉").doesNotContain("腿腹");
    }

    @Test
    void renormalizeTwoRemainingWeights() {
        var result = evaluate(new Input(FRESH, 18000L, null, HISTORY, null, null), WEIGHTS);
        assertThat(result.dimensions().values().stream().mapToDouble(Dimension::weight).sum()).isCloseTo(1, within(1e-9));
        assertThat(result.dimensions().get("sleep").weight()).isCloseTo(25.0 / 60, within(1e-9));
        assertThat(result.score()).isEqualTo(75);
        assertThat(result.confidence()).isEqualTo("LOW");
    }

    @Test
    void customWeightsAffectTotal() {
        var input = new Input(FRESH, 18000L, null, HISTORY, null, null);
        var result = evaluate(input, new ReadinessWeights(1, 3, 1, 1, 1));
        assertThat(result.score()).isEqualTo(55);
        assertThat(result.tier()).isEqualTo("REDUCE");
    }

    @Test
    void highTrainingAndActivityCanReduceScoreWithoutOverride() {
        var input = new Input(null, 18000L, 80.0, HISTORY, 40, 30000L);
        var result = evaluate(input, WEIGHTS);
        assertThat(result.tier()).isEqualTo("REST");
        assertThat(result.hardRules()).isEmpty();
        assertThat(result.dimensions().get("training").score()).isZero();
        assertThat(result.dimensions().get("activity").score()).isZero();
    }
}
