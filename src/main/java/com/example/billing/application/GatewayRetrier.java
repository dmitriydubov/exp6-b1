package com.example.billing.application;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * Repeats one gateway operation after transient failures: at most {@code maxAttempts} calls, the pause before call
 * {@code n + 1} is {@code initialBackoff × 2^(n − 1)}. Pauses go through {@link Sleeper}, never through the clock.
 */
public final class GatewayRetrier {

    private final RetrySettings settings;
    private final Sleeper sleeper;

    public GatewayRetrier(RetrySettings settings, Sleeper sleeper) {
        this.settings = settings;
        this.sleeper = sleeper;
    }

    /**
     * Calls the gateway until it decides, rejects, or the budget is spent. An interrupted pause restores the interrupt
     * flag and stops retrying; the last (transient) result is returned.
     */
    public <T> Attempted<T> call(Supplier<GatewayResult<T>> operation) {
        GatewayResult<T> last = new GatewayResult.Transient<>("not called");
        int attempts = 0;
        while (attempts < settings.maxAttempts()) {
            if (attempts > 0 && !pauseBefore(attempts + 1)) {
                break;
            }
            last = operation.get();
            attempts++;
            if (!(last instanceof GatewayResult.Transient<T>)) {
                break;
            }
        }
        return new Attempted<>(last, attempts);
    }

    private boolean pauseBefore(int nextCall) {
        Duration pause = settings.initialBackoff().multipliedBy(1L << (nextCall - 2));
        try {
            sleeper.sleep(pause);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Final result of the operation and the number of gateway calls made.
     */
    public record Attempted<T>(GatewayResult<T> result, int attempts) {
    }
}
