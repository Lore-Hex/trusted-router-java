package com.trustedrouter.batches;

/** What a job file says of its batch. It changes only for something that the batch's epoch has signed. */
public enum SealedBatchState {
    /** The requests are sealed, and the file holds nothing that shows more. The batch may exist. */
    SEALED("sealed"),
    /** Something that the epoch signed has shown that the batch was accepted: its receipt, as a rule. */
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
