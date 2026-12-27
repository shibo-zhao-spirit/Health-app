package com.healthapp.readiness;

import java.util.List;
import java.util.Set;

record Checkin(int fatigue, List<String> soreParts, int soreness, int sleepQuality, String notes) {
    private static final Set<String> PARTS = Set.of("push", "pull", "legs", "abs", "none");

    Checkin {
        if (fatigue < 1 || fatigue > 5 || soreness < 1 || soreness > 5 || sleepQuality < 1 || sleepQuality > 5
                || soreParts == null || soreParts.isEmpty() || soreParts.size() > 4
                || soreParts.stream().anyMatch(part -> part == null || !PARTS.contains(part))
                || Set.copyOf(soreParts).size() != soreParts.size()
                || (soreParts.contains("none") && soreParts.size() != 1)
                || (notes != null && (notes.length() > 1000 || notes.indexOf(0) >= 0))) {
            throw new IllegalArgumentException("打卡参数无效");
        }
        soreParts = List.copyOf(soreParts);
    }
}
