package com.resolvos.metrics;

import com.resolvos.metrics.dto.DashboardMetricsResponse;
import com.resolvos.tenant.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
@Transactional(readOnly = true)
public class MetricsService {

    private final JdbcTemplate jdbcTemplate;

    public MetricsService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public DashboardMetricsResponse getMetrics(UUID tenantId) {
        if (tenantId == null) {
            return new DashboardMetricsResponse(
                    0, 0, 0, 0, BigDecimal.ZERO, 0, 0,
                    List.of(), List.of(), List.of(), List.of()
            );
        }

        Long totalCasesLong = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM tickets WHERE tenant_id = ?",
                Long.class, tenantId);
        long totalCases = totalCasesLong != null ? totalCasesLong : 0L;

        Long approvedLong = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM tickets WHERE tenant_id = ? AND status = 'COMPLETED' AND (outcome IS NULL OR (outcome != 'DENIED' AND outcome != 'HUMAN_REJECTED'))",
                Long.class, tenantId);
        long approved = approvedLong != null ? approvedLong : 0L;

        // Only what no person decided: a completed case may also be HUMAN_APPROVED.
        Long autoResolvedLong = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM tickets WHERE tenant_id = ? AND status = 'COMPLETED' AND outcome = 'AUTO_APPROVED'",
                Long.class, tenantId);
        long autoResolved = autoResolvedLong != null ? autoResolvedLong : 0L;

        Long escalatedLong = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM tickets WHERE tenant_id = ? AND (status = 'AWAITING_HUMAN' OR status = 'ESCALATED')",
                Long.class, tenantId);
        long escalated = escalatedLong != null ? escalatedLong : 0L;

        Long rejectedLong = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM tickets WHERE tenant_id = ? AND (status = 'FAILED' OR outcome = 'DENIED' OR outcome = 'HUMAN_REJECTED')",
                Long.class, tenantId);
        long rejected = rejectedLong != null ? rejectedLong : 0L;

        BigDecimal totalRefunded = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(amount), 0) FROM refunds WHERE tenant_id = ? AND status = 'SUCCESS'",
                BigDecimal.class, tenantId);
        if (totalRefunded == null) totalRefunded = BigDecimal.ZERO;
        Double avgMsDouble = jdbcTemplate.queryForObject(
                "SELECT COALESCE(AVG(EXTRACT(EPOCH FROM (completed_at - created_at)) * 1000), 0) FROM tickets WHERE tenant_id = ? AND completed_at IS NOT NULL",
                Double.class, tenantId);
        long avgResolutionMs = avgMsDouble != null && avgMsDouble > 0 ? Math.round(avgMsDouble) : 0L; // 0: nothing measured yet

        int pctApproved = totalCases > 0 ? (int) Math.round((double) approved * 100 / totalCases) : 0;
        int pctRej = totalCases > 0 ? (int) Math.round((double) rejected * 100 / totalCases) : 0;
        int pctEsc = totalCases > 0 ? (int) Math.round((double) escalated * 100 / totalCases) : 0;

        List<DashboardMetricsResponse.OutcomeCountDto> casesByOutcome = List.of(
                new DashboardMetricsResponse.OutcomeCountDto("ALLOW", "Resolved (allow)", approved, pctApproved, "var(--success)"),
                new DashboardMetricsResponse.OutcomeCountDto("DENY", "Rejected (deny)", rejected, pctRej, "var(--danger)"),
                new DashboardMetricsResponse.OutcomeCountDto("ESCALATE", "Escalated (review)", escalated, pctEsc, "var(--warning)")
        );

        // 7-day timeline
        ZoneId zone = ZoneId.of("Asia/Kolkata");
        LocalDate today = LocalDate.now(zone);
        LocalDate startDate = today.minusDays(6);
        Instant startInstant = startDate.atStartOfDay(zone).toInstant();

        Map<LocalDate, Long> countsByDate = new HashMap<>();
        String timelineSql = "SELECT CAST(created_at AT TIME ZONE 'Asia/Kolkata' AS DATE) as d, COUNT(*) as cnt " +
                "FROM tickets WHERE tenant_id = ? AND created_at >= ? GROUP BY d";
        jdbcTemplate.query(timelineSql, rs -> {
            java.sql.Date d = rs.getDate("d");
            if (d != null) {
                countsByDate.put(d.toLocalDate(), rs.getLong("cnt"));
            }
        }, tenantId, java.sql.Timestamp.from(startInstant));

        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);
        List<DashboardMetricsResponse.DateCountDto> casesOverTime = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            LocalDate d = startDate.plusDays(i);
            long cnt = countsByDate.getOrDefault(d, 0L);
            casesOverTime.add(new DashboardMetricsResponse.DateCountDto(d.format(formatter), cnt));
        }

        // Pipeline stage latencies
        Map<String, Long> dbAverages = new HashMap<>();
        String stageSql = "SELECT r.node, COALESCE(AVG(r.duration_ms), 0) as avg_ms " +
                "FROM case_node_runs r " +
                "JOIN tickets t ON t.id = r.ticket_id " +
                "WHERE t.tenant_id = ? " +
                "GROUP BY r.node";
        jdbcTemplate.query(stageSql, rs -> {
            dbAverages.put(rs.getString("node"), Math.round(rs.getDouble("avg_ms")));
        }, tenantId);

        List<StageConfig> stages = List.of(
                new StageConfig("INTAKE", "Intake"),
                new StageConfig("VALIDATION", "Validation"),
                new StageConfig("POLICY_RETRIEVAL", "Policy retrieval"),
                new StageConfig("DECISION", "Decision (LLM)"),
                new StageConfig("RISK", "Risk classification"),
                new StageConfig("ENFORCEMENT", "Policy enforcement"),
                new StageConfig("EXECUTION", "Execution")
        );

        List<DashboardMetricsResponse.StageLatencyDto> latencies = stages.stream()
                .map(sc -> {
                    long lat = dbAverages.getOrDefault(sc.stage, 0L); // 0: nothing measured yet
                    return new DashboardMetricsResponse.StageLatencyDto(sc.stage, sc.stage, sc.label, lat, lat);
                })
                .toList();

        return new DashboardMetricsResponse(
                totalCases,
                autoResolved,
                escalated,
                rejected,
                totalRefunded,
                avgResolutionMs,
                avgResolutionMs,
                casesByOutcome,
                casesOverTime,
                latencies,
                latencies
        );
    }

    /** The caller's own tenant, or null. A tenant named in the request is never used. */
    public UUID currentTenantId() {
        String tenantId = TenantContext.getTenantId();
        return tenantId != null && !tenantId.isBlank() ? UUID.fromString(tenantId) : null;
    }

    private record StageConfig(String stage, String label) {}
}
