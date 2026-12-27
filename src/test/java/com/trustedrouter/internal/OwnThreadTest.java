package com.trustedrouter.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.trustedrouter.errors.InternalException;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Work on a thread of its own, and how waiting for it ends. */
class OwnThreadTest {
    private static final long LONG = 20_000L;

    @AfterEach
    void unbound() { Transport.clearCancellation(); }

    private static <T> OwnThread<T> begun(java.util.concurrent.Callable<T> work) {
        OwnThread<T> thread = new OwnThread<>("unit", work);
        thread.start();
        return thread;
    }

    private static Object held(CountDownLatch release) throws InterruptedException {
        release.await();
        return "late";
    }

    private static void cancelled(Throwable thrown) {
        assertThat(thrown).isInstanceOf(InternalException.class).hasMessage("TrustedRouter request cancelled");
        assertThat(((InternalException) thrown).getStatusCode()).isEqualTo(499);
    }

    @Test
    void theWorkRunsOnADaemonThreadWithItsName() throws Exception {
        Thread ran = begun(Thread::currentThread).await(LONG);
        assertThat(ran).isNotSameAs(Thread.currentThread());
        assertThat(ran.isDaemon()).isTrue();
        assertThat(ran.getName()).isEqualTo("unit");
        Transport.bindCancellation(new Transport.CancellationToken());
        assertThat(begun(() -> "made").await(LONG)).isEqualTo("made");
        // Nothing, too, is something that work can give.
        assertThat(begun(() -> null).await(LONG)).isNull();
    }

    @Test
    void whatTheWorkThrowsComesOut() {
        IOException failure = new IOException("unit");
        for (Transport.CancellationToken token : new Transport.CancellationToken[] {null, new Transport.CancellationToken()}) {
            Transport.bindCancellation(token);
            OwnThread<Object> failing = begun(() -> { throw failure; });
            assertThat(catchThrowable(() -> failing.await(LONG))).isInstanceOf(ExecutionException.class).hasCause(failure);
            StackOverflowError error = new StackOverflowError();
            OwnThread<Object> breaking = begun(() -> { throw error; });
            assertThat(catchThrowable(() -> breaking.await(LONG))).isSameAs(error);
        }
    }

    @Test
    void waitingEndsAfterItsTime() {
        CountDownLatch release = new CountDownLatch(1);
        for (Transport.CancellationToken token : new Transport.CancellationToken[] {null, new Transport.CancellationToken()}) {
            Transport.bindCancellation(token);
            OwnThread<Object> slow = begun(() -> held(release));
            assertThat(catchThrowable(() -> slow.await(20))).isInstanceOf(TimeoutException.class);
        }
        release.countDown();
    }

    /** Waits on a thread of its own, which is ended once it waits, and gives what came out. */
    private static Throwable endedBy(Transport.CancellationToken token, OwnThread<?> work) throws Exception {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread caller = new Thread(() -> {
            Transport.bindCancellation(token);
            thrown.set(catchThrowable(() -> work.await(Long.MAX_VALUE)));
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        caller.start();
        while (caller.getState() != Thread.State.TIMED_WAITING) { Thread.sleep(1); }
        if (token == null) { caller.interrupt(); } else { token.cancel(); }
        caller.join(LONG);
        assertThat(caller.isAlive()).isFalse();
        assertThat(interrupted.get()).isEqualTo(token == null);
        return thrown.get();
    }

    @Test
    void anInterruptOrACancelledFutureEndsTheWaitingAndNotTheWork() throws Exception {
        for (Transport.CancellationToken token : new Transport.CancellationToken[] {null, new Transport.CancellationToken()}) {
            CountDownLatch release = new CountDownLatch(1);
            OwnThread<Object> work = begun(() -> held(release));
            cancelled(endedBy(token, work));
            release.countDown();
            assertThat(work.await(LONG)).isEqualTo("late");
        }
    }

    @Test
    void aCallThatWasEndedGetsNothingOfWorkThatIsOver() throws Exception {
        OwnThread<String> work = begun(() -> "made");
        assertThat(work.await(LONG)).isEqualTo("made");
        Thread.currentThread().interrupt();
        Throwable interrupted = catchThrowable(() -> work.await(LONG));
        assertThat(Thread.interrupted()).isTrue();
        cancelled(interrupted);
        Transport.CancellationToken token = new Transport.CancellationToken();
        token.cancel();
        Transport.bindCancellation(token);
        cancelled(catchThrowable(() -> work.await(LONG)));
    }

    @Test
    void workThatIsGivenUpIsInterrupted() throws Exception {
        CountDownLatch over = new CountDownLatch(1);
        OwnThread<Object> work = begun(() -> {
            try {
                return held(new CountDownLatch(1));
            } finally {
                over.countDown();
            }
        });
        work.giveUp();
        assertThat(over.await(LONG, TimeUnit.MILLISECONDS)).isTrue();
    }
}
