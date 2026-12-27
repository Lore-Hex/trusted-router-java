package com.trustedrouter.batches;

import com.google.gson.JsonElement;

/** What a read of a job found. */
public final class SealedBatchStatus {
    private final String id;
    private final SealedBatchState state;
    private final String status;
    private final JsonElement requestCounts;
    private final SealedBatchSummary summary;
    private final boolean receiptVerified;
    private final ReplacedBatch replaced;
    private final Double retryAfterSeconds;

    /**
     * Creates a SealedBatchStatus.
     *
     * @param id the batch id
     * @param state what the job file says after the read
     * @param status how the job stands, or null
     * @param requestCounts the counts as the gateway gave them, or null
     * @param summary the signed summary of a job that has ended, or null
     * @param receiptVerified whether the read carried a receipt that verified
     * @param replaced what was found of the batch that the job replaces, or null
     * @param retryAfterSeconds the server's hint for the next read, or null
     */
    public SealedBatchStatus(String id, SealedBatchState state, String status, JsonElement requestCounts,
                             SealedBatchSummary summary, boolean receiptVerified, ReplacedBatch replaced,
                             Double retryAfterSeconds) {
        this.id = id;
        this.state = state;
        this.status = status;
        this.requestCounts = requestCounts;
        this.summary = summary;
        this.receiptVerified = receiptVerified;
        this.replaced = replaced;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /**
     * The batch id.
     *
     * @return the id
     */
    public String getId() { return id; }

    /**
     * What the job file says after this read.
     *
     * @return the state
     */
    public SealedBatchState getState() { return state; }

    /**
     * The signed summary's status once the job has ended. Before that it is the gateway's word, which
     * nothing signs.
     *
     * @return the status, or null when the gateway gave none
     */
    public String getStatus() { return status; }

    /**
     * Whether the job has ended, and its signed summary verified.
     *
     * @return true once it has ended
     */
    public boolean isEnded() { return summary != null; }

    /**
     * The gateway's word as it gave it: not signed, and unchecked.
     *
     * @return the counts, or null when there are none, or when what is under their name is longer than 4 KiB as JSON
     *     in ASCII, in which every other character is an escape
     */
    public JsonElement getRequestCounts() { return requestCounts; }

    /**
     * What the epoch signed about a job that has ended.
     *
     * @return the summary, or null while the job runs
     */
    public SealedBatchSummary getSummary() { return summary; }

    /**
     * Whether this read of a running job carried a receipt that verified. It is false for a job that has
     * ended, of which the signed summary alone is checked.
     *
     * @return true when a receipt verified
     */
    public boolean isReceiptVerified() { return receiptVerified; }

    /**
     * For a job made with {@code replaces}: what was found of the batch that it replaces.
     *
     * @return the report, or null
     */
    public ReplacedBatch getReplaced() { return replaced; }

    /**
     * The server's hint for the next read.
     *
     * @return seconds, or null when there is none
     */
    public Double getRetryAfterSeconds() { return retryAfterSeconds; }

    /** Leaves out what nothing signs. */
    @Override
    public String toString() {
        return "SealedBatchStatus{id=" + id + ", state=" + state + ", receiptVerified=" + receiptVerified
                + ", summary=" + summary + ", replaced=" + replaced + '}';
    }
}
