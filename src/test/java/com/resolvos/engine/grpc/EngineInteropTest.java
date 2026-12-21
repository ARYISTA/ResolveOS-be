package com.resolvos.engine.grpc;

import com.resolvos.audit.AuditService;
import com.resolvos.common.config.GrpcEngineProperties;
import com.resolvos.engine.EngineEventListener;
import com.resolvos.engine.ResolveCaseRequest;
import com.resolvos.engine.ResumeCaseRequest;
import com.resolvos.engine.grpc.v1.*;
import com.resolvos.review.HumanReviewRepository;
import com.resolvos.ticket.AiDecisionRepository;
import com.resolvos.ticket.RiskAssessmentRepository;
import com.resolvos.ticket.TicketRepository;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * This backend's gateway and service token against the real engine process. The callbacks are answered
 * by a stub, so no database is needed; LiveEngineWorkflowIntegrationTest covers the complete backend.
 */
@EnabledIfEnvironmentVariable(named = EngineProcess.PYTHON, matches = ".+")
class EngineInteropTest {

    private static final String TOKEN = "interop-test-token-0123456789abcdef";
    private static final List<EnforceDecisionRequest> enforced = new CopyOnWriteArrayList<>();
    private static final List<ExecuteRefundRequest> refunds = new CopyOnWriteArrayList<>();
    private static volatile String verdict;
    private static Server callbacks;
    private static EngineProcess engine;

    private final EngineEventListener listener = mock(EngineEventListener.class);
    private final UUID tenantId = UUID.randomUUID();
    private final UUID caseId = UUID.randomUUID();

    @BeforeAll
    static void start() throws Exception {
        callbacks = ServerBuilder.forPort(0).intercept(new ServiceToken(TOKEN)).addService(new Callbacks()).build().start();
        engine = new EngineProcess(callbacks.getPort(), TOKEN);
    }

    @AfterAll
    static void stop() throws Exception {
        if (engine != null) engine.close();
        callbacks.shutdownNow();
    }

    @BeforeEach
    void reset() {
        enforced.clear();
        refunds.clear();
    }

    @Test
    void anAllowedCasePaysTheEnforcedAmountOnceEvenIfDeliveredTwice() {
        verdict = "ALLOW";
        resolve(TOKEN);
        resolve(TOKEN);

        assertThat(enforced).hasSize(1);
        assertThat(refunds).hasSize(1);
        assertThat(refunds.get(0).getAmount()).isEqualTo(enforced.get(0).getRecommendedAmount()).isEqualTo("1234.56");
        assertThat(refunds.get(0).getTenantId()).isEqualTo(tenantId.toString());
        ArgumentCaptor<BigDecimal> paid = ArgumentCaptor.forClass(BigDecimal.class);
        verify(listener).onCaseCompleted(eq(caseId), eq("ALLOW"), eq("GW-1"), paid.capture());
        assertThat(paid.getValue()).isEqualByComparingTo("1234.56");
        verify(listener, never()).onNodeFailed(any(), any(), any());
    }

    @Test
    void anEscalatedCasePaysWhatTheReviewerApproved() {
        verdict = "ESCALATE";
        resolve(TOKEN);
        verify(listener).onHitlRequired(eq(caseId), any(), any());
        assertThat(refunds).isEmpty();

        resume("APPROVED", "1000.00");

        assertThat(refunds).extracting(ExecuteRefundRequest::getAmount).containsExactly("1000.00");
        verify(listener).onCaseCompleted(eq(caseId), eq("ALLOW"), eq("GW-1"), any());
    }

    @Test
    void aRejectedCaseIsNotPaid() {
        verdict = "ESCALATE";
        resolve(TOKEN);
        resume("REJECTED", null);
        assertThat(refunds).isEmpty();
        verify(listener).onCaseCompleted(eq(caseId), eq("DENY"), any(), any());
    }

    @Test
    void theEngineRefusesAWrongToken() {
        resolve(TOKEN + "x");
        verify(listener).onNodeFailed(eq(caseId), any(), contains("UNAUTHENTICATED"));
        assertThat(enforced).isEmpty();
    }

    @Test
    void anEngineWithAWrongTokenCannotReachTheBackend() throws Exception {
        verdict = "ALLOW";
        try (EngineProcess stranger = new EngineProcess(callbacks.getPort(), TOKEN + "x")) {
            gateway(stranger.target, TOKEN + "x").resolve(request(), listener);
        }
        verify(listener).onNodeFailed(eq(caseId), eq("INTAKE"), contains("UNAUTHENTICATED"));
        assertThat(refunds).isEmpty();
    }

    private void resolve(String token) {
        gateway(engine.target, token).resolve(request(), listener);
    }

    private ResolveCaseRequest request() {
        return new ResolveCaseRequest(tenantId, caseId, UUID.randomUUID(), UUID.randomUUID(),
                "UPI payment failed", new BigDecimal("1234.56"), "trc-interop");
    }

    private void resume(String decision, String amount) {
        gateway(engine.target, TOKEN).resume(new ResumeCaseRequest(tenantId, caseId, "trc-interop", "Reviewer", decision,
                amount != null ? new BigDecimal(amount) : null, "checked"), listener);
    }

    private static GrpcEngineGateway gateway(String target, String token) {
        return new GrpcEngineGateway(new GrpcEngineProperties(target, 30), new ServiceToken(token), mock(AuditService.class),
                mock(AiDecisionRepository.class), mock(RiskAssessmentRepository.class), mock(HumanReviewRepository.class),
                mock(TicketRepository.class), mock(JdbcTemplate.class), new ObjectMapper());
    }

    private static class Callbacks extends BackendCallbackGrpc.BackendCallbackImplBase {
        @Override
        public void getCaseContext(GetCaseContextRequest r, StreamObserver<GetCaseContextResponse> o) {
            answer(o, GetCaseContextResponse.newBuilder().setCustomerName("C").setCustomerTier("Standard")
                    .setTransactionAmount("1234.56").setTransactionStatus("Failed").build());
        }

        @Override
        public void validateCase(ValidateCaseRequest r, StreamObserver<ValidateCaseResponse> o) {
            answer(o, ValidateCaseResponse.newBuilder().setValid(true).build());
        }

        @Override
        public void searchPolicyChunks(SearchPolicyChunksRequest r, StreamObserver<SearchPolicyChunksResponse> o) {
            answer(o, SearchPolicyChunksResponse.newBuilder().addChunks(PolicyReference.newBuilder()
                    .setChunkId("chunk-1").setExcerpt("Failed UPI debits are refunded.").setSimilarityScore(0.9)).build());
        }

        @Override
        public void enforceDecision(EnforceDecisionRequest r, StreamObserver<EnforceDecisionResponse> o) {
            enforced.add(r);
            answer(o, EnforceDecisionResponse.newBuilder().setVerdict(verdict).setReason("stub").build());
        }

        @Override
        public void executeRefund(ExecuteRefundRequest r, StreamObserver<ExecuteRefundResponse> o) {
            refunds.add(r);
            answer(o, ExecuteRefundResponse.newBuilder().setStatus("SUCCESS").setRefundId("R-1").setGatewayRef("GW-1").build());
        }

        private static <T> void answer(StreamObserver<T> observer, T value) {
            observer.onNext(value);
            observer.onCompleted();
        }
    }
}
