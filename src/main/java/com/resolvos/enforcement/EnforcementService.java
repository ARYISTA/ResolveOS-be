package com.resolvos.enforcement;

import com.resolvos.audit.AuditService;
import com.resolvos.customer.Customer;
import com.resolvos.customer.Transaction;
import com.resolvos.tenant.TenantSettings;
import com.resolvos.ticket.CaseValidationService.ValidationResult;
import com.resolvos.ticket.EnforcementResult;
import com.resolvos.ticket.EnforcementResultRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Evaluates a recommendation and stores the verdict. The simulator and the gRPC callback both go
 * through here, so they apply the same rules, and nothing else writes enforcement verdicts.
 * An ALLOW is stored with the exact amount evaluated; RefundService pays that amount only.
 */
@Service
public class EnforcementService {

    private final PolicyEnforcementPoint pep;
    private final EnforcementResultRepository enforcementResults;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    /** What the engine recommends. Never trusted beyond this: all facts come from the validation. */
    public record Recommendation(String decision, BigDecimal amount, BigDecimal confidence, String riskLevel) {}

    public EnforcementService(PolicyEnforcementPoint pep,
                              EnforcementResultRepository enforcementResults,
                              AuditService auditService,
                              ObjectMapper objectMapper) {
        this.pep = pep;
        this.enforcementResults = enforcementResults;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public PolicyEnforcementPoint.PepResult enforce(UUID tenantId, UUID ticketId, String traceId,
                                                    Recommendation recommendation,
                                                    ValidationResult validation,
                                                    List<UUID> chunkTenantIds) {
        Customer customer = validation.customer();
        Transaction transaction = validation.transaction();
        TenantSettings settings = validation.settings();

        PolicyEnforcementPoint.PepResult result = pep.evaluate(new EnforcementContext(
                recommendation.decision(),
                recommendation.amount(),
                recommendation.confidence(),
                recommendation.riskLevel(),
                tenantId,
                customer != null ? customer.getTenantId() : null,
                transaction != null ? transaction.getTenantId() : null,
                chunkTenantIds,
                chunkTenantIds.size(),
                transaction != null ? transaction.getAmount().subtract(validation.refundedOnTransaction()) : null,
                validation.refundedForCustomer(),
                settings.getMaxRefundPerCustomer(),
                transaction != null,
                customer != null && transaction != null && transaction.getCustomerId().equals(customer.getId()),
                validation.passed("TRANSACTION_WINDOW"),
                !validation.passed("DUPLICATE_CHECK"),
                settings.getMinConfidence(),
                settings.getAutoApproveLimit(),
                settings.getHitlTriggerLimit()
        ));

        BigDecimal authorized = result.verdict() == Verdict.ALLOW ? recommendation.amount() : null;
        enforcementResults.save(new EnforcementResult(
                ticketId, result.verdict().name(), objectMapper.writeValueAsString(result.checks()),
                result.reason(), authorized));

        for (EnforcementCheck check : result.checks()) {
            auditService.logEvent(
                    tenantId, ticketId, "Policy Enforcement Point", "SYSTEM",
                    "RULE_CHECKED", null, null, traceId,
                    Map.of("rule", check.rule(), "passed", check.passed(), "reason", check.reason()));
        }
        if (authorized != null) {
            auditService.logEvent(
                    tenantId, ticketId, "Policy Enforcement Point", "SYSTEM",
                    "REFUND_AUTHORIZED", null, null, traceId, Map.of("authorizedAmount", authorized));
        }
        return result;
    }
}
