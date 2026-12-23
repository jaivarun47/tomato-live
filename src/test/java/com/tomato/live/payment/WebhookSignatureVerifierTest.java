package com.tomato.live.payment;

import com.tomato.live.testing.TestWebhook;
import com.tomato.live.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookSignatureVerifierTest {

    private static final Instant NOW = Instant.ofEpochSecond(1_800_000_000L);
    private static final byte[] BODY = "{ \"id\": \"café\" }\r\n".getBytes(StandardCharsets.UTF_8);
    private final WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(TestWebhook.SECRET, 300);

    @Test
    void acceptsTheExactUtf8BytesAtBothTimestampBoundaries() {
        for (long offset : new long[] {-300, 0, 300}) {
            String header = TestWebhook.sign(TestWebhook.SECRET, NOW.getEpochSecond() + offset, BODY);
            assertThatCode(() -> verifier.verify(List.of(header), BODY, NOW)).doesNotThrowAnyException();
        }
    }

    @Test
    void rejectsMissingMalformedAndAmbiguousHeaders() {
        String good = TestWebhook.sign(TestWebhook.SECRET, NOW.getEpochSecond(), BODY);
        for (List<String> headers : List.of(List.<String>of(), List.of("v1=abc"), List.of(good, good),
                List.of(good + "," + good), List.of(good.replace("t=", "t=-")), List.of(good.replace("v1=", "v2=")),
                List.of("t=9999999999999999999," + good.split(",", 2)[1]))) {
            assertRejected(headers, BODY, "INVALID_PAYMENT_SIGNATURE");
        }
    }

    @Test
    void rejectsWrongKeysAndSemanticallyEquivalentButModifiedBodies() {
        byte[] compact = "{\"id\":\"café\"}".getBytes(StandardCharsets.UTF_8);
        String good = TestWebhook.sign(TestWebhook.SECRET, NOW.getEpochSecond(), BODY);
        String wrong = TestWebhook.sign("different-test-key", NOW.getEpochSecond(), BODY);
        assertRejected(List.of(wrong), BODY, "INVALID_PAYMENT_SIGNATURE");
        assertRejected(List.of(good), compact, "INVALID_PAYMENT_SIGNATURE");
    }

    @Test
    void rejectsOldAndFutureTimestampsAndUsesConfiguredTolerance() {
        for (long offset : new long[] {-301, 301}) {
            assertRejected(List.of(TestWebhook.sign(TestWebhook.SECRET, NOW.getEpochSecond() + offset, BODY)),
                    BODY, "PAYMENT_TIMESTAMP_OUT_OF_RANGE");
        }
        WebhookSignatureVerifier strict = new WebhookSignatureVerifier(TestWebhook.SECRET, 10);
        String header = TestWebhook.sign(TestWebhook.SECRET, NOW.getEpochSecond() - 11, BODY);
        assertThatThrownBy(() -> strict.verify(List.of(header), BODY, NOW))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo("PAYMENT_TIMESTAMP_OUT_OF_RANGE"));
    }

    private void assertRejected(List<String> headers, byte[] body, String code) {
        assertThatThrownBy(() -> verifier.verify(headers, body, NOW))
                .isInstanceOfSatisfying(ApiException.class, error -> {
                    assertThat(error.status().value()).isEqualTo(401);
                    assertThat(error.code()).isEqualTo(code);
                });
    }
}
