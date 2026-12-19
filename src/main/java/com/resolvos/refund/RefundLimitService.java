package com.resolvos.refund;

import com.resolvos.common.error.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Cumulative refund limits: refunds on a transaction never exceed its amount, and refunds for a
 * customer never exceed the tenant's cap within the rolling period.
 *
 * <p>Both methods must run in the transaction that records the refund. Locks are always taken in
 * the order customer, transaction, refund row, so refunds cannot deadlock each other.
 * They are held until that transaction ends, including while the payment gateway is called, so a
 * slow gateway delays other refunds for the same customer.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class RefundLimitService {

    // Same defaults as a newly created tenant.
    private static final BigDecimal DEFAULT_CUSTOMER_CAP = new BigDecimal("100000.00");
    private static final int DEFAULT_PERIOD_DAYS = 30;

    private final JdbcTemplate jdbcTemplate;

    public record RefundScope(UUID tenantId, UUID ticketId, UUID customerId, UUID transactionId, BigDecimal transactionAmount) {}

    public RefundLimitService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Locks the ticket's customer and transaction after checking that all three belong together.
     * NO KEY UPDATE excludes other refunds but, unlike FOR UPDATE, still lets tickets be created.
     */
    public RefundScope lock(UUID tenantId, UUID ticketId) {
        Map<String, Object> ticket = requireRow("ticket",
                "SELECT customer_id, transaction_id FROM tickets WHERE id = ? AND tenant_id = ?", ticketId, tenantId);
        UUID customerId = (UUID) ticket.get("customer_id");
        UUID transactionId = (UUID) ticket.get("transaction_id");

        requireRow("customer",
                "SELECT id FROM customers WHERE id = ? AND tenant_id = ? FOR NO KEY UPDATE", customerId, tenantId);
        Map<String, Object> transaction = requireRow("transaction",
                "SELECT customer_id, amount FROM transactions WHERE id = ? AND tenant_id = ? FOR NO KEY UPDATE", transactionId, tenantId);

        if (!customerId.equals(transaction.get("customer_id"))) {
            throw ApiException.unprocessable("Refund refused: transaction does not belong to the customer of ticket " + ticketId);
        }
        return new RefundScope(tenantId, ticketId, customerId, transactionId, (BigDecimal) transaction.get("amount"));
    }

    /**
     * Refuses an amount that would break a limit. The totals are queried here, after the locks were
     * obtained, so they include every refund committed by the previous lock holder.
     */
    public void check(RefundScope scope, BigDecimal amount) {
        if (amount.stripTrailingZeros().scale() > 2) {
            throw ApiException.unprocessable("Refund refused: amount " + amount + " has more than two decimal places");
        }

        BigDecimal transactionTotal = amount.add(jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(r.amount), 0)
                FROM refunds r
                JOIN tickets t ON t.id = r.ticket_id
                WHERE r.tenant_id = ?
                  AND t.transaction_id = ?
                  AND r.ticket_id <> ?
                  AND r.status IN ('SUCCESS', 'PENDING')
                """, BigDecimal.class, scope.tenantId(), scope.transactionId(), scope.ticketId()));
        if (transactionTotal.compareTo(scope.transactionAmount()) > 0) {
            throw ApiException.unprocessable("Refund refused: total refunds of " + transactionTotal
                    + " would exceed the transaction amount " + scope.transactionAmount());
        }

        BigDecimal cap = DEFAULT_CUSTOMER_CAP;
        int periodDays = DEFAULT_PERIOD_DAYS;
        List<Map<String, Object>> settings = jdbcTemplate.queryForList(
                "SELECT max_refund_per_customer, refund_period_days FROM tenant_settings WHERE tenant_id = ?", scope.tenantId());
        if (!settings.isEmpty()) {
            cap = (BigDecimal) settings.get(0).get("max_refund_per_customer");
            periodDays = Math.max(1, (Integer) settings.get(0).get("refund_period_days"));
        }

        BigDecimal customerTotal = amount.add(jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(r.amount), 0)
                FROM refunds r
                JOIN tickets t ON t.id = r.ticket_id
                WHERE r.tenant_id = ?
                  AND t.customer_id = ?
                  AND r.ticket_id <> ?
                  AND r.status IN ('SUCCESS', 'PENDING')
                  AND r.created_at >= now() - (? * interval '1 day')
                """, BigDecimal.class, scope.tenantId(), scope.customerId(), scope.ticketId(), periodDays));
        if (customerTotal.compareTo(cap) > 0) {
            throw ApiException.unprocessable("Refund refused: total refunds of " + customerTotal
                    + " in " + periodDays + " days would exceed the customer cap " + cap);
        }
    }

    private Map<String, Object> requireRow(String entity, String sql, UUID id, UUID tenantId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, id, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.unprocessable("Refund refused: " + entity + " " + id + " not found for tenant");
        }
        return rows.get(0);
    }
}
