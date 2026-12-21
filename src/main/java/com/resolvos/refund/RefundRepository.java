package com.resolvos.refund;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;
import java.util.Optional;
import java.util.UUID;

@Transactional(readOnly = true) // opens a transaction, without which row-level security hides every row
public interface RefundRepository extends JpaRepository<Refund, UUID> {
    Optional<Refund> findByTicketId(UUID ticketId);
    Optional<Refund> findByIdempotencyKey(String idempotencyKey);
    boolean existsByTicketId(UUID ticketId);
}
