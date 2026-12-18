package com.example.billing.application;

import com.example.billing.domain.GatewayEvent;
import com.example.billing.domain.GatewayEventType;
import java.time.Clock;
import java.time.Instant;

/**
 * Accepts charge notifications of the payment gateway: signature first (over the raw bytes), then body parsing and
 * validation, then one transaction that stores the event and applies it to the payment.
 */
public class WebhookService {

    private static final int MAX_DECLINE_CODE_LENGTH = 200;

    private final WebhookSignatureVerifier verifier;
    private final GatewayEventParser parser;
    private final PaymentRecorder recorder;
    private final Clock clock;

    public WebhookService(
            WebhookSignatureVerifier verifier,
            GatewayEventParser parser,
            PaymentRecorder recorder,
            Clock clock
    ) {
        this.verifier = verifier;
        this.parser = parser;
        this.recorder = recorder;
        this.clock = clock;
    }

    public WebhookResult handle(String signatureHeader, byte[] rawBody) {
        byte[] body = rawBody == null ? new byte[0] : rawBody;
        verifier.verify(signatureHeader, body);
        GatewayEvent event = validate(parser.parse(body));
        return new WebhookResult(event.eventId(), recorder.applyGatewayEvent(event));
    }

    private GatewayEvent validate(RawGatewayEvent raw) {
        String eventId = InputValidator.requireText(text(raw, raw.eventId(), "eventId"), "eventId");
        GatewayEventType type = requireType(text(raw, raw.type(), "type"));
        String chargeId = InputValidator.requireText(text(raw, raw.chargeId(), "chargeId"), "chargeId");
        String merchantReference = InputValidator.requireText(
                text(raw, raw.merchantReference(), "merchantReference"), "merchantReference");
        Instant occurredAt = ScalarValidator.requireInstant(text(raw, raw.occurredAt(), "occurredAt"), "occurredAt");
        String declineCode = optionalDeclineCode(text(raw, raw.declineCode(), "declineCode"));
        return new GatewayEvent(eventId, type, chargeId, merchantReference, occurredAt, declineCode, clock.instant());
    }

    private static String text(RawGatewayEvent raw, String value, String field) {
        if (raw.nonTextFields().contains(field)) {
            throw BillingException.invalid(field);
        }
        return value;
    }

    private static GatewayEventType requireType(String raw) {
        String trimmed = InputValidator.requireText(raw, "type");
        return GatewayEventType.fromWireName(trimmed).orElseThrow(() -> BillingException.invalid("type"));
    }

    private static String optionalDeclineCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_DECLINE_CODE_LENGTH) {
            throw BillingException.invalid("declineCode");
        }
        return trimmed;
    }
}
