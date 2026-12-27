package com.healthapp.readiness;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("readiness.weights")
record ReadinessWeights(int checkin, int sleep, int heart, int training, int activity) {
    ReadinessWeights {
        if (checkin <= 0 || sleep <= 0 || heart <= 0 || training <= 0 || activity <= 0) {
            throw new IllegalArgumentException("准备度各维度权重必须为正数");
        }
    }
}
