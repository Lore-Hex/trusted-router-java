package com.trustedrouter.batches;

import com.trustedrouter.internal.AsyncRunner;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * A sealed batch, by its job file, with futures. {@link AsyncBatches} gives it. Each call does what the one with its
 * name in {@link SealedBatchJob} does, on the client's executor, and fails with the same errors.
 */
public final class AsyncSealedBatchJob {
    private final SealedBatchJob job;
    private final AsyncRunner runner;

    AsyncSealedBatchJob(SealedBatchJob job, AsyncRunner runner) {
        this.job = job;
        this.runner = runner;
    }

    /**
     * The batch id.
     *
     * @return the id
     */
    public String getId() { return job.getId(); }

    /**
     * The job file, as it was named when the job was made or opened.
     *
     * @return the path
     */
    public Path getJobFile() { return job.getJobFile(); }

    /**
     * The suite that the requests are sealed with.
     *
     * @return the suite's name
     */
    public String getSuite() { return job.getSuite(); }

    /**
     * The suite that the answers are sealed with.
     *
     * @return the suite's name
     */
    public String getResultSuite() { return job.getResultSuite(); }

    /**
     * What the job file says now. No network.
     *
     * @return a future of the state
     */
    public CompletableFuture<SealedBatchState> getState() { return runner.run(job::getState); }

    /**
     * Reads the job, with 60 seconds in which a further read may start: see {@link SealedBatchJob#refresh(Duration)}.
     *
     * @return a future of what the read found
     */
    public CompletableFuture<SealedBatchStatus> refresh() { return refresh(SealedBatchJob.READ_TIMEOUT); }

    /**
     * Reads the job: see {@link SealedBatchJob#refresh(Duration)}.
     *
     * @param timeout the time within which a read may start
     * @return a future of what the read found
     */
    public CompletableFuture<SealedBatchStatus> refresh(Duration timeout) { return runner.run(() -> job.refresh(timeout)); }

    /**
     * Reads the job until it has ended: see {@link SealedBatchJob#await(Duration)}. It holds a thread of the client's
     * executor for all that time, also while it pauses between two reads.
     *
     * @param timeout the time within which a read may start
     * @return a future of what the last read found
     */
    public CompletableFuture<SealedBatchStatus> await(Duration timeout) { return runner.run(() -> job.await(timeout)); }

    /**
     * Reads the answers of the finished job, with 60 seconds in which a further read may start: see
     * {@link SealedBatchJob#results(Duration)}.
     *
     * @return a future of the answers in the order of the requests
     */
    public CompletableFuture<SealedBatchResults> results() { return results(SealedBatchJob.READ_TIMEOUT); }

    /**
     * Reads every answer of the finished job: see {@link SealedBatchJob#results(Duration)}. The summary and the whole
     * set of answers have passed their checks when the future completes. Each answer is opened when it is handed out,
     * on the thread that goes through them.
     *
     * @param timeout the time within which a read may start
     * @return a future of the answers in the order of the requests
     */
    public CompletableFuture<SealedBatchResults> results(Duration timeout) { return runner.run(() -> job.results(timeout)); }

    /**
     * Checks a saved answer to a read of the finished job, without the network: see {@link
     * SealedBatchJob#verify(byte[])}.
     *
     * @param saved the answer's bytes, which must not change until the future completes
     * @return a future of the signed summary
     */
    public CompletableFuture<SealedBatchSummary> verify(byte[] saved) { return runner.run(() -> job.verify(saved)); }

    @Override
    public String toString() {
        return "AsyncSealedBatchJob{id=" + getId() + ", jobFile=" + getJobFile() + '}';
    }
}
