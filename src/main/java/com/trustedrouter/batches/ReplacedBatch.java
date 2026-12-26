package com.trustedrouter.batches;

import java.io.Serializable;

/** What a read found of the batch that a job made with {@code replaces} replaces. */
public final class ReplacedBatch implements Serializable {
    private static final long serialVersionUID = 1L;

    /** Serialized batch id. */
    private final String batchId;
    /** Serialized path of the job file. */
    private final String jobFile;
    /** Serialized flag: the batch was accepted. */
    private final boolean accepted;
    /** Serialized flag: the job file is still there. */
    private final boolean jobFileFound;
    /** Serialized evidence. */
    private final String evidence;

    /**
     * Creates a ReplacedBatch.
     *
     * @param batchId the id of the batch that is replaced
     * @param jobFile its job file, as {@code replaces} named it
     * @param accepted whether something that its epoch signed was found
     * @param jobFileFound whether its job file is still there
     * @param evidence what was found, or null
     */
    public ReplacedBatch(String batchId, String jobFile, boolean accepted, boolean jobFileFound,
                         String evidence) {
        this.batchId = batchId;
        this.jobFile = jobFile;
        this.accepted = accepted;
        this.jobFileFound = jobFileFound;
        this.evidence = evidence;
    }

    /**
     * The id of the batch that is replaced.
     *
     * @return the batch id
     */
    public String getBatchId() { return batchId; }

    /**
     * Its job file, as {@code replaces} named it.
     *
     * @return the path
     */
    public String getJobFile() { return jobFile; }

    /**
     * Whether something that its epoch signed was found, so that batch was accepted.
     *
     * @return true once it is known to be accepted
     */
    public boolean isAccepted() { return accepted; }

    /**
     * Whether its job file is still there. It alone opens that batch's answers.
     *
     * @return true when the file was found and holds that batch
     */
    public boolean isJobFileFound() { return jobFileFound; }

    /**
     * What was found: {@code receipt}, {@code summary} or {@code answer}.
     *
     * @return the kind of evidence, or null when there was none
     */
    public String getEvidence() { return evidence; }

    @Override
    public String toString() {
        return "ReplacedBatch{batchId=" + batchId + ", jobFile=" + jobFile + ", accepted=" + accepted
                + ", jobFileFound=" + jobFileFound + ", evidence=" + evidence + '}';
    }
}
