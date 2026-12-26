package com.trustedrouter.batches;

import com.google.gson.JsonObject;
import com.trustedrouter.batches.Batches.ExternalResultKey;
import com.trustedrouter.internal.AsyncRunner;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

/**
 * Batches of requests, with futures. Each call does what the one with its name in {@link Batches} does, on the
 * client's executor, and fails with the same errors.
 *
 * <p>Whoever waits for a future that is cancelled gets a {@link java.util.concurrent.CancellationException}, also when
 * its call had not begun. Nothing more is sent for the call after that. Code of yours that it is waiting for (what
 * makes the requests, or a key kept elsewhere) runs until it returns. If a create had been sent by then the batch may
 * exist: the library leaves its job file, and {@link #create(Path)} goes on with it.
 */
public final class AsyncBatches {
    private final Batches batches;
    private final AsyncRunner runner;

    /**
     * Creates an AsyncBatches. {@code client.async().batches()} gives it.
     *
     * @param batches the calls of the blocking client
     * @param runner what runs them
     */
    public AsyncBatches(Batches batches, AsyncRunner runner) {
        this.batches = batches;
        this.runner = runner;
    }

    /**
     * Makes a sealed batch: see {@link Batches#create(NewSealedBatch)}. The requests are gone through on the client's
     * executor.
     *
     * @param batch the batch
     * @return a future of the job, whose create was accepted
     */
    public CompletableFuture<AsyncSealedBatchJob> create(NewSealedBatch batch) {
        return runner.run(() -> job(batches.create(batch)));
    }

    /**
     * Sends the stored body of a create again whose outcome is not known: see {@link Batches#create(Path)}.
     *
     * @param jobFile the job file
     * @return a future of the job, whose create was accepted
     */
    public CompletableFuture<AsyncSealedBatchJob> create(Path jobFile) {
        return runner.run(() -> job(batches.create(jobFile)));
    }

    /**
     * Sends the stored body of a create again: see {@link Batches#create(StoredSealedBatch)}.
     *
     * @param batch the stored batch
     * @return a future of the job, whose create was accepted
     */
    public CompletableFuture<AsyncSealedBatchJob> create(StoredSealedBatch batch) {
        return runner.run(() -> job(batches.create(batch)));
    }

    /**
     * Opens a job file, which is checked to hold together. No network.
     *
     * @param jobFile the job file
     * @return a future of the job
     */
    public CompletableFuture<AsyncSealedBatchJob> open(Path jobFile) {
        return open(jobFile, null);
    }

    /**
     * Opens a job file whose result key is kept elsewhere. No network.
     *
     * @param jobFile the job file
     * @param resultKey the result key, or null when the job file has it
     * @return a future of the job
     */
    public CompletableFuture<AsyncSealedBatchJob> open(Path jobFile, ExternalResultKey resultKey) {
        return runner.run(() -> job(batches.open(jobFile, resultKey)));
    }

    /**
     * Makes a batch that is not sealed: see {@link Batches#createUnsealed(UnsealedBatch)}.
     *
     * @param batch the batch
     * @return a future of the batch object
     */
    public CompletableFuture<JsonObject> createUnsealed(UnsealedBatch batch) {
        return runner.run(() -> batches.createUnsealed(batch));
    }

    /**
     * Reads a batch that is not sealed by its id, with its results once it has ended.
     *
     * @param batchId the batch's id
     * @return a future of the batch object
     */
    public CompletableFuture<JsonObject> retrieveUnsealed(String batchId) {
        return runner.run(() -> batches.retrieveUnsealed(batchId));
    }

    private AsyncSealedBatchJob job(SealedBatchJob job) {
        return new AsyncSealedBatchJob(job, runner);
    }
}
