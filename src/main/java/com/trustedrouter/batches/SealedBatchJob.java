package com.trustedrouter.batches;

import com.trustedrouter.internal.batches.OpenBatch;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

/**
 * A sealed batch, by its job file. {@link Batches#create(NewSealedBatch)} and {@link Batches#open(Path)} give it.
 *
 * <p>The calls that can throw read the job file again, and they keep to this batch: when the file holds
 * another one by now, the call ends with {@link SealedJobFileException}. Interrupting the thread ends a call
 * that is using the network, with {@link com.trustedrouter.errors.InternalException} and the status 499, and
 * nothing more is sent for it after that. A result key of yours that it is waiting for runs until it returns.
 *
 * <p>The answer to a read is held in memory while it is checked, and that of a finished job has all its answers. It may
 * be as large as an eighth of the memory that this Java process may use, and 2 GiB at most. It may have 1,000,000
 * values in 1,000 nested levels, and by a cautious estimate those may take a quarter of that memory. An answer over one
 * of these limits ends the call with {@link SealedFormatException} and the reason {@code too_large}. More memory ({@code
 * -Xmx}) raises the size, up to 2 GiB with 16 GiB of memory, and what the values may take, but neither their number nor
 * their levels. Where you expect large answers, make smaller batches.
 *
 * <p>A job file that is opened may take a sixteenth of that memory with its values, by the same estimate. Nearly all of
 * them are your names for the requests. {@link SealedJobFileException} with the reason {@code too_large} says that it takes
 * more, and nothing else about the file: keep it, and open it in a process with more memory. In every process it may be 64
 * MiB long. As long as the batch has no receipt, 8 KiB of that have to be left for what becomes of it. A longer file is
 * {@code job_file_invalid}.
 *
 * <p>The limits are meant for 128 MiB of memory or more. With less, a call can end in an {@link OutOfMemoryError}. They
 * leave room for the library's own work on one read. What your program holds at that time, such as many results at once or
 * the answers to other reads, comes on top.
 */
public final class SealedBatchJob {
    static final Duration READ_TIMEOUT = Duration.ofSeconds(60);

    private final OpenBatch opened;

    SealedBatchJob(OpenBatch opened) {
        this.opened = opened;
    }

    /**
     * The batch id.
     *
     * @return the id
     */
    public String getId() { return opened.id(); }

    /**
     * The job file, as it was named when the job was made or opened.
     *
     * @return the path
     */
    public Path getJobFile() { return opened.jobFile(); }

    /**
     * The suite that the requests are sealed with.
     *
     * @return the suite's name
     */
    public String getSuite() { return opened.suite(); }

    /**
     * The suite that the answers are sealed with.
     *
     * @return the suite's name
     */
    public String getResultSuite() { return opened.resultSuite(); }

    /**
     * What the job file says now. No network.
     *
     * @return the state
     * @throws SealedJobFileException when the file is gone, cannot be read, does not hold together, or holds
     *     another batch
     * @throws IOException only as one of the kinds above
     */
    public SealedBatchState getState() throws IOException { return opened.state(); }

    /**
     * Reads the job, with 60 seconds in which a further read may start: see {@link #refresh(Duration)}.
     *
     * @return what the read found
     * @throws SealedBatchReadException when no usable answer came
     * @throws SealedFormatException when the answer does not have its form, or its summary fails a check
     * @throws SealedJobFileException when the job file cannot be read, or does not hold this batch any more
     * @throws IOException when the system cannot write the job file, or the call was ended
     */
    public SealedBatchStatus refresh() throws IOException { return refresh(READ_TIMEOUT); }

    /**
     * Reads the job. While it runs, the status and the counts are the gateway's word, unsigned and
     * unchecked, and its receipt is checked. Once it has ended, its signed summary alone is, and the
     * status is that summary's. Whether the answers are all there, and verify, is for {@link #results}.
     *
     * @param timeout the time within which a further read may start. It holds back no first one, and cuts none
     *     short
     * @return what the read found
     * @throws SealedBatchReadException when no usable answer came
     * @throws SealedFormatException when the answer does not have its form, or its summary fails a check
     * @throws SealedJobFileException when the job file cannot be read, or does not hold this batch any more
     * @throws IOException when the system cannot write the job file, or the call was ended
     */
    public SealedBatchStatus refresh(Duration timeout) throws IOException { return opened.refresh(timeout); }

    /**
     * Reads the job until it has ended, and gives that status. ({@code Object} has the name {@code wait}.)
     * A job that ended as {@code expired} or {@code failed} is given like one that {@code completed}: what
     * became of each request is in its answer. The pause between two reads starts at two seconds and grows to 60
     * seconds. A hint of the server can lengthen one pause, up to that same maximum. If a pause would end after
     * the time, the call ends immediately. For a job made with {@code replaces}, the batch that it replaces is
     * read as well.
     *
     * <p>A Pool order runs for at most its {@code finish_within} and 25 hours, counted from the create. The
     * summary normally comes right after the order's end, and later if the gateway was interrupted. When
     * the time is over first, call this again on the same job.
     *
     * @param timeout the time within which a further read may start. It holds back no first one, and cuts none
     *     short
     * @return what the last read found
     * @throws SealedBatchReadException with the outcome {@code TIMEOUT} when the job had not ended in time,
     *     or when a read had no usable answer
     * @throws SealedFormatException when an answer does not have its form, or its summary fails a check
     * @throws SealedJobFileException when the job file cannot be read, or does not hold this batch any more
     * @throws IOException when the system cannot write the job file, or the call was ended
     */
    public SealedBatchStatus await(Duration timeout) throws IOException { return opened.awaitEnd(timeout); }

    /**
     * Reads the answers of the finished job, with 60 seconds in which a further read may start: see
     * {@link #results(Duration)}.
     *
     * @return the answers in the order of the requests
     * @throws SealedBatchReadException when the job has not ended, or no usable answer came
     * @throws SealedCheckException when the summary, the set of answers or a signature fails its check
     * @throws SealedJobFileException when the job file cannot be read, or does not hold this batch any more
     * @throws IOException when the system cannot write the job file, or the call was ended
     */
    public SealedBatchResults results() throws IOException { return results(READ_TIMEOUT); }

    /**
     * Reads every answer of the finished job. The signed summary and the whole set of answers have passed
     * their checks when this returns. Each answer is opened when it is handed out: {@link
     * SealedBatchResults} says what happens when one does not open.
     *
     * @param timeout the time within which a further read may start. It holds back no first one, and cuts none
     *     short
     * @return the answers in the order of the requests
     * @throws SealedBatchReadException when the job has not ended, or no usable answer came
     * @throws SealedCheckException when the summary, the set of answers or a signature fails its check
     * @throws SealedJobFileException when the job file cannot be read, or does not hold this batch any more
     * @throws IOException when the system cannot write the job file, or the call was ended
     */
    public SealedBatchResults results(Duration timeout) throws IOException { return opened.results(timeout); }

    /**
     * Checks, without the network, the answer to a read of the finished job that you saved as it came: the
     * signed summary, one answer for every request, and each answer's signature. Nothing is opened. A saved
     * answer has the limits of any other.
     *
     * @param saved the answer's bytes
     * @return the signed summary
     * @throws SealedFormatException when the bytes do not have their form or are over a limit, or a check
     *     refuses them
     * @throws SealedJobFileException when the job file cannot be read, or does not hold this batch any more
     * @throws IOException only as one of the kinds above
     */
    public SealedBatchSummary verify(byte[] saved) throws IOException { return opened.verify(saved); }

    @Override
    public String toString() {
        return "SealedBatchJob{id=" + getId() + ", jobFile=" + getJobFile() + '}';
    }
}
