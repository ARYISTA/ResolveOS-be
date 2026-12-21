package com.resolvos.outbox;

import com.resolvos.ticket.ResolutionOrchestrator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Dispatches outbox events. Safe to run in several instances. Delivery is at least once: an event is
 * dispatched again if its poller died, so the orchestrator skips events that no longer apply.
 */
@Component
public class OutboxPoller {

    private static final Logger log = LoggerFactory.getLogger(OutboxPoller.class);
    private static final int MAX_PER_POLL = 10;

    private final OutboxRepository outboxRepository;
    private final ResolutionOrchestrator resolutionOrchestrator;

    public OutboxPoller(OutboxRepository outboxRepository,
                        ResolutionOrchestrator resolutionOrchestrator) {
        this.outboxRepository = outboxRepository;
        this.resolutionOrchestrator = resolutionOrchestrator;
    }

    @Scheduled(fixedDelay = 200)
    public void pollAndProcess() {
        // Claimed one by one, so an event's lease does not run out while it waits behind others.
        for (int i = 0; i < MAX_PER_POLL; i++) {
            List<OutboxEvent> claimed;
            try {
                claimed = outboxRepository.claimNext(OutboxRepository.MAX_ATTEMPTS, OutboxRepository.LEASE_SECONDS);
            } catch (RuntimeException e) {
                log.warn("Failed to claim an outbox event: {}", e.getMessage());
                return;
            }
            if (claimed.isEmpty()) {
                break;
            }
            process(claimed.get(0));
        }
        outboxRepository.failNextAbandoned(OutboxRepository.MAX_ATTEMPTS).forEach(resolutionOrchestrator::abandon);
    }

    private void process(OutboxEvent event) {
        int attempt = event.getAttempts();
        String status;
        try {
            resolutionOrchestrator.dispatch(event);
            status = "DONE";
        } catch (RuntimeException e) {
            log.error("Outbox event {} failed on attempt {}: {}", event.getId(), attempt, e.getMessage());
            if (attempt < OutboxRepository.MAX_ATTEMPTS) {
                if (outboxRepository.retryLater(event.getId(), attempt, OutboxRepository.retryDelaySeconds(attempt)) == 0) {
                    log.warn("Outbox event {}: the lease of attempt {} was lost", event.getId(), attempt);
                }
                return;
            }
            status = "FAILED";
        }
        if (outboxRepository.finish(event.getId(), attempt, status) == 0) {
            log.warn("Outbox event {}: the lease of attempt {} was lost, result {} ignored", event.getId(), attempt, status);
        } else if ("FAILED".equals(status)) {
            resolutionOrchestrator.abandon(event);
        }
    }
}
