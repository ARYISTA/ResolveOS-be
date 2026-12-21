package com.resolvos.common.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Row-level security reads the tenant from a setting that each transaction sets. Spring Data opens no
 * transaction for declared query methods, so without this annotation they find nothing when called
 * outside one. Tests that connect as the database owner cannot notice that.
 */
class RepositoryTransactionTest {

    @ParameterizedTest
    @ValueSource(strings = {"ticket.Ticket", "customer.Customer", "customer.Transaction", "policy.Policy",
            "policy.PolicyChunk", "refund.Refund", "audit.AuditLog"})
    void repositoriesOfProtectedTablesOpenATransaction(String name) throws Exception {
        Class<?> repository = Class.forName("com.resolvos." + name + "Repository");
        assertThat(repository.getAnnotation(Transactional.class)).isNotNull();
        for (Method method : repository.getDeclaredMethods()) {
            if (method.isAnnotationPresent(Modifying.class) || method.getName().startsWith("delete")) {
                Transactional own = method.getAnnotation(Transactional.class);
                assertThat(own).as(method.getName() + " writes").isNotNull();
                assertThat(own.readOnly()).isFalse();
            }
        }
    }

    @Test
    void theAuditLogEndpointOpensATransaction() {
        assertThat(java.util.Arrays.stream(com.resolvos.audit.AuditController.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("getAuditLogs")))
                .singleElement().satisfies(method -> assertThat(method.isAnnotationPresent(Transactional.class)).isTrue());
    }
}
