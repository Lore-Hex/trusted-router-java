package com.trustedrouter.batches;

/**
 * A sealed create that did not end accepted. The library leaves the job file.
 *
 * <p>{@link #getOutcome()} says what is known after it.
 */
public class SealedCreateException extends SealedBatchException {
    private static final long serialVersionUID = 1L;

    /** What is known after a create that did not end accepted. {@code toString} gives its word. */
    public enum Outcome {
        /** The batch may exist and may be running. */
        UNCERTAIN("uncertain"),
        /**
         * An instance that holds the key refused the body, under its signature. The batch may exist
         * all the same.
         */
        REFUSED("refused"),
        /** The gateway found a request not valid, under its signature. */
        REJECTED("rejected"),
        /** The gateway said that a request was not valid, but its answer could not be checked. */
        UNCHECKED("unchecked"),
        /**
         * The gateway does not take sealed batches from this account, as it said to the first attempt
         * of a new create.
         */
        NOT_TAKEN("not_taken"),
        /** A 410 answer; see {@link SealedBatchException#getReason()}. */
        GONE("gone"),
        /**
         * Any other answer after which the SDK does not send again, or something here that keeps it
         * from sending. The message says whether the same bytes can go later, once that is put right.
         */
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
    /** Serialized path of the job file. */
    private final String jobFile;
    /** Serialized name of what the answer was about. */
    private final String param;

    /**
     * Creates a SealedCreateException.
     *
     * @param message what happened, in plain words
     * @param reason the short stable word for it
     * @param outcome what is known after it
     * @param jobFile the job file, as the caller spelled its path
     * @param statusCode the HTTP status of the last answer, or 0 when there was none
     * @param param what the answer was about, or null
     */
    public SealedCreateException(String message, String reason, Outcome outcome, String jobFile,
                                 int statusCode, String param) {
        super(message, reason, statusCode, null);
        this.outcome = outcome;
        this.jobFile = jobFile;
        this.param = param;
    }

    /**
     * What is known after this create.
     *
     * @return the outcome
     */
    public Outcome getOutcome() {
        return outcome;
    }

    /**
     * The job file, as the caller spelled its path. The library leaves it.
     *
     * @return the path
     */
    public String getJobFile() {
        return jobFile;
    }

    /**
     * What the gateway's answer was about, when it named the {@code model}, the {@code pool} or one
     * of its terms ({@code pool.on_deadline}, say).
     *
     * @return the name, or null
     */
    public String getParam() {
        return param;
    }
}
