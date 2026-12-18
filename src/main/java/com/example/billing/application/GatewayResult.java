package com.example.billing.application;

/**
 * Classified result of one charge or refund call.
 */
public sealed interface GatewayResult<T> {

    /**
     * {@code 201} with a readable body: the gateway decided.
     */
    record Completed<T>(T reply) implements GatewayResult<T> {
    }

    /**
     * {@code 400}, {@code 409} or {@code 422}: the request was rejected and a retry will not help.
     */
    record Rejected<T>(int httpStatus) implements GatewayResult<T> {
    }

    /**
     * Timeout, connection failure, {@code 429}, {@code 5xx} or any unexpected answer: the outcome is unknown.
     */
    record Transient<T>(String reason) implements GatewayResult<T> {
    }
}
