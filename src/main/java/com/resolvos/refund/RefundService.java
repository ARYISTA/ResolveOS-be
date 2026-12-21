package com.resolvos.refund;

import com.resolvos.audit.AuditService;
import com.resolvos.common.error.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Executes refunds. A database transaction cannot undo a payment, so a refund takes two:
 *
 * <ol>
 *   <li><b>Reserve</b>: check authorization and limits, and commit a PENDING row holding the amount
 *       and idempotency key. PENDING rows count towards the limits.</li>
 *   <li><b>Pay</b>: lock that row, call the gateway, and commit SUCCESS or FAILED.</li>
 * </ol>
 *
 * <p>If the process dies, the commit fails or the gateway does not answer during step 2, the row
 * stays PENDING: the money may have been sent. A later call repeats the payment with the same key
 * and amount, which a gateway that honours the key answers without paying twice. The
 * {@link MockPaymentGateway} does not remember keys, so it does not demonstrate that last part.
 */
@Service
public class RefundService {

    private static final Logger log = LoggerFactory.getLogger(RefundService.class);

    private final PaymentGateway paymentGateway;
    private final RefundLimitService refundLimitService;
    private final AuditService auditService;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate newTransaction;

    public record RefundExecutionResult(
            UUID refundId,
            UUID ticketId,
            BigDecimal amount,
            String gatewayRef,
            String status
    ) {}

    private record RefundRow(UUID id, BigDecimal amount, String status, String gatewayRef,
                             String idempotencyKey, int attempt) {}

    /** Exactly one is set: the refund, or the error to raise once the transaction has committed. */
    private record Payment(RefundExecutionResult result, ApiException error) {}

    public RefundService(PaymentGateway paymentGateway,
                         RefundLimitService refundLimitService,
                         AuditService auditService,
                         JdbcTemplate jdbcTemplate,
                         PlatformTransactionManager transactionManager) {
        this.paymentGateway = paymentGateway;
        this.refundLimitService = refundLimitService;
        this.auditService = auditService;
        this.jdbcTemplate = jdbcTemplate;
        // Never joins a caller's transaction: the reservation must be committed before the payment.
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public RefundExecutionResult executeRefund(UUID tenantId, UUID ticketId, BigDecimal amount, String traceId) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw ApiException.unprocessable("Refund amount must be strictly positive");
        }
        RefundLimitService.requireWholePaise(amount);

        RefundExecutionResult alreadyPaid = newTransaction.execute(tx -> reserve(tenantId, ticketId, amount));
        if (alreadyPaid != null) {
            return alreadyPaid;
        }
        Payment payment = Objects.requireNonNull(newTransaction.execute(tx -> pay(tenantId, ticketId, amount, traceId)));
        if (payment.error() != null) {
            throw payment.error();
        }
        return payment.result();
    }

    private static void requireSameAmount(RefundRow row, BigDecimal amount) {
        if (row.amount().compareTo(amount) != 0) {
            throw ApiException.conflict("Refund refused: " + row.amount() + " was already paid for this ticket, not " + amount);
        }
    }

    /** Returns the refund if it was already paid; otherwise leaves a PENDING row for the amount. */
    private RefundExecutionResult reserve(UUID tenantId, UUID ticketId, BigDecimal amount) {
        List<RefundRow> existing = findRow(tenantId, ticketId, "");
        if (!existing.isEmpty() && "SUCCESS".equals(existing.get(0).status())) {
            requireSameAmount(existing.get(0), amount);
            return paid(ticketId, existing.get(0));
        }

        // Checks the tenant, and locks customer and transaction before the refund row, in every refund
        RefundLimitService.RefundScope scope = refundLimitService.lock(tenantId, ticketId);
        verifyAuthorization(ticketId, amount);

        // No conflict target: simultaneous calls also collide on idempotency_key
        jdbcTemplate.update("""
            INSERT INTO refunds (id, tenant_id, ticket_id, amount, status, idempotency_key, created_at)
            VALUES (?, ?, ?, ?, 'PENDING', ?, now())
            ON CONFLICT DO NOTHING
            """, UUID.randomUUID(), tenantId, ticketId, amount, "refund:" + ticketId);

        RefundRow row = lockRow(tenantId, ticketId);
        if ("SUCCESS".equals(row.status())) {
            requireSameAmount(row, amount);
            return paid(ticketId, row);
        }
        if ("PENDING".equals(row.status()) && row.amount().compareTo(amount) != 0) {
            throw ApiException.conflict("Refund refused: a payment of " + row.amount()
                    + " with unknown outcome exists for ticket " + ticketId + " and must be settled first");
        }

        refundLimitService.check(scope, amount);

        if ("FAILED".equals(row.status())) {
            int attempt = row.attempt() + 1;
            jdbcTemplate.update("""
                UPDATE refunds
                SET status = 'PENDING', amount = ?, attempt = ?, idempotency_key = ?, created_at = now()
                WHERE id = ?
                """, amount, attempt, "refund:" + ticketId + ":" + attempt, row.id());
        }
        return null;
    }

    private Payment pay(UUID tenantId, UUID ticketId, BigDecimal amount, String traceId) {
        // Same lock order as reserve(). Simultaneous calls for the ticket wait here for the winner.
        refundLimitService.lock(tenantId, ticketId);
        RefundRow row = lockRow(tenantId, ticketId);
        if ("SUCCESS".equals(row.status())) {
            return new Payment(paid(ticketId, row), null);
        }
        if (!"PENDING".equals(row.status()) || row.amount().compareTo(amount) != 0) {
            return new Payment(null, ApiException.unprocessable(
                    "Refund execution failed: the reserved payment was declined or replaced by another request"));
        }

        PaymentGateway.PaymentResult result;
        try {
            result = paymentGateway.processRefund(tenantId, ticketId, amount, row.idempotencyKey());
        } catch (RuntimeException e) {
            log.error("Payment gateway call for ticket {} did not complete", ticketId, e);
            result = PaymentGateway.PaymentResult.pending("gateway call did not complete");
        }

        return switch (result.outcome()) {
            case SUCCEEDED -> {
                jdbcTemplate.update("UPDATE refunds SET status = 'SUCCESS', gateway_ref = ? WHERE id = ?",
                        result.gatewayRef(), row.id());
                audit(tenantId, ticketId, traceId, "REFUND_EXECUTED", "COMPLETED", amount,
                        "gatewayRef", result.gatewayRef() != null ? result.gatewayRef() : "SUCCESS");
                yield new Payment(new RefundExecutionResult(row.id(), ticketId, amount, result.gatewayRef(), "SUCCESS"), null);
            }
            case DECLINED -> {
                jdbcTemplate.update("UPDATE refunds SET status = 'FAILED' WHERE id = ?", row.id());
                audit(tenantId, ticketId, traceId, "REFUND_FAILED", "FAILED", amount,
                        "error", result.errorMessage() != null ? result.errorMessage() : "Gateway error");
                yield new Payment(null, ApiException.unprocessable("Refund execution failed: " + result.errorMessage()));
            }
            case PENDING -> {
                audit(tenantId, ticketId, traceId, "REFUND_OUTCOME_UNKNOWN", "PROCESSING", amount,
                        "error", result.errorMessage() != null ? result.errorMessage() : "No final answer from gateway");
                yield new Payment(null, ApiException.conflict("Refund outcome unknown for ticket " + ticketId
                        + ": the payment may have been made. Retrying is safe and reuses the same payment request"));
            }
        };
    }

    /**
     * A human decision, once requested, overrides the automatic verdict; otherwise an ALLOW verdict
     * is required. Either way the amount must be exactly the authorized one.
     */
    private void verifyAuthorization(UUID ticketId, BigDecimal amount) {
        List<Map<String, Object>> reviews = jdbcTemplate.queryForList(
                "SELECT status, decision_amount FROM human_reviews WHERE ticket_id = ?", ticketId);
        if (!reviews.isEmpty()) {
            String status = (String) reviews.get(0).get("status");
            if (!"APPROVED".equals(status)) {
                throw ApiException.unprocessable("Refund refused: human review of ticket " + ticketId + " is " + status);
            }
            requireExactAmount(amount, (BigDecimal) reviews.get(0).get("decision_amount"), "human-approved amount");
            return;
        }

        List<Map<String, Object>> verdicts = jdbcTemplate.queryForList(
                "SELECT verdict, authorized_amount FROM enforcement_results WHERE ticket_id = ?", ticketId);
        if (verdicts.isEmpty() || !"ALLOW".equals(verdicts.get(0).get("verdict"))) {
            throw ApiException.unprocessable("Refund refused: no ALLOW verdict or approved human review exists for ticket " + ticketId);
        }
        requireExactAmount(amount, (BigDecimal) verdicts.get(0).get("authorized_amount"), "approved limit");
    }

    private static void requireExactAmount(BigDecimal amount, BigDecimal authorized, String source) {
        if (authorized == null) {
            throw ApiException.unprocessable("Refund refused: the authorization does not state an amount; retry the case to obtain a new one");
        }
        int difference = amount.compareTo(authorized);
        if (difference != 0) {
            throw ApiException.unprocessable("Refund refused: requested amount " + amount
                    + (difference > 0 ? " exceeds " : " is below ") + source + " " + authorized);
        }
    }

    private RefundRow lockRow(UUID tenantId, UUID ticketId) {
        return findRow(tenantId, ticketId, " FOR UPDATE").stream().findFirst()
                .orElseThrow(() -> ApiException.conflict("Refund refused: no reservation for ticket " + ticketId));
    }

    private List<RefundRow> findRow(UUID tenantId, UUID ticketId, String lock) {
        return jdbcTemplate.query(
                "SELECT id, amount, status, gateway_ref, idempotency_key, attempt FROM refunds WHERE ticket_id = ? AND tenant_id = ?" + lock,
                (rs, n) -> new RefundRow(rs.getObject("id", UUID.class), rs.getBigDecimal("amount"), rs.getString("status"),
                        rs.getString("gateway_ref"), rs.getString("idempotency_key"), rs.getInt("attempt")),
                ticketId, tenantId);
    }

    private static RefundExecutionResult paid(UUID ticketId, RefundRow row) {
        log.info("Refund already executed for ticket {}: returning existing refund {}", ticketId, row.id());
        return new RefundExecutionResult(row.id(), ticketId, row.amount(), row.gatewayRef(), row.status());
    }

    private void audit(UUID tenantId, UUID ticketId, String traceId, String action, String newState,
                       BigDecimal amount, String detailKey, String detail) {
        auditService.logEvent(tenantId, ticketId, "System", "SYSTEM", action, "PROCESSING", newState,
                traceId, Map.of("amount", amount, detailKey, detail));
    }
}
