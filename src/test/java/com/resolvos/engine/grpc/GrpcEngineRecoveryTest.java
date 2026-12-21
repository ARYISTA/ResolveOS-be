package com.resolvos.engine.grpc;

import com.resolvos.audit.AuditService;
import com.resolvos.engine.EngineEventListener;
import com.resolvos.engine.ResolveCaseRequest;
import com.resolvos.engine.ResumeCaseRequest;
import com.resolvos.engine.grpc.v1.EngineEvent;
import com.resolvos.engine.grpc.v1.FinalDecisionEvent;
import com.resolvos.engine.grpc.v1.ResolutionEngineGrpc;
import com.resolvos.review.HumanReviewRepository;
import com.resolvos.ticket.AiDecisionRepository;
import com.resolvos.ticket.RiskAssessmentRepository;
import com.resolvos.ticket.TicketRepository;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** gRPC waits longer after every failed connection. A run asked for once the engine is back must not fail because of that. */
@Timeout(60)
class GrpcEngineRecoveryTest {

    private final UUID caseId = UUID.randomUUID();
    private final UUID tenantId = UUID.randomUUID();
    private final EngineEventListener listener = mock(EngineEventListener.class);
    private final AtomicInteger runs = new AtomicInteger();
    private final int port = EngineProcess.freePort();
    private final ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build();
    private final GrpcEngineGateway gateway = new GrpcEngineGateway(channel, false, 10, mock(AuditService.class),
            mock(AiDecisionRepository.class), mock(RiskAssessmentRepository.class), mock(HumanReviewRepository.class),
            mock(TicketRepository.class), mock(JdbcTemplate.class), new ObjectMapper());
    private Server engine;

    @AfterEach
    void stop() {
        channel.shutdownNow();
        if (engine != null) engine.shutdownNow();
    }

    @Test
    void theFirstRunAfterTheEngineIsBackSucceeds() throws Exception {
        resolve();
        resolve();
        verify(listener, times(2)).onNodeFailed(eq(caseId), eq("INTAKE"), contains("UNAVAILABLE"));

        startEngine();
        resolve();

        verify(listener).onCaseCompleted(eq(caseId), eq("ALLOW"), any(), any());
        verify(listener, times(2)).onNodeFailed(any(), any(), any());
        assertThat(runs).hasValue(1);
    }

    @Test
    void aReviewDecisionAfterTheEngineIsBackSucceeds() throws Exception {
        resume();
        verify(listener).onNodeFailed(eq(caseId), eq("HUMAN_REVIEW"), contains("UNAVAILABLE"));

        startEngine();
        resume();

        verify(listener).onCaseCompleted(eq(caseId), eq("ALLOW"), any(), any());
        assertThat(runs).hasValue(1);
    }

    @Test
    void aRunDuringAnOutageFailsSoonAndDoesNotFloodTheEngineWithConnections() throws Exception {
        AtomicInteger connections = new AtomicInteger();
        try (ServerSocket broken = new ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))) {
            Thread.ofVirtual().start(() -> {
                while (!broken.isClosed()) {
                    try {
                        broken.accept().close();
                        connections.incrementAndGet();
                    } catch (java.io.IOException e) {
                        return;
                    }
                }
            });
            long start = System.nanoTime();
            for (int i = 0; i < 3; i++) resolve();
            assertThat((System.nanoTime() - start) / 1_000_000_000L).isLessThan(15);
        }
        verify(listener, times(3)).onNodeFailed(eq(caseId), eq("INTAKE"), contains("UNAVAILABLE"));
        verify(listener, never()).onCaseCompleted(any(), any(), any(), any());
        assertThat(connections.get()).isBetween(1, 12);
    }

    @Test
    void anInterruptedRunStopsWaitingForTheEngine() {
        resolve();
        Thread.currentThread().interrupt();
        long start = System.nanoTime();
        try {
            resolve();
        } finally {
            assertThat(Thread.interrupted()).as("still interrupted").isTrue();
        }
        assertThat((System.nanoTime() - start) / 1_000_000L).isLessThan(1_500);
        verify(listener, times(2)).onNodeFailed(eq(caseId), any(), any());
    }

    private void startEngine() throws Exception {
        engine = ServerBuilder.forPort(port).addService(new ResolutionEngineGrpc.ResolutionEngineImplBase() {
            @Override
            public void resolve(com.resolvos.engine.grpc.v1.ResolveCaseRequest request, StreamObserver<EngineEvent> observer) {
                allow(observer);
            }

            @Override
            public void resume(com.resolvos.engine.grpc.v1.ResumeCaseRequest request, StreamObserver<EngineEvent> observer) {
                allow(observer);
            }
        }).build().start();
    }

    private void allow(StreamObserver<EngineEvent> observer) {
        runs.incrementAndGet();
        observer.onNext(EngineEvent.newBuilder().setFinalDecision(FinalDecisionEvent.newBuilder()
                .setDecision("APPROVE_REFUND").setRecommendedAction("ALLOW").setRecommendedAmount("10.00")).build());
        observer.onCompleted();
    }

    private void resolve() {
        gateway.resolve(new ResolveCaseRequest(tenantId, caseId, UUID.randomUUID(), UUID.randomUUID(),
                "m", new BigDecimal("10.00"), "trc"), listener);
    }

    private void resume() {
        gateway.resume(new ResumeCaseRequest(tenantId, caseId, "trc", "Reviewer", "APPROVED", new BigDecimal("10.00"), "ok"), listener);
    }
}
