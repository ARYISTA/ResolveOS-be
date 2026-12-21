package com.resolvos.policy;

import com.resolvos.common.config.JwtProperties;
import com.resolvos.common.error.ApiException;
import com.resolvos.policy.storage.PolicyFileTokenService;
import com.resolvos.policy.storage.StorageService;
import com.resolvos.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Signed URLs are opened without a login. With row-level security a query made without a tenant finds
 * nothing, so each repository call must see the tenant from the token. The integration tests connect as
 * a superuser when no tenant is set and cannot notice if it is missing.
 */
class SignedUrlTenantTest {

    private final PolicyRepository policies = mock(PolicyRepository.class);
    private final PolicyVersionRepository versions = mock(PolicyVersionRepository.class);
    private final StorageService storage = mock(StorageService.class);
    private final PolicyFileTokenService tokens =
            new PolicyFileTokenService(new JwtProperties("unit-test-secret-at-least-32-bytes!!", 15, 7));
    private final PolicyService service =
            new PolicyService(policies, versions, null, null, storage, null, tokens, null);

    private final UUID tenantId = UUID.randomUUID();
    private final UUID policyId = UUID.randomUUID();

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    void readsTheFileUnderTheTokensTenant() throws Exception {
        policyOwnedBy(tenantId);
        when(storage.load("file.pdf")).thenReturn(new byte[]{1});

        assertThat(service.getFileBytes(policyId, 1, tokens.generateToken(tenantId, policyId, 1))).hasSize(1);
        assertThat(TenantContext.getTenantId()).as("not left behind on the thread").isNull();
    }

    @Test
    void anInvalidTokenIsRefusedBeforeAnyQuery() {
        String valid = tokens.generateToken(tenantId, policyId, 1);
        for (String token : new String[]{null, "", "x", valid + "0", tokens.generateToken(tenantId, policyId, 2),
                valid.replace(tenantId.toString(), UUID.randomUUID().toString())}) {
            assertThatThrownBy(() -> service.getFileBytes(policyId, 1, token))
                    .isInstanceOf(ApiException.class).hasMessageContaining("Invalid or expired file access token");
        }
        verifyNoInteractions(policies, versions, storage);
    }

    @Test
    void aTenantCannotObtainAUrlForAnotherTenantsPolicy() {
        policyOwnedBy(UUID.randomUUID());
        TenantContext.setTenantId(tenantId.toString());
        assertThatThrownBy(() -> service.generateSignedUrl(policyId, 1))
                .isInstanceOf(ApiException.class).hasMessageContaining("not found");
    }

    private void policyOwnedBy(UUID owner) {
        when(policies.findById(policyId)).thenAnswer(call -> {
            assertThat(TenantContext.getTenantId()).isEqualTo(tenantId.toString());
            return Optional.of(new Policy(policyId, owner, "Policy"));
        });
        when(versions.findByPolicyIdAndVersion(any(), eq(1)))
                .thenReturn(Optional.of(new PolicyVersion(UUID.randomUUID(), policyId, 1, "file.pdf")));
    }
}
