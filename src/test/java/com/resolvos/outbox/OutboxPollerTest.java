package com.resolvos.outbox;

import com.resolvos.ticket.ResolutionOrchestrator;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

class OutboxPollerTest {

    private final OutboxRepository repository = mock(OutboxRepository.class);
    private final ResolutionOrchestrator orchestrator = mock(ResolutionOrchestrator.class);
    private final OutboxPoller poller = new OutboxPoller(repository, orchestrator);

    @Test
    void finishesADispatchedEventUnderItsOwnAttempt() {
        OutboxEvent event = claimed(2);
        when(repository.finish(event.getId(), 2, "DONE")).thenReturn(1);

        poller.pollAndProcess();

        verify(orchestrator).dispatch(event);
        verify(repository).finish(event.getId(), 2, "DONE");
        verify(orchestrator, never()).abandon(any());
    }

    @Test
    void retriesAFailedEventOnlyAfterADelay() {
        OutboxEvent event = claimed(2);
        doThrow(new IllegalStateException("engine down")).when(orchestrator).dispatch(event);
        when(repository.retryLater(event.getId(), 2, 10)).thenReturn(1);

        poller.pollAndProcess();

        verify(repository).retryLater(event.getId(), 2, 10);
        verify(repository, never()).finish(any(), anyInt(), any());
        verify(orchestrator, never()).abandon(any());
    }

    @Test
    void abandonsTheCaseAfterTheLastAttempt() {
        OutboxEvent event = claimed(OutboxRepository.MAX_ATTEMPTS);
        doThrow(new IllegalStateException("engine down")).when(orchestrator).dispatch(event);
        when(repository.finish(event.getId(), OutboxRepository.MAX_ATTEMPTS, "FAILED")).thenReturn(1);

        poller.pollAndProcess();

        verify(orchestrator).abandon(event);
    }

    @Test
    void aPollerThatLostItsLeaseDoesNotTouchTheCase() {
        OutboxEvent event = claimed(OutboxRepository.MAX_ATTEMPTS);
        doThrow(new IllegalStateException("too slow")).when(orchestrator).dispatch(event);
        when(repository.finish(any(), anyInt(), any())).thenReturn(0);

        poller.pollAndProcess();

        verify(orchestrator, never()).abandon(any());
    }

    @Test
    void abandonsEventsWhosePollerDiedOnTheLastAttempt() {
        OutboxEvent event = event(OutboxRepository.MAX_ATTEMPTS);
        when(repository.failNextAbandoned(OutboxRepository.MAX_ATTEMPTS)).thenReturn(List.of(event));

        poller.pollAndProcess();

        verify(orchestrator).abandon(event);
        verify(orchestrator, never()).dispatch(any());
    }

    private OutboxEvent claimed(int attempt) {
        OutboxEvent event = event(attempt);
        when(repository.claimNext(anyInt(), anyInt())).thenReturn(List.of(event), List.of());
        return event;
    }

    private static OutboxEvent event(int attempt) {
        OutboxEvent event = spy(new OutboxEvent(UUID.randomUUID(), UUID.randomUUID(), "RESOLVE_REQUESTED", "{}"));
        doReturn(attempt).when(event).getAttempts();
        return event;
    }
}
