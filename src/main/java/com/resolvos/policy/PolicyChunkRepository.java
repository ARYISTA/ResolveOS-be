package com.resolvos.policy;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;

@Transactional(readOnly = true) // opens a transaction, without which row-level security hides every row
public interface PolicyChunkRepository extends JpaRepository<PolicyChunk, UUID> {
    List<PolicyChunk> findByPolicyIdAndPolicyVersionOrderByPageNumberAsc(UUID policyId, int policyVersion);
    int countByPolicyIdAndPolicyVersion(UUID policyId, int policyVersion);
    @Transactional
    void deleteByPolicyIdAndPolicyVersion(UUID policyId, int policyVersion);
}
