package com.trustedrouter.internal.batches;

import java.io.IOException;
import java.time.Duration;

/** The time within which a call may begin another request. */
final class CallTime {
    private static final Duration LONGEST = Duration.ofMillis(Long.MAX_VALUE);

    private final Machine machine;
    private final long end;

    CallTime(Machine machine, Duration allowed) {
        this.machine = machine;
        long now = machine.elapsed();
        long millis = allowed.compareTo(LONGEST) < 0 ? allowed.toMillis() : Long.MAX_VALUE;
        this.end = now > Long.MAX_VALUE - millis ? Long.MAX_VALUE : now + millis;
    }

    /** The time of a call as the caller gave it, refused where it means nothing. */
    static Duration checked(Duration allowed) {
        if (allowed == null || allowed.isNegative()) {
            throw new IllegalArgumentException("timeout must be a length of time that is not negative");
        }
        return allowed;
    }

    boolean isOver() {
        return machine.elapsed() > end;
    }

    /**
     * Pauses before another request, and says whether it may still be made. No pause is made that would end
     * after the call's time, and the clock is looked at again after it, since a pause can end late.
     */
    boolean allowsAfter(long pause) throws IOException {
        if (machine.elapsed() > end - pause) { return false; }
        machine.pause(pause);
        return !isOver();
    }

    /** The server's hint is a floor under the client's own pause. It never takes the pause away. */
    static long pause(Double retryAfterSeconds, long own) {
        return retryAfterSeconds == null ? own : Math.max(own, (long) Math.ceil(retryAfterSeconds * 1000.0d));
    }
}
