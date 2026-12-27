package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.Batches.ExternalResultKey;
import com.trustedrouter.batches.SealedBatchResults;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedBatchStatus;
import com.trustedrouter.batches.SealedBatchSummary;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

/**
 * A job file that has been opened. It keeps to its batch: a file that holds another one by now is refused.
 * Internal class with no compatibility guarantees.
 */
public final class OpenBatch {
    private final Machine machine;
    private final JobFolder folder;
    private final JobReader reader;
    private final Path given;
    private final JobPlace place;
    private final BatchView view;
    private final ExternalResultKey external;
    private final JobReader.History history;

    OpenBatch(Machine machine, JobFolder folder, JobReader reader, Path given, JobPlace place, JobFile job,
              ExternalResultKey external) {
        this.machine = machine;
        this.folder = folder;
        this.reader = reader;
        this.given = given;
        this.place = place;
        this.view = job.view;
        this.external = external;
        this.history = new JobReader.History(job.replaces);
    }

    /**
     * The batch id.
     *
     * @return the id
     */
    public String id() { return view.batchId; }

    /**
     * The job file, as the caller spelled it.
     *
     * @return the path
     */
    public Path jobFile() { return given; }

    /**
     * The suite that the requests are sealed with.
     *
     * @return the suite's name
     */
    public String suite() { return view.parsed.suite.wire; }

    /**
     * The suite that the answers are sealed with.
     *
     * @return the suite's name
     */
    public String resultSuite() { return view.parsed.resultSuite.wire; }

    /**
     * What the job file says now.
     *
     * @return the state
     * @throws IOException when the file cannot be read, or holds another batch
     */
    public SealedBatchState state() throws IOException {
        return folder.files.read(place, view.batchId).state;
    }

    /**
     * Reads the job once.
     *
     * @param timeout the time within which a read may start
     * @return what the read found
     * @throws IOException when it found nothing usable
     */
    public SealedBatchStatus refresh(Duration timeout) throws IOException {
        CallTime time = new CallTime(machine, CallTime.checked(timeout));
        machine.requireRunning();
        return reader.refresh(place, folder.files.read(place, view.batchId), time, history);
    }

    /**
     * Reads the job until it has ended.
     *
     * @param timeout the time within which a read may start
     * @return what the last read found
     * @throws IOException when the job had not ended in that time, or a read found nothing usable
     */
    public SealedBatchStatus awaitEnd(Duration timeout) throws IOException {
        CallTime time = new CallTime(machine, CallTime.checked(timeout));
        machine.requireRunning();
        return reader.awaitEnd(place, view.batchId, time, history);
    }

    /**
     * Reads and checks the answers of the finished job.
     *
     * @param timeout the time within which a read may start
     * @return the answers, which are opened as they are handed out
     * @throws IOException when the job has not ended, or a check refused what came
     */
    public SealedBatchResults results(Duration timeout) throws IOException {
        CallTime time = new CallTime(machine, CallTime.checked(timeout));
        machine.requireRunning();
        return reader.results(place, view.batchId, time, external);
    }

    /**
     * Checks a saved answer to a read of the finished job, without the network.
     *
     * @param saved the answer as it came
     * @return the signed summary
     * @throws IOException when a check refused it
     */
    public SealedBatchSummary verify(byte[] saved) throws IOException {
        return reader.verify(place, view.batchId, saved);
    }
}
