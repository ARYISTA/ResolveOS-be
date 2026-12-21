package com.resolvos.ticket;

import com.resolvos.common.error.ApiException;
import com.resolvos.outbox.OutboxService;
import com.resolvos.review.HumanReview;
import com.resolvos.review.HumanReviewRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Retrying or re-resolving a failed case must repeat a human decision, never replace it. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TicketRetryTest {

    @Mock private TicketRepository ticketRepository;
    @Mock private HumanReviewRepository humanReviewRepository;
    @Mock private OutboxService outboxService;
    @Mock private com.resolvos.customer.CustomerRepository customerRepository;
    @Mock private com.resolvos.customer.TransactionRepository transactionRepository;
    @Mock private com.resolvos.tenant.TenantRepository tenantRepository;
    @Mock private CaseNodeRunRepository caseNodeRunRepository;
    @Mock private AiDecisionRepository aiDecisionRepository;
    @Mock private RiskAssessmentRepository riskAssessmentRepository;
    @Mock private EnforcementResultRepository enforcementResultRepository;
    @Mock private com.resolvos.refund.RefundRepository refundRepository;
    @Mock private com.resolvos.audit.AuditLogRepository auditLogRepository;
    @InjectMocks private TicketService service;

    private final UUID tenantId = UUID.randomUUID();
    private final UUID ticketId = UUID.randomUUID();

    @BeforeEach
    void failedTicket() {
        Ticket ticket = new Ticket(ticketId, tenantId, UUID.randomUUID(), UUID.randomUUID(), "msg",
                new BigDecimal("900.00"), "trc-1", null);
        ticket.setStatus("FAILED");
        when(ticketRepository.findByIdAndTenantId(ticketId, tenantId)).thenReturn(Optional.of(ticket));
        when(ticketRepository.findById(ticketId)).thenReturn(Optional.of(ticket));
        when(ticketRepository.transition(ticketId, tenantId, "FAILED", "PROCESSING")).thenReturn(1);
        when(ticketRepository.transitionToProcessing(ticketId, tenantId)).thenReturn(1);
    }

    @Test
    void retryAfterRejectionReplaysTheRejection() {
        givenReview("REJECTED", null);
        service.retryTicket(ticketId, tenantId);
        assertThat(recorded("RESUME_REQUESTED")).containsEntry("decision", "REJECTED").doesNotContainKey("approvedAmount");
    }

    @Test
    void resolveAfterRejectionReplaysTheRejectionToo() {
        givenReview("REJECTED", null);
        service.resolveTicket(ticketId, tenantId);
        assertThat(recorded("RESUME_REQUESTED")).containsEntry("decision", "REJECTED");
    }

    @Test
    void retryAfterApprovalUsesTheApprovedAmount() {
        givenReview("APPROVED", new BigDecimal("450.00"));
        service.retryTicket(ticketId, tenantId);
        assertThat(recorded("RESUME_REQUESTED")).containsEntry("approvedAmount", "450.00");
    }

    @Test
    void anApprovalWithoutAnAmountIsNotReplacedByTheRequestedAmount() {
        givenReview("APPROVED", null);
        assertThatThrownBy(() -> service.retryTicket(ticketId, tenantId))
                .isInstanceOf(ApiException.class).hasMessageContaining("does not state an amount");
        verifyNoInteractions(outboxService);
    }

    @Test
    void retryWithoutAHumanDecisionStartsOver() {
        service.retryTicket(ticketId, tenantId);
        assertThat(recorded("RESOLVE_REQUESTED")).containsEntry("requestedAmount", "900.00");
    }

    @Test
    void theLoserOfTwoSimultaneousRetriesGetsAConflict() {
        when(ticketRepository.transition(ticketId, tenantId, "FAILED", "PROCESSING")).thenReturn(0);
        assertThatThrownBy(() -> service.retryTicket(ticketId, tenantId))
                .isInstanceOf(ApiException.class).hasMessageContaining("already being retried");
        verifyNoInteractions(outboxService);
    }

    private void givenReview(String status, BigDecimal amount) {
        HumanReview review = new HumanReview(ticketId, status, "reason", "HIGH");
        review.setDecisionAmount(amount);
        when(humanReviewRepository.findById(ticketId)).thenReturn(Optional.of(review));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> recorded(String type) {
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(outboxService).recordEvent(eq(tenantId), eq(type), payload.capture());
        verify(outboxService, times(1)).recordEvent(any(), any(), any());
        return payload.getValue();
    }
}
