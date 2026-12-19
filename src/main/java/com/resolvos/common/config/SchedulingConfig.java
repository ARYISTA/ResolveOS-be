package com.resolvos.common.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Enables {@code @Scheduled} background work. On unless
 * {@code resolvos.outbox.scheduling.enabled=false}.
 *
 * <p>The switch exists for integration tests, which drive {@code OutboxPoller} by hand and
 * would otherwise race the background poll for the same events. Do not disable it in a
 * deployment: cases would stay in {@code PROCESSING}. {@code @EnableScheduling} applies to the
 * whole context, so the switch also stops the WebSocket keep-alive pings in
 * {@code CaseWebSocketHandler}.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "resolvos.outbox.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
