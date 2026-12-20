package com.resolvos.enforcement;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Engine output the policy does not recognise must never be allowed automatically. */
class PolicyEnforcementFailClosedTest {

    @ParameterizedTest(name = "{0}, {1}, confidence {2}, risk {3} -> {4}")
    @CsvSource({
            "APPROVE_REFUND, 2500.00,  0.89, LOW,    ALLOW",
            "PARTIAL_REFUND, 2500.00,  0.89, MEDIUM, ALLOW",
            "APPROVE_REFUND, 2500.000, 0.89, LOW,    ALLOW",
            "PAY_EVERYTHING, 2500.00,  0.89, LOW,    DENY",
            "'',             2500.00,  0.89, LOW,    DENY",
            "APPROVE_REFUND, 2500.005, 0.89, LOW,    DENY",
            "APPROVE_REFUND, 2500.00,  0.89, '',     ESCALATE",
            "APPROVE_REFUND, 2500.00,  0.89, NONE,   ESCALATE",
            "APPROVE_REFUND, 2500.00,  89,   LOW,    ESCALATE",
            "APPROVE_REFUND, 2500.00,  ,     LOW,    ESCALATE"})
    void verdict(String decision, BigDecimal amount, BigDecimal confidence, String risk, Verdict expected) {
        UUID tenant = UUID.randomUUID();
        assertThat(new PolicyEnforcementPoint().evaluate(new EnforcementContext(
                decision, amount, confidence, risk, tenant, tenant, tenant, List.of(tenant), 1,
                new BigDecimal("3000.00"), BigDecimal.ZERO, new BigDecimal("100000.00"),
                true, true, true, false,
                new BigDecimal("0.700"), new BigDecimal("5000.00"), new BigDecimal("25000.00"))).verdict())
                .isEqualTo(expected);
    }
}
