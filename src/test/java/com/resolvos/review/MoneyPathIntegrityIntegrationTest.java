package com.resolvos.review;

import com.resolvos.AbstractIntegrationTest;
import com.resolvos.common.error.ApiException;
import com.resolvos.outbox.OutboxEvent;
import com.resolvos.outbox.OutboxRepository;
import com.resolvos.refund.PaymentGateway;
import com.resolvos.refund.PaymentGateway.PaymentResult;
import com.resolvos.refund.RefundService;
import com.resolvos.tenant.TenantContext;
import com.resolvos.ticket.CaseValidationService;
import com.resolvos.ticket.CreateTicketRequest;
import com.resolvos.ticket.TicketService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Reviewer races, payment recovery, outbox leases and early validation against PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext
class MoneyPathIntegrityIntegrationTest extends AbstractIntegrationTest {

    private static final int REVIEWERS = 10;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ReviewService reviewService;
    @Autowired private RefundService refundService;
    @Autowired private TicketService ticketService;
    @Autowired private CaseValidationService validationService;
    @Autowired private OutboxRepository outbox;
    @MockitoSpyBean private PaymentGateway gateway;

    private final ExecutorService executor = Executors.newFixedThreadPool(REVIEWERS);
    private UUID tenantId;
    private UUID customerId;
    private UUID transactionId;

    @BeforeEach
    void setUp() {
        tenantId = tenant();
        customerId = customer(tenantId);
        transactionId = transaction(tenantId, customerId, "1000.00");
        TenantContext.setTenantId(tenantId.toString());
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        TenantContext.clear();
        unparkEvents();
        for (String table : List.of("refunds", "audit_logs", "outbox_events")) {
            jdbc.update("DELETE FROM " + table + " WHERE tenant_id = ?", tenantId);
        }
        for (String table : List.of("human_reviews", "enforcement_results")) {
            jdbc.update("DELETE FROM " + table + " WHERE ticket_id IN (SELECT id FROM tickets WHERE tenant_id = ?)", tenantId);
        }
        for (String table : List.of("tickets", "transactions", "customers", "tenant_settings")) {
            jdbc.update("DELETE FROM " + table + " WHERE tenant_id = ?", tenantId);
        }
        jdbc.update("DELETE FROM tenants WHERE id = ?", tenantId);
    }

    @Test
    @DisplayName("Of 10 simultaneous approvals and rejections exactly one wins; the others get 409")
    void oneDecisionPerCase() throws Exception {
        for (int round = 0; round < 20; round++) {
            UUID ticket = awaitingHuman("100.00");
            List<Callable<Object>> calls = new ArrayList<>();
            for (int i = 0; i < REVIEWERS; i++) {
                boolean approve = i % 2 == 0;
                calls.add(() -> approve
                        ? reviewService.approve(ticket, tenantId, new ApproveEscalationRequest(new BigDecimal("100.00"), null, "ok"), null, "A")
                        : reviewService.reject(ticket, tenantId, new RejectEscalationRequest("not covered by policy", null), null, "B"));
            }

            List<Exception> errors = together(calls);

            assertThat(errors).hasSize(REVIEWERS - 1).allSatisfy(e -> assertThat(e).isInstanceOfSatisfying(
                    ApiException.class, api -> assertThat(api.getStatus()).isEqualTo(HttpStatus.CONFLICT)));
            assertThat(count("SELECT count(*) FROM outbox_events WHERE type = 'RESUME_REQUESTED' AND payload->>'caseId' = ?", ticket.toString()))
                    .isEqualTo(1);
            assertThat(count("SELECT count(*) FROM audit_logs WHERE case_id = ? AND action IN ('HUMAN_APPROVED', 'HUMAN_REJECTED')", ticket))
                    .isEqualTo(1);
            // The stored decision is the one that was announced to the engine.
            assertThat(jdbc.queryForObject("SELECT payload->>'decision' FROM outbox_events WHERE payload->>'caseId' = ?", String.class, ticket.toString()))
                    .isEqualTo(jdbc.queryForObject("SELECT status FROM human_reviews WHERE ticket_id = ?", String.class, ticket));
        }
    }

    @Test
    @DisplayName("Approval is refused early when earlier refunds leave too little on the transaction")
    void approvalCountsEarlierRefunds() {
        refund(awaitingHuman("700.00"), "700.00", "SUCCESS");
        UUID ticket = awaitingHuman("400.00");

        assertThatThrownBy(() -> reviewService.approve(ticket, tenantId,
                new ApproveEscalationRequest(new BigDecimal("300.01"), null, "ok"), null, "A"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
        assertThat(jdbc.queryForObject("SELECT status FROM human_reviews WHERE ticket_id = ?", String.class, ticket)).isEqualTo("OPEN");

        reviewService.approve(ticket, tenantId, new ApproveEscalationRequest(new BigDecimal("300.00"), null, "ok"), null, "A");
    }

    @Test
    @DisplayName("Validation sees other tickets' refunds on the transaction, but not the ticket's own")
    void validationDetectsDuplicates() {
        UUID paid = awaitingHuman("1000.00");
        refund(paid, "1000.00", "SUCCESS");
        UUID second = awaitingHuman("1000.00");

        var duplicate = validationService.validate(tenantId, second, customerId, transactionId, new BigDecimal("1000.00"));
        assertThat(duplicate.passed("DUPLICATE_CHECK")).isFalse();
        assertThat(duplicate.passed("AMOUNT_LIMIT")).isFalse();
        assertThat(duplicate.refundedForCustomer()).isEqualByComparingTo("1000.00");

        assertThat(validationService.validate(tenantId, paid, customerId, transactionId, new BigDecimal("1000.00")).allPassed()).isTrue();
    }

    @Test
    @DisplayName("A dispute about another tenant's or customer's transaction cannot be created")
    void foreignAssociationsAreRefused() {
        UUID otherCustomer = customer(tenantId);
        UUID otherTenant = tenant();
        UUID foreignCustomer = customer(otherTenant);
        UUID foreignTransaction = transaction(otherTenant, foreignCustomer, "50.00");
        try {
            for (UUID[] pair : new UUID[][]{{otherCustomer, transactionId}, {customerId, foreignTransaction}, {foreignCustomer, foreignTransaction}}) {
                assertThatThrownBy(() -> ticketService.createTicket(new CreateTicketRequest(pair[0], pair[1], "m",
                        new BigDecimal("10.00"), null, null, null, null, null, null, null, null, null, null, null), null, "AGENT"))
                        .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
            }
            assertThat(count("SELECT count(*) FROM tickets WHERE tenant_id = ?", tenantId)).isZero();
        } finally {
            jdbc.update("DELETE FROM transactions WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM customers WHERE tenant_id = ?", otherTenant);
            jdbc.update("DELETE FROM tenants WHERE id = ?", otherTenant);
        }
    }

    @Test
    @DisplayName("An unanswered payment stays PENDING, counts towards limits, and is resumed with the same key")
    void unknownOutcomeIsRecovered() {
        UUID ticket = approved("800.00");
        doThrow(new IllegalStateException("read timed out")).doCallRealMethod()
                .when(gateway).processRefund(any(), eq(ticket), any(), any());

        assertThatThrownBy(() -> execute(ticket, "800.00")).hasMessageContaining("outcome unknown");
        assertThat(refundStatus(ticket)).isEqualTo("PENDING");
        UUID other = approved("300.00");
        assertThatThrownBy(() -> execute(other, "300.00")).hasMessageContaining("would exceed the transaction amount");

        assertThat(execute(ticket, "800.00").status()).isEqualTo("SUCCESS");
        verify(gateway, times(2)).processRefund(tenantId, ticket, new BigDecimal("800.00"), "refund:" + ticket);
    }

    @Test
    @DisplayName("A declined payment is stored as FAILED, and a new attempt gets a new key")
    void declineThenSuccess() {
        UUID ticket = approved("100.00");
        doReturn(PaymentResult.failure("declined")).doCallRealMethod()
                .when(gateway).processRefund(any(), eq(ticket), any(), any());

        assertThatThrownBy(() -> execute(ticket, "100.00")).hasMessageContaining("declined");
        assertThat(refundStatus(ticket)).isEqualTo("FAILED");

        assertThat(execute(ticket, "100.00").status()).isEqualTo("SUCCESS");
        verify(gateway).processRefund(tenantId, ticket, new BigDecimal("100.00"), "refund:" + ticket + ":2");
    }

    @Test
    @DisplayName("Simultaneous pollers never claim the same event")
    void claimsAreExclusive() throws Exception {
        parkOtherTenantsEvents();
        List<UUID> expected = new ArrayList<>();
        for (int i = 0; i < 30; i++) expected.add(event("PENDING", 0, null));
        List<UUID> claimed = java.util.Collections.synchronizedList(new ArrayList<>());

        List<Exception> errors = together(java.util.Collections.nCopies(6, () -> {
            for (List<OutboxEvent> next = claim(); !next.isEmpty(); next = claim()) claimed.add(next.get(0).getId());
            return null;
        }));

        assertThat(errors).isEmpty();
        assertThat(claimed).doesNotHaveDuplicates().containsAll(expected);
    }

    @Test
    @DisplayName("An expired lease can be taken over, and the old holder can no longer finish the event")
    void leases() {
        parkOtherTenantsEvents();
        event("PROCESSING", 1, "now() + interval '1 minute'");
        assertThat(claim()).as("a running event is not taken over").isEmpty();

        UUID stranded = event("PROCESSING", 1, "now() - interval '1 second'");
        OutboxEvent retaken = claim().get(0);
        assertThat(retaken.getId()).isEqualTo(stranded);
        assertThat(retaken.getAttempts()).isEqualTo(2);

        assertThat(outbox.finish(stranded, 1, "DONE")).isZero();
        assertThat(outbox.finish(stranded, 2, "DONE")).isEqualTo(1);

        UUID dead = event("PROCESSING", OutboxRepository.MAX_ATTEMPTS, "now() - interval '1 second'");
        assertThat(claim()).isEmpty();
        assertThat(outbox.failNextAbandoned(OutboxRepository.MAX_ATTEMPTS)).extracting(OutboxEvent::getId).containsExactly(dead);
        assertThat(outbox.failNextAbandoned(OutboxRepository.MAX_ATTEMPTS)).isEmpty();
    }

    // ─── Helpers ────────────────────────────────────────────────────────────────

    private final List<java.util.Map<String, Object>> parked = new ArrayList<>();

    /**
     * The claim queries take any tenant's event from the shared database. Events left by other test
     * classes are taken out of reach here and restored afterwards, so these tests see only their own.
     */
    private void parkOtherTenantsEvents() {
        parked.addAll(jdbc.queryForList(
                "SELECT id, attempts, locked_until FROM outbox_events WHERE tenant_id <> ? AND status IN ('PENDING', 'PROCESSING')", tenantId));
        jdbc.update("""
                UPDATE outbox_events SET attempts = attempts + 1000, locked_until = now() + interval '1 day'
                WHERE tenant_id <> ? AND status IN ('PENDING', 'PROCESSING')
                """, tenantId);
    }

    private void unparkEvents() {
        for (java.util.Map<String, Object> event : parked) {
            jdbc.update("UPDATE outbox_events SET attempts = ?, locked_until = ? WHERE id = ?",
                    event.get("attempts"), event.get("locked_until"), event.get("id"));
        }
        parked.clear();
    }

    private List<OutboxEvent> claim() {
        return outbox.claimNext(OutboxRepository.MAX_ATTEMPTS, OutboxRepository.LEASE_SECONDS);
    }

    private List<Exception> together(List<? extends Callable<?>> calls) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(calls.size());
        List<Future<Exception>> futures = new ArrayList<>();
        for (Callable<?> call : calls) {
            futures.add(executor.submit(() -> {
                TenantContext.setTenantId(tenantId.toString());
                try {
                    barrier.await(10, TimeUnit.SECONDS);
                    call.call();
                    return null;
                } catch (Exception e) {
                    return e;
                } finally {
                    TenantContext.clear();
                }
            }));
        }
        List<Exception> errors = new ArrayList<>();
        for (Future<Exception> future : futures) {
            Exception error = future.get(30, TimeUnit.SECONDS);
            if (error != null) errors.add(error);
        }
        return errors;
    }

    private RefundService.RefundExecutionResult execute(UUID ticket, String amount) {
        return refundService.executeRefund(tenantId, ticket, new BigDecimal(amount), "trc");
    }

    private String refundStatus(UUID ticket) {
        return jdbc.queryForObject("SELECT status FROM refunds WHERE ticket_id = ?", String.class, ticket);
    }

    private int count(String sql, Object arg) {
        return jdbc.queryForObject(sql, Integer.class, arg);
    }

    private UUID tenant() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, slug, name, domain) VALUES (?, ?, 'Integrity Tenant', 'banking')", id, "integrity-" + id);
        return id;
    }

    private UUID customer(UUID tenant) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO customers (id, tenant_id, name) VALUES (?, ?, 'Customer')", id, tenant);
        return id;
    }

    private UUID transaction(UUID tenant, UUID customer, String amount) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO transactions (id, tenant_id, customer_id, type, amount, status, occurred_at) VALUES (?, ?, ?, 'UPI', ?, 'Settled', now())",
                id, tenant, customer, new BigDecimal(amount));
        return id;
    }

    private UUID awaitingHuman(String amount) {
        return ticket(amount, "AWAITING_HUMAN", "ESCALATE", "OPEN");
    }

    private UUID approved(String amount) {
        return ticket(amount, "PROCESSING", "ALLOW", null);
    }

    private UUID ticket(String amount, String status, String verdict, String review) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO tickets (id, tenant_id, customer_id, transaction_id, message, requested_amount, status, trace_id)
                VALUES (?, ?, ?, ?, 'm', ?, ?, 'trc')
                """, id, tenantId, customerId, transactionId, new BigDecimal(amount), status);
        jdbc.update("INSERT INTO enforcement_results (ticket_id, verdict, checks, authorized_amount) VALUES (?, ?, '[]'::jsonb, ?)",
                id, verdict, "ALLOW".equals(verdict) ? new BigDecimal(amount) : null);
        if (review != null) {
            jdbc.update("INSERT INTO human_reviews (ticket_id, status, reason, risk_level) VALUES (?, ?, 'r', 'HIGH')", id, review);
        }
        return id;
    }

    private void refund(UUID ticket, String amount, String status) {
        jdbc.update("INSERT INTO refunds (tenant_id, ticket_id, amount, status, idempotency_key) VALUES (?, ?, ?, ?, ?)",
                tenantId, ticket, new BigDecimal(amount), status, "refund:" + ticket);
    }

    private UUID event(String status, int attempts, String lockedUntil) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO outbox_events (id, tenant_id, type, payload, status, attempts, locked_until) VALUES (?, ?, 'RESOLVE_REQUESTED', '{}'::jsonb, ?, ?, "
                + lockedUntil + ")", id, tenantId, status, attempts);
        return id;
    }
}
