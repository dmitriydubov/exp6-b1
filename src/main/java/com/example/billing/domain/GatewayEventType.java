package com.example.billing.domain;

import java.util.Optional;

/**
 * Charge outcome notifications accepted from the payment gateway webhook.
 */
public enum GatewayEventType {
    CHARGE_SUCCEEDED("charge.succeeded"),
    CHARGE_DECLINED("charge.declined");

    private final String wireName;

    GatewayEventType(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static Optional<GatewayEventType> fromWireName(String value) {
        for (GatewayEventType type : values()) {
            if (type.wireName.equals(value)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }
}
