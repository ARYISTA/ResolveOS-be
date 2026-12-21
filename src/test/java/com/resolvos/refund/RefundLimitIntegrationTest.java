package com.resolvos.refund;

import com.resolvos.AbstractIntegrationTest;
import com.resolvos.common.error.ApiException;
import com.resolvos.refund.RefundService.RefundExecutionResult;
import com.resolvos.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Cumulative refund limits, enforced by {@link RefundService#executeRefund} for every caller:
 * refunds on a transaction never exceed its amount, and refunds for a customer never exceed the
 * tenant's cap within the rolling period.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext
class RefundLimitIntegrationTest extends AbstractIntegrationTest {

    private static final int ROUNDS = 20;
    private static final String OVER_TRANSACTION = "exceed the transaction amount";
    private static final String OVER_CUSTOMER_CAP = "exceed the customer cap";

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private RefundService refundService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoSpyBean
    private PaymentGateway paymentGateway;

    private final ExecutorService executor = Executors.newFixedThreadPool(16);
    private final List<UUID> tenants = new ArrayList<>();

    private record Attempt(UUID ticketId, RefundExecutionResult result, Exception error) {}

    @AfterEach
    void tearDown() throws Exception {
        executor.shutdownNow();
        executor.awaitTermination(10, TimeUnit.SECONDS);
        for (UUID t : tenants) {
            jdbc.update("DELETE FROM refunds WHERE tenant_id = ?", t);
            jdbc.update("DELETE FROM enforcement_results WHERE ticket_id IN (SELECT id FROM tickets WHERE tenant_id = ?)", t);
            jdbc.update("DELETE FROM human_reviews WHERE ticket_id IN (SELECT id FROM tickets WHERE tenant_id = ?)", t);
            jdbc.update("DELETE FROM audit_logs WHERE tenant_id = ?", t);
            jdbc.update("DELETE FROM tickets WHERE tenant_id = ?", t);
        }
        for (UUID t : tenants) {
            jdbc.update("DELETE FROM transactions WHERE tenant_id = ?", t);
            jdbc.update("DELETE FROM customers WHERE tenant_id = ?", t);
            jdbc.update("DELETE FROM tenant_settings WHERE tenant_id = ?", t);
            jdbc.update("DELETE FROM tenants WHERE id = ?", t);
        }
    }

    // ─── Boundaries: 600.00 already refunded against a limit of 1000.00 ────────

    @ParameterizedTest(name = "{0} more, allowed: {1}")
    @CsvSource({"399.99, true", "400.00, true", "400.01, false"})
    @DisplayName("Transaction limit boundary")
    void transactionBoundary(String amount, boolean allowed) {
        UUID tenant = tenant("100000.00", 30);
        UUID customer = customer(tenant);
        UUID transaction = transaction(tenant, customer, "1000.00");
        earlierRefund(tenant, customer, transaction, "600.00", "SUCCESS", 0);

        assertOutcome(tenant, ticket(tenant, customer, transaction, amount), amount, allowed, OVER_TRANSACTION);
    }

    @ParameterizedTest(name = "{0} more, allowed: {1}")
    @CsvSource({"399.99, true", "400.00, true", "400.01, false"})
    @DisplayName("Customer-period cap boundary, across different transactions")
    void customerCapBoundary(String amount, boolean allowed) {
        UUID tenant = tenant("1000.00", 30);
        UUID customer = customer(tenant);
        earlierRefund(tenant, customer, transaction(tenant, customer, "5000.00"), "600.00", "SUCCESS", 0);

        UUID ticket = ticket(tenant, customer, transaction(tenant, customer, "5000.00"), amount);
        assertOutcome(tenant, ticket, amount, allowed, OVER_CUSTOMER_CAP);
    }

    @ParameterizedTest(name = "human-approved {0} more, allowed: {1}")
    @CsvSource({"400.00, true", "400.01, false"})
    @DisplayName("Human-approved refunds obey both limits at execution")
    void humanApprovedRefunds(String amount, boolean allowed) {
        UUID tenant = tenant("1000.00", 30);
        UUID customer = customer(tenant);
        earlierRefund(tenant, customer, transaction(tenant, customer, "5000.00"), "600.00", "SUCCESS", 0);
        UUID capTicket = humanApprovedTicket(tenant, customer, transaction(tenant, customer, "5000.00"), amount);
        assertOutcome(tenant, capTicket, amount, allowed, OVER_CUSTOMER_CAP);

        UUID wideTenant = tenant("100000.00", 30);
        UUID other = customer(wideTenant);
        UUID transaction = transaction(wideTenant, other, "1000.00");
        earlierRefund(wideTenant, other, transaction, "600.00", "SUCCESS", 0);
        UUID transactionTicket = humanApprovedTicket(wideTenant, other, transaction, amount);
        assertOutcome(wideTenant, transactionTicket, amount, allowed, OVER_TRANSACTION);
    }

    // ─── What counts ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("PENDING refunds count towards both limits; FAILED refunds do not")
    void statusesThatCount() {
        UUID tenant = tenant("1000.00", 30);
        UUID customer = customer(tenant);
        UUID transaction = transaction(tenant, customer, "1000.00");
        earlierRefund(tenant, customer, transaction, "600.00", "PENDING", 0);
        earlierRefund(tenant, customer, transaction, "900.00", "FAILED", 0);

        assertRefused(tenant, ticket(tenant, customer, transaction, "400.01"), "400.01", OVER_TRANSACTION);
        UUID otherTransaction = transaction(tenant, customer, "5000.00");
        assertRefused(tenant, ticket(tenant, customer, otherTransaction, "400.01"), "400.01", OVER_CUSTOMER_CAP);
        assertPaid(tenant, ticket(tenant, customer, transaction, "400.00"), "400.00");
    }

    @Test
    @DisplayName("A ticket's own unfinished payment is not counted and is resumed; another amount is refused")
    void ownUnfinishedRow() {
        UUID tenant = tenant("1000.00", 30);
        UUID customer = customer(tenant);
        UUID ticket = ticket(tenant, customer, transaction(tenant, customer, "1000.00"), "1000.00");
        refundRow(tenant, ticket, "1000.00", "PENDING", 0);

        assertPaid(tenant, ticket, "1000.00");

        // The 700.00 may already have been sent, so paying 100.00 instead could pay twice.
        UUID other = customer(tenant);
        UUID changed = ticket(tenant, other, transaction(tenant, other, "1000.00"), "100.00");
        refundRow(tenant, changed, "700.00", "PENDING", 0);
        assertThatThrownBy(() -> execute(tenant, changed, "100.00"))
                .isInstanceOf(ApiException.class).hasMessageContaining("unknown outcome");
        verify(paymentGateway, never()).processRefund(any(), eq(changed), any(), any());
    }

    @Test
    @DisplayName("Refunds older than the period leave the customer cap but still count on the transaction")
    void refundsOutsideThePeriod() {
        UUID tenant = tenant("1000.00", 30);
        UUID customer = customer(tenant);
        UUID transaction = transaction(tenant, customer, "1000.00");
        earlierRefund(tenant, customer, transaction, "600.00", "SUCCESS", 31);

        assertRefused(tenant, ticket(tenant, customer, transaction, "400.01"), "400.01", OVER_TRANSACTION);
        assertPaid(tenant, ticket(tenant, customer, transaction(tenant, customer, "1000.00"), "1000.00"), "1000.00");
    }

    @Test
    @DisplayName("Without tenant settings the cap is 100000.00 over 30 days")
    void defaultCapWithoutSettings() {
        UUID tenant = tenantWithoutSettings();
        UUID customer = customer(tenant);
        UUID transaction = transaction(tenant, customer, "500000.00");
        earlierRefund(tenant, customer, transaction, "50000.00", "SUCCESS", 31);
        earlierRefund(tenant, customer, transaction, "60000.00", "SUCCESS", 29);

        assertRefused(tenant, ticket(tenant, customer, transaction, "40000.01"), "40000.01", OVER_CUSTOMER_CAP);
        assertPaid(tenant, ticket(tenant, customer, transaction, "40000.00"), "40000.00");
    }

    // ─── Repeats and refusals ──────────────────────────────────────────────────

    @Test
    @DisplayName("Repeating a paid refund returns the original even when both limits are full")
    void repeatAfterLimitsAreFull() {
        UUID tenant = tenant("1000.00", 30);
        UUID customer = customer(tenant);
        UUID transaction = transaction(tenant, customer, "1000.00");
        UUID ticket = ticket(tenant, customer, transaction, "1000.00");

        RefundExecutionResult first = assertPaid(tenant, ticket, "1000.00");
        assertRefused(tenant, ticket(tenant, customer, transaction, "0.01"), "0.01", OVER_TRANSACTION);

        assertThat(execute(tenant, ticket, "1000.00").refundId()).isEqualTo(first.refundId());
        assertThat(execute(tenant, ticket, "1000.00").gatewayRef()).isEqualTo(first.gatewayRef());
        verify(paymentGateway, times(1)).processRefund(any(), eq(ticket), any(), any());
    }

    @Test
    @DisplayName("Refused refunds leave no row, declined refunds are recorded as FAILED, and neither uses capacity")
    void refusalUsesNoCapacity() {
        UUID tenant = tenant("1000.00", 30);
        UUID customer = customer(tenant);
        UUID transaction = transaction(tenant, customer, "1000.00");

        assertRefused(tenant, ticket(tenant, customer, transaction, "1000.01"), "1000.01", OVER_TRANSACTION);

        UUID declining = transaction(tenant, customer, "1000.00");
        jdbc.update("UPDATE transactions SET force_gateway_failure = true WHERE id = ?", declining);
        UUID declined = ticket(tenant, customer, declining, "1000.00");
        assertThatThrownBy(() -> execute(tenant, declined, "1000.00"))
                .isInstanceOf(ApiException.class).hasMessageContaining("Refund execution failed");
        assertThat(jdbc.queryForObject("SELECT status FROM refunds WHERE ticket_id = ?", String.class, declined)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE case_id = ? AND action = 'REFUND_FAILED'",
                Integer.class, declined)).isEqualTo(1);

        assertPaid(tenant, ticket(tenant, customer, transaction, "1000.00"), "1000.00");
    }

    // ─── Ownership and amounts ─────────────────────────────────────────────────

    @Test
    @DisplayName("One customer's full cap does not affect another customer or tenant")
    void customersAndTenantsAreIsolated() {
        UUID tenant = tenant("1000.00", 30);
        UUID full = customer(tenant);
        assertPaid(tenant, ticket(tenant, full, transaction(tenant, full, "1000.00"), "1000.00"), "1000.00");

        UUID other = customer(tenant);
        assertPaid(tenant, ticket(tenant, other, transaction(tenant, other, "1000.00"), "1000.00"), "1000.00");

        UUID otherTenant = tenant("1000.00", 30);
        UUID foreign = customer(otherTenant);
        assertPaid(otherTenant, ticket(otherTenant, foreign, transaction(otherTenant, foreign, "1000.00"), "1000.00"), "1000.00");
    }

    @ParameterizedTest(name = "with tenant context (RLS role): {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("A ticket, customer or transaction of another tenant is refused")
    void crossTenant(boolean withTenantContext) {
        UUID tenant = tenant("100000.00", 30);
        UUID customer = customer(tenant);
        UUID otherTenant = tenant("100000.00", 30);
        UUID otherCustomer = customer(otherTenant);
        UUID otherTransaction = transaction(otherTenant, otherCustomer, "1000.00");

        UUID foreignTicket = ticket(otherTenant, otherCustomer, otherTransaction, "100.00");
        UUID foreignTransaction = ticket(tenant, customer, otherTransaction, "100.00");
        UUID foreignCustomer = ticket(tenant, otherCustomer, transaction(tenant, customer, "1000.00"), "100.00");

        for (UUID ticket : List.of(foreignTicket, foreignTransaction, foreignCustomer)) {
            assertThatThrownBy(() -> {
                if (withTenantContext) {
                    execute(tenant, ticket, "100.00");
                } else {
                    refundService.executeRefund(tenant, ticket, new BigDecimal("100.00"), "trc-limit");
                }
            }).isInstanceOf(ApiException.class).hasMessageContaining("Refund refused");
            assertNothingPaid(ticket);
        }
    }

    @Test
    @DisplayName("A transaction belonging to a different customer is refused")
    void customerTransactionMismatch() {
        UUID tenant = tenant("100000.00", 30);
        UUID transaction = transaction(tenant, customer(tenant), "1000.00");

        assertRefused(tenant, ticket(tenant, customer(tenant), transaction, "100.00"), "100.00", "does not belong to the customer");
    }

    @Test
    @DisplayName("Amounts finer than one paisa are refused; trailing zeros are not")
    void subPaisaAmounts() {
        UUID tenant = tenant("100000.00", 30);
        UUID customer = customer(tenant);
        UUID transaction = transaction(tenant, customer, "1000.00");
        UUID ticket = ticket(tenant, customer, transaction, "100.00");

        assertRefused(tenant, ticket, "0.004", "two decimal places");
        assertRefused(tenant, ticket, "99.999", "two decimal places");
        assertPaid(tenant, ticket, "100.000");
    }

    // ─── Concurrency ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("10 simultaneous 1000.00 refunds on one 5000.00 transaction: exactly 5 are paid")
    void concurrentTicketsOnOneTransaction() throws Exception {
        UUID tenant = tenant("100000.00", 30);
        for (int round = 0; round < ROUNDS; round++) {
            UUID customer = customer(tenant);
            UUID transaction = transaction(tenant, customer, "5000.00");
            List<UUID> tickets = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                tickets.add(ticket(tenant, customer, transaction, "1000.00"));
            }

            assertPaidCount(executeTogether(tenant, tickets), 5, OVER_TRANSACTION);
            assertThat(paidForCustomer(customer)).isEqualByComparingTo("5000.00");
        }
    }

    @Test
    @DisplayName("10 simultaneous 1000.00 refunds on 10 transactions under a 5000.00 cap: exactly 5 are paid")
    void concurrentTransactionsForOneCustomer() throws Exception {
        UUID tenant = tenant("5000.00", 30);
        for (int round = 0; round < ROUNDS; round++) {
            UUID customer = customer(tenant);
            List<UUID> tickets = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                tickets.add(ticket(tenant, customer, transaction(tenant, customer, "1000.00"), "1000.00"));
            }

            assertPaidCount(executeTogether(tenant, tickets), 5, OVER_CUSTOMER_CAP);
            assertThat(paidForCustomer(customer)).isEqualByComparingTo("5000.00");
        }
    }

    @Test
    @DisplayName("Mixed customers, transactions and repeats: limits hold with no deadlock or timeout")
    void mixedConcurrentRequests() throws Exception {
        UUID tenant = tenant("5000.00", 30);
        for (int round = 0; round < ROUNDS; round++) {
            List<UUID> customers = List.of(customer(tenant), customer(tenant));
            List<List<UUID>> transactions = new ArrayList<>();
            for (UUID customer : customers) {
                transactions.add(List.of(transaction(tenant, customer, "3000.00"), transaction(tenant, customer, "3000.00")));
            }
            List<UUID> tickets = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                for (int t = 0; t < 2; t++) {
                    for (int c = 0; c < 2; c++) {
                        tickets.add(ticket(tenant, customers.get(c), transactions.get(c).get(t), "1000.00"));
                    }
                }
            }
            List<UUID> requests = new ArrayList<>(tickets);
            requests.addAll(tickets.subList(0, 4));

            List<Attempt> attempts = executeTogether(tenant, requests);

            // Each customer could use 3000.00 on both transactions, but the cap stops at 5000.00.
            for (UUID customer : customers) {
                assertThat(paidForCustomer(customer)).isEqualByComparingTo("5000.00");
            }
            for (List<UUID> pair : transactions) {
                for (UUID transaction : pair) {
                    assertThat(paidOnTransaction(transaction)).isLessThanOrEqualTo(new BigDecimal("3000.00"));
                }
            }
            for (UUID ticket : tickets) {
                List<Attempt> same = attempts.stream().filter(a -> a.ticketId().equals(ticket)).toList();
                boolean paid = same.get(0).result() != null;
                assertThat(same).allMatch(a -> (a.result() != null) == paid);
                assertThat(same.stream().filter(a -> a.result() != null).map(a -> a.result().refundId()).distinct().count())
                        .isEqualTo(paid ? 1 : 0);
                verify(paymentGateway, times(paid ? 1 : 0)).processRefund(any(), eq(ticket), any(), any());
            }
            assertThat(attempts).filteredOn(a -> a.error() != null)
                    .allSatisfy(a -> assertThat(a.error()).isInstanceOf(ApiException.class)
                            .message().containsAnyOf(OVER_TRANSACTION, OVER_CUSTOMER_CAP));
        }
    }

    @Test
    @DisplayName("A refund waits for an uncommitted change to the transaction amount and uses the new amount")
    void transactionAmountIsReadUnderLock() throws Exception {
        UUID tenant = tenant("100000.00", 30);
        UUID customer = customer(tenant);
        UUID transaction = transaction(tenant, customer, "1000.00");
        UUID ticket = ticket(tenant, customer, transaction, "1000.00");

        Future<Attempt> refund = new TransactionTemplate(transactionManager).execute(status -> {
            jdbc.update("UPDATE transactions SET amount = 500.00 WHERE id = ?", transaction);
            Future<Attempt> started = submit(tenant, ticket, null);
            assertStillWaiting(started);
            return started;
        });

        assertThat(refund.get(15, TimeUnit.SECONDS).error()).isInstanceOf(ApiException.class)
                .hasMessageContaining(OVER_TRANSACTION);
        assertNothingPaid(ticket);
    }

    /**
     * The locks are held while the gateway is called, so a slow gateway delays the same customer's
     * other refunds. This pins down how far that delay reaches.
     */
    @Test
    @DisplayName("A slow gateway delays only refunds of the same customer, not other customers or new tickets")
    void slowGateway() throws Exception {
        UUID tenant = tenant("100000.00", 30);
        UUID customer = customer(tenant);
        UUID transaction = transaction(tenant, customer, "1000.00");
        UUID slow = ticket(tenant, customer, transaction, "100.00");
        UUID sameCustomer = ticket(tenant, customer, transaction(tenant, customer, "1000.00"), "100.00");
        UUID other = customer(tenant);
        UUID otherCustomer = ticket(tenant, other, transaction(tenant, other, "1000.00"), "100.00");

        CountDownLatch inGateway = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            inGateway.countDown();
            assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(paymentGateway).processRefund(any(), eq(slow), any(), any());

        try {
            Future<Attempt> slowRefund = submit(tenant, slow, null);
            assertThat(inGateway.await(10, TimeUnit.SECONDS)).isTrue();

            Future<Attempt> waiting = submit(tenant, sameCustomer, null);
            assertStillWaiting(waiting);
            assertThat(submit(tenant, otherCustomer, null).get(10, TimeUnit.SECONDS).error()).isNull();
            executor.submit(() -> ticket(tenant, customer, transaction, "50.00")).get(10, TimeUnit.SECONDS);
            assertThat(waiting.isDone()).isFalse();

            release.countDown();
            assertThat(slowRefund.get(10, TimeUnit.SECONDS).error()).isNull();
            assertThat(waiting.get(10, TimeUnit.SECONDS).error()).isNull();
        } finally {
            release.countDown();
        }
    }

    // ─── Assertions ────────────────────────────────────────────────────────────

    private void assertOutcome(UUID tenant, UUID ticket, String amount, boolean allowed, String refusal) {
        if (allowed) {
            assertPaid(tenant, ticket, amount);
        } else {
            assertRefused(tenant, ticket, amount, refusal);
        }
    }

    private RefundExecutionResult assertPaid(UUID tenant, UUID ticket, String amount) {
        RefundExecutionResult result = execute(tenant, ticket, amount);
        assertThat(result.status()).isEqualTo("SUCCESS");
        assertThat(jdbc.queryForObject("SELECT amount FROM refunds WHERE ticket_id = ? AND status = 'SUCCESS'",
                BigDecimal.class, ticket)).isEqualByComparingTo(amount);
        verify(paymentGateway, times(1)).processRefund(tenant, ticket, new BigDecimal(amount), "refund:" + ticket);
        return result;
    }

    private void assertRefused(UUID tenant, UUID ticket, String amount, String reason) {
        assertThatThrownBy(() -> execute(tenant, ticket, amount))
                .isInstanceOf(ApiException.class).hasMessageContaining(reason);
        assertNothingPaid(ticket);
    }

    private void assertNothingPaid(UUID ticket) {
        verify(paymentGateway, never()).processRefund(any(), eq(ticket), any(), any());
        assertThat(refundRows(ticket)).isZero();
    }

    private void assertPaidCount(List<Attempt> attempts, int paid, String refusal) {
        assertThat(attempts).filteredOn(a -> a.error() != null)
                .allSatisfy(a -> {
                    assertThat(a.error()).isInstanceOf(ApiException.class).hasMessageContaining(refusal);
                    assertNothingPaid(a.ticketId());
                });
        assertThat(attempts).filteredOn(a -> a.error() == null).hasSize(paid)
                .allSatisfy(a -> verify(paymentGateway, times(1)).processRefund(any(), eq(a.ticketId()), any(), any()));
    }

    private static void assertStillWaiting(Future<?> future) {
        assertThatThrownBy(() -> future.get(700, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
    }

    // ─── Execution ─────────────────────────────────────────────────────────────

    private RefundExecutionResult execute(UUID tenant, UUID ticket, String amount) {
        TenantContext.setTenantId(tenant.toString());
        try {
            return refundService.executeRefund(tenant, ticket, new BigDecimal(amount), "trc-limit");
        } finally {
            TenantContext.clear();
        }
    }

    private List<Attempt> executeTogether(UUID tenant, List<UUID> tickets) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(tickets.size());
        List<Future<Attempt>> futures = tickets.stream().map(ticket -> submit(tenant, ticket, barrier)).toList();
        List<Attempt> attempts = new ArrayList<>();
        for (Future<Attempt> future : futures) {
            attempts.add(future.get(30, TimeUnit.SECONDS));
        }
        return attempts;
    }

    /** Refunds the ticket's full requested amount on another thread. */
    private Future<Attempt> submit(UUID tenant, UUID ticket, CyclicBarrier barrier) {
        String amount = jdbc.queryForObject("SELECT requested_amount::text FROM tickets WHERE id = ?", String.class, ticket);
        return executor.submit(() -> {
            try {
                if (barrier != null) {
                    barrier.await(10, TimeUnit.SECONDS);
                }
                return new Attempt(ticket, execute(tenant, ticket, amount), null);
            } catch (Exception e) {
                return new Attempt(ticket, null, e);
            }
        });
    }

    // ─── Data ──────────────────────────────────────────────────────────────────

    private UUID tenantWithoutSettings() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, slug, name, domain) VALUES (?, ?, 'Refund Limit Tenant', 'banking')", id, "limit-" + id);
        tenants.add(id);
        return id;
    }

    private UUID tenant(String customerCap, int periodDays) {
        UUID id = tenantWithoutSettings();
        jdbc.update("""
            INSERT INTO tenant_settings (tenant_id, auto_approve_limit, hitl_trigger_limit, max_refund_per_customer, refund_period_days)
            VALUES (?, 5000.00, 25000.00, ?, ?)
            """, id, new BigDecimal(customerCap), periodDays);
        return id;
    }

    private UUID customer(UUID tenant) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO customers (id, tenant_id, name) VALUES (?, ?, 'Limit Customer')", id, tenant);
        return id;
    }

    private UUID transaction(UUID tenant, UUID customer, String amount) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO transactions (id, tenant_id, customer_id, type, amount, status, occurred_at) VALUES (?, ?, ?, 'UPI', ?, 'Settled', now())",
                id, tenant, customer, new BigDecimal(amount));
        return id;
    }

    private UUID ticket(UUID tenant, UUID customer, UUID transaction, String amount) {
        return ticketWithVerdict(tenant, customer, transaction, amount, "ALLOW");
    }

    private UUID humanApprovedTicket(UUID tenant, UUID customer, UUID transaction, String amount) {
        UUID id = ticketWithVerdict(tenant, customer, transaction, amount, "ESCALATE");
        jdbc.update("INSERT INTO human_reviews (ticket_id, status, reason, risk_level, decision_amount) VALUES (?, 'APPROVED', 'Test', 'LOW', ?)",
                id, new BigDecimal(amount));
        return id;
    }

    private UUID ticketWithVerdict(UUID tenant, UUID customer, UUID transaction, String amount, String verdict) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO tickets (id, tenant_id, case_number, customer_id, transaction_id, message, requested_amount, status, trace_id)
            VALUES (?, ?, ?, ?, ?, 'Refund limit', ?, 'PROCESSING', 'trc-limit')
            """, id, tenant, "CASE-" + id, customer, transaction, new BigDecimal(amount));
        jdbc.update("INSERT INTO enforcement_results (ticket_id, verdict, checks, authorized_amount) VALUES (?, ?, '[]'::jsonb, ?)",
                id, verdict, "ALLOW".equals(verdict) ? new BigDecimal(amount) : null);
        return id;
    }

    private void earlierRefund(UUID tenant, UUID customer, UUID transaction, String amount, String status, int daysAgo) {
        refundRow(tenant, ticket(tenant, customer, transaction, amount), amount, status, daysAgo);
    }

    private void refundRow(UUID tenant, UUID ticket, String amount, String status, int daysAgo) {
        jdbc.update("""
            INSERT INTO refunds (tenant_id, ticket_id, amount, status, idempotency_key, created_at)
            VALUES (?, ?, ?, ?, ?, now() - (? * interval '1 day'))
            """, tenant, ticket, new BigDecimal(amount), status, "refund:" + ticket, daysAgo);
    }

    private int refundRows(UUID ticket) {
        return jdbc.queryForObject("SELECT count(*) FROM refunds WHERE ticket_id = ?", Integer.class, ticket);
    }

    private BigDecimal paidForCustomer(UUID customer) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(r.amount), 0) FROM refunds r JOIN tickets t ON t.id = r.ticket_id WHERE t.customer_id = ?",
                BigDecimal.class, customer);
    }

    private BigDecimal paidOnTransaction(UUID transaction) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(r.amount), 0) FROM refunds r JOIN tickets t ON t.id = r.ticket_id WHERE t.transaction_id = ?",
                BigDecimal.class, transaction);
    }
}
