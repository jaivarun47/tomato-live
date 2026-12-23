package com.tomato.live.testing;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class TestWebhook {

    public static final String PATH = "/api/payments/webhook";
    public static final String SECRET = UUID.randomUUID().toString();

    private TestWebhook() {
    }

    public static String event(String eventId, UUID orderId, String amount) {
        return """
                {"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":%s}}
                """.formatted(eventId, orderId, amount);
    }

    public static String sign(String body) {
        return sign(SECRET, Instant.now().getEpochSecond(), body.getBytes(StandardCharsets.UTF_8));
    }

    public static String sign(String secret, long timestamp, byte[] body) {
        byte[] prefix = (timestamp + ".").getBytes(StandardCharsets.UTF_8);
        byte[] message = ByteBuffer.allocate(prefix.length + body.length).put(prefix).put(body).array();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal(message));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
