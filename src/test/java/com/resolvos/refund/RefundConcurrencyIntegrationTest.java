package com.resolvos.refund;

import com.resolvos.AbstractIntegrationTest;
import com.resolvos.refund.RefundService.RefundExecutionResult;
import com.resolvos.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Simultaneous {@code executeRefund} calls for one ticket must all resolve to the same persisted
 * refund, with the payment gateway called once.
 *
 * <p>The losing callers race inside a single INSERT, so one attempt rarely shows a defect: the
 * test repeats many rounds and reports the SQLSTATE and constraint of every failed call.
 * The gateway spy needs its own context, which is closed afterwards to release its connections.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext
class RefundConcurrencyIntegrationTest extends AbstractIntegrationTest {

    private static final int CALLERS = 10;
    private static final int ROUNDS = 100;
    private static final BigDecimal AMOUNT = new BigDecimal("1000.00");

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private RefundService refundService;

    @MockitoSpyBean
    private PaymentGateway paymentGateway;

    private final ExecutorService executor = Executors.newFixedThreadPool(CALLERS);
    private UUID tenantId;

    private record Outcome(RefundExecutionResult result, String error) {}

    @BeforeEach
    void setUp() {
        tenantId = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, slug, name, domain, created_at) VALUES (?, ?, ?, ?, now())",
                tenantId, "refund-race-" + tenantId, "Refund Race Tenant", "banking");
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        jdbc.update("DELETE FROM refunds WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM enforcement_results WHERE ticket_id IN (SELECT id FROM tickets WHERE tenant_id = ?)", tenantId);
        jdbc.update("DELETE FROM audit_logs WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM tickets WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM transactions WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM customers WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM tenants WHERE id = ?", tenantId);
    }

    @ParameterizedTest(name = "with tenant context (RLS role): {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("Simultaneous calls for one ticket return one persisted refund and pay once")
    void sameTicket(boolean withTenantContext) throws Exception {
        List<String> errors = new ArrayList<>();

        for (int round = 0; round < ROUNDS; round++) {
            UUID ticketId = seedAuthorizedTicket();
            List<Outcome> outcomes = callTogether(Collections.nCopies(CALLERS, ticketId), withTenantContext);
            assertThat(outcomes).hasSize(CALLERS);

            // Holds even when a caller fails: one row, one payment, one audit entry.
            Map<String, Object> row = assertPaidExactlyOnce(ticketId);

            for (Outcome outcome : outcomes) {
                if (outcome.error() != null) {
                    errors.add("round " + round + ": " + outcome.error());
                } else {
                    assertMatchesRow(outcome.result(), ticketId, row);
                }
            }
        }

        assertThat(errors).as("failed calls out of %d", ROUNDS * CALLERS).isEmpty();
    }

    @Test
    @DisplayName("Simultaneous calls for different tickets each get their own refund and payment")
    void differentTickets() throws Exception {
        for (int round = 0; round < 10; round++) {
            List<UUID> ticketIds = new ArrayList<>();
            for (int i = 0; i < CALLERS; i++) {
                ticketIds.add(seedAuthorizedTicket());
            }

            List<Outcome> outcomes = callTogether(ticketIds, true);

            assertThat(outcomes).extracting(Outcome::error).containsOnlyNulls();
            assertThat(outcomes).extracting(o -> o.result().refundId()).doesNotHaveDuplicates();
            assertThat(outcomes).extracting(o -> o.result().gatewayRef()).doesNotHaveDuplicates();
            for (int i = 0; i < CALLERS; i++) {
                assertMatchesRow(outcomes.get(i).result(), ticketIds.get(i), assertPaidExactlyOnce(ticketIds.get(i)));
            }
        }
    }

    private Map<String, Object> assertPaidExactlyOnce(UUID ticketId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, amount, status, gateway_ref, idempotency_key FROM refunds WHERE ticket_id = ?", ticketId);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).containsEntry("status", "SUCCESS").containsEntry("idempotency_key", "refund:" + ticketId);

        verify(paymentGateway, times(1)).processRefund(any(), eq(ticketId), any(), any());
        verify(paymentGateway, times(1)).processRefund(tenantId, ticketId, AMOUNT, "refund:" + ticketId);

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE case_id = ? AND action = 'REFUND_EXECUTED'", Integer.class, ticketId))
                .isEqualTo(1);
        return rows.get(0);
    }

    private static void assertMatchesRow(RefundExecutionResult result, UUID ticketId, Map<String, Object> row) {
        assertThat(result.ticketId()).isEqualTo(ticketId);
        assertThat(result.refundId()).isEqualTo(row.get("id"));
        assertThat(result.gatewayRef()).isNotBlank().isEqualTo(row.get("gateway_ref"));
        assertThat(result.amount()).isEqualByComparingTo((BigDecimal) row.get("amount"));
        assertThat(result.status()).isEqualTo("SUCCESS");
    }

    /** Releases all callers from a barrier at once; outcome i belongs to ticketIds.get(i). */
    private List<Outcome> callTogether(List<UUID> ticketIds, boolean withTenantContext) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(ticketIds.size());
        List<Future<Outcome>> futures = new ArrayList<>();
        for (UUID ticketId : ticketIds) {
            futures.add(executor.submit(() -> {
                if (withTenantContext) {
                    TenantContext.setTenantId(tenantId.toString());
                }
                try {
                    barrier.await(10, TimeUnit.SECONDS);
                    return new Outcome(refundService.executeRefund(tenantId, ticketId, AMOUNT, "trc-race"), null);
                } catch (Exception e) {
                    return new Outcome(null, describe(e));
                } finally {
                    TenantContext.clear();
                }
            }));
        }
        List<Outcome> outcomes = new ArrayList<>();
        for (Future<Outcome> future : futures) {
            outcomes.add(future.get(30, TimeUnit.SECONDS));
        }
        return outcomes;
    }

    private static String describe(Throwable thrown) {
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            if (t instanceof PSQLException sql) {
                ServerErrorMessage server = sql.getServerErrorMessage();
                return thrown.getClass().getSimpleName() + " SQLSTATE=" + sql.getSQLState()
                        + " constraint=" + (server != null ? server.getConstraint() : null);
            }
        }
        return thrown.toString();
    }

    /** Each ticket gets its own customer and transaction, so cumulative refund limits never apply. */
    private UUID seedAuthorizedTicket() {
        UUID ticketId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID transactionId = UUID.randomUUID();
        jdbc.update("INSERT INTO customers (id, tenant_id, name, tier, history_count, created_at) VALUES (?, ?, ?, ?, ?, now())",
                customerId, tenantId, "Race Customer", "Standard", 1);
        jdbc.update("""
            INSERT INTO transactions (id, tenant_id, customer_id, type, amount, status, merchant_or_product, occurred_at, force_gateway_failure, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, now(), false, now())
            """, transactionId, tenantId, customerId, "UPI", new BigDecimal("5000.00"), "Settled", "TestMerchant");
        jdbc.update("""
            INSERT INTO tickets (id, tenant_id, case_number, customer_id, transaction_id, message, requested_amount, status, trace_id, event_seq, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, now())
            """, ticketId, tenantId, "CASE-" + ticketId, customerId, transactionId, "Refund race", AMOUNT, "PROCESSING", "trc-race");
        jdbc.update("INSERT INTO enforcement_results (ticket_id, verdict, checks, reason, authorized_amount, created_at) VALUES (?, 'ALLOW', '[]'::jsonb, 'Approved', ?, now())",
                ticketId, AMOUNT);
        return ticketId;
    }
}
