package com.example.billing.application;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verifies {@code Gateway-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256 of "t.rawBody">} before the body is parsed.
 *
 * <p>Refusals carry only a code and a field name: neither the secret nor the header value is ever echoed.
 */
public final class WebhookSignatureVerifier {

    public static final String HEADER = "Gateway-Signature";

    private static final String ALGORITHM = "HmacSHA256";
    private static final int MAX_HEADER_LENGTH = "t=".length() + 18 + ",v1=".length() + 128;
    private static final Pattern HEADER_FORMAT = Pattern.compile("t=([0-9]{1,18}),v1=([^,\\s]{1,128})");

    private final WebhookSettings settings;
    private final Clock clock;

    public WebhookSignatureVerifier(WebhookSettings settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
    }

    public void verify(String header, byte[] rawBody) {
        if (header == null || header.length() > MAX_HEADER_LENGTH) {
            throw BillingException.unauthorized("INVALID_SIGNATURE", HEADER);
        }
        Matcher matcher = HEADER_FORMAT.matcher(header);
        if (!matcher.matches()) {
            throw BillingException.unauthorized("INVALID_SIGNATURE", HEADER);
        }
        String timestamp = matcher.group(1);
        String signature = matcher.group(2);
        if (isStale(Long.parseLong(timestamp))) {
            throw BillingException.unauthorized("STALE_SIGNATURE", "t");
        }
        byte[] expected = sign(timestamp, rawBody).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, signature.getBytes(StandardCharsets.UTF_8))) {
            throw BillingException.unauthorized("INVALID_SIGNATURE", "v1");
        }
    }

    /**
     * Lower-case hex HMAC-SHA256 of {@code timestamp + "." + rawBody} keyed with the UTF-8 bytes of the secret.
     */
    public String sign(String timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(settings.secret().getBytes(StandardCharsets.UTF_8), ALGORITHM));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("webhook signature algorithm unavailable", ex);
        }
    }

    private boolean isStale(long epochSeconds) {
        Instant now = clock.instant();
        Duration sinceEpoch = Duration.ofSeconds(now.getEpochSecond(), now.getNano());
        Duration distance = sinceEpoch.minus(Duration.ofSeconds(epochSeconds)).abs();
        return distance.compareTo(settings.signatureTolerance()) > 0;
    }
}
