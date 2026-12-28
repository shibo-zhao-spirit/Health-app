package com.healthapp.weight;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/weights")
class WeightController {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final ObjectReader READER = JsonMapper.builder()
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build().readerFor(Input.class);
    private final JdbcTemplate jdbc;

    WeightController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Input(BigDecimal weightKg) {}
    record Entry(LocalDate date, BigDecimal weightKg) {}

    @GetMapping
    List<Entry> recent(@AuthenticationPrincipal Jwt jwt) {
        var today = LocalDate.now(ZONE);
        return jdbc.query("""
                SELECT date, weight_kg FROM weight_record
                WHERE user_id = ? AND date BETWEEN ? AND ? ORDER BY date
                """, (rs, row) -> new Entry(rs.getObject(1, LocalDate.class), rs.getBigDecimal(2)),
                Long.parseLong(jwt.getSubject()), today.minusDays(89), today);
    }

    @PutMapping(value = "/{date}", consumes = MediaType.APPLICATION_JSON_VALUE)
    Entry save(@AuthenticationPrincipal Jwt jwt,
               @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
               @RequestBody byte[] body) throws IOException {
        Input input = READER.readValue(body);
        BigDecimal kg = input == null ? null : input.weightKg();
        if (date.getYear() < 1 || date.isAfter(LocalDate.now(ZONE)) || kg == null || kg.scale() > 1
                || kg.compareTo(BigDecimal.valueOf(30)) < 0 || kg.compareTo(BigDecimal.valueOf(200)) > 0) {
            throw new IllegalArgumentException();
        }
        return jdbc.queryForObject("""
                INSERT INTO weight_record(user_id, date, weight_kg) VALUES (?, ?, ?)
                ON CONFLICT (user_id, date) DO UPDATE SET weight_kg = excluded.weight_kg
                RETURNING weight_kg
                """, (rs, row) -> new Entry(date, rs.getBigDecimal(1)), Long.parseLong(jwt.getSubject()), date, kg);
    }

    @DeleteMapping("/{date}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal Jwt jwt,
                @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        if (date.getYear() < 1 || date.getYear() > 9999) throw new IllegalArgumentException();
        jdbc.update("DELETE FROM weight_record WHERE user_id = ? AND date = ?", Long.parseLong(jwt.getSubject()), date);
    }

    @ExceptionHandler({IOException.class, IllegalArgumentException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> invalid() {
        return Map.of("code", "INVALID_WEIGHT");
    }
}
