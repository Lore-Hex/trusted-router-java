package com.trustedrouter.batches;

/** The tokens and the cost of a sealed batch, as its epoch signed them. */
public final class SealedBatchUsage {
    private final long promptTokens;
    private final long completionTokens;
    private final long costMicrodollars;
    private final boolean byok;

    /**
     * Creates a SealedBatchUsage.
     *
     * @param promptTokens the tokens of the requests
     * @param completionTokens the tokens of the answers
     * @param costMicrodollars the cost in millionths of a dollar
     * @param byok whether the batch ran with a provider key of the account's own
     */
    public SealedBatchUsage(long promptTokens, long completionTokens, long costMicrodollars, boolean byok) {
        this.promptTokens = promptTokens;
        this.completionTokens = completionTokens;
        this.costMicrodollars = costMicrodollars;
        this.byok = byok;
    }

    /**
     * The tokens of the requests.
     *
     * @return the number of tokens
     */
    public long getPromptTokens() { return promptTokens; }

    /**
     * The tokens of the answers.
     *
     * @return the number of tokens
     */
    public long getCompletionTokens() { return completionTokens; }

    /**
     * The cost in millionths of a dollar.
     *
     * @return the cost
     */
    public long getCostMicrodollars() { return costMicrodollars; }

    /**
     * Whether the batch ran with a provider key of the account's own.
     *
     * @return true for such a batch
     */
    public boolean isByok() { return byok; }

    @Override
    public String toString() {
        return "SealedBatchUsage{promptTokens=" + promptTokens + ", completionTokens=" + completionTokens
                + ", costMicrodollars=" + costMicrodollars + ", byok=" + byok + '}';
    }
}
