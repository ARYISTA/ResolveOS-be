package com.resolvos.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "resolvos.grpc")
public record GrpcEngineProperties(
        String engineTarget,
        int deadlineSeconds
) {
    public GrpcEngineProperties {
        if (engineTarget == null || engineTarget.isBlank()) {
            engineTarget = "localhost:50051";
        }
        if (deadlineSeconds <= 0) {
            deadlineSeconds = 60;
        }
    }
}
