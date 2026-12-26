package com.tomato.live.payment;

import com.tomato.live.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
class WebhookSignatureVerifier {

    private static final String ALGORITHM = "HmacSHA256";
    private static final Pattern SIGNATURE = Pattern.compile("t=(0|[1-9][0-9]{0,18}),v1=([0-9a-fA-F]{64})");

    private final SecretKeySpec key;
    private final long toleranceSeconds;

    WebhookSignatureVerifier(@Value("${tomato.payment.webhook-secret}") String secret,
                             @Value("${tomato.payment.webhook-tolerance-seconds}") long toleranceSeconds) {
        if (toleranceSeconds < 1 || toleranceSeconds > 86400) {
            throw new IllegalArgumentException("Payment webhook tolerance must be between 1 and 86400 seconds.");
        }
        key = secret.isBlank() ? null : new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM);
        this.toleranceSeconds = toleranceSeconds;
    }

    void verify(List<String> headers, byte[] body, Instant now) {
        if (key == null) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_WEBHOOK_UNCONFIGURED",
                    "Payment verification is unavailable.");
        }
        if (headers.size() != 1) {
            throw invalidSignature();
        }
        Matcher match = SIGNATURE.matcher(headers.getFirst());
        if (!match.matches()) {
            throw invalidSignature();
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(match.group(1));
        } catch (NumberFormatException ex) {
            throw invalidSignature();
        }

        long currentSecond = now.getEpochSecond();
        if (timestamp < currentSecond - toleranceSeconds || timestamp > currentSecond + toleranceSeconds) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "PAYMENT_TIMESTAMP_OUT_OF_RANGE",
                    "The payment signature timestamp is outside the allowed window.");
        }

        byte[] supplied = HexFormat.of().parseHex(match.group(2));
        if (!MessageDigest.isEqual(signatureFor(match.group(1), body), supplied)) {
            throw invalidSignature();
        }
    }

    String sign(byte[] body, Instant now) {
        String timestamp = Long.toString(now.getEpochSecond());
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(signatureFor(timestamp, body));
    }

    private byte[] signatureFor(String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(body);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Payment signature verification is unavailable.", ex);
        }
    }

    private static ApiException invalidSignature() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_PAYMENT_SIGNATURE",
                "A valid X-Signature header is required.");
    }
}
