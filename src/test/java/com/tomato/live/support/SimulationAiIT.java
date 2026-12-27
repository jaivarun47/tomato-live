package com.tomato.live.support;

import com.tomato.live.demo.DemoHttp;
import com.tomato.live.testing.LocalContainers;
import com.tomato.live.testing.TestWebhook;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@Testcontainers
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {
        "tomato.demo.enabled=true", "tomato.demo.admission-enabled=true", "tomato.demo.simulator-enabled=true",
        "tomato.support.ai.enabled=true", "tomato.support.ai.api-key=local-mock-key",
        "tomato.support.ai.model=mock", "tomato.support.ai.timeout-seconds=5", "tomato.support.ai.max-concurrent=4"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SimulationAiIT {
    private static final String INVITATION = DemoHttp.key();
    private static final String KEY = DemoHttp.key();
    private static final String DEMO_KEY = DemoHttp.key();
    private static final String PAYMENT_KEY = DemoHttp.key();
    private static final MockSupportProvider PROVIDER = new MockSupportProvider();

    @Container static final PostgreSQLContainer POSTGRES = LocalContainers.postgres();
    @Container static final GenericContainer<?> REDIS = LocalContainers.redis();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("tomato.auth.jwt-secret-base64", () -> KEY);
        registry.add("tomato.payment.webhook-secret", () -> TestWebhook.SECRET);
        registry.add("tomato.demo.jwt-secret-base64", () -> DEMO_KEY);
        registry.add("tomato.demo.admission-code", () -> INVITATION);
        registry.add("tomato.demo.payment-secret", () -> PAYMENT_KEY);
        registry.add("tomato.support.ai.base-url", PROVIDER::baseUrl);
    }

    @LocalServerPort int port;

    @AfterAll
    static void closeProvider() {
        PROVIDER.close();
    }

    @Test
    void manualPreferenceIsScopedAndRunOptInIsFrozenAndBounded() {
        var api = new DemoHttp(port);
        var a = api.demo(INVITATION);
        var b = api.demo(INVITATION);
        UUID manualA = api.place(a.members());
        UUID manualB = api.place(b.members());
        String settings = "/api/demo/admin/inference";
        PROVIDER.use(MockSupportProvider.Scenario.SUCCESS);

        api.get(settings, a.members().customer().token()).expect(403);
        var off = api.post(settings, a.admin(), "{\"requested\":false}").expect(200).json();
        assertThat(off.path("requested").asBoolean()).isFalse();
        assertThat(off.path("globalAiEnabled").asBoolean()).isTrue();
        assertThat(ask(api, a, manualA)).isEqualTo("FALLBACK");
        assertThat(PROVIDER.requests).isEmpty();
        assertThat(api.get(settings, b.admin()).expect(200).json().path("requested").asBoolean()).isTrue();
        assertThat(ask(api, b, manualB)).isEqualTo("AI");
        assertThat(PROVIDER.requests).hasSize(2);

        String path = "/api/demo/simulations";
        PROVIDER.use(MockSupportProvider.Scenario.SUCCESS);
        api.post(settings, a.admin(), "{\"requested\":true}").expect(200);
        UUID deterministic = api.post(path, a.admin(), """
                {"profile":"SMOKE","requestId":"%s"}
                """.formatted(UUID.randomUUID())).expect(202).id();
        JsonNode checkpoint = await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(1))
                .until(() -> api.get(path + "/" + deterministic, a.admin()).expect(200).json(),
                        result -> result.path("progress").path("fallbackResponses").asInt() > 0);
        assertThat(checkpoint.path("aiRequested").asBoolean(true)).isFalse();
        assertThat(PROVIDER.requests).isEmpty();
        api.post(path + "/" + deterministic + "/cancel", a.admin(), "{}").expect(200);
        await().atMost(Duration.ofSeconds(15)).until(() -> api.get(path + "/" + deterministic, a.admin())
                .expect(200).json().path("cleanedAt").isString());

        api.post(settings, a.admin(), "{\"requested\":false}").expect(200);
        UUID id = api.post(path, a.admin(), """
                {"profile":"SMOKE","requestId":"%s","aiRequested":true}
                """.formatted(UUID.randomUUID())).expect(202).id();
        api.post(settings, a.admin(), "{\"requested\":true}").expect(200);
        api.post(settings, a.admin(), "{\"requested\":false}").expect(200);
        JsonNode run = await().atMost(Duration.ofSeconds(160)).pollInterval(Duration.ofSeconds(1))
                .until(() -> api.get(path + "/" + id, a.admin()).expect(200).json(),
                        result -> result.path("cleanedAt").isString());
        assertThat(run.path("state").asString()).isEqualTo("COMPLETED");
        assertThat(run.path("aiRequested").asBoolean()).isTrue();
        JsonNode progress = run.path("report").path("lastCheckpoint");
        assertThat(progress.path("aiResponses").asInt()).isEqualTo(3);
        assertThat(progress.path("fallbackResponses").asInt(-1)).isZero();
        assertThat(PROVIDER.requests).hasSize(6);
        assertThat(PROVIDER.unexpected.get()).isZero();
    }

    private static String ask(DemoHttp api, DemoHttp.Session session, UUID order) {
        return api.post("/api/demo/support/ask", session.members().customer().token(), """
                {"order_id":"%s","question":"Where is my order?"}
                """.formatted(order)).expect(200).json().path("response_mode").asString();
    }
}
