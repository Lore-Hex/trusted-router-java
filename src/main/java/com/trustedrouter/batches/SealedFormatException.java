package com.trustedrouter.batches;

/** Bytes that are not in their form, or a value that a format cannot hold. */
public class SealedFormatException extends SealedBatchException {
    private static final long serialVersionUID = 1L;

    /** Serialized detail. */
    private final String detail;
    /** Serialized index. */
    private final Integer index;

    /**
     * Creates a SealedFormatException.
     *
     * @param reason the short stable word for the rule
     * @param detail what the rule was about, or an empty text
     * @param index the position of the request or answer concerned, or null
     */
    public SealedFormatException(String reason, String detail, Integer index) {
        this(reason, detail, index, "", null);
    }

    /**
     * Creates a SealedFormatException that also reports on the batch that the job replaces.
     *
     * @param reason the short stable word for the rule
     * @param detail what the rule was about, or an empty text
     * @param index the position of the request or answer concerned, or null
     * @param more a text that the message ends with
     * @param replaced what was found of the batch that the job replaces, or null
     */
    public SealedFormatException(String reason, String detail, Integer index, String more,
                                 ReplacedBatch replaced) {
        super((detail.isEmpty() ? reason : reason + ": " + detail) + more, reason, 0, replaced);
        this.detail = detail;
        this.index = index;
    }

    /**
     * What the rule was about, in plain words.
     *
     * @return the detail, which can be empty
     */
    public String getDetail() {
        return detail;
    }

    /**
     * The position of the request or answer concerned, from 0.
     *
     * @return the index, or null when there is none
     */
    public Integer getIndex() {
        return index;
    }
}
