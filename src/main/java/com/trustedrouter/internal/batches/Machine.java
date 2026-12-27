package com.trustedrouter.internal.batches;

import com.trustedrouter.internal.SingleSender;
import java.io.IOException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

/** What a call takes from the machine that it runs on. Only a test gives another one. */
class Machine {
    static final Machine REAL = new Machine();
    private static final SecureRandom RANDOM = new SecureRandom();

    Machine() {}

    /** Seconds since 1970, for the dates of the evidence. */
    long now() {
        return Instant.now().getEpochSecond();
    }

    /** Milliseconds that setting the time of day does not move, for a call's own time. */
    long elapsed() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    /** Pauses, until the pause is over or the call is ended from outside, which is then thrown. */
    void pause(long millis) throws IOException {
        SingleSender.pause(millis);
    }

    /** Throws when the call has been ended from outside. */
    void requireRunning() throws IOException {
        SingleSender.requireRunning();
    }

    SecureRandom random() {
        return RANDOM;
    }

    Disk disk() {
        return Disk.SYSTEM;
    }

    /** What a job file that is opened may take. */
    JobFile.Limits jobFileLimits() {
        return JobFile.Limits.OPENED;
    }

    /** How much memory the values of a stored body may take. */
    long memory() {
        return StrictJson.MAX_MEMORY;
    }
}
