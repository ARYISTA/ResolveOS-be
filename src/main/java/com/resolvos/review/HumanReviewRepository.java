package com.resolvos.review;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface HumanReviewRepository extends JpaRepository<HumanReview, UUID> {
    Optional<HumanReview> findByTicketId(UUID ticketId);

    /** Decides an OPEN review. Returns 0 if another reviewer decided it first. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE HumanReview r
            SET r.status = :status, r.decisionAmount = :amount, r.comment = :comment,
                r.reviewerId = :reviewerId, r.resolvedAt = :resolvedAt
            WHERE r.ticketId = :ticketId AND r.status = 'OPEN'
            """)
    int decide(@Param("ticketId") UUID ticketId, @Param("status") String status, @Param("amount") BigDecimal amount,
               @Param("comment") String comment, @Param("reviewerId") UUID reviewerId, @Param("resolvedAt") Instant resolvedAt);
}
