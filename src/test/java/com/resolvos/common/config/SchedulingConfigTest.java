package com.resolvos.common.config;

import com.resolvos.outbox.OutboxPoller;
import com.resolvos.outbox.OutboxRepository;
import com.resolvos.ticket.ResolutionOrchestrator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.config.ScheduledTaskHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * Guards the scheduling switch: integration tests turn it off, so nothing else would notice if
 * the outbox poller stopped running in a real deployment. Loads the packaged application.yml
 * files, so a profile that disabled scheduling would fail here too. Needs no database.
 */
class SchedulingConfigTest {

    private static final String PROPERTY = "resolvos.outbox.scheduling.enabled";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withBean(OutboxRepository.class, () -> mock(OutboxRepository.class))
            .withBean(ResolutionOrchestrator.class, () -> mock(ResolutionOrchestrator.class))
            .withUserConfiguration(SchedulingConfig.class, OutboxPoller.class);

    @ParameterizedTest(name = "profile \"{0}\"")
    @ValueSource(strings = {"", "dev", "sim", "demo", "grpc"})
    @DisplayName("Outbox polling runs by default in every profile")
    void schedulingIsOnByDefault(String profile) {
        runner.withPropertyValues("spring.profiles.active=" + profile).run(context -> {
            assertThat(context.getEnvironment().getActiveProfiles())
                    .containsExactly(profile.isEmpty() ? new String[0] : new String[]{profile});
            assertThat(context.getEnvironment().getProperty("spring.application.name"))
                    .as("application.yml is loaded").isEqualTo("resolvos-backend");
            assertOutboxIsPolled(context);
        });
    }

    @Test
    @DisplayName("Outbox polling runs when explicitly enabled")
    void schedulingIsOnWhenEnabled() {
        runner.withPropertyValues(PROPERTY + "=true").run(SchedulingConfigTest::assertOutboxIsPolled);
    }

    @Test
    @DisplayName("No background polling when explicitly disabled; the poller can still be called by hand")
    void schedulingIsOffWhenDisabled() {
        runner.withPropertyValues(PROPERTY + "=false").run(context -> {
            assertThat(context).hasNotFailed()
                    .doesNotHaveBean(SchedulingConfig.class)
                    .doesNotHaveBean(ScheduledTaskHolder.class);

            context.getBean(OutboxPoller.class).pollAndProcess();
            verify(context.getBean(OutboxRepository.class)).claimNext(anyInt(), anyInt());
        });
    }

    private static void assertOutboxIsPolled(AssertableApplicationContext context) {
        assertThat(context).hasNotFailed().hasSingleBean(SchedulingConfig.class);
        assertThat(context.getBean(ScheduledTaskHolder.class).getScheduledTasks())
                .anyMatch(task -> task.toString().contains("OutboxPoller.pollAndProcess"));
        // The background thread really polls; nothing here calls the poller.
        verify(context.getBean(OutboxRepository.class), timeout(5_000).atLeastOnce())
                .claimNext(anyInt(), anyInt());
    }
}
