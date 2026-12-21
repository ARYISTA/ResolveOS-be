package com.resolvos.engine.grpc;

import com.resolvos.audit.AuditService;
import com.resolvos.common.config.GrpcEngineProperties;
import com.resolvos.engine.EngineEventListener;
import com.resolvos.engine.EngineGateway;
import com.resolvos.engine.ResolveCaseRequest;
import com.resolvos.engine.ResumeCaseRequest;
import com.resolvos.engine.grpc.v1.EngineEvent;
import com.resolvos.engine.grpc.v1.FinalDecisionEvent;
import com.resolvos.engine.grpc.v1.HitlRequiredEvent;
import com.resolvos.engine.grpc.v1.NodeCompletedEvent;
import com.resolvos.engine.grpc.v1.NodeFailedEvent;
import com.resolvos.engine.grpc.v1.ResolutionEngineGrpc;
import com.resolvos.review.HumanReview;
import com.resolvos.review.HumanReviewRepository;
import com.resolvos.ticket.AiDecision;
import com.resolvos.ticket.AiDecisionRepository;
import com.resolvos.ticket.RiskAssessment;
import com.resolvos.ticket.RiskAssessmentRepository;
import com.resolvos.ticket.TicketRepository;
import io.grpc.ConnectivityState;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Live gRPC EngineGateway communicating with the Python LangGraph ResolutionEngine service.
 * Active under the "grpc" profile.
 */
@Service
@Profile("grpc")
public class GrpcEngineGateway implements EngineGateway {

    private static final Logger log = LoggerFactory.getLogger(GrpcEngineGateway.class);
    private static final Metadata.Key<String> TRACE_ID_KEY =
            Metadata.Key.of("trace_id", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> TENANT_ID_KEY =
            Metadata.Key.of("tenant_id", Metadata.ASCII_STRING_MARSHALLER);

    /** How long a run waits for a lost connection to come back before it fails. */
    private static final long RECONNECT_WAIT_MILLIS = 2_000;

    private final ManagedChannel channel;
    private final boolean ownsChannel;
    private final int deadlineSeconds;
    private final AuditService auditService;
    private final AiDecisionRepository aiDecisionRepository;
    private final RiskAssessmentRepository riskAssessmentRepository;
    private final HumanReviewRepository humanReviewRepository;
    private final TicketRepository ticketRepository;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    @Autowired
    public GrpcEngineGateway(GrpcEngineProperties properties,
                             ServiceToken serviceToken,
                             AuditService auditService,
                             AiDecisionRepository aiDecisionRepository,
                             RiskAssessmentRepository riskAssessmentRepository,
                             HumanReviewRepository humanReviewRepository,
                             TicketRepository ticketRepository,
                             JdbcTemplate jdbcTemplate,
                             ObjectMapper objectMapper) {
        this(
                ManagedChannelBuilder.forTarget(properties.engineTarget()).usePlaintext()
                        .intercept(MetadataUtils.newAttachHeadersInterceptor(serviceToken.headers())).build(),
                true,
                properties.deadlineSeconds(),
                auditService,
                aiDecisionRepository,
                riskAssessmentRepository,
                humanReviewRepository,
                ticketRepository,
                jdbcTemplate,
                objectMapper
        );
    }

    GrpcEngineGateway(ManagedChannel channel,
                      boolean ownsChannel,
                      int deadlineSeconds,
                      AuditService auditService,
                      AiDecisionRepository aiDecisionRepository,
                      RiskAssessmentRepository riskAssessmentRepository,
                      HumanReviewRepository humanReviewRepository,
                      TicketRepository ticketRepository,
                      JdbcTemplate jdbcTemplate,
                      ObjectMapper objectMapper) {
        this.channel = channel;
        this.ownsChannel = ownsChannel;
        this.deadlineSeconds = deadlineSeconds;
        this.auditService = auditService;
        this.aiDecisionRepository = aiDecisionRepository;
        this.riskAssessmentRepository = riskAssessmentRepository;
        this.humanReviewRepository = humanReviewRepository;
        this.ticketRepository = ticketRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @PreDestroy
    public void shutdown() {
        if (ownsChannel && !channel.isShutdown()) {
            channel.shutdown();
            try {
                if (!channel.awaitTermination(3, TimeUnit.SECONDS)) {
                    channel.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                channel.shutdownNow();
            }
        }
    }

    @Override
    public void resolve(ResolveCaseRequest request, EngineEventListener listener) {
        log.info("GrpcEngineGateway resolving case {} (traceId: {})", request.caseId(), request.traceId());

        com.resolvos.engine.grpc.v1.ResolveCaseRequest protoReq =
                com.resolvos.engine.grpc.v1.ResolveCaseRequest.newBuilder()
                        .setTenantId(request.tenantId().toString())
                        .setCaseId(request.caseId().toString())
                        .setCustomerId(request.customerId().toString())
                        .setTransactionId(request.transactionId().toString())
                        .setTicketText(request.ticketText() != null ? request.ticketText() : "")
                        .setRequestedAmount(request.requestedAmount().toPlainString())
                        .setTraceId(request.traceId() != null ? request.traceId() : "")
                        .build();

        ResolutionEngineGrpc.ResolutionEngineBlockingStub stub = createStub(request.tenantId(), request.traceId());
        consumeStream(request.tenantId(), request.caseId(), request.traceId(), false,
                () -> stub.resolve(protoReq), listener);
    }

    @Override
    public void resume(ResumeCaseRequest request, EngineEventListener listener) {
        log.info("GrpcEngineGateway resuming case {} with decision {} (traceId: {})",
                request.caseId(), request.decision(), request.traceId());

        com.resolvos.engine.grpc.v1.ResumeCaseRequest.Builder builder =
                com.resolvos.engine.grpc.v1.ResumeCaseRequest.newBuilder()
                        .setCaseId(request.caseId().toString())
                        .setTraceId(request.traceId() != null ? request.traceId() : "")
                        .setReviewer(request.reviewer() != null ? request.reviewer() : "Reviewer")
                        .setDecision(request.decision() != null ? request.decision() : "REJECTED")
                        .setComment(request.comment() != null ? request.comment() : "");
        if (request.approvedAmount() != null) {
            builder.setApprovedAmount(request.approvedAmount().toPlainString());
        }

        ResolutionEngineGrpc.ResolutionEngineBlockingStub stub = createStub(request.tenantId(), request.traceId());
        consumeStream(request.tenantId(), request.caseId(), request.traceId(), true,
                () -> stub.resume(builder.build()), listener);
    }

    private ResolutionEngineGrpc.ResolutionEngineBlockingStub createStub(UUID tenantId, String traceId) {
        Metadata headers = new Metadata();
        if (tenantId != null) {
            headers.put(TENANT_ID_KEY, tenantId.toString());
        }
        if (traceId != null && !traceId.isBlank()) {
            headers.put(TRACE_ID_KEY, traceId);
        }
        reconnectIfLost();
        return ResolutionEngineGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                .withDeadlineAfter(deadlineSeconds, TimeUnit.SECONDS);
    }

    /**
     * After failed connections gRPC pauses up to two minutes before the next attempt and refuses every call
     * meanwhile, even if the engine is back. So a run asks for an attempt now and waits briefly for it. This
     * adds at most one attempt per run, and none while another attempt is under way.
     */
    private void reconnectIfLost() {
        if (channel.getState(false) != ConnectivityState.TRANSIENT_FAILURE) {
            return;
        }
        CountDownLatch changed = new CountDownLatch(1);
        channel.notifyWhenStateChanged(ConnectivityState.TRANSIENT_FAILURE, changed::countDown);
        channel.resetConnectBackoff();
        try {
            changed.await(RECONNECT_WAIT_MILLIS, TimeUnit.MILLISECONDS); // still lost: the call fails at once
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void consumeStream(UUID tenantId,
                               UUID caseId,
                               String traceId,
                               boolean isResume,
                               java.util.function.Supplier<Iterator<EngineEvent>> call,
                               EngineEventListener listener) {
        String activeNode = isResume ? "HUMAN_REVIEW" : "INTAKE";
        boolean terminalEmitted = false;
        String lastRefundRef = null;
        BigDecimal lastRefundAmount = null;
        String humanDecision = null;

        // If an event cannot be accepted, the engine must not carry on to the refund.
        Context.CancellableContext rpc = Context.current().withCancellation();
        Context previous = rpc.attach();
        try {
            Iterator<EngineEvent> events = call.get();
            while (events.hasNext()) {
                EngineEvent ev = events.next();
                switch (ev.getEventCase()) {
                    case NODE_STARTED -> {
                        activeNode = ev.getNodeStarted().getNode();
                        listener.onNodeStarted(caseId, activeNode);
                    }
                    case NODE_COMPLETED -> {
                        NodeCompletedEvent nc = ev.getNodeCompleted();
                        String node = nc.getNode();
                        Map<String, Object> output = parseJsonMap(nc.getOutputJson());
                        listener.onNodeCompleted(caseId, node, nc.getDurationMs(), output);

                        if ("POLICY_RETRIEVAL".equals(node)) {
                            int count = output.get("chunksRetrieved") instanceof Number n ? n.intValue() : 0;
                            auditService.logEvent(tenantId, caseId, "Retrieval Agent", "AI",
                                    "POLICY_RETRIEVED", null, null, traceId, Map.of("citationsCount", count));
                            listener.onAuditEvent(caseId, "POLICY_RETRIEVED", "Retrieval Agent", null, null);
                        } else if ("DECISION".equals(node)) {
                            String dec = output.get("decision") instanceof String d ? d : null;
                            BigDecimal recAmt = toBigDecimal(output.get("recommendedAmount"), null);
                            BigDecimal conf = toBigDecimal(output.get("confidence"), null);
                            if (dec == null || recAmt == null || conf == null) {
                                // Never fill in a decision the engine did not make
                                throw Status.INTERNAL.withDescription("engine sent an incomplete decision").asRuntimeException();
                            }
                            String summary = String.valueOf(output.getOrDefault("reasoningSummary", ""));

                            aiDecisionRepository.findByTicketId(caseId).ifPresent(aiDecisionRepository::delete);
                            aiDecisionRepository.save(new AiDecision(UUID.randomUUID(), caseId, dec, recAmt, conf, summary, false));

                            auditService.logEvent(tenantId, caseId, "Decision Agent", "AI",
                                    "AI_DECISION_GENERATED", null, null, traceId,
                                    Map.of("decision", dec, "recommendedAmount", recAmt));
                            listener.onAuditEvent(caseId, "AI_DECISION_GENERATED", "Decision Agent", null, null);
                        } else if ("RISK".equals(node)) {
                            String level = String.valueOf(output.getOrDefault("riskLevel", "HIGH"));
                            List<String> factors = extractStringList(output.get("riskFactors"));
                            riskAssessmentRepository.findByTicketId(caseId).ifPresent(riskAssessmentRepository::delete);
                            riskAssessmentRepository.save(new RiskAssessment(
                                    UUID.randomUUID(), caseId, level, factors.toArray(new String[0])));
                        } else if ("ENFORCEMENT".equals(node)) {
                            listener.onAuditEvent(caseId, "RULE_CHECKED", "Policy Enforcement Point", null, null);
                        } else if ("HUMAN_REVIEW".equals(node)) {
                            humanDecision = String.valueOf(output.getOrDefault("decision", "REJECTED"));
                            String reviewer = String.valueOf(output.getOrDefault("reviewer", "Compliance Reviewer"));
                            BigDecimal modAmt = output.containsKey("approvedAmount")
                                    ? toBigDecimal(output.get("approvedAmount"), null)
                                    : null;
                            String comment = output.containsKey("comment") ? String.valueOf(output.get("comment")) : null;
                            listener.onHitlResolved(caseId, humanDecision, reviewer, modAmt, comment);
                        } else if ("EXECUTION".equals(node)) {
                            Object refObj = output.get("refundRef");
                            lastRefundRef = refObj != null ? String.valueOf(refObj) : null;
                            lastRefundAmount = toBigDecimal(output.get("amount"), null);
                        }
                    }
                    case NODE_FAILED -> {
                        NodeFailedEvent nf = ev.getNodeFailed();
                        terminalEmitted = true;
                        listener.onNodeFailed(caseId, nf.getNode(), nf.getError());
                        updateTicketOutcome(caseId, "FAILED", null);
                    }
                    case HITL_REQUIRED -> {
                        HitlRequiredEvent hr = ev.getHitlRequired();
                        terminalEmitted = true;
                        saveHumanReview(caseId, "OPEN", hr.getReason(), hr.getRiskLevel());
                        updateTicketOutcome(caseId, "AWAITING_HUMAN", null);
                        auditService.logEvent(tenantId, caseId, "Policy Enforcement Point", "SYSTEM",
                                "HITL_TRIGGERED", "PROCESSING", "AWAITING_HUMAN", traceId,
                                Map.of("reason", hr.getReason()));
                        listener.onAuditEvent(caseId, "HITL_TRIGGERED", "Policy Enforcement Point",
                                "PROCESSING", "AWAITING_HUMAN");
                        listener.onHitlRequired(caseId, hr.getReason(), hr.getRiskLevel());
                    }
                    case FINAL_DECISION -> {
                        FinalDecisionEvent fd = ev.getFinalDecision();
                        terminalEmitted = true;
                        persistModelRun(caseId, traceId, fd);

                        String verdict = "ALLOW".equalsIgnoreCase(fd.getRecommendedAction()) ? "ALLOW" : "DENY";
                        String outcome;
                        if (isResume || humanDecision != null) {
                            outcome = "ALLOW".equals(verdict) ? "HUMAN_APPROVED" : "HUMAN_REJECTED";
                        } else {
                            outcome = "ALLOW".equals(verdict) ? "AUTO_APPROVED" : "DENIED";
                        }
                        updateTicketOutcome(caseId, "COMPLETED", outcome);
                        BigDecimal finalAmt = lastRefundAmount != null
                                ? lastRefundAmount
                                : ("ALLOW".equals(verdict) ? toBigDecimal(fd.getRecommendedAmount(), null) : null);
                        listener.onCaseCompleted(caseId, verdict, lastRefundRef, finalAmt);
                    }
                    case EVENT_NOT_SET -> log.warn("Received EngineEvent with no payload for case {}", caseId);
                }
            }
            if (!terminalEmitted) {
                throw Status.INTERNAL.withDescription("engine ended without an outcome").asRuntimeException();
            }
        } catch (StatusRuntimeException sre) {
            log.error("gRPC stream failed for case {} at node {}: {} ({})",
                    caseId, activeNode, sre.getStatus().getCode(), sre.getStatus().getDescription(), sre);
            if (!terminalEmitted) {
                String msg = "gRPC engine error (" + sre.getStatus().getCode() + "): "
                        + (sre.getStatus().getDescription() != null ? sre.getStatus().getDescription() : sre.getMessage());
                listener.onNodeFailed(caseId, activeNode, msg);
                updateTicketOutcome(caseId, "FAILED", null);
            }
        } finally {
            rpc.detach(previous);
            rpc.cancel(null);
        }
    }

    private void persistModelRun(UUID caseId, String traceId, FinalDecisionEvent fd) {
        if (!fd.hasModelConfig()) {
            return;
        }
        try {
            String mcJson = objectMapper.writeValueAsString(Map.of(
                    "provider", fd.getModelConfig().getProvider(),
                    "model", fd.getModelConfig().getModel(),
                    "version", fd.getModelConfig().getVersion(),
                    "date", fd.getModelConfig().getDate()
            ));
            jdbcTemplate.update("""
                    INSERT INTO ai_runs (id, ticket_id, trace_id, model_config, started_at, finished_at)
                    VALUES (?, ?, ?, ?::jsonb, now(), now())
                    """, UUID.randomUUID(), caseId, traceId != null ? traceId : "", mcJson);
        } catch (Exception e) {
            log.warn("Failed to persist ai_runs metadata for case {}: {}", caseId, e.getMessage());
        }
    }

    private Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Collections.emptyMap();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.warn("Failed to parse node output JSON: {}", e.getMessage());
            return Collections.emptyMap();
        }
    }

    private List<String> extractStringList(Object obj) {
        if (obj instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return List.of();
    }

    private BigDecimal toBigDecimal(Object val, BigDecimal fallback) {
        if (val == null) return fallback;
        try {
            return new BigDecimal(String.valueOf(val));
        } catch (Exception e) {
            return fallback;
        }
    }

    private void saveHumanReview(UUID ticketId, String status, String reason, String riskLevel) {
        HumanReview review = humanReviewRepository.findById(ticketId)
                .orElse(new HumanReview(ticketId, reason, riskLevel));
        review.setStatus(status);
        review.setReason(reason);
        review.setRiskLevel(riskLevel);
        humanReviewRepository.save(review);
    }

    private void updateTicketOutcome(UUID ticketId, String status, String outcome) {
        // Never overwrites a newer state, such as a decision a reviewer made meanwhile
        if (ticketRepository.finishRun(ticketId, status, outcome) == 0) {
            log.warn("Case {} is no longer PROCESSING; not moving it to {}", ticketId, status);
        }
    }
}
