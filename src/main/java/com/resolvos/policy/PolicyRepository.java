package com.resolvos.policy;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Transactional(readOnly = true) // opens a transaction, without which row-level security hides every row
public interface PolicyRepository extends JpaRepository<Policy, UUID> {
    List<Policy> findAllByOrderByCreatedAtDesc();
    Optional<Policy> findByIdAndTenantId(UUID id, UUID tenantId);
}
