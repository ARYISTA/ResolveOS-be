package com.resolvos.ticket;

import com.resolvos.realtime.RealtimeBroadcaster;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CaseEventHandlerTest {

    @Test
    void anyErrorTextIsStoredAsValidJson() {
        CaseNodeRunRepository runs = mock(CaseNodeRunRepository.class);
        when(runs.findByTicketIdAndNode(any(), any())).thenReturn(Optional.empty());
        ObjectMapper mapper = new ObjectMapper();
        CaseEventHandler handler = new CaseEventHandler(
                mock(TicketRepository.class), runs, mock(RealtimeBroadcaster.class), mapper);
        String error = "could not read \"C:\\data\"\n\tat line 2";

        handler.onNodeFailed(UUID.randomUUID(), "DECISION", error);

        ArgumentCaptor<CaseNodeRun> saved = ArgumentCaptor.forClass(CaseNodeRun.class);
        verify(runs).save(saved.capture());
        assertThat(saved.getValue().getStatus()).isEqualTo("FAILED");
        assertThat(mapper.readTree(saved.getValue().getOutput()).get("error").asString()).isEqualTo(error);
    }
}
