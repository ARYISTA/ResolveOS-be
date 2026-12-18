package com.resolvos.common.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.grpc.server.security.AuthenticationProcessInterceptor;
import org.springframework.grpc.server.security.GrpcSecurity;

/**
 * Configures Spring gRPC server security so internal BackendCallback RPCs from the
 * Python LangGraph engine are permitted on the internal callback port while all other
 * gRPC methods are denied by default.
 *
 * <p>Scoped to the {@code grpc} profile, matching {@code BackendCallbackGrpcService}:
 * the {@link GrpcSecurity} bean is only auto-configured when a gRPC server (and hence a
 * bindable service) exists, so loading this configuration in other profiles fails context
 * startup with {@code NoSuchBeanDefinitionException}.
 */
@Configuration
@Profile("grpc")
public class GrpcSecurityConfig {

    @Bean
    @GlobalServerInterceptor
    public AuthenticationProcessInterceptor grpcSecurityInterceptor(GrpcSecurity grpc) throws Exception {
        return grpc
                .authorizeRequests(requests -> requests
                        .methods(
                                "resolvos.engine.v1.BackendCallback/GetCaseContext",
                                "resolvos.engine.v1.BackendCallback/ValidateCase",
                                "resolvos.engine.v1.BackendCallback/SearchPolicyChunks",
                                "resolvos.engine.v1.BackendCallback/EnforceDecision",
                                "resolvos.engine.v1.BackendCallback/ExecuteRefund",
                                "grpc.health.v1.Health/Check",
                                "grpc.health.v1.Health/Watch"
                        ).permitAll()
                        .allRequests().denyAll()
                )
                .build();
    }
}
