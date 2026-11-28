package app.sprout.payments.domain;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verifies {@code Railpay-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256 of "t.body">} headers.
 */
public final class RailpaySignature {

    private RailpaySignature() {}

    /** Returns true iff the header parses cleanly, timestamp is within tolerance, and v1 matches HMAC-SHA256(t + "." + body). */
    public static boolean verify(String secret, String signatureHeader, String rawBody, Instant now, Duration tolerance) {
        if (secret == null || secret.isBlank() || signatureHeader == null || signatureHeader.isBlank() || rawBody == null) {
            return false;
        }
        Long timestamp = null;
        String v1 = null;
        for (String part : signatureHeader.split(",")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq).trim();
            String val = part.substring(eq + 1).trim();
            if ("t".equals(key)) {
                try {
                    timestamp = Long.parseLong(val);
                } catch (NumberFormatException e) {
                    return false;
                }
            } else if ("v1".equals(key)) {
                v1 = val.toLowerCase(Locale.ROOT);
            }
        }
        if (timestamp == null || v1 == null || !v1.matches("[0-9a-f]{64}")) {
            return false;
        }
        long ageSeconds = Math.abs(now.getEpochSecond() - timestamp);
        if (ageSeconds > tolerance.toSeconds()) {
            return false;
        }
        String expected = signHex(secret, timestamp + "." + rawBody);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                v1.getBytes(StandardCharsets.UTF_8));
    }

    public static String signHex(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String header(String secret, long epochSeconds, String rawBody) {
        return "t=" + epochSeconds + ",v1=" + signHex(secret, epochSeconds + "." + rawBody);
    }
}
