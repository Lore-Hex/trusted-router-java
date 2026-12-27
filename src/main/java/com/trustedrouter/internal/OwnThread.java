package com.trustedrouter.internal;

import com.trustedrouter.errors.InternalException;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Work on a daemon thread of its own, for which a call waits. An interrupt, or a cancelled future, ends the
 * waiting at once, whatever the work itself waits for: a name lookup, for one, that nothing can end. Internal
 * class with no compatibility guarantees.
 *
 * @param <T> what the work gives
 */
public final class OwnThread<T> {
    private final CompletableFuture<T> result = new CompletableFuture<>();
    private final Thread thread;

    /**
     * Work that has not begun.
     *
     * @param name the thread's name
     * @param work the work
     */
    public OwnThread(String name, Callable<T> work) {
        this.thread = new Thread(() -> {
            try {
                result.complete(work.call());
            } catch (Throwable failed) {
                // An Error too: the call that waits throws it on.
                result.completeExceptionally(failed);
            }
        }, name);
        thread.setDaemon(true);
    }

    /** Begins. */
    public void start() {
        thread.start();
    }

    /** Interrupts the work. What it gives after that is for nobody. */
    public void giveUp() {
        thread.interrupt();
    }

    /**
     * Waits for the work.
     *
     * @param millis how long to wait at most
     * @return what the work gave
     * @throws InternalException with the status 499 when the call was cancelled or its thread interrupted
     * @throws ExecutionException with the failure of the work, unless that is an {@link Error}, which is thrown
     * @throws TimeoutException when the work goes on for longer
     */
    public T await(long millis) throws InternalException, ExecutionException, TimeoutException {
        Transport.CancellationToken cancellation = Transport.currentCancellation();
        try {
            if (cancellation != null) {
                Object first = CompletableFuture.anyOf(result.handle((value, failure) -> this), cancellation.stopped())
                        .get(millis, TimeUnit.MILLISECONDS);
                if (first != this) { throw SingleSender.stopped(null); }
            }
            T given = result.get(millis, TimeUnit.MILLISECONDS);
            // Work that is over needs no waiting, which an interrupt could end. The call ends all the same.
            SingleSender.requireRunning();
            return given;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw SingleSender.stopped(interrupted);
        } catch (ExecutionException failed) {
            SingleSender.requireRunning();
            if (failed.getCause() instanceof Error error) { throw error; }
            throw failed;
        }
    }
}
