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
    /** Serialized flag: the answer about the batch was not looked at. */
    private final boolean answerTooLarge;

    /**
     * Creates a ReplacedBatch.
     *
     * @param batchId the id of the batch that is replaced
     * @param jobFile its job file, as {@code replaces} named it
     * @param accepted whether something that its epoch signed was found
     * @param jobFileFound whether its job file is still there
     * @param evidence what was found, or null
     * @param answerTooLarge whether the answer about it was too large to be looked at
     */
    public ReplacedBatch(String batchId, String jobFile, boolean accepted, boolean jobFileFound,
                         String evidence, boolean answerTooLarge) {
        this.batchId = batchId;
        this.jobFile = jobFile;
        this.accepted = accepted;
        this.jobFileFound = jobFileFound;
        this.evidence = evidence;
        this.answerTooLarge = answerTooLarge;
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
     * Whether its job file is still there. To open that batch's answers takes the file, and its result key as well if
     * that was kept elsewhere.
     *
     * @return true when the file was found and holds that batch, and also when a file is there that takes more memory
     *     than this process may use for it, so that it was not looked at
     */
    public boolean isJobFileFound() { return jobFileFound; }

    /**
     * What was found: {@code receipt}, {@code summary} or {@code answer}.
     *
     * @return the kind of evidence, or null when there was none
     */
    public String getEvidence() { return evidence; }

    /**
     * Whether the gateway's answer about that batch was over a limit of this library, so that nothing in it was looked
     * at. That says nothing about whether the batch was accepted. {@link SealedBatchJob} has the limits, and says when
     * more memory helps: refresh the job again then.
     *
     * @return true when the last answer about it was too large
     */
    public boolean isAnswerTooLarge() { return answerTooLarge; }

    @Override
    public String toString() {
        return "ReplacedBatch{batchId=" + batchId + ", jobFile=" + jobFile + ", accepted=" + accepted
                + ", jobFileFound=" + jobFileFound + ", evidence=" + evidence + ", answerTooLarge=" + answerTooLarge + '}';
    }
}
