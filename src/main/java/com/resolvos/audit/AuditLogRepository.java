package com.resolvos.audit;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Transactional(readOnly = true) // opens a transaction, without which row-level security hides every row
public interface AuditLogRepository extends JpaRepository<AuditLog, UUID> {
    List<AuditLog> findByCaseIdOrderByTsAsc(UUID caseId);
    Page<AuditLog> findByTenantIdOrderByTsDesc(UUID tenantId, Pageable pageable);
}
