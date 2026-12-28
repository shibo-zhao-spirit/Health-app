package com.healthapp.readiness;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.dao.DataAccessException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.springframework.format.annotation.DateTimeFormat.ISO.DATE;

@RestController
@RequestMapping("/api/v1")
class ReadinessController {
    private static final ObjectReader READER = JsonMapper.builder()
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build().readerFor(Checkin.class);
    private final ReadinessService service;

    private final ExplanationService explanations;

    ReadinessController(ReadinessService service, ExplanationService explanations) {
        this.service = service;
        this.explanations = explanations;
    }

    @PostMapping("/readiness/today/{id}/explanation")
    ResponseEntity<ExplanationService.Result> explain(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        return service.todaySnapshot(Long.parseLong(jwt.getSubject()), id)
                .map(snapshot -> ResponseEntity.ok(explanations.explain(snapshot)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/checkin/today")
    ResponseEntity<Checkin> checkin(@AuthenticationPrincipal Jwt jwt) {
        var saved = service.checkin(Long.parseLong(jwt.getSubject()));
        return saved == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(saved);
    }

    @PutMapping(value = "/checkin/today", consumes = MediaType.APPLICATION_JSON_VALUE)
    ReadinessService.Today submit(@AuthenticationPrincipal Jwt jwt, @RequestBody byte[] body) throws IOException {
        Checkin checkin = READER.readValue(body);
        if (checkin == null) throw new IllegalArgumentException();
        return service.today(Long.parseLong(jwt.getSubject()), checkin, true);
    }

    @GetMapping("/readiness/today")
    ReadinessService.Today today(@AuthenticationPrincipal Jwt jwt) {
        return service.today(Long.parseLong(jwt.getSubject()), null, false);
    }

    @PostMapping("/readiness/today")
    ReadinessService.Today generate(@AuthenticationPrincipal Jwt jwt) {
        return service.today(Long.parseLong(jwt.getSubject()), null, true);
    }

    @GetMapping("/trends")
    List<ReadinessInputs.TrendDay> trends(@AuthenticationPrincipal Jwt jwt) {
        return service.trends(Long.parseLong(jwt.getSubject()));
    }

    @GetMapping("/readiness/history")
    List<ReadinessService.Snapshot> history(@AuthenticationPrincipal Jwt jwt,
                                            @RequestParam @DateTimeFormat(iso = DATE) LocalDate from,
                                            @RequestParam @DateTimeFormat(iso = DATE) LocalDate to) {
        return service.history(Long.parseLong(jwt.getSubject()), from, to);
    }

    @PostMapping("/readiness/recalculate")
    ReadinessService.Snapshot recalculate(@AuthenticationPrincipal Jwt jwt,
                                          @RequestParam @DateTimeFormat(iso = DATE) LocalDate date) {
        return service.recalculate(Long.parseLong(jwt.getSubject()), date);
    }

    @ExceptionHandler({IOException.class, IllegalArgumentException.class, HttpMessageNotReadableException.class,
            MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> invalid() {
        return Map.of("code", "INVALID_READINESS_REQUEST");
    }

    @ExceptionHandler(DataAccessException.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    Map<String, String> storageFailure() {
        return Map.of("code", "READINESS_STORAGE_FAILED");
    }
}
