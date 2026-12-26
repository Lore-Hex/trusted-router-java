package com.trustedrouter.batches;

import com.trustedrouter.errors.TrustedRouterException;

/**
 * Base of the errors about a sealed batch, its key and its files.
 *
 * <p>Every one carries {@link #getReason()}, a short stable word for the rule or the answer that
 * stopped the call, and a message in plain words. Neither ever holds a result key's seed, a shared
 * secret, an API key or an opened answer, and with one exception no message holds anything of a
 * request: {@link SealedRequestRejectedException} says what the gateway sealed to this client about a
 * request that is not valid, which can quote from that request (its {@code custom_id}, for one). Log
 * {@code getReason()} alone where that would be too much.
 *
 * <p>What an answer of the gateway says is signed by nobody unless the text says so: such an answer is
 * named by its status and its code, and it is never quoted, so {@link #getPayload()} is always null
 * here.
 *
 * <p>{@link #getStatusCode()} is the HTTP status of the answer that the error is about, or 0 when it
 * is about none.
 *
 * <p>A sealed call can also throw what is not about the batch: an {@link IllegalArgumentException}
 * for arguments that do not go together, the file system's own {@link java.io.IOException} for a file
 * that cannot be written, and {@link com.trustedrouter.errors.InternalException} with the status 499
 * when the call was cancelled or its thread was interrupted. A job file or a stored body that cannot be
 * read is a {@link SealedJobFileException}.
 */
public class SealedBatchException extends TrustedRouterException {
    private static final long serialVersionUID = 1L;

    /** Serialized reason. */
    private final String reason;
    /** Serialized report about the batch that the job replaces. */
    private final ReplacedBatch replaced;

    /**
     * Creates a SealedBatchException.
     *
     * @param message what happened, in plain words
     * @param reason the short stable word for it
     * @param statusCode the HTTP status of the answer it is about, or 0
     * @param replaced what was found of the batch that the job replaces, or null
     */
    protected SealedBatchException(String message, String reason, int statusCode, ReplacedBatch replaced) {
        super(statusCode, message, null);
        this.reason = reason;
        this.replaced = replaced;
    }

    /**
     * A short stable word for the rule or the answer that stopped the call. The TrustedRouter SDKs have
     * the same words, but for a few cases that only one of them has.
     *
     * @return the reason
     */
    public String getReason() {
        return reason;
    }

    /**
     * For a job made with {@code replaces}: what the call found of the batch that it replaces.
     *
     * @return the report, or null
     */
    public ReplacedBatch getReplaced() {
        return replaced;
    }

    /**
     * The sealing key could not be got or checked, so no batch was sent, and neither of its files got its
     * name. An empty temporary file can stay beside them when it cannot be removed.
     *
     * <p>{@link #getStep()} is the step of the check that refused: 1 the answer that carries the key,
     * 2 the attestation token, 3 the token's binding to the key document, 4 the signed custody list,
     * 5 the image on that list, 6 the time left to seal and a suite that this client has.
     */
    public static final class SealingKeyException extends SealedBatchException {
        private static final long serialVersionUID = 1L;

        /** Serialized step. */
        private final int step;

        /**
         * Creates a SealingKeyException.
         *
         * @param message what happened, in plain words
         * @param reason the short stable word for it
         * @param step the step of the check, from 1 to 6
         */
        public SealingKeyException(String message, String reason, int step) {
            super(message, reason, 0, null);
            this.step = step;
        }

        /**
         * The step of the check that refused.
         *
         * @return a number from 1 to 6
         */
        public int getStep() {
            return step;
        }
    }
}
