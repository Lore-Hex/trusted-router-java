package com.trustedrouter.internal.batches;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.trustedrouter.errors.InternalException;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The machine that a program really has. The other tests give the library one of their own. */
class MachineTest {
    /** The numbers that the README names. */
    @Test
    void aJobFileMayTakeASixteenthOfTheHeap() {
        long heap = Runtime.getRuntime().maxMemory();
        assertThat(Machine.REAL.jobFileLimits()).isEqualTo(new JobFile.Limits(64 * 1024 * 1024, heap / 16));
        assertThat(Machine.REAL.memory()).isEqualTo(heap / 4);
    }

    @Test
    void itsDatesAreInSecondsAndItsPausesInMilliseconds() throws Exception {
        long date = System.currentTimeMillis() / 1000;
        assertThat(Machine.REAL.now()).isBetween(date, System.currentTimeMillis() / 1000);
        long began = System.nanoTime();
        long start = Machine.REAL.elapsed();
        Machine.REAL.pause(50);
        assertThat(Machine.REAL.elapsed() - start).isBetween(40L, (System.nanoTime() - began) / 1_000_000 + 1);
    }

    @Test
    @Timeout(60)
    void aCallThatWasEndedDoesNotGoOn() throws Exception {
        for (ThrowingCallable step : List.<ThrowingCallable>of(() -> Machine.REAL.pause(600_000), Machine.REAL::requireRunning)) {
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(step).isInstanceOf(InternalException.class).hasMessage("TrustedRouter request cancelled");
            } finally {
                Thread.interrupted();
            }
        }
        Machine.REAL.requireRunning();
    }
}
