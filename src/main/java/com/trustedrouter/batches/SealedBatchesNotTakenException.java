package com.trustedrouter.batches;

/**
 * The gateway does not take sealed batches from this account: it answered the {@code seal} block in
 * the first attempt of a new create as it answers an unknown field.
 *
 * <p>After an attempt that had no answer, and for a stored body, the same answer settles nothing: that
 * is a {@link SealedCreateUncertainException}.
 */
public final class SealedBatchesNotTakenException extends SealedCreateException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates a SealedBatchesNotTakenException.
     *
     * @param message what happened, in plain words
     * @param reason the short stable word for it
     * @param jobFile the job file, as the caller spelled its path
     * @param statusCode the HTTP status of the answer
     */
    public SealedBatchesNotTakenException(String message, String reason, String jobFile, int statusCode) {
        super(message, reason, Outcome.NOT_TAKEN, jobFile, statusCode, null);
    }
}
