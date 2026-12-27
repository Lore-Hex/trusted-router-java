package com.trustedrouter.batches;

/**
 * A job file or its stored body that is not there, cannot be read, is not in its form, or does not hold
 * together (a seed that does not give its public key, among others). With the reason {@code too_large} nothing is wrong
 * with the file: its values take more memory than they may in this process.
 */
public final class SealedJobFileException extends SealedBatchException {
    private static final long serialVersionUID = 1L;

    /** Serialized path. */
    private final String path;

    /**
     * Creates a SealedJobFileException.
     *
     * @param message what happened, in plain words
     * @param reason the short stable word for it
     * @param path the file that it is about, or null
     */
    public SealedJobFileException(String message, String reason, String path) {
        super(message, reason, 0, null);
        this.path = path;
    }

    /**
     * The file that the error is about.
     *
     * @return its path, or null
     */
    public String getPath() {
        return path;
    }
}
