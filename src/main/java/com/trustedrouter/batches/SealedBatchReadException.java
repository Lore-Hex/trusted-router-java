package com.trustedrouter.batches;

/**
 * A sealed batch could not be read, or it has not finished.
 *
 * <p>HTTP 410 with {@code batch_expired} means that the time for reading is over: it ends 28 days after
 * the summary's {@code endedAt}, or 25 for a Pool order. The status {@code expired} says how a job
 * ended. It does not by itself end the time for reading.
 *
 * <p>For HTTP 410 with {@code sealing_key_lost}, keep the local files private and contact support with
 * the batch id to request a refund.
 */
public final class SealedBatchReadException extends SealedBatchException {
    private static final long serialVersionUID = 1L;

    /** What a read that gave no batch or no results ended with. {@code toString} gives its word. */
    public enum Outcome {
        /** The batch was deleted. */
        DELETED("deleted"),
        /** The time for reading is over. */
        EXPIRED("expired"),
        /** The gateway reports that it lost the sealing key before the batch finished. */
        KEY_LOST("key_lost"),
        /** The gateway says that it has no such batch. Nothing signs that. */
        NOT_FOUND("not_found"),
        /** The job has not ended, so it has no results yet. */
        NOT_FINISHED("not_finished"),
        /** No usable answer came in the time allowed. */
        UNAVAILABLE("unavailable"),
        /** The job had not ended when the time allowed was over. */
        TIMEOUT("timeout"),
        /** Any other answer. */
        STOPPED("stopped");

        private final String word;

        Outcome(String word) {
            this.word = word;
        }

        @Override
        public String toString() {
            return word;
        }
    }

    /** Serialized outcome. */
    private final Outcome outcome;
    /** Serialized flag: the job file holds the epoch's signed receipt. */
    private final boolean proofOfAcceptance;

    /**
     * Creates a SealedBatchReadException.
     *
     * @param message what happened, in plain words
     * @param reason the short stable word for it
     * @param outcome what the read ended with
     * @param statusCode the HTTP status of the answer, or 0 when it is about none
     * @param proofOfAcceptance whether the job file holds the epoch's signed receipt
     * @param replaced what was found of the batch that the job replaces, or null
     */
    public SealedBatchReadException(String message, String reason, Outcome outcome, int statusCode,
                                    boolean proofOfAcceptance, ReplacedBatch replaced) {
        super(message, reason, statusCode, replaced);
        this.outcome = outcome;
        this.proofOfAcceptance = proofOfAcceptance;
    }

    /**
     * What the read ended with.
     *
     * @return the outcome
     */
    public Outcome getOutcome() {
        return outcome;
    }

    /**
     * True on a read's 404 when the job file holds the epoch's signed receipt: the batch was accepted,
     * and storage may have removed it since.
     *
     * @return whether the job file proves that the batch was accepted
     */
    public boolean isProofOfAcceptance() {
        return proofOfAcceptance;
    }
}
