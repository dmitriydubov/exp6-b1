package com.example.billing.application;

/**
 * Classified result of one status query of a charge or a refund.
 */
public sealed interface GatewayLookup<T> {

    /**
     * {@code 200} with a readable body.
     */
    record Found<T>(T reply) implements GatewayLookup<T> {
    }

    /**
     * {@code 404}: the gateway never created the operation.
     */
    record NotFound<T>() implements GatewayLookup<T> {
    }

    /**
     * Anything else: no conclusion in this run.
     */
    record Unavailable<T>(String reason) implements GatewayLookup<T> {
    }
}
