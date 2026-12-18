package com.example.billing.application;

/**
 * Reads a webhook body that already passed signature verification.
 */
public interface GatewayEventParser {

    /**
     * @throws BillingException {@code VALIDATION body} when the body is not a JSON object
     */
    RawGatewayEvent parse(byte[] body);
}
