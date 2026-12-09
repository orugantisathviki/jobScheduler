package com.scheduler.core.testutil;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe controllable {@link Clock} for deterministic time-based testing without sleeps.
 */
public final class MutableClock extends Clock {

    private final AtomicReference<Instant> currentInstant;
    private final ZoneId zone;

    public MutableClock(Instant initialInstant) {
        this(initialInstant, ZoneOffset.UTC);
    }

    private MutableClock(Instant initialInstant, ZoneId zone) {
        this.currentInstant = new AtomicReference<>(Objects.requireNonNull(initialInstant));
        this.zone = Objects.requireNonNull(zone);
    }

    public void advanceBy(Duration duration) {
        Objects.requireNonNull(duration, "duration must not be null");
        currentInstant.updateAndGet(t -> t.plus(duration));
    }

    public void setInstant(Instant instant) {
        currentInstant.set(Objects.requireNonNull(instant));
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return new MutableClock(currentInstant.get(), zone);
    }

    @Override
    public Instant instant() {
        return currentInstant.get();
    }
}
