package com.resolvos.engine.grpc;

import com.resolvos.AbstractIntegrationTest;
import com.resolvos.outbox.OutboxPoller;
import com.resolvos.review.ApproveEscalationRequest;
import com.resolvos.review.RejectEscalationRequest;
import com.resolvos.review.ReviewService;
import com.resolvos.tenant.TenantContext;
import com.resolvos.ticket.CreateTicketRequest;
import com.resolvos.ticket.TicketService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The complete workflow: PostgreSQL, outbox, real callback server and the real engine process (mock model). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("grpc")
@DirtiesContext
@EnabledIfEnvironmentVariable(named = EngineProcess.PYTHON, matches = ".+")
class LiveEngineWorkflowIntegrationTest extends AbstractIntegrationTest {

    private static EngineProcess engine;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private TicketService tickets;
    @Autowired private ReviewService reviews;
    @Autowired private OutboxPoller poller;

    private final UUID tenantId = UUID.randomUUID();
    private final UUID customerId = UUID.randomUUID();
    private final UUID policyId = UUID.randomUUID();

    @DynamicPropertySource
    static void startEngine(DynamicPropertyRegistry registry) throws Exception {
        int callbackPort = EngineProcess.freePort();
        engine = new EngineProcess(callbackPort, "test-service-token-at-least-32-chars");
        registry.add("GRPC_CALLBACK_PORT", () -> callbackPort);
        registry.add("GRPC_ENGINE_TARGET", () -> engine.target);
    }

    @AfterAll
    static void stopEngine() throws Exception {
        engine.close();
    }

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO tenants (id, slug, name, domain) VALUES (?, ?, 'Live Tenant', 'banking')", tenantId, "live-" + tenantId);
        jdbc.update("""
                INSERT INTO tenant_settings (tenant_id, currency, auto_approve_limit, hitl_trigger_limit, max_refund_per_customer, refund_period_days, refund_window_days, min_confidence)
                VALUES (?, 'INR', 5000.00, 25000.00, 100000.00, 30, 90, 0.700)
                """, tenantId);
        jdbc.update("INSERT INTO customers (id, tenant_id, name, tier) VALUES (?, ?, 'Customer', 'Standard')", customerId, tenantId);
        jdbc.update("INSERT INTO policies (id, tenant_id, name) VALUES (?, ?, 'Refund Policy')", policyId, tenantId);
        jdbc.update("""
                INSERT INTO policy_versions (id, policy_id, version, status, active, file_path, page_count, ingestion_config, uploaded_at)
                VALUES (?, ?, 1, 'INDEXED', true, '/tmp/p.pdf', 1, '{}'::jsonb, now())
                """, UUID.randomUUID(), policyId);
        jdbc.update("""
                INSERT INTO policy_chunks (id, tenant_id, policy_id, policy_version, document_name, page_number, section, token_count, content, embedding)
                VALUES (?, ?, ?, 1, 'Refund Policy', 1, '4.2', 12, 'Failed UPI debits are refunded within 24 hours.', ?::vector)
                """, UUID.randomUUID(), tenantId, policyId, "[" + String.join(",", Collections.nCopies(768, "0.1")) + "]");
        TenantContext.setTenantId(tenantId.toString());
    }

    @AfterEach
    void clean() {
        TenantContext.clear();
        for (String table : List.of("human_reviews", "enforcement_results", "risk_assessments", "ai_decisions", "ai_runs", "case_node_runs")) {
            jdbc.update("DELETE FROM " + table + " WHERE ticket_id IN (SELECT id FROM tickets WHERE tenant_id = ?)", tenantId);
        }
        jdbc.update("DELETE FROM policy_versions WHERE policy_id = ?", policyId);
        for (String table : List.of("refunds", "audit_logs", "outbox_events", "tickets", "transactions", "customers",
                "policy_chunks", "policies", "tenant_settings")) {
            jdbc.update("DELETE FROM " + table + " WHERE tenant_id = ?", tenantId);
        }
        jdbc.update("DELETE FROM tenants WHERE id = ?", tenantId);
    }

    @Test
    @DisplayName("A small valid dispute is refunded automatically, once")
    void automaticRefund() {
        UUID ticket = createAndRun("2500.00");
        assertThat(state(ticket)).isEqualTo("COMPLETED/AUTO_APPROVED");
        assertRefunded(ticket, "2500.00");
        assertThat(jdbc.queryForList("SELECT node FROM case_node_runs WHERE ticket_id = ?", String.class, ticket))
                .contains("INTAKE", "VALIDATION", "POLICY_RETRIEVAL", "DECISION", "RISK", "ENFORCEMENT", "EXECUTION");
    }

    @Test
    @DisplayName("A large dispute waits for a person, and the approved amount is refunded")
    void humanApproval() {
        UUID ticket = createAndRun("40000.00");
        assertThat(state(ticket)).isEqualTo("AWAITING_HUMAN/null");
        assertThat(refunds(ticket)).isEmpty();

        reviews.approve(ticket, tenantId, new ApproveEscalationRequest(new BigDecimal("30000.00"), null, "verified"), null, "Reviewer");
        poll();

        assertThat(state(ticket)).isEqualTo("COMPLETED/HUMAN_APPROVED");
        assertRefunded(ticket, "30000.00");
    }

    @Test
    @DisplayName("A rejected dispute is closed without a refund")
    void humanRejection() {
        UUID ticket = createAndRun("40000.00");
        reviews.reject(ticket, tenantId, new RejectEscalationRequest("not covered by policy", null), null, "Reviewer");
        poll();
        assertThat(state(ticket)).isEqualTo("COMPLETED/HUMAN_REJECTED");
        assertThat(refunds(ticket)).isEmpty();
    }

    private UUID createAndRun(String amount) {
        UUID transaction = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO transactions (id, tenant_id, customer_id, type, amount, status, occurred_at)
                VALUES (?, ?, ?, 'UPI', ?, 'Failed', now())
                """, transaction, tenantId, customerId, new BigDecimal(amount));
        tickets.createTicket(new CreateTicketRequest(customerId, transaction, "UPI payment failed but the account was debited",
                new BigDecimal(amount), null, null, null, null, null, null, null, null, null, null, null), null, "AGENT");
        UUID ticket = jdbc.queryForObject("SELECT id FROM tickets WHERE transaction_id = ?", UUID.class, transaction);
        tickets.resolveTicket(ticket, tenantId);
        poll();
        return ticket;
    }

    private void poll() {
        TenantContext.clear(); // the scheduler thread has no tenant
        poller.pollAndProcess();
        TenantContext.setTenantId(tenantId.toString());
    }

    private String state(UUID ticket) {
        return jdbc.queryForObject("SELECT status || '/' || COALESCE(outcome, 'null') FROM tickets WHERE id = ?", String.class, ticket);
    }

    private List<BigDecimal> refunds(UUID ticket) {
        return jdbc.queryForList("SELECT amount FROM refunds WHERE ticket_id = ? AND status = 'SUCCESS'", BigDecimal.class, ticket);
    }

    private void assertRefunded(UUID ticket, String amount) {
        assertThat(refunds(ticket)).containsExactly(new BigDecimal(amount));
    }
}
