package com.trustedrouter.batches;

/** What the epoch signed about a finished batch. The times are in seconds since 1970, UTC. */
public final class SealedBatchSummary {
    /** How a batch ended. {@code toString} gives the word that every TrustedRouter SDK uses. */
    public enum Status {
        /** Every request has its answer or its error. */
        COMPLETED("completed"),
        /** Its time was over before every request had an answer. The others have an error. */
        EXPIRED("expired"),
        /** It was cancelled. */
        CANCELLED("cancelled"),
        /** It failed as a whole. */
        FAILED("failed");

        private final String word;

        Status(String word) {
            this.word = word;
        }

        @Override
        public String toString() {
            return word;
        }
    }

    private final Status status;
    private final int count;
    private final long completed;
    private final long failed;
    private final long createdAt;
    private final long finalizedAt;
    private final long endedAt;
    private final SealedBatchUsage usage;

    /**
     * Creates a SealedBatchSummary.
     *
     * @param status how the batch ended
     * @param count the number of requests
     * @param completed how many have an answer
     * @param failed how many have an error
     * @param createdAt when the batch was accepted
     * @param finalizedAt when its results were complete
     * @param endedAt when its last request ended
     * @param usage the tokens and the cost
     */
    public SealedBatchSummary(Status status, int count, long completed, long failed, long createdAt,
                              long finalizedAt, long endedAt, SealedBatchUsage usage) {
        this.status = status;
        this.count = count;
        this.completed = completed;
        this.failed = failed;
        this.createdAt = createdAt;
        this.finalizedAt = finalizedAt;
        this.endedAt = endedAt;
        this.usage = usage;
    }

    /**
     * How the batch ended.
     *
     * @return the status
     */
    public Status getStatus() { return status; }

    /**
     * The number of requests.
     *
     * @return the number of requests
     */
    public int getCount() { return count; }

    /**
     * How many requests have an answer.
     *
     * @return the number of answers
     */
    public long getCompleted() { return completed; }

    /**
     * How many requests have an error.
     *
     * @return the number of errors
     */
    public long getFailed() { return failed; }

    /**
     * When the batch was accepted.
     *
     * @return seconds since 1970, UTC
     */
    public long getCreatedAt() { return createdAt; }

    /**
     * When its results were complete.
     *
     * @return seconds since 1970, UTC
     */
    public long getFinalizedAt() { return finalizedAt; }

    /**
     * When its last request ended. The time for reading the results counts from here.
     *
     * @return seconds since 1970, UTC
     */
    public long getEndedAt() { return endedAt; }

    /**
     * The tokens and the cost.
     *
     * @return the usage
     */
    public SealedBatchUsage getUsage() { return usage; }

    @Override
    public String toString() {
        return "SealedBatchSummary{status=" + status + ", count=" + count + ", completed=" + completed
                + ", failed=" + failed + ", createdAt=" + createdAt + ", finalizedAt=" + finalizedAt
                + ", endedAt=" + endedAt + ", usage=" + usage + '}';
    }
}
