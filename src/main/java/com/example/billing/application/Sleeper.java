package com.example.billing.application;

import java.time.Duration;

/**
 * Waits between gateway retries; real time, independent of the business {@code Clock}.
 */
@FunctionalInterface
public interface Sleeper {

    void sleep(Duration duration) throws InterruptedException;
}
