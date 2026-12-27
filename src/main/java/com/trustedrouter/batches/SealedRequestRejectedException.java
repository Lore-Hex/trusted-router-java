package com.trustedrouter.batches;

/**
 * The gateway found a request not valid, and said which under the epoch's signature, sealed to the
 * result key.
 *
 * <p>{@link #getRule()} and {@link #getDetailMessage()} are for people to read. Nothing should be
 * decided by them. They, and this error's message, can quote from the request: where that must not be
 * seen, log {@link #getReason()} alone.
 */
public final class SealedRequestRejectedException extends SealedCreateException {
    private static final long serialVersionUID = 1L;

    /** Serialized index. */
    private final int index;
    /** Serialized rule. */
    private final String rule;
    /** Serialized message of the detail. */
    private final String detailMessage;

    /**
     * Creates a SealedRequestRejectedException.
     *
     * @param message what happened, in plain words
     * @param index the request's position, from 0
     * @param rule the rule that the request does not meet
     * @param detailMessage what the gateway says of it
     * @param jobFile the job file, as the caller spelled its path
     */
    public SealedRequestRejectedException(String message, int index, String rule, String detailMessage,
                                          String jobFile) {
        super(message, "sealed_request_rejected", Outcome.REJECTED, jobFile, 400, null);
        this.index = index;
        this.rule = rule;
        this.detailMessage = detailMessage;
    }

    /**
     * The request's position, from 0.
     *
     * @return the index
     */
    public int getIndex() {
        return index;
    }

    /**
     * The rule that the request does not meet, for people to read.
     *
     * @return the rule
     */
    public String getRule() {
        return rule;
    }

    /**
     * What the gateway says of the request, for people to read. It can quote from the request.
     *
     * @return the text
     */
    public String getDetailMessage() {
        return detailMessage;
    }
}
