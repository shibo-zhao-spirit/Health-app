package com.healthapp.training;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
class TrainingController {

    private static final Logger LOG = LoggerFactory.getLogger(TrainingController.class);
    private static final String SESSIONS = "/training/sessions";
    // 仅对训练记录使用严格反序列化，避免小数次数被截断或缺失的 RIR 被当作 0。
    private static final ObjectReader READER = JsonMapper.builder()
            .addModule(new JavaTimeModule())
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build().readerFor(TrainingSession.class);

    private final TrainingService service;

    TrainingController(TrainingService service) {
        this.service = service;
    }

    @GetMapping("/exercises")
    List<TrainingService.Exercise> exercises(@RequestParam(required = false) String bodyPart) {
        return service.exercises(bodyPart);
    }

    @GetMapping("/training/summary")
    TrainingService.DailySummary summary(@AuthenticationPrincipal Jwt jwt,
                                         @RequestParam @DateTimeFormat(iso = DATE) LocalDate date) {
        return service.summary(Long.parseLong(jwt.getSubject()), date);
    }

    @PostMapping(value = SESSIONS, consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    TrainingSession create(@AuthenticationPrincipal Jwt jwt, @RequestBody byte[] body) {
        return service.create(Long.parseLong(jwt.getSubject()), parse(body));
    }

    @PutMapping(value = SESSIONS + "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    TrainingSession replace(@AuthenticationPrincipal Jwt jwt, @PathVariable long id, @RequestBody byte[] body) {
        return service.replace(Long.parseLong(jwt.getSubject()), id, parse(body));
    }

    @DeleteMapping(SESSIONS + "/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        service.delete(Long.parseLong(jwt.getSubject()), id);
    }

    @GetMapping(SESSIONS + "/{id}")
    TrainingSession get(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        return service.get(Long.parseLong(jwt.getSubject()), id);
    }

    @GetMapping(SESSIONS)
    List<TrainingSession> range(@AuthenticationPrincipal Jwt jwt,
                                @RequestParam @DateTimeFormat(iso = DATE) LocalDate from,
                                @RequestParam @DateTimeFormat(iso = DATE) LocalDate to) {
        return service.range(Long.parseLong(jwt.getSubject()), from, to);
    }

    @GetMapping(SESSIONS + "/latest")
    TrainingSession latest(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) String type,
                           @RequestParam(required = false) @DateTimeFormat(iso = DATE) LocalDate before) {
        return service.latest(Long.parseLong(jwt.getSubject()), type, before);
    }

    private TrainingSession parse(byte[] body) {
        try {
            TrainingSession session = READER.readValue(body);
            TrainingSession.require(session != null);
            return session;
        } catch (IOException invalid) {
            throw new TrainingSession.Invalid();
        }
    }

    @ExceptionHandler({TrainingSession.Invalid.class, HttpMessageNotReadableException.class,
            MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> invalid() {
        return Map.of("code", "INVALID_TRAINING_SESSION");
    }

    @ExceptionHandler(TrainingSession.NotFound.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    Map<String, String> notFound() {
        return Map.of("code", "TRAINING_SESSION_NOT_FOUND");
    }

    @ExceptionHandler(DataAccessException.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    Map<String, String> storageFailure(DataAccessException failure) {
        LOG.error("训练记录访问失败 ({})", failure.getClass().getSimpleName());
        return Map.of("code", "TRAINING_STORAGE_FAILED");
    }
}
