package com.trustedrouter.batches;

/** What a job file says of its batch. It changes only for something that the batch's epoch has signed. */
public enum SealedBatchState {
    /** The requests are sealed, and no answer that proves anything has come yet. The batch may exist. */
    SEALED("sealed"),
    /** The epoch's receipt, or its signed summary, shows that the batch was accepted. */
    ACCEPTED("accepted"),
    /**
     * A holder of the epoch's key refused the create with its signature. It says nothing about whether the
     * batch exists.
     */
    REFUSED("refused");

    private final String word;

    SealedBatchState(String word) {
        this.word = word;
    }

    /** The word that the job file has. */
    @Override
    public String toString() {
        return word;
    }
}
