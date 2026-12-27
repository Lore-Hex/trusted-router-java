package com.trustedrouter.batches;

/** The outcome of the create is not known: the batch may exist. The library removes neither of its files. */
public final class SealedCreateUncertainException extends SealedCreateException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates a SealedCreateUncertainException.
     *
     * @param message what happened, in plain words
     * @param reason the short stable word for it
     * @param jobFile the job file, as the caller spelled its path
     * @param statusCode the HTTP status of the last answer, or 0 when there was none
     * @param param what the answer was about, or null
     */
    public SealedCreateUncertainException(String message, String reason, String jobFile, int statusCode,
                                          String param) {
        super(message, reason, Outcome.UNCERTAIN, jobFile, statusCode, param);
    }
}
