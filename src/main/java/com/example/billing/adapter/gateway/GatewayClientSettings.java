package com.example.billing.adapter.gateway;

import java.time.Duration;

/**
 * Transport settings of the payment gateway client.
 */
public record GatewayClientSettings(
        String baseUrl,
        Duration connectTimeout,
        Duration readTimeout,
        String currency
) {
}
