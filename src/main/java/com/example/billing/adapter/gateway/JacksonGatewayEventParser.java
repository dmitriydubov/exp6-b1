package com.example.billing.adapter.gateway;

import com.example.billing.application.BillingException;
import com.example.billing.application.GatewayEventParser;
import com.example.billing.application.RawGatewayEvent;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads the webhook body with Jackson after the signature is verified; unknown fields are ignored.
 */
public class JacksonGatewayEventParser implements GatewayEventParser {

    private static final List<String> FIELDS =
            List.of("eventId", "type", "chargeId", "merchantReference", "occurredAt", "declineCode");

    private final JsonMapper json;

    public JacksonGatewayEventParser(JsonMapper json) {
        this.json = json;
    }

    @Override
    public RawGatewayEvent parse(byte[] body) {
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (JacksonException ex) {
            throw BillingException.invalid("body", ex);
        }
        if (root == null || !root.isObject()) {
            throw BillingException.invalid("body");
        }
        Set<String> nonText = new HashSet<>();
        String[] values = new String[FIELDS.size()];
        for (int i = 0; i < FIELDS.size(); i++) {
            JsonNode value = root.get(FIELDS.get(i));
            if (value == null || value.isNull()) {
                continue;
            }
            if (value.isString()) {
                values[i] = value.stringValue();
            } else {
                nonText.add(FIELDS.get(i));
            }
        }
        return new RawGatewayEvent(values[0], values[1], values[2], values[3], values[4], values[5], nonText);
    }
}
