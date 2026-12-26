package com.trustedrouter.batches;

/**
 * A signed refusal verified, and a read by the batch id found nothing that the epoch signed. The batch
 * may exist all the same.
 */
public final class SealedCreateRefusedException extends SealedCreateException {
    private static final long serialVersionUID = 1L;

    /** Serialized reason of the refusal. */
    private final String refusalReason;

    /**
     * Creates a SealedCreateRefusedException.
     *
     * @param message what happened, in plain words
     * @param refusalReason the reason that the signed refusal gives
     * @param jobFile the job file, as the caller spelled its path
     * @param statusCode the HTTP status of the answer
     */
    public SealedCreateRefusedException(String message, String refusalReason, String jobFile, int statusCode) {
        super(message, "sealing_key_expired", Outcome.REFUSED, jobFile, statusCode, null);
        this.refusalReason = refusalReason;
    }

    /**
     * The reason that the signed refusal gives: {@code seal_window_closed} or
     * {@code hard_end_beyond_epoch}.
     *
     * @return the reason of the refusal
     */
    public String getRefusalReason() {
        return refusalReason;
    }
}
