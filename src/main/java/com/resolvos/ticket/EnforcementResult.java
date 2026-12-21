package com.resolvos.ticket;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "enforcement_results")
public class EnforcementResult {

    @Id
    @Column(name = "ticket_id", nullable = false)
    private UUID ticketId;

    @Column(nullable = false)
    private String verdict;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private String checks;

    @Column
    private String reason;

    /** The only amount a refund may be paid with under this verdict; null unless ALLOW. */
    @Column(name = "authorized_amount", precision = 14, scale = 2)
    private BigDecimal authorizedAmount;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    protected EnforcementResult() {}

    public EnforcementResult(UUID ticketId, String verdict, String checks, String reason, BigDecimal authorizedAmount) {
        this.ticketId = ticketId;
        this.verdict = verdict;
        this.checks = checks;
        this.reason = reason;
        this.authorizedAmount = authorizedAmount;
        this.createdAt = Instant.now();
    }

    public UUID getTicketId() { return ticketId; }
    public String getVerdict() { return verdict; }
    public String getChecks() { return checks; }
    public String getReason() { return reason; }
    public BigDecimal getAuthorizedAmount() { return authorizedAmount; }
    public Instant getCreatedAt() { return createdAt; }
}
