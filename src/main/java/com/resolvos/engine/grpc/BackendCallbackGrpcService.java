package com.resolvos.engine.grpc;

import com.resolvos.audit.AuditService;
import com.resolvos.common.error.ApiException;
import com.resolvos.customer.Customer;
import com.resolvos.customer.CustomerRepository;
import com.resolvos.customer.Transaction;
import com.resolvos.customer.TransactionRepository;
import com.resolvos.enforcement.EnforcementCheck;
import com.resolvos.enforcement.EnforcementContext;
import com.resolvos.enforcement.PolicyEnforcementPoint;
import com.resolvos.engine.grpc.v1.BackendCallbackGrpc;
import com.resolvos.engine.grpc.v1.EnforceDecisionRequest;
import com.resolvos.engine.grpc.v1.EnforceDecisionResponse;
import com.resolvos.engine.grpc.v1.EnforcementRuleCheck;
import com.resolvos.engine.grpc.v1.ExecuteRefundRequest;
import com.resolvos.engine.grpc.v1.ExecuteRefundResponse;
import com.resolvos.engine.grpc.v1.GetCaseContextRequest;
import com.resolvos.engine.grpc.v1.GetCaseContextResponse;
import com.resolvos.engine.grpc.v1.PolicyReference;
import com.resolvos.engine.grpc.v1.SearchPolicyChunksRequest;
import com.resolvos.engine.grpc.v1.SearchPolicyChunksResponse;
import com.resolvos.engine.grpc.v1.ValidateCaseRequest;
import com.resolvos.engine.grpc.v1.ValidateCaseResponse;
import com.resolvos.engine.grpc.v1.ValidationCheck;
import com.resolvos.policy.retrieval.PolicyRetrievalService;
import com.resolvos.refund.RefundService;
import com.resolvos.tenant.TenantContext;
import com.resolvos.tenant.TenantSettings;
import com.resolvos.ticket.CaseNodeRun;
import com.resolvos.ticket.CaseNodeRunRepository;
import com.resolvos.ticket.CaseValidationService;
import com.resolvos.ticket.EnforcementResult;
import com.resolvos.ticket.EnforcementResultRepository;
import com.resolvos.ticket.Ticket;
import com.resolvos.ticket.TicketRepository;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Spring Boot gRPC callback server invoked by the Python LangGraph engine.
 * Spring remains the sole authority for tenant RLS, validation, PEP, audit, and refunds.
 */
@Service
@Profile("grpc")
public class BackendCallbackGrpcService extends BackendCallbackGrpc.BackendCallbackImplBase {

    private static final Logger log = LoggerFactory.getLogger(BackendCallbackGrpcService.class);

    private final TicketRepository ticketRepository;
    private final CustomerRepository customerRepository;
    private final TransactionRepository transactionRepository;
    private final CaseValidationService validationService;
    private final PolicyRetrievalService retrievalService;
    private final PolicyEnforcementPoint pep;
    private final EnforcementResultRepository enforcementResultRepository;
    private final CaseNodeRunRepository caseNodeRunRepository;
    private final RefundService refundService;
    private final AuditService auditService;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate readTx;

    public BackendCallbackGrpcService(TicketRepository ticketRepository,
                                      CustomerRepository customerRepository,
                                      TransactionRepository transactionRepository,
                                      CaseValidationService validationService,
                                      PolicyRetrievalService retrievalService,
                                      PolicyEnforcementPoint pep,
                                      EnforcementResultRepository enforcementResultRepository,
                                      CaseNodeRunRepository caseNodeRunRepository,
                                      RefundService refundService,
                                      AuditService auditService,
                                      JdbcTemplate jdbcTemplate,
                                      ObjectMapper objectMapper,
                                      PlatformTransactionManager transactionManager) {
        this.ticketRepository = ticketRepository;
        this.customerRepository = customerRepository;
        this.transactionRepository = transactionRepository;
        this.validationService = validationService;
        this.retrievalService = retrievalService;
        this.pep = pep;
        this.enforcementResultRepository = enforcementResultRepository;
        this.caseNodeRunRepository = caseNodeRunRepository;
        this.refundService = refundService;
        this.auditService = auditService;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.writeTx = new TransactionTemplate(transactionManager);
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
    }

    @Override
    public void getCaseContext(GetCaseContextRequest request, StreamObserver<GetCaseContextResponse> responseObserver) {
        try {
            UUID tenantId = parseUuid(request.getTenantId(), "tenant_id");
            UUID caseId = parseUuid(request.getCaseId(), "case_id");
            String traceId = request.getTraceId();

            GetCaseContextResponse resp = inTenantTx(tenantId, traceId, readTx, () -> {
                Ticket ticket = ticketRepository.findByIdAndTenantId(caseId, tenantId)
                        .orElseThrow(() -> Status.NOT_FOUND.withDescription("Case not found in tenant").asRuntimeException());

                Customer customer = customerRepository.findById(ticket.getCustomerId())
                        .filter(c -> tenantId.equals(c.getTenantId()))
                        .orElseThrow(() -> Status.PERMISSION_DENIED.withDescription("Customer tenant mismatch").asRuntimeException());

                Transaction txn = transactionRepository.findById(ticket.getTransactionId())
                        .filter(t -> tenantId.equals(t.getTenantId()))
                        .orElseThrow(() -> Status.PERMISSION_DENIED.withDescription("Transaction tenant mismatch").asRuntimeException());

                return GetCaseContextResponse.newBuilder()
                        .setCustomerId(customer.getId().toString())
                        .setCustomerName(customer.getName())
                        .setCustomerTier(customer.getTier())
                        .setCustomerDisputeCount(customer.getHistoryCount())
                        .setTransactionId(txn.getId().toString())
                        .setTransactionAmount(txn.getAmount().toPlainString())
                        .setTransactionStatus(txn.getStatus())
                        .setMerchant(txn.getMerchantOrProduct() != null ? txn.getMerchantOrProduct() : "")
                        .setOccurredAt(txn.getOccurredAt() != null ? txn.getOccurredAt().toString() : "")
                        .build();
            });

            responseObserver.onNext(resp);
            responseObserver.onCompleted();
        } catch (Exception ex) {
            handleException("GetCaseContext", ex, responseObserver);
        }
    }

    @Override
    public void validateCase(ValidateCaseRequest request, StreamObserver<ValidateCaseResponse> responseObserver) {
        try {
            UUID tenantId = parseUuid(request.getTenantId(), "tenant_id");
            UUID caseId = parseUuid(request.getCaseId(), "case_id");
            BigDecimal requestedAmount = parseAmount(request.getRequestedAmount(), "requested_amount");

            ValidateCaseResponse resp = inTenantTx(tenantId, null, readTx, () -> {
                Ticket ticket = ticketRepository.findByIdAndTenantId(caseId, tenantId)
                        .orElseThrow(() -> Status.NOT_FOUND.withDescription("Case not found in tenant").asRuntimeException());

                CaseValidationService.ValidationResult result = validationService.validate(
                        tenantId, ticket.getCustomerId(), ticket.getTransactionId(), requestedAmount
                );

                ValidateCaseResponse.Builder builder = ValidateCaseResponse.newBuilder()
                        .setValid(result.allPassed())
                        .setMessage(result.message());
                for (CaseValidationService.ValidationRuleResult chk : result.checks()) {
                    builder.addChecks(ValidationCheck.newBuilder()
                            .setRule(chk.rule())
                            .setPassed(chk.passed())
                            .setReason(chk.reason())
                            .build());
                }
                return builder.build();
            });

            responseObserver.onNext(resp);
            responseObserver.onCompleted();
        } catch (Exception ex) {
            handleException("ValidateCase", ex, responseObserver);
        }
    }

    @Override
    public void searchPolicyChunks(SearchPolicyChunksRequest request, StreamObserver<SearchPolicyChunksResponse> responseObserver) {
        try {
            UUID tenantId = parseUuid(request.getTenantId(), "tenant_id");
            int topK = request.getTopK() > 0 ? request.getTopK() : 4;

            SearchPolicyChunksResponse resp = inTenantTx(tenantId, null, readTx, () -> {
                List<com.resolvos.policy.retrieval.PolicyReference> refs =
                        retrievalService.search(tenantId, request.getQueryText(), topK);

                SearchPolicyChunksResponse.Builder builder = SearchPolicyChunksResponse.newBuilder();
                for (com.resolvos.policy.retrieval.PolicyReference ref : refs) {
                    builder.addChunks(PolicyReference.newBuilder()
                            .setPolicyId(ref.policyId().toString())
                            .setVersion(ref.version())
                            .setDocumentName(ref.documentName())
                            .setSection(ref.section() != null ? ref.section() : "")
                            .setPageNumber(ref.page())
                            .setChunkId(ref.chunkId().toString())
                            .setExcerpt(ref.excerpt() != null ? ref.excerpt() : "")
                            .setSimilarityScore(ref.score())
                            .build());
                }
                return builder.build();
            });

            responseObserver.onNext(resp);
            responseObserver.onCompleted();
        } catch (Exception ex) {
            handleException("SearchPolicyChunks", ex, responseObserver);
        }
    }

    @Override
    public void enforceDecision(EnforceDecisionRequest request, StreamObserver<EnforceDecisionResponse> responseObserver) {
        try {
            UUID tenantId = parseUuid(request.getTenantId(), "tenant_id");
            UUID caseId = parseUuid(request.getCaseId(), "case_id");
            BigDecimal recommendedAmount = parseAmount(request.getRecommendedAmount(), "recommended_amount");

            EnforceDecisionResponse resp = inTenantTx(tenantId, null, writeTx, () -> {
                Ticket ticket = ticketRepository.findByIdAndTenantId(caseId, tenantId)
                        .orElseThrow(() -> Status.NOT_FOUND.withDescription("Case not found in tenant").asRuntimeException());

                // Recompute authoritative transaction, customer, and policy context from DB
                CaseValidationService.ValidationResult val = validationService.validate(
                        tenantId, ticket.getCustomerId(), ticket.getTransactionId(), recommendedAmount
                );

                List<UUID> chunkTenantIds = resolveStoredChunkTenantIds(caseId, tenantId, ticket.getMessage());
                TenantSettings settings = val.settings();
                Customer cust = val.customer();
                Transaction txn = val.transaction();
                BigDecimal customerPeriodRefunds = calculateCustomerPeriodRefunds(
                        tenantId, ticket.getCustomerId(), settings.getRefundPeriodDays()
                );

                boolean txnWindowOk = val.checks().stream()
                        .anyMatch(c -> "TRANSACTION_WINDOW".equals(c.rule()) && c.passed());
                boolean duplicateFailed = val.checks().stream()
                        .anyMatch(c -> "DUPLICATE_CHECK".equals(c.rule()) && !c.passed());

                EnforcementContext ctx = new EnforcementContext(
                        request.getDecision(),
                        recommendedAmount,
                        BigDecimal.valueOf(request.getConfidence()),
                        request.getRiskLevel(),
                        tenantId,
                        cust != null ? cust.getTenantId() : null,
                        txn != null ? txn.getTenantId() : null,
                        chunkTenantIds,
                        chunkTenantIds.size(),
                        txn != null ? txn.getAmount() : null,
                        customerPeriodRefunds,
                        settings.getMaxRefundPerCustomer(),
                        txn != null,
                        cust != null && txn != null && txn.getCustomerId().equals(cust.getId()),
                        txnWindowOk,
                        duplicateFailed,
                        settings.getMinConfidence(),
                        settings.getAutoApproveLimit(),
                        settings.getHitlTriggerLimit()
                );

                PolicyEnforcementPoint.PepResult pepResult = pep.evaluate(ctx);

                String checksJson = "[]";
                try {
                    checksJson = objectMapper.writeValueAsString(pepResult.checks());
                } catch (Exception ignored) {}
                enforcementResultRepository.save(new EnforcementResult(
                        caseId, pepResult.verdict().name(), checksJson, pepResult.reason()
                ));

                for (EnforcementCheck chk : pepResult.checks()) {
                    auditService.logEvent(
                            tenantId, caseId, "Policy Enforcement Point", "SYSTEM",
                            "RULE_CHECKED", null, null, ticket.getTraceId(),
                            Map.of("rule", chk.rule(), "passed", chk.passed(), "reason", chk.reason())
                    );
                }

                EnforceDecisionResponse.Builder builder = EnforceDecisionResponse.newBuilder()
                        .setVerdict(pepResult.verdict().name())
                        .setReason(pepResult.reason() != null ? pepResult.reason() : "");
                for (EnforcementCheck chk : pepResult.checks()) {
                    builder.addChecks(EnforcementRuleCheck.newBuilder()
                            .setRule(chk.rule())
                            .setPassed(chk.passed())
                            .setReason(chk.reason())
                            .build());
                }
                return builder.build();
            });

            responseObserver.onNext(resp);
            responseObserver.onCompleted();
        } catch (Exception ex) {
            handleException("EnforceDecision", ex, responseObserver);
        }
    }

    @Override
    public void executeRefund(ExecuteRefundRequest request, StreamObserver<ExecuteRefundResponse> responseObserver) {
        try {
            UUID tenantId = parseUuid(request.getTenantId(), "tenant_id");
            UUID caseId = parseUuid(request.getCaseId(), "case_id");
            BigDecimal amount = parseAmount(request.getAmount(), "amount");

            String traceId = inTenantTx(tenantId, null, readTx, () -> {
                Ticket ticket = ticketRepository.findByIdAndTenantId(caseId, tenantId)
                        .orElseThrow(() -> Status.NOT_FOUND.withDescription("Case not found in tenant").asRuntimeException());
                return ticket.getTraceId();
            });

            ExecuteRefundResponse resp;
            TenantContext.setTenantId(tenantId.toString());
            MDC.put("tenantId", tenantId.toString());
            if (traceId != null && !traceId.isBlank()) {
                MDC.put("traceId", traceId);
            }
            try {
                RefundService.RefundExecutionResult res = refundService.executeRefund(
                        tenantId, caseId, amount, traceId
                );
                resp = ExecuteRefundResponse.newBuilder()
                        .setRefundId(res.refundId().toString())
                        .setStatus(res.status())
                        .setGatewayRef(res.gatewayRef() != null ? res.gatewayRef() : "")
                        .setError("")
                        .build();
            } catch (ApiException apiEx) {
                resp = ExecuteRefundResponse.newBuilder()
                        .setRefundId("")
                        .setStatus("FAILED")
                        .setGatewayRef("")
                        .setError(apiEx.getMessage() != null ? apiEx.getMessage() : "Refund execution refused")
                        .build();
            } finally {
                TenantContext.clear();
                MDC.remove("tenantId");
                MDC.remove("traceId");
            }

            responseObserver.onNext(resp);
            responseObserver.onCompleted();
        } catch (Exception ex) {
            handleException("ExecuteRefund", ex, responseObserver);
        }
    }

    private List<UUID> resolveStoredChunkTenantIds(UUID caseId, UUID tenantId, String queryText) {
        CaseNodeRun retrievalRun = caseNodeRunRepository.findByTicketIdAndNode(caseId, "POLICY_RETRIEVAL").orElse(null);
        if (retrievalRun != null && retrievalRun.getOutput() != null) {
            try {
                JsonNode root = objectMapper.readTree(retrievalRun.getOutput());
                JsonNode arr = root.has("citations") ? root.get("citations") : root.get("chunks");
                if (arr != null && arr.isArray()) {
                    List<UUID> chunkIds = new ArrayList<>();
                    for (JsonNode item : arr) {
                        if (item.hasNonNull("chunkId")) {
                            chunkIds.add(UUID.fromString(item.get("chunkId").asText()));
                        }
                    }
                    if (!chunkIds.isEmpty()) {
                        List<UUID> verifiedTenantIds = new ArrayList<>(chunkIds.size());
                        for (UUID cid : chunkIds) {
                            List<UUID> found = jdbcTemplate.query(
                                    "SELECT tenant_id FROM policy_chunks WHERE id = ?",
                                    (rs, rowNum) -> rs.getObject("tenant_id", UUID.class),
                                    cid
                            );
                            if (found.isEmpty()) {
                                verifiedTenantIds.add(new UUID(0L, 0L));
                            } else {
                                verifiedTenantIds.add(found.get(0));
                            }
                        }
                        return verifiedTenantIds;
                    }
                    return List.of();
                }
            } catch (Exception e) {
                log.warn("Unable to parse stored POLICY_RETRIEVAL chunks for case {}: {}", caseId, e.getMessage());
            }
        }
        return retrievalService.search(tenantId, queryText != null ? queryText : "", 4)
                .stream()
                .map(c -> tenantId)
                .toList();
    }

    private BigDecimal calculateCustomerPeriodRefunds(UUID tenantId, UUID customerId, int periodDays) {
        BigDecimal sum = jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(r.amount), 0)
                FROM refunds r
                JOIN tickets t ON t.id = r.ticket_id
                WHERE r.tenant_id = ?
                  AND t.customer_id = ?
                  AND r.status = 'SUCCESS'
                  AND r.created_at >= now() - (? * interval '1 day')
                """, BigDecimal.class, tenantId, customerId, Math.max(1, periodDays));
        return sum != null ? sum : BigDecimal.ZERO;
    }

    private <T> T inTenantTx(UUID tenantId, String traceId, TransactionTemplate tx, java.util.function.Supplier<T> fn) {
        TenantContext.setTenantId(tenantId.toString());
        MDC.put("tenantId", tenantId.toString());
        if (traceId != null && !traceId.isBlank()) {
            MDC.put("traceId", traceId);
        }
        try {
            return tx.execute(status -> fn.get());
        } finally {
            TenantContext.clear();
            MDC.remove("tenantId");
            MDC.remove("traceId");
        }
    }

    private UUID parseUuid(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw Status.INVALID_ARGUMENT.withDescription(field + " is required").asRuntimeException();
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            throw Status.INVALID_ARGUMENT.withDescription("Invalid UUID for " + field).asRuntimeException();
        }
    }

    private BigDecimal parseAmount(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw Status.INVALID_ARGUMENT.withDescription(field + " is required").asRuntimeException();
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            throw Status.INVALID_ARGUMENT.withDescription("Invalid decimal for " + field).asRuntimeException();
        }
    }

    private void handleException(String op, Exception ex, StreamObserver<?> observer) {
        if (ex instanceof io.grpc.StatusRuntimeException sre) {
            log.warn("BackendCallback.{} rejected: {} - {}", op, sre.getStatus().getCode(), sre.getStatus().getDescription());
            observer.onError(sre);
            return;
        }
        if (ex instanceof ApiException apiEx) {
            Status status = switch (apiEx.getStatus().value()) {
                case 404 -> Status.NOT_FOUND;
                case 401, 403 -> Status.PERMISSION_DENIED;
                case 409, 422 -> Status.FAILED_PRECONDITION;
                default -> Status.INVALID_ARGUMENT;
            };
            observer.onError(status.withDescription(apiEx.getMessage()).asRuntimeException());
            return;
        }
        log.error("BackendCallback.{} internal failure: {}", op, ex.getMessage(), ex);
        observer.onError(Status.INTERNAL.withDescription("Backend callback error: " + ex.getMessage()).asRuntimeException());
    }
}
