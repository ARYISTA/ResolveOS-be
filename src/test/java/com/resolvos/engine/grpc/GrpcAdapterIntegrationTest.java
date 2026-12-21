package com.resolvos.engine.grpc;

import com.resolvos.AbstractIntegrationTest;
import com.resolvos.audit.AuditService;
import com.resolvos.engine.EngineEventListener;
import com.resolvos.engine.EngineGateway;
import com.resolvos.engine.ResolveCaseRequest;
import com.resolvos.engine.ResumeCaseRequest;
import com.resolvos.engine.grpc.v1.BackendCallbackGrpc;
import com.resolvos.engine.grpc.v1.EnforceDecisionRequest;
import com.resolvos.engine.grpc.v1.EnforceDecisionResponse;
import com.resolvos.engine.grpc.v1.EngineEvent;
import com.resolvos.engine.grpc.v1.ExecuteRefundRequest;
import com.resolvos.engine.grpc.v1.ExecuteRefundResponse;
import com.resolvos.engine.grpc.v1.FinalDecisionEvent;
import com.resolvos.engine.grpc.v1.GetCaseContextRequest;
import com.resolvos.engine.grpc.v1.GetCaseContextResponse;
import com.resolvos.engine.grpc.v1.HitlRequiredEvent;
import com.resolvos.engine.grpc.v1.ModelConfig;
import com.resolvos.engine.grpc.v1.NodeCompletedEvent;
import com.resolvos.engine.grpc.v1.NodeStartedEvent;
import com.resolvos.engine.grpc.v1.ResolutionEngineGrpc;
import com.resolvos.engine.grpc.v1.SearchPolicyChunksRequest;
import com.resolvos.engine.grpc.v1.SearchPolicyChunksResponse;
import com.resolvos.engine.grpc.v1.ValidateCaseRequest;
import com.resolvos.engine.grpc.v1.ValidateCaseResponse;
import com.resolvos.refund.RefundRepository;
import com.resolvos.review.HumanReviewRepository;
import com.resolvos.tenant.TenantContext;
import com.resolvos.ticket.AiDecisionRepository;
import com.resolvos.ticket.RiskAssessmentRepository;
import com.resolvos.ticket.Ticket;
import com.resolvos.ticket.TicketRepository;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "spring.grpc.server.port=0")
@ActiveProfiles("grpc")
class GrpcAdapterIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private EngineGateway engineGateway;

    @Autowired
    private BackendCallbackGrpcService backendCallbackGrpcService;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AuditService auditService;

    @Autowired
    private AiDecisionRepository aiDecisionRepository;

    @Autowired
    private RiskAssessmentRepository riskAssessmentRepository;

    @Autowired
    private HumanReviewRepository humanReviewRepository;

    @Autowired
    private TicketRepository ticketRepository;

    @Autowired
    private RefundRepository refundRepository;

    @Autowired
    private ObjectMapper objectMapper;

    private UUID tenantId;
    private UUID otherTenantId;
    private UUID customerId;
    private UUID transactionId;
    private UUID ticketId;
    private UUID policyId;

    @BeforeEach
    void setUp() {
        tenantId = UUID.randomUUID();
        otherTenantId = UUID.randomUUID();
        customerId = UUID.randomUUID();
        transactionId = UUID.randomUUID();
        ticketId = UUID.randomUUID();
        policyId = UUID.randomUUID();

        jdbc.update("INSERT INTO tenants (id, slug, name, domain, created_at) VALUES (?, ?, 'Tenant A', 'BANKING', now())",
                tenantId, "grpc-a-" + tenantId.toString().substring(0, 8));
        jdbc.update("INSERT INTO tenants (id, slug, name, domain, created_at) VALUES (?, ?, 'Tenant B', 'BANKING', now())",
                otherTenantId, "grpc-b-" + otherTenantId.toString().substring(0, 8));

        jdbc.update("""
                INSERT INTO tenant_settings (tenant_id, currency, auto_approve_limit, hitl_trigger_limit, max_refund_per_customer, refund_period_days, refund_window_days, min_confidence)
                VALUES (?, 'INR', 5000.00, 25000.00, 100000.00, 30, 90, 0.700)
                """, tenantId);

        jdbc.update("INSERT INTO customers (id, tenant_id, name, tier, history_count, created_at) VALUES (?, ?, 'Arjun Sharma', 'Premium', 2, now())",
                customerId, tenantId);

        jdbc.update("""
                INSERT INTO transactions (id, tenant_id, customer_id, type, amount, status, merchant_or_product, occurred_at, force_gateway_failure, created_at)
                VALUES (?, ?, ?, 'UPI', 2500.00, 'Failed', 'ShopMart', now(), false, now())
                """, transactionId, tenantId, customerId);

        jdbc.update("INSERT INTO policies (id, tenant_id, name, created_at) VALUES (?, ?, 'Refund Policy', now())",
                policyId, tenantId);
        jdbc.update("""
                INSERT INTO policy_versions (id, policy_id, version, status, active, file_path, page_count, ingestion_config, uploaded_at)
                VALUES (?, ?, 1, 'INDEXED', true, '/tmp/p.pdf', 1, '{}'::jsonb, now())
                """, UUID.randomUUID(), policyId);

        String zeroVec = "[" + String.join(",", Collections.nCopies(768, "0.0")) + "]";
        jdbc.update("""
                INSERT INTO policy_chunks (id, tenant_id, policy_id, policy_version, document_name, page_number, section, token_count, content, embedding)
                VALUES (?, ?, ?, 1, 'Refund Policy', 1, '4.2 UPI Reversal', 12, 'Failed UPI debits are refunded within 24 hours.', ?::vector)
                """, UUID.randomUUID(), tenantId, policyId, zeroVec);

        jdbc.update("""
                INSERT INTO tickets (id, tenant_id, customer_id, transaction_id, message, requested_amount, status, trace_id, event_seq)
                VALUES (?, ?, ?, ?, 'UPI payment failed', 2500.00, 'PROCESSING', 'trc-grpc-1', 0)
                """, ticketId, tenantId, customerId, transactionId);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        jdbc.update("DELETE FROM refunds WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM human_reviews WHERE ticket_id = ?", ticketId);
        jdbc.update("DELETE FROM enforcement_results WHERE ticket_id = ?", ticketId);
        jdbc.update("DELETE FROM risk_assessments WHERE ticket_id = ?", ticketId);
        jdbc.update("DELETE FROM ai_decisions WHERE ticket_id = ?", ticketId);
        jdbc.update("DELETE FROM ai_runs WHERE ticket_id = ?", ticketId);
        jdbc.update("DELETE FROM case_node_runs WHERE ticket_id = ?", ticketId);
        jdbc.update("DELETE FROM audit_logs WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM tickets WHERE id = ?", ticketId);
        jdbc.update("DELETE FROM policy_chunks WHERE policy_id = ?", policyId);
        jdbc.update("DELETE FROM policy_versions WHERE policy_id = ?", policyId);
        jdbc.update("DELETE FROM policies WHERE id = ?", policyId);
        jdbc.update("DELETE FROM transactions WHERE id = ?", transactionId);
        jdbc.update("DELETE FROM customers WHERE id = ?", customerId);
        jdbc.update("DELETE FROM tenant_settings WHERE tenant_id = ?", tenantId);
        jdbc.update("DELETE FROM tenants WHERE id IN (?, ?)", tenantId, otherTenantId);
    }

    @Test
    @DisplayName("G1 - BackendCallbackGrpcService executes context, validation, RAG, PEP, and idempotent refund with tenant isolation")
    void testBackendCallbackServerEndToEndAndTenantIsolation() throws Exception {
        assertThat(engineGateway).isInstanceOf(GrpcEngineGateway.class);

        Server cbServer = ServerBuilder.forPort(0).addService(backendCallbackGrpcService).build().start();
        ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", cbServer.getPort()).usePlaintext().build();
        try {
            BackendCallbackGrpc.BackendCallbackBlockingStub stub = BackendCallbackGrpc.newBlockingStub(channel);

            // 1. Cross-tenant access must fail
            assertThatThrownBy(() -> stub.getCaseContext(GetCaseContextRequest.newBuilder()
                    .setTenantId(otherTenantId.toString())
                    .setCaseId(ticketId.toString())
                    .setTraceId("trc-cross")
                    .build()))
                    .isInstanceOf(StatusRuntimeException.class)
                    .satisfies(ex -> assertThat(((StatusRuntimeException) ex).getStatus().getCode())
                            .isEqualTo(Status.Code.NOT_FOUND));

            // 2. Valid GetCaseContext
            GetCaseContextResponse ctx = stub.getCaseContext(GetCaseContextRequest.newBuilder()
                    .setTenantId(tenantId.toString())
                    .setCaseId(ticketId.toString())
                    .setTraceId("trc-grpc-1")
                    .build());
            assertThat(ctx.getCustomerName()).isEqualTo("Arjun Sharma");
            assertThat(ctx.getTransactionAmount()).isEqualTo("2500.00");

            // 3. ValidateCase
            ValidateCaseResponse val = stub.validateCase(ValidateCaseRequest.newBuilder()
                    .setTenantId(tenantId.toString())
                    .setCaseId(ticketId.toString())
                    .setRequestedAmount("2500.00")
                    .setTransactionId(transactionId.toString())
                    .setCustomerId(customerId.toString())
                    .build());
            assertThat(val.getValid()).isTrue();
            assertThat(val.getChecksCount()).isEqualTo(5);

            // 4. SearchPolicyChunks
            SearchPolicyChunksResponse chunks = stub.searchPolicyChunks(SearchPolicyChunksRequest.newBuilder()
                    .setTenantId(tenantId.toString())
                    .setQueryText("UPI failed")
                    .setTopK(4)
                    .build());
            assertThat(chunks.getChunksCount()).isEqualTo(1);
            assertThat(chunks.getChunks(0).getDocumentName()).isEqualTo("Refund Policy");

            // 5. ExecuteRefund BEFORE EnforceDecision must fail/refuse
            ExecuteRefundResponse refused = stub.executeRefund(ExecuteRefundRequest.newBuilder()
                    .setTenantId(tenantId.toString())
                    .setCaseId(ticketId.toString())
                    .setAmount("2500.00")
                    .setIdempotencyKey("refund:" + ticketId)
                    .build());
            assertThat(refused.getStatus()).isEqualTo("FAILED");
            assertThat(refused.getError()).contains("Refund refused");

            // More than the customer asked for is not a valid recommendation
            jdbc.update("UPDATE tickets SET requested_amount = 2000.00 WHERE id = ?", ticketId);
            assertRefusedAsPrecondition(() -> stub.enforceDecision(EnforceDecisionRequest.newBuilder()
                    .setTenantId(tenantId.toString()).setCaseId(ticketId.toString()).setDecision("APPROVE_REFUND")
                    .setRecommendedAmount("2500.00").setConfidence(0.92).setRiskLevel("LOW").build()));
            jdbc.update("UPDATE tickets SET requested_amount = 2500.00 WHERE id = ?", ticketId);

            // 6. EnforceDecision -> ALLOW
            EnforceDecisionResponse enf = stub.enforceDecision(EnforceDecisionRequest.newBuilder()
                    .setTenantId(tenantId.toString())
                    .setCaseId(ticketId.toString())
                    .setDecision("APPROVE_REFUND")
                    .setRecommendedAmount("2500.00")
                    .setConfidence(0.92)
                    .setRiskLevel("LOW")
                    .build());
            assertThat(enf.getVerdict()).isEqualTo("ALLOW");

            // 7. ExecuteRefund AFTER ALLOW -> SUCCESS, and duplicate call is idempotent
            ExecuteRefundResponse r1 = stub.executeRefund(ExecuteRefundRequest.newBuilder()
                    .setTenantId(tenantId.toString())
                    .setCaseId(ticketId.toString())
                    .setAmount("2500.00")
                    .setIdempotencyKey("refund:" + ticketId)
                    .build());
            ExecuteRefundResponse r2 = stub.executeRefund(ExecuteRefundRequest.newBuilder()
                    .setTenantId(tenantId.toString())
                    .setCaseId(ticketId.toString())
                    .setAmount("2500.00")
                    .setIdempotencyKey("refund:" + ticketId)
                    .build());
            assertThat(r1.getStatus()).isEqualTo("SUCCESS");
            assertThat(r2.getRefundId()).isEqualTo(r1.getRefundId());
            assertThat(refundRepository.findByTicketId(ticketId)).isPresent();

            // 8. A case that is not running cannot be decided or paid
            jdbc.update("UPDATE tickets SET status = 'COMPLETED' WHERE id = ?", ticketId);
            assertRefusedAsPrecondition(() -> stub.enforceDecision(EnforceDecisionRequest.newBuilder()
                    .setTenantId(tenantId.toString()).setCaseId(ticketId.toString()).setDecision("APPROVE_REFUND")
                    .setRecommendedAmount("2500.00").setConfidence(0.92).setRiskLevel("LOW").build()));
            assertRefusedAsPrecondition(() -> stub.executeRefund(ExecuteRefundRequest.newBuilder()
                    .setTenantId(tenantId.toString()).setCaseId(ticketId.toString()).setAmount("2500.00").build()));
        } finally {
            channel.shutdownNow();
            cbServer.shutdownNow();
        }
    }

    private static void assertRefusedAsPrecondition(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(StatusRuntimeException.class,
                ex -> assertThat(ex.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION));
    }

    @Test
    @DisplayName("G2 - GrpcEngineGateway streams EngineEvents, persists AI artifacts, and handles gRPC unavailability")
    void testGrpcEngineGatewayStreamingAndErrorTranslation() throws Exception {
        ResolutionEngineGrpc.ResolutionEngineImplBase fakePython = new ResolutionEngineGrpc.ResolutionEngineImplBase() {
            @Override
            public void resolve(com.resolvos.engine.grpc.v1.ResolveCaseRequest request, StreamObserver<EngineEvent> responseObserver) {
                responseObserver.onNext(EngineEvent.newBuilder()
                        .setCaseId(request.getCaseId()).setSeq(1).setTraceId(request.getTraceId())
                        .setNodeStarted(NodeStartedEvent.newBuilder().setNode("DECISION").setTs("2026-12-07T00:00:00Z").build())
                        .build());
                responseObserver.onNext(EngineEvent.newBuilder()
                        .setCaseId(request.getCaseId()).setSeq(2).setTraceId(request.getTraceId())
                        .setNodeCompleted(NodeCompletedEvent.newBuilder()
                                .setNode("DECISION").setDurationMs(15)
                                .setOutputJson("{\"decision\":\"APPROVE_REFUND\",\"recommendedAmount\":2500.00,\"confidence\":0.91,\"reasoningSummary\":\"Policy supports reversal\"}")
                                .build())
                        .build());
                responseObserver.onNext(EngineEvent.newBuilder()
                        .setCaseId(request.getCaseId()).setSeq(3).setTraceId(request.getTraceId())
                        .setHitlRequired(HitlRequiredEvent.newBuilder().setReason("High risk").setRiskLevel("HIGH").build())
                        .build());
                responseObserver.onCompleted();
            }

            @Override
            public void resume(com.resolvos.engine.grpc.v1.ResumeCaseRequest request, StreamObserver<EngineEvent> responseObserver) {
                responseObserver.onNext(EngineEvent.newBuilder()
                        .setCaseId(request.getCaseId()).setSeq(1).setTraceId(request.getTraceId())
                        .setNodeCompleted(NodeCompletedEvent.newBuilder()
                                .setNode("HUMAN_REVIEW").setDurationMs(10)
                                .setOutputJson("{\"reviewer\":\"Reviewer\",\"decision\":\"APPROVED\",\"approvedAmount\":2500.00,\"comment\":\"OK\"}")
                                .build())
                        .build());
                responseObserver.onNext(EngineEvent.newBuilder()
                        .setCaseId(request.getCaseId()).setSeq(2).setTraceId(request.getTraceId())
                        .setFinalDecision(FinalDecisionEvent.newBuilder()
                                .setDecision("APPROVE_REFUND").setRecommendedAction("ALLOW").setRecommendedAmount("2500.00")
                                .setConfidence(0.91).setRiskLevel("HIGH").setTraceId(request.getTraceId())
                                .setModelConfig(ModelConfig.newBuilder().setProvider("mock").setModel("gpt-4o-mini").setVersion("1").setDate("2026-12-07").build())
                                .build())
                        .build());
                responseObserver.onCompleted();
            }
        };

        Server engServer = ServerBuilder.forPort(0).addService(fakePython).build().start();
        ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", engServer.getPort()).usePlaintext().build();

        GrpcEngineGateway gateway = new GrpcEngineGateway(
                channel, false, 10, auditService, aiDecisionRepository,
                riskAssessmentRepository, humanReviewRepository, ticketRepository, jdbc, objectMapper
        );

        List<String> capturedEvents = new ArrayList<>();
        EngineEventListener listener = new EngineEventListener() {
            @Override public void onNodeStarted(UUID caseId, String node) { capturedEvents.add("STARTED:" + node); }
            @Override public void onNodeCompleted(UUID caseId, String node, long durationMs, Map<String, Object> output) { capturedEvents.add("COMPLETED:" + node); }
            @Override public void onNodeFailed(UUID caseId, String node, String error) { capturedEvents.add("FAILED:" + node + ":" + error); }
            @Override public void onHitlRequired(UUID caseId, String reason, String riskLevel) { capturedEvents.add("HITL_REQ:" + riskLevel); }
            @Override public void onHitlResolved(UUID caseId, String decision, String reviewer, BigDecimal modifiedAmount, String reason) { capturedEvents.add("HITL_RES:" + decision); }
            @Override public void onCaseCompleted(UUID caseId, String verdict, String refundRef, BigDecimal approvedAmount) { capturedEvents.add("DONE:" + verdict); }
            @Override public void onAuditEvent(UUID caseId, String action, String actor, String oldState, String newState) { capturedEvents.add("AUDIT:" + action); }
        };

        try {
            TenantContext.setTenantId(tenantId.toString());
            gateway.resolve(new ResolveCaseRequest(tenantId, ticketId, customerId, transactionId, "UPI failed", new BigDecimal("2500.00"), "trc-grpc-1"), listener);
            assertThat(capturedEvents).contains("STARTED:DECISION", "COMPLETED:DECISION", "HITL_REQ:HIGH");
            assertThat(aiDecisionRepository.findByTicketId(ticketId)).isPresent();
            assertThat(humanReviewRepository.findById(ticketId)).isPresent();

            Ticket awaiting = ticketRepository.findById(ticketId).orElseThrow();
            assertThat(awaiting.getStatus()).isEqualTo("AWAITING_HUMAN");

            // A review decision puts the case back to PROCESSING before the engine is resumed (ReviewService.decide)
            ticketRepository.transition(ticketId, tenantId, "AWAITING_HUMAN", "PROCESSING");
            gateway.resume(new ResumeCaseRequest(tenantId, ticketId, "trc-grpc-1", "Reviewer", "APPROVED", new BigDecimal("2500.00"), "OK"), listener);
            assertThat(capturedEvents).contains("COMPLETED:HUMAN_REVIEW", "HITL_RES:APPROVED", "DONE:ALLOW");

            Ticket completed = ticketRepository.findById(ticketId).orElseThrow();
            assertThat(completed.getStatus()).isEqualTo("COMPLETED");
            assertThat(completed.getOutcome()).isEqualTo("HUMAN_APPROVED");

            // Now shut down server and verify UNAVAILABLE error translation
            channel.shutdownNow();
            engServer.shutdownNow();
            List<String> errEvents = new ArrayList<>();
            EngineEventListener errListener = new EngineEventListener() {
                @Override public void onNodeStarted(UUID caseId, String node) {}
                @Override public void onNodeCompleted(UUID caseId, String node, long durationMs, Map<String, Object> output) {}
                @Override public void onNodeFailed(UUID caseId, String node, String error) { errEvents.add("FAILED:" + node + ":" + error); }
                @Override public void onHitlRequired(UUID caseId, String reason, String riskLevel) {}
                @Override public void onHitlResolved(UUID caseId, String decision, String reviewer, BigDecimal modifiedAmount, String reason) {}
                @Override public void onCaseCompleted(UUID caseId, String verdict, String refundRef, BigDecimal approvedAmount) {}
                @Override public void onAuditEvent(UUID caseId, String action, String actor, String oldState, String newState) {}
            };
            gateway.resolve(new ResolveCaseRequest(tenantId, ticketId, customerId, transactionId, "UPI failed", new BigDecimal("2500.00"), "trc-err"), errListener);
            assertThat(errEvents).anyMatch(s -> s.startsWith("FAILED:INTAKE:gRPC engine error"));
        } finally {
            TenantContext.clear();
            channel.shutdownNow();
            engServer.shutdownNow();
        }
    }
}
