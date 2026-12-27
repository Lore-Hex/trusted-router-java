package com.trustedrouter.batches;

/**
 * One of the checks of a finished job refused what came back.
 *
 * <p>{@link #getCheck()} is its number: 1 the signed summary, 2 one answer for every index, 3 each
 * answer's signature, 4 each answer opens under the result key.
 */
public final class SealedCheckException extends SealedFormatException {
    private static final long serialVersionUID = 1L;

    /** Serialized check. */
    private final int check;

    /**
     * Creates a SealedCheckException.
     *
     * @param check the number of the check, from 1 to 4
     * @param reason the short stable word for the rule
     * @param detail what the rule was about, or an empty text
     * @param index the position of the answer concerned, or null
     */
    public SealedCheckException(int check, String reason, String detail, Integer index) {
        this(check, reason, detail, index, "", null);
    }

    /**
     * Creates a SealedCheckException that also reports on the batch that the job replaces.
     *
     * @param check the number of the check, from 1 to 4
     * @param reason the short stable word for the rule
     * @param detail what the rule was about, or an empty text
     * @param index the position of the answer concerned, or null
     * @param more a text that the message ends with
     * @param replaced what was found of the batch that the job replaces, or null
     */
    public SealedCheckException(int check, String reason, String detail, Integer index, String more,
                                ReplacedBatch replaced) {
        super(reason, detail, index, more, replaced);
        this.check = check;
    }

    /**
     * The number of the check that refused.
     *
     * @return a number from 1 to 4
     */
    public int getCheck() {
        return check;
    }
}
