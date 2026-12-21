package com.resolvos.realtime;

import com.resolvos.auth.JwtService;
import com.resolvos.auth.Role;
import com.resolvos.auth.User;
import com.resolvos.tenant.TenantContext;
import com.resolvos.ticket.Ticket;
import com.resolvos.ticket.TicketRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.oauth2.jwt.Jwt;

import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WsHandshakeInterceptorTest {

    @Mock
    private JwtService jwtService;

    @Mock
    private TicketRepository ticketRepository;

    @Mock
    private ServerHttpRequest request;

    @Mock
    private ServerHttpResponse response;

    private WsHandshakeInterceptor interceptor;

    @BeforeEach
    void setUp() {
        interceptor = new WsHandshakeInterceptor(jwtService, ticketRepository);
    }

    @Test
    void validTokenAcceptsHandshakeAndSetsAttributes() {
        UUID tenantId = UUID.randomUUID();
        String validToken = "valid.jwt.token";

        when(request.getURI()).thenReturn(URI.create("http://localhost:8080/ws/tenant?access_token=" + validToken));

        Jwt mockJwt = new Jwt(
                validToken,
                Instant.now(),
                Instant.now().plusSeconds(900),
                Map.of("alg", "HS256"),
                Map.of(
                        "sub", "user@meridian.com",
                        "tenantId", tenantId.toString(),
                        "role", "SUPPORT_AGENT"
                )
        );
        when(jwtService.validateAccessToken(validToken)).thenReturn(mockJwt);

        Map<String, Object> attributes = new HashMap<>();
        boolean result = interceptor.beforeHandshake(request, response, null, attributes);

        assertThat(result).isTrue();
        assertThat(attributes.get("tenantId")).isEqualTo(tenantId.toString());
        assertThat(attributes.get("role")).isEqualTo("SUPPORT_AGENT");
        assertThat(attributes.get("userEmail")).isEqualTo("user@meridian.com");
    }

    @Test
    void missingTokenRejectsHandshakeWith401() {
        when(request.getURI()).thenReturn(URI.create("http://localhost:8080/ws/tenant"));

        Map<String, Object> attributes = new HashMap<>();
        boolean result = interceptor.beforeHandshake(request, response, null, attributes);

        assertThat(result).isFalse();
        verify(response).setStatusCode(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void invalidTokenRejectsHandshakeWith401() {
        String badToken = "bad.token";
        when(request.getURI()).thenReturn(URI.create("http://localhost:8080/ws/tenant?access_token=" + badToken));
        when(jwtService.validateAccessToken(badToken)).thenThrow(new RuntimeException("Signature invalid"));

        Map<String, Object> attributes = new HashMap<>();
        boolean result = interceptor.beforeHandshake(request, response, null, attributes);

        assertThat(result).isFalse();
        verify(response).setStatusCode(HttpStatus.UNAUTHORIZED);
    }

    // ─── Case channel ───────────────────────────────────────────────────────

    @Test
    void caseChannelWithoutTokenIsRejectedWith401() {
        assertThat(connectToCase(UUID.randomUUID().toString(), null)).isFalse();
        verify(response).setStatusCode(HttpStatus.UNAUTHORIZED);
        verifyNoInteractions(ticketRepository);
    }

    @Test
    void caseChannelAcceptsTheOwningTenantAndLooksItUpUnderThatTenant() {
        UUID tenantId = UUID.randomUUID();
        UUID caseId = UUID.randomUUID();
        when(ticketRepository.findByIdAndTenantId(caseId, tenantId)).thenAnswer(call -> {
            assertThat(TenantContext.getTenantId()).isEqualTo(tenantId.toString());
            return Optional.of(mock(Ticket.class));
        });

        assertThat(connectToCase(caseId.toString(), tenantId)).isTrue();
        assertThat(TenantContext.getTenantId()).isNull();
    }

    @Test
    void caseChannelOfAnotherTenantIsRejectedWith403() {
        assertThat(connectToCase(UUID.randomUUID().toString(), UUID.randomUUID())).isFalse();
        verify(response).setStatusCode(HttpStatus.FORBIDDEN);
    }

    @Test
    void malformedCaseIdIsRejectedWith403() {
        assertThat(connectToCase("not-a-uuid", UUID.randomUUID())).isFalse();
        verify(response).setStatusCode(HttpStatus.FORBIDDEN);
    }

    private boolean connectToCase(String caseId, UUID tenantId) {
        String query = tenantId != null ? "?access_token=good" : "";
        when(request.getURI()).thenReturn(URI.create("http://localhost:8080/ws/cases/" + caseId + query));
        if (tenantId != null) {
            when(jwtService.validateAccessToken("good")).thenReturn(new Jwt("good", Instant.now(), Instant.now().plusSeconds(60),
                    Map.of("alg", "HS256"), Map.of("sub", "a@b.c", "role", "REVIEWER", "tenantId", tenantId.toString())));
        }
        return interceptor.beforeHandshake(request, response, null, new HashMap<>());
    }
}
