package com.resolvos.engine.grpc;

import com.resolvos.audit.AuditService;
import com.resolvos.engine.EngineEventListener;
import com.resolvos.engine.ResolveCaseRequest;
import com.resolvos.engine.grpc.v1.EngineEvent;
import com.resolvos.engine.grpc.v1.FinalDecisionEvent;
import com.resolvos.engine.grpc.v1.NodeCompletedEvent;
import com.resolvos.engine.grpc.v1.ResolutionEngineGrpc;
import com.resolvos.review.HumanReviewRepository;
import com.resolvos.ticket.AiDecisionRepository;
import com.resolvos.ticket.RiskAssessmentRepository;
import com.resolvos.ticket.Ticket;
import com.resolvos.ticket.TicketRepository;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** An engine answer that cannot be used must fail the case and stop the engine, never be filled in. */
class GrpcEngineGatewayStreamTest {

    private final UUID caseId = UUID.randomUUID();
    private final EngineEventListener listener = mock(EngineEventListener.class);
    private final AiDecisionRepository decisions = mock(AiDecisionRepository.class);
    private final TicketRepository tickets = mock(TicketRepository.class);
    private final Ticket ticket = mock(Ticket.class);
    private final CountDownLatch cancelled = new CountDownLatch(1);
    private Consumer<StreamObserver<EngineEvent>> engine;
    private Server server;
    private ManagedChannel channel;

    @BeforeEach
    void start() throws Exception {
        when(tickets.findById(caseId)).thenReturn(Optional.of(ticket));
        server = ServerBuilder.forPort(0).addService(new ResolutionEngineGrpc.ResolutionEngineImplBase() {
            @Override
            public void resolve(com.resolvos.engine.grpc.v1.ResolveCaseRequest request, StreamObserver<EngineEvent> observer) {
                ((ServerCallStreamObserver<EngineEvent>) observer).setOnCancelHandler(cancelled::countDown);
                engine.accept(observer);
            }
        }).build().start();
        channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        server.shutdownNow();
    }

    @Test
    void aStreamThatEndsWithoutAnOutcomeFailsTheCase() {
        engine = observer -> {
            observer.onNext(completed("INTAKE", "{}"));
            observer.onCompleted();
        };
        resolve();
        verify(listener).onNodeFailed(eq(caseId), any(), contains("ended without an outcome"));
        verify(ticket).setStatus("FAILED");
    }

    @Test
    void anIncompleteDecisionFailsTheCaseAndCancelsTheEngine() throws Exception {
        for (String output : new String[]{"{}", "not json",
                "{\"decision\":\"APPROVE_REFUND\",\"recommendedAmount\":10}",
                "{\"decision\":\"APPROVE_REFUND\",\"confidence\":0.9}",
                "{\"recommendedAmount\":10,\"confidence\":0.9}"}) {
            engine = observer -> observer.onNext(completed("DECISION", output)); // the stream stays open
            resolve();
        }
        verify(listener, org.mockito.Mockito.times(5)).onNodeFailed(eq(caseId), any(), contains("incomplete decision"));
        verify(decisions, never()).save(any());
        assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void aFailureWhileStoringAnEventIsPassedOnForRedeliveryAndCancelsTheEngine() throws Exception {
        engine = observer -> observer.onNext(completed("INTAKE", "{}"));
        doThrow(new IllegalStateException("database down")).when(listener).onNodeCompleted(any(), any(), anyLong(), any());
        assertThatThrownBy(this::resolve).hasMessage("database down");
        assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void aCompleteAnswerFinishesTheCase() {
        engine = observer -> {
            observer.onNext(completed("DECISION", "{\"decision\":\"REJECT\",\"recommendedAmount\":10,\"confidence\":0.0}"));
            observer.onNext(EngineEvent.newBuilder().setFinalDecision(
                    FinalDecisionEvent.newBuilder().setDecision("REJECT").setRecommendedAction("DENY")).build());
            observer.onCompleted();
        };
        resolve();
        verify(listener).onCaseCompleted(caseId, "DENY", null, null);
        verify(listener, never()).onNodeFailed(any(), any(), any());
    }

    private void resolve() {
        new GrpcEngineGateway(channel, false, 10, mock(AuditService.class), decisions, mock(RiskAssessmentRepository.class),
                mock(HumanReviewRepository.class), tickets, mock(JdbcTemplate.class), new ObjectMapper())
                .resolve(new ResolveCaseRequest(UUID.randomUUID(), caseId, UUID.randomUUID(), UUID.randomUUID(),
                        "m", new BigDecimal("10.00"), "trc"), listener);
    }

    private static EngineEvent completed(String node, String output) {
        return EngineEvent.newBuilder().setNodeCompleted(
                NodeCompletedEvent.newBuilder().setNode(node).setDurationMs(1).setOutputJson(output)).build();
    }
}
