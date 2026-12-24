package com.healthapp.auth;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

@Component
class LoginRateLimiter {

    private static final int MAX_ADDRESSES = 4096;
    private static final int MAX_ATTEMPTS = 10;
    private static final long WINDOW = Duration.ofMinutes(1).toNanos();
    private final Map<String, ArrayDeque<Long>> attempts = new HashMap<>();

    // 在 BCrypt 前计数，包含成功请求和未知用户。只使用直连地址。
    synchronized boolean allow(String address) {
        long now = System.nanoTime();
        if (attempts.size() >= MAX_ADDRESSES && !attempts.containsKey(address)) {
            attempts.values().removeIf(times -> now - times.getLast() >= WINDOW);
            if (attempts.size() >= MAX_ADDRESSES) {
                return false;
            }
        }
        var times = attempts.computeIfAbsent(address, ignored -> new ArrayDeque<>());
        while (!times.isEmpty() && now - times.getFirst() >= WINDOW) {
            times.removeFirst();
        }
        if (times.size() >= MAX_ATTEMPTS) {
            return false;
        }
        times.addLast(now);
        return true;
    }
}
