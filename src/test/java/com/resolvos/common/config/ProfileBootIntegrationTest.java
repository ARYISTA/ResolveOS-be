package com.resolvos.common.config;

import com.resolvos.AbstractIntegrationTest;
import com.resolvos.auth.DemoAuthController;
import com.resolvos.demo.DemoSeeder;
import com.resolvos.engine.EngineGateway;
import com.resolvos.engine.grpc.BackendCallbackGrpcService;
import com.resolvos.engine.grpc.GrpcEngineGateway;
import com.resolvos.engine.sim.SimulatedEngineGateway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Boots the full web application context once per supported profile combination and
 * checks which workflow path (simulated vs live gRPC engine) is wired.
 *
 * <p>Regression guard for commit de4632f, where an unconditional gRPC security
 * configuration prevented every non-{@code grpc} context from starting.
 * Each nested context is closed after use so idle connection pools do not accumulate
 * against the shared Testcontainers PostgreSQL instance.
 */
class ProfileBootIntegrationTest {

    private static final String WEB = "spring.grpc.server.port=0";

    abstract static class BootCheck extends AbstractIntegrationTest {

        @Autowired
        ApplicationContext context;

        @LocalServerPort
        int port;

        void assertHealthUp() throws Exception {
            HttpResponse<String> res = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(res.statusCode()).isEqualTo(200);
            assertThat(res.body()).contains("\"UP\"");
        }

        void assertSimulatedEngine() {
            assertThat(context.getBean(EngineGateway.class)).isInstanceOf(SimulatedEngineGateway.class);
            assertThat(context.getBeansOfType(GrpcSecurityConfig.class)).isEmpty();
            assertThat(context.getBeansOfType(BackendCallbackGrpcService.class)).isEmpty();
        }

        void assertGrpcEngine() {
            assertThat(context.getBean(EngineGateway.class)).isInstanceOf(GrpcEngineGateway.class);
            assertThat(context.getBeansOfType(GrpcSecurityConfig.class)).hasSize(1);
            assertThat(context.getBeansOfType(BackendCallbackGrpcService.class)).hasSize(1);
        }

        void assertDemo(boolean expected) {
            assertThat(context.getBeansOfType(DemoSeeder.class)).hasSize(expected ? 1 : 0);
            assertThat(context.getBeansOfType(DemoAuthController.class)).hasSize(expected ? 1 : 0);
        }
    }

    @Nested
    @DisplayName("profile: dev")
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = WEB)
    @ActiveProfiles("dev")
    @DirtiesContext
    class Dev extends BootCheck {
        @Test
        void boots_with_simulated_engine() throws Exception {
            assertHealthUp();
            assertSimulatedEngine();
            assertDemo(false);
        }
    }

    @Nested
    @DisplayName("profile: sim")
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = WEB)
    @ActiveProfiles("sim")
    @DirtiesContext
    class Sim extends BootCheck {
        @Test
        void boots_with_simulated_engine() throws Exception {
            assertHealthUp();
            assertSimulatedEngine();
            assertDemo(false);
        }
    }

    @Nested
    @DisplayName("profile: demo")
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = WEB)
    @ActiveProfiles("demo")
    @DirtiesContext
    class Demo extends BootCheck {
        @Test
        void boots_with_simulated_engine_and_demo_beans() throws Exception {
            assertHealthUp();
            assertSimulatedEngine();
            assertDemo(true);
        }
    }

    @Nested
    @DisplayName("profile: grpc")
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = WEB)
    @ActiveProfiles("grpc")
    @DirtiesContext
    class Grpc extends BootCheck {
        @Test
        void boots_with_grpc_engine_and_callback_security() throws Exception {
            assertHealthUp();
            assertGrpcEngine();
            assertDemo(false);
        }
    }

    @Nested
    @DisplayName("profiles: demo,grpc")
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = WEB)
    @ActiveProfiles({"demo", "grpc"})
    @DirtiesContext
    class DemoGrpc extends BootCheck {
        @Test
        void boots_with_grpc_engine_and_demo_beans() throws Exception {
            assertHealthUp();
            assertGrpcEngine();
            assertDemo(true);
        }
    }
}
