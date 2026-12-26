package com.trustedrouter.internal;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

/** Runs calls on the executor of an asynchronous client. Internal interface with no compatibility guarantees. */
public interface AsyncRunner {
    /**
     * Runs a call. A future that is cancelled ends it, and nothing more is sent for it.
     *
     * @param call the call
     * @param <T> what the call gives
     * @return a future of what the call gives, or of its failure
     */
    <T> CompletableFuture<T> run(Callable<T> call);
}
