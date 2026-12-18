package com.example.billing.application;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Wait port that only records the requested pauses; optionally interrupts the pause with the given number.
 */
public final class RecordingSleeper implements Sleeper {

    public final List<Duration> pauses = new ArrayList<>();
    private int interruptOnPause;

    @Override
    public void sleep(Duration duration) throws InterruptedException {
        pauses.add(duration);
        if (pauses.size() == interruptOnPause) {
            throw new InterruptedException("test interrupt");
        }
    }

    public void interruptOnPause(int pauseNumber) {
        this.interruptOnPause = pauseNumber;
    }
}
