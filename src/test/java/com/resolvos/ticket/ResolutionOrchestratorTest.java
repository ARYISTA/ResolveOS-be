package com.resolvos.ticket;

import com.resolvos.engine.EngineGateway;
import com.resolvos.outbox.OutboxEvent;
import com.resolvos.review.HumanReview;
import com.resolvos.review.HumanReviewRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Outbox delivery is at least once, so a redelivered event must not restart a case that moved on. */
class ResolutionOrchestratorTest {

    private final EngineGateway gateway = mock(EngineGateway.class);
    private final CaseEventHandler events = mock(CaseEventHandler.class);
    private final TicketRepository tickets = mock(TicketRepository.class);
    private final HumanReviewRepository reviews = mock(HumanReviewRepository.class);
    private final ResolutionOrchestrator orchestrator =
            new ResolutionOrchestrator(gateway, events, tickets, reviews, new ObjectMapper());

    private final UUID tenantId = UUID.randomUUID();
    private final UUID caseId = UUID.randomUUID();

    @ParameterizedTest(name = "{0}, ticket {1}, review {2}: dispatched {3}")
    @CsvSource({
            "RESOLVE_REQUESTED, PROCESSING,     ,         true",
            "RESOLVE_REQUESTED, PROCESSING,     OPEN,     true",
            "RESOLVE_REQUESTED, PROCESSING,     APPROVED, false",
            "RESOLVE_REQUESTED, PROCESSING,     REJECTED, false",
            "RESOLVE_REQUESTED, AWAITING_HUMAN, OPEN,     false",
            "RESOLVE_REQUESTED, COMPLETED,      ,         false",
            "RESUME_REQUESTED,  PROCESSING,     APPROVED, true",
            "RESUME_REQUESTED,  COMPLETED,      APPROVED, false"})
    void dispatchesOnlyEventsThatStillApply(String type, String ticketStatus, String reviewStatus, boolean dispatched) {
        givenCase(ticketStatus, reviewStatus);

        orchestrator.dispatch(event(type));

        boolean resolve = "RESOLVE_REQUESTED".equals(type);
        verify(gateway, times(dispatched && resolve ? 1 : 0)).resolve(any(), any());
        verify(gateway, times(dispatched && !resolve ? 1 : 0)).resume(any(), any());
    }

    @Test
    void abandoningAnEventFailsTheCaseSoItCanBeRetried() {
        givenCase("PROCESSING", null);
        orchestrator.abandon(event("RESOLVE_REQUESTED"));
        verify(events).onNodeFailed(eq(caseId), eq("INTAKE"), any());
    }

    @Test
    void abandoningAnEventLeavesAFinishedCaseAlone() {
        givenCase("COMPLETED", null);
        orchestrator.abandon(event("RESOLVE_REQUESTED"));
        verifyNoInteractions(events);
    }

    private void givenCase(String ticketStatus, String reviewStatus) {
        Ticket ticket = mock(Ticket.class);
        when(ticket.getStatus()).thenReturn(ticketStatus);
        when(tickets.findByIdAndTenantId(caseId, tenantId)).thenReturn(Optional.of(ticket));
        when(reviews.findById(caseId)).thenReturn(
                Optional.ofNullable(reviewStatus).map(status -> new HumanReview(caseId, status, "r", "HIGH")));
    }

    private OutboxEvent event(String type) {
        return new OutboxEvent(UUID.randomUUID(), tenantId, type, """
                {"caseId": "%s", "customerId": "%s", "transactionId": "%s", "requestedAmount": "10.00",
                 "decision": "APPROVED", "approvedAmount": "10.00"}
                """.formatted(caseId, UUID.randomUUID(), UUID.randomUUID()));
    }
}
