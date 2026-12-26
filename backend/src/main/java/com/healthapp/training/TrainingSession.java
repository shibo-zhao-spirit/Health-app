package com.healthapp.training;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

record TrainingSession(@JsonProperty(access = JsonProperty.Access.READ_ONLY) Long id,
                       LocalDate date, String type, OffsetDateTime startAt, OffsetDateTime endAt,
                       String notes, List<TrainingSet> sets) {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Set<String> TYPES = Set.of("push", "pull", "legs_abs", "rest");
    static class Invalid extends RuntimeException {}
    static class NotFound extends RuntimeException {}

    record TrainingSet(long exerciseId, int setOrder, BigDecimal weightKg, int reps, int rir, boolean warmup) {
        void validate() {
            require(exerciseId > 0 && setOrder > 0);
            require(weightKg != null && weightKg.signum() >= 0 && weightKg.compareTo(BigDecimal.valueOf(500)) <= 0
                    && weightKg.stripTrailingZeros().scale() <= 2);
            require(reps >= 1 && reps <= 100 && rir >= 0 && rir <= 5);
        }
    }

    static void checkType(String type) {
        require(type != null && TYPES.contains(type));
    }

    static void checkDate(LocalDate date) {
        require(date != null && date.getYear() >= 1 && date.getYear() <= 9999);
    }

    void validate() {
        checkType(type);
        checkDate(date);
        require(!date.isAfter(LocalDate.now(ZONE)));
        require(notes == null || !notes.contains("\0"));
        if (startAt != null || endAt != null) {
            require(startAt != null && endAt != null && endAt.isAfter(startAt));
            require(startAt.getNano() % 1000 == 0 && endAt.getNano() % 1000 == 0);
            require(date.equals(startAt.atZoneSameInstant(ZONE).toLocalDate()));
            checkDate(endAt.atZoneSameInstant(ZONE).toLocalDate());
        }
        require(sets != null);
        if (type.equals("rest")) {
            require(sets.isEmpty());
            return;
        }
        require(!sets.isEmpty());
        var orders = new HashSet<Integer>();
        for (var set : sets) {
            require(set != null && orders.add(set.setOrder()));
            set.validate();
        }
    }

    static void require(boolean valid) {
        if (!valid) {
            throw new Invalid();
        }
    }
}
