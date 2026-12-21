package com.resolvos.refund;

import com.resolvos.audit.AuditService;
import com.resolvos.common.error.ApiException;
import com.resolvos.refund.PaymentGateway.PaymentResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What survives when a refund is interrupted. One refund row is kept in memory and restored on
 * rollback, so a lost commit can be simulated; the SQL itself is covered by the integration tests.
 */
class RefundRecoveryTest {

    private static final BigDecimal AMOUNT = new BigDecimal("100.00");

    private final UUID tenantId = UUID.randomUUID();
    private final UUID ticketId = UUID.randomUUID();
    private final Database db = new Database();
    private final List<String> paymentKeys = new ArrayList<>();
    private final List<PaymentResult> answers = new ArrayList<>();
    private final RefundLimitService limits = mock(RefundLimitService.class);
    private RefundService service;

    @BeforeEach
    void setUp() {
        when(limits.lock(any(), any())).thenReturn(null);
        service = new RefundService((tenant, ticket, amount, key) -> {
            assertThat(db.committed).as("the reservation is committed before the payment")
                    .containsEntry("status", "PENDING").containsEntry("amount", AMOUNT);
            paymentKeys.add(key);
            PaymentResult answer = answers.remove(0);
            if (answer == null) throw new IllegalStateException("read timed out");
            return answer;
        }, limits, mock(AuditService.class), db, db.transactions);
    }

    @Test
    void aPaymentWhoseCommitIsLostIsRepeatedWithTheSameKey() {
        answers.add(PaymentResult.success("ref-1"));
        answers.add(PaymentResult.success("ref-1"));
        db.failCommitNumber = 2;

        assertThatThrownBy(this::execute).isInstanceOf(TransactionSystemException.class);
        assertThat(db.committed).containsEntry("status", "PENDING");

        assertThat(execute().gatewayRef()).isEqualTo("ref-1");
        assertThat(db.committed).containsEntry("status", "SUCCESS");
        assertThat(paymentKeys).containsExactly("refund:" + ticketId, "refund:" + ticketId);
    }

    @Test
    void anUnansweredPaymentStaysPendingAndIsNotReportedAsDeclined() {
        answers.add(null);
        answers.add(PaymentResult.pending("processing"));
        answers.add(PaymentResult.success("ref-1"));

        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(this::execute).isInstanceOf(ApiException.class).hasMessageContaining("outcome unknown");
            assertThat(db.committed).containsEntry("status", "PENDING");
        }
        execute();
        assertThat(paymentKeys).hasSize(3).containsOnly("refund:" + ticketId);
    }

    @Test
    void whileTheOutcomeIsUnknownAnotherAmountIsRefused() {
        answers.add(null);
        assertThatThrownBy(this::execute).isInstanceOf(ApiException.class);

        db.authorized = new BigDecimal("60.00");
        assertThatThrownBy(() -> service.executeRefund(tenantId, ticketId, db.authorized, "t"))
                .isInstanceOf(ApiException.class).hasMessageContaining("unknown outcome");
        assertThat(paymentKeys).hasSize(1);
    }

    @Test
    void aDeclineIsStoredAndTheNextAttemptUsesANewKey() {
        answers.add(PaymentResult.failure("card closed"));
        answers.add(PaymentResult.success("ref-2"));

        assertThatThrownBy(this::execute).isInstanceOf(ApiException.class).hasMessageContaining("card closed");
        assertThat(db.committed).containsEntry("status", "FAILED");

        execute();
        assertThat(paymentKeys).containsExactly("refund:" + ticketId, "refund:" + ticketId + ":2");
    }

    @Test
    void aPaidRefundIsReturnedWithoutPayingAgain() {
        answers.add(PaymentResult.success("ref-1"));
        assertThat(execute()).isEqualTo(execute());
        assertThat(paymentKeys).hasSize(1);
    }

    @Test
    void aPaidRefundIsNotReportedUnderAnotherAmount() {
        answers.add(PaymentResult.success("ref-1"));
        execute();
        db.authorized = new BigDecimal("60.00");
        assertThatThrownBy(() -> service.executeRefund(tenantId, ticketId, db.authorized, "t"))
                .isInstanceOf(ApiException.class).hasMessageContaining("already paid");
        assertThat(paymentKeys).hasSize(1);
    }

    @Test
    void onlyTheExactAuthorizedAmountIsPaid() {
        for (String amount : new String[]{"100.01", "99.99", "0.01"}) {
            assertThatThrownBy(() -> service.executeRefund(tenantId, ticketId, new BigDecimal(amount), "t"))
                    .isInstanceOf(ApiException.class).hasMessageContaining("Refund refused");
        }
        db.authorized = null; // an ALLOW recorded before amounts were bound
        assertThatThrownBy(this::execute).isInstanceOf(ApiException.class).hasMessageContaining("does not state an amount");
        assertThat(paymentKeys).isEmpty();
        assertThat(db.committed).isEmpty();
    }

    @Test
    void aHumanDecisionOverridesAnEarlierAllow() {
        for (String status : new String[]{"OPEN", "REJECTED"}) {
            db.review = new HashMap<>(Map.of("status", status));
            assertThatThrownBy(this::execute).isInstanceOf(ApiException.class).hasMessageContaining("human review");
        }
        db.review = Map.of("status", "APPROVED", "decision_amount", new BigDecimal("40.00"));
        assertThatThrownBy(this::execute).isInstanceOf(ApiException.class).hasMessageContaining("human-approved amount");
        assertThat(paymentKeys).isEmpty();
    }

    private RefundService.RefundExecutionResult execute() {
        return service.executeRefund(tenantId, ticketId, AMOUNT, "t");
    }

    /** Understands only the statements of RefundService, and fails on any other. */
    private static class Database extends JdbcTemplate {

        Map<String, Object> committed = new HashMap<>();
        private Map<String, Object> row = new HashMap<>();
        BigDecimal authorized = AMOUNT;
        Map<String, Object> review;
        int failCommitNumber;
        private int commits;

        final PlatformTransactionManager transactions = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                row = new HashMap<>(committed);
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
                if (++commits == failCommitNumber) throw new TransactionSystemException("connection lost");
                committed = new HashMap<>(row);
            }

            @Override
            public void rollback(TransactionStatus status) {
                row = new HashMap<>(committed);
            }
        };

        @Override
        public List<Map<String, Object>> queryForList(String sql, Object... args) {
            if (sql.contains("FROM human_reviews")) {
                return review == null ? List.of() : List.of(review);
            }
            assertThat(sql).contains("FROM enforcement_results");
            Map<String, Object> verdict = new HashMap<>(Map.of("verdict", "ALLOW"));
            verdict.put("authorized_amount", authorized);
            return List.of(verdict);
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            assertThat(sql).contains("FROM refunds");
            if (row.isEmpty()) return List.of();
            ResultSet rs = mock(ResultSet.class, call -> call.getArguments().length == 0 ? null : row.get(call.getArgument(0)));
            try {
                return List.of(mapper.mapRow(rs, 0));
            } catch (java.sql.SQLException e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public int update(String sql, Object... args) {
            if (sql.contains("INSERT INTO refunds")) {
                if (!row.isEmpty()) return 0;
                row.putAll(Map.of("id", args[0], "amount", args[3], "status", "PENDING", "idempotency_key", args[4], "attempt", 1));
            } else if (sql.contains("attempt = ?")) {
                row.putAll(Map.of("status", "PENDING", "amount", args[0], "attempt", args[1], "idempotency_key", args[2]));
            } else if (sql.contains("'SUCCESS'")) {
                row.put("status", "SUCCESS");
                row.put("gateway_ref", args[0]);
            } else {
                assertThat(sql).contains("'FAILED'");
                row.put("status", "FAILED");
            }
            return 1;
        }
    }
}
