package com.resolvos.engine.grpc;

import com.resolvos.engine.grpc.v1.BackendCallbackGrpc;
import com.resolvos.engine.grpc.v1.ExecuteRefundRequest;
import com.resolvos.engine.grpc.v1.ExecuteRefundResponse;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ServiceTokenTest {

    private static final String TOKEN = "correct-token-with-more-than-32-characters";

    private final AtomicInteger executed = new AtomicInteger();
    private Server server;
    private ManagedChannel channel;

    @BeforeEach
    void start() throws Exception {
        server = ServerBuilder.forPort(0).intercept(new ServiceToken(TOKEN))
                .addService(new BackendCallbackGrpc.BackendCallbackImplBase() {
                    @Override
                    public void executeRefund(ExecuteRefundRequest request, StreamObserver<ExecuteRefundResponse> observer) {
                        executed.incrementAndGet();
                        observer.onNext(ExecuteRefundResponse.getDefaultInstance());
                        observer.onCompleted();
                    }
                }).build().start();
        channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        server.shutdownNow();
    }

    @Test
    void acceptsTheSharedToken() {
        call(new ServiceToken(TOKEN).headers());
        assertThat(executed).hasValue(1);
    }

    @Test
    void refusesAMissingOrWrongTokenBeforeTheServiceRuns() {
        for (Metadata headers : new Metadata[]{new Metadata(), new ServiceToken(TOKEN + "x").headers()}) {
            assertThatThrownBy(() -> call(headers)).isInstanceOfSatisfying(StatusRuntimeException.class,
                    e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED));
        }
        assertThat(executed).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "too-short", "thirty-two characters with spaces in it", "thirty-two-characters-with-an-\u00e9-in-it"})
    void startupFailsWithoutAProperToken(String token) {
        assertThatThrownBy(() -> new ServiceToken(token)).hasMessageContaining("SERVICE_AUTH_TOKEN");
    }

    private void call(Metadata headers) {
        BackendCallbackGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                .executeRefund(ExecuteRefundRequest.getDefaultInstance());
    }
}
