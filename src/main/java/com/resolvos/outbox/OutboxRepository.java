package com.resolvos.outbox;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * An event is claimed by one poller at a time. The claim is a lease: if the poller dies, the event
 * becomes claimable again when locked_until passes. {@code attempts} increases with every claim and
 * identifies it, so a poller that lost its lease can no longer change the event.
 */
public interface OutboxRepository extends JpaRepository<OutboxEvent, UUID> {

    int MAX_ATTEMPTS = 5;

    /** Longer than any dispatch: the engine stream deadline defaults to 60 seconds. */
    int LEASE_SECONDS = 300;

    /** Claims the oldest available event in one statement; empty if there is none. */
    @Transactional
    @Query(value = """
        UPDATE outbox_events
        SET status = 'PROCESSING', attempts = attempts + 1,
            locked_until = now() + (:leaseSeconds * interval '1 second')
        WHERE id = (
            SELECT id FROM outbox_events
            WHERE attempts < :maxAttempts
              AND (status = 'PENDING' OR (status = 'PROCESSING' AND locked_until < now()))
            ORDER BY created_at
            LIMIT 1
            FOR UPDATE SKIP LOCKED)
        RETURNING *
        """, nativeQuery = true)
    List<OutboxEvent> claimNext(@Param("maxAttempts") int maxAttempts, @Param("leaseSeconds") int leaseSeconds);

    /** Fails one event whose last allowed attempt never finished; empty if there is none. */
    @Transactional
    @Query(value = """
        UPDATE outbox_events
        SET status = 'FAILED', processed_at = now(), locked_until = NULL
        WHERE id = (
            SELECT id FROM outbox_events
            WHERE status = 'PROCESSING' AND attempts >= :maxAttempts AND locked_until < now()
            ORDER BY created_at
            LIMIT 1
            FOR UPDATE SKIP LOCKED)
        RETURNING *
        """, nativeQuery = true)
    List<OutboxEvent> failNextAbandoned(@Param("maxAttempts") int maxAttempts);

    /** Seconds before attempt n + 1 may start: 5, 10, 15 and 20, so a short engine outage does not use up all attempts. */
    static int retryDelaySeconds(int attempt) {
        return 5 * attempt;
    }

    /** Keeps the event claimed until the delay has passed; claimNext then takes it like an expired lease. */
    @Transactional
    @Modifying
    @Query(value = """
        UPDATE outbox_events
        SET locked_until = now() + (:delaySeconds * interval '1 second')
        WHERE id = :id AND status = 'PROCESSING' AND attempts = :attempt
        """, nativeQuery = true)
    int retryLater(@Param("id") UUID id, @Param("attempt") int attempt, @Param("delaySeconds") int delaySeconds);

    /** Ends a claim. Returns 0 if the lease was lost and the event now belongs to another claim. */
    @Transactional
    @Modifying
    @Query(value = """
        UPDATE outbox_events
        SET status = :status, processed_at = now(), locked_until = NULL
        WHERE id = :id AND status = 'PROCESSING' AND attempts = :attempt
        """, nativeQuery = true)
    int finish(@Param("id") UUID id, @Param("attempt") int attempt, @Param("status") String status);
}
