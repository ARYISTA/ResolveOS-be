package com.resolvos;

import com.resolvos.audit.AuditController;
import com.resolvos.outbox.OutboxPoller;
import com.resolvos.review.ApproveEscalationRequest;
import com.resolvos.review.ReviewService;
import com.resolvos.tenant.TenantContext;
import com.resolvos.ticket.CreateTicketRequest;
import com.resolvos.ticket.TicketRepository;
import com.resolvos.ticket.TicketService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The workflow connected as resolvos_app, as in a deployment. The other integration tests connect as the
 * owner, who bypasses row-level security whenever a query runs outside a tenant transaction.
 * It does not extend AbstractIntegrationTest because that class sets the owner as the runtime user.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext
class RuntimeRoleIntegrationTest {

    private static final JdbcTemplate OWNER = new JdbcTemplate(new DriverManagerDataSource(
            AbstractIntegrationTest.POSTGRES.getJdbcUrl(), "resolvos_owner", "test_password"));

    @Autowired private JdbcTemplate app;
    @Autowired private TicketService tickets;
    @Autowired private TicketRepository ticketRepository;
    @Autowired private ReviewService reviews;
    @Autowired private OutboxPoller poller;
    @Autowired private AuditController audit;

    private final UUID tenantId = UUID.randomUUID();
    private final UUID customerId = UUID.randomUUID();
    private final UUID policyId = UUID.randomUUID();

    @DynamicPropertySource
    static void connectAsApplicationRole(DynamicPropertyRegistry registry) {
        // Same attributes as V8, which keeps an existing role
        OWNER.execute("""
                DO $$ BEGIN
                    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'resolvos_app') THEN
                        CREATE ROLE resolvos_app WITH LOGIN NOINHERIT NOBYPASSRLS;
                    END IF;
                END $$""");
        OWNER.execute("ALTER ROLE resolvos_app PASSWORD 'app_test_password'");
        registry.add("spring.datasource.url", AbstractIntegrationTest.POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "resolvos_app");
        registry.add("spring.datasource.password", () -> "app_test_password");
        registry.add("spring.flyway.url", AbstractIntegrationTest.POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", () -> "resolvos_owner");
        registry.add("spring.flyway.password", () -> "test_password");
        registry.add("resolvos.jwt.secret", () -> "test-secret-at-least-32-bytes-long!!");
        registry.add("resolvos.outbox.scheduling.enabled", () -> "false");
    }

    @BeforeEach
    void seed() {
        OWNER.update("INSERT INTO tenants (id, slug, name, domain) VALUES (?, ?, 'Role Tenant', 'banking')", tenantId, "role-" + tenantId);
        OWNER.update("""
                INSERT INTO tenant_settings (tenant_id, currency, auto_approve_limit, hitl_trigger_limit, max_refund_per_customer, refund_period_days, refund_window_days, min_confidence)
                VALUES (?, 'INR', 5000.00, 25000.00, 100000.00, 30, 90, 0.700)
                """, tenantId);
        OWNER.update("INSERT INTO customers (id, tenant_id, name, tier) VALUES (?, ?, 'Customer', 'Standard')", customerId, tenantId);
        OWNER.update("INSERT INTO policies (id, tenant_id, name) VALUES (?, ?, 'Refund Policy')", policyId, tenantId);
        OWNER.update("""
                INSERT INTO policy_versions (id, policy_id, version, status, active, file_path, page_count, ingestion_config, uploaded_at)
                VALUES (?, ?, 1, 'INDEXED', true, '/tmp/p.pdf', 1, '{}'::jsonb, now())
                """, UUID.randomUUID(), policyId);
        OWNER.update("""
                INSERT INTO policy_chunks (id, tenant_id, policy_id, policy_version, document_name, page_number, section, token_count, content, embedding)
                VALUES (?, ?, ?, 1, 'Refund Policy', 1, '4.2', 12, 'Failed UPI debits are refunded within 24 hours.', ?::vector)
                """, UUID.randomUUID(), tenantId, policyId, "[" + String.join(",", Collections.nCopies(768, "0.1")) + "]");
        TenantContext.setTenantId(tenantId.toString());
    }

    @AfterEach
    void clean() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
        for (String table : List.of("human_reviews", "enforcement_results", "risk_assessments", "ai_decisions", "ai_runs", "case_node_runs")) {
            OWNER.update("DELETE FROM " + table + " WHERE ticket_id IN (SELECT id FROM tickets WHERE tenant_id = ?)", tenantId);
        }
        OWNER.update("DELETE FROM policy_versions WHERE policy_id = ?", policyId);
        for (String table : List.of("refunds", "audit_logs", "outbox_events", "tickets", "transactions", "customers",
                "policy_chunks", "policies", "tenant_settings")) {
            OWNER.update("DELETE FROM " + table + " WHERE tenant_id = ?", tenantId);
        }
        OWNER.update("DELETE FROM tenants WHERE id = ?", tenantId);
    }

    @Test
    @DisplayName("The application is connected as a role that cannot bypass row-level security")
    void role() {
        assertThat(app.queryForObject("SELECT rolname || '/' || (rolsuper OR rolbypassrls) FROM pg_roles WHERE rolname = current_user",
                String.class)).isEqualTo("resolvos_app/false");
    }

    @Test
    @DisplayName("Automatic and human-approved refunds complete, and their audit trail is visible to their tenant only")
    void workflow() {
        UUID small = createAndRun("2500.00");
        assertThat(status(small)).isEqualTo("COMPLETED");
        assertThat(paid(small)).containsExactly(new BigDecimal("2500.00"));

        UUID large = createAndRun("40000.00");
        assertThat(status(large)).isEqualTo("AWAITING_HUMAN");
        reviews.approve(large, tenantId, new ApproveEscalationRequest(new BigDecimal("30000.00"), null, "verified"), null, "Reviewer");
        poll();
        assertThat(status(large)).isEqualTo("COMPLETED");
        assertThat(paid(large)).containsExactly(new BigDecimal("30000.00"));

        // Outside any transaction of the caller, as in the outbox poller and the WebSocket handshake
        assertThat(ticketRepository.findByIdAndTenantId(small, tenantId)).isPresent();

        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken("r", null, "ROLE_REVIEWER"));
        assertThat((List<?>) auditLogs()).isNotEmpty();
        TenantContext.setTenantId(UUID.randomUUID().toString());
        assertThat((List<?>) auditLogs()).isEmpty();
        assertThat(ticketRepository.findById(small)).isEmpty();
    }

    private Object auditLogs() {
        return audit.getAuditLogs(null, null, null, null, null, null, null, null, null).getBody();
    }

    private UUID createAndRun(String amount) {
        UUID transaction = UUID.randomUUID();
        OWNER.update("""
                INSERT INTO transactions (id, tenant_id, customer_id, type, amount, status, occurred_at)
                VALUES (?, ?, ?, 'UPI', ?, 'Failed', now())
                """, transaction, tenantId, customerId, new BigDecimal(amount));
        tickets.createTicket(new CreateTicketRequest(customerId, transaction, "UPI payment failed but the account was debited",
                new BigDecimal(amount), null, null, null, null, null, null, null, null, null, null, null), null, "AGENT");
        UUID ticket = OWNER.queryForObject("SELECT id FROM tickets WHERE transaction_id = ?", UUID.class, transaction);
        tickets.resolveTicket(ticket, tenantId);
        poll();
        return ticket;
    }

    private void poll() {
        TenantContext.clear(); // the scheduler thread has no tenant
        poller.pollAndProcess();
        TenantContext.setTenantId(tenantId.toString());
    }

    private static String status(UUID ticket) {
        return OWNER.queryForObject("SELECT status FROM tickets WHERE id = ?", String.class, ticket);
    }

    private static List<BigDecimal> paid(UUID ticket) {
        return OWNER.queryForList("SELECT amount FROM refunds WHERE ticket_id = ? AND status = 'SUCCESS'", BigDecimal.class, ticket);
    }
}
