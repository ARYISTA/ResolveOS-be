package com.resolvos.ticket;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Transactional(readOnly = true) // opens a transaction, without which row-level security hides every row
public interface TicketRepository extends JpaRepository<Ticket, UUID> {
    Optional<Ticket> findByIdAndTenantId(UUID id, UUID tenantId);
    Page<Ticket> findByTenantIdOrderByCreatedAtDesc(UUID tenantId, Pageable pageable);
    List<Ticket> findByTenantIdAndStatusOrderByCreatedAtDesc(UUID tenantId, String status);

    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("UPDATE Ticket t SET t.status = 'PROCESSING' WHERE t.id = :id AND t.tenantId = :tenantId AND t.status IN ('RECEIVED', 'FAILED')")
    int transitionToProcessing(@Param("id") UUID id, @Param("tenantId") UUID tenantId);

    /**
     * Records how an engine run ended, unless the case has moved on meanwhile (for example a reviewer
     * decided it). Returns 0 then, and nothing changes.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
        UPDATE tickets
        SET status = :next,
            outcome = COALESCE(CAST(:outcome AS text), outcome),
            completed_at = CASE WHEN CAST(:next AS text) = 'COMPLETED' THEN now() ELSE completed_at END
        WHERE id = :id AND status = 'PROCESSING'
        """, nativeQuery = true)
    int finishRun(@Param("id") UUID id, @Param("next") String next, @Param("outcome") String outcome);

    /** Moves the ticket only if it still has the expected status. Returns 0 if it does not. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE Ticket t SET t.status = :next WHERE t.id = :id AND t.tenantId = :tenantId AND t.status = :expected")
    int transition(@Param("id") UUID id, @Param("tenantId") UUID tenantId,
                   @Param("expected") String expected, @Param("next") String next);
}
