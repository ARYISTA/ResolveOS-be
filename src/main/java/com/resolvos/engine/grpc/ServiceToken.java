package com.resolvos.engine.grpc;

import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Shared secret with which Spring and the Python engine identify themselves to each other.
 * Without it, anyone who can reach the callback port could authorize and execute refunds.
 * The token is sent as is: across hosts, gRPC also needs TLS.
 */
@Component
@Profile("grpc")
@GlobalServerInterceptor
public class ServiceToken implements ServerInterceptor {

    static final Metadata.Key<String> HEADER =
            Metadata.Key.of("x-resolvos-service-token", Metadata.ASCII_STRING_MARSHALLER);

    private final String token;

    public ServiceToken(@Value("${resolvos.grpc.service-token:}") String token) {
        if (token.length() < 32) {
            throw new IllegalStateException(
                    "SERVICE_AUTH_TOKEN must be set to at least 32 characters, the same value as in the engine.");
        }
        this.token = token;
    }

    Metadata headers() {
        Metadata headers = new Metadata();
        headers.put(HEADER, token);
        return headers;
    }

    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
        String given = headers.get(HEADER);
        boolean health = "grpc.health.v1.Health".equals(call.getMethodDescriptor().getServiceName());
        if (health || (given != null && MessageDigest.isEqual(
                given.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8)))) {
            return next.startCall(call, headers);
        }
        call.close(Status.UNAUTHENTICATED.withDescription("Missing or invalid service token"), new Metadata());
        return new ServerCall.Listener<>() {};
    }
}
