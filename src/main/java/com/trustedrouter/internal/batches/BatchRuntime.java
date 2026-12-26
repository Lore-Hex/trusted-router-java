package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.Batches.ExternalResultKey;
import com.trustedrouter.internal.Transport;
import java.io.IOException;
import java.nio.file.Path;

/**
 * What {@code com.trustedrouter.batches} does with sealed batches, for one client. Internal class with no
 * compatibility guarantees.
 */
public final class BatchRuntime {
    private final Machine machine;
    private final JobFolder folder;
    private final JobReader reader;

    /**
     * Creates a BatchRuntime.
     *
     * @param transport the client's own transport
     */
    public BatchRuntime(Transport transport) {
        this(Machine.REAL, new LiveGateway(transport.singleSender()));
    }

    /** With another machine or another gateway, for a test. */
    BatchRuntime(Machine machine, Gateway gateway) {
        this.machine = machine;
        this.folder = new JobFolder(machine.disk());
        this.reader = new JobReader(machine, gateway, folder);
    }

    /**
     * Opens a job file, which is checked to hold together. No network.
     *
     * @param jobFile the job file
     * @param external the result key when it is kept elsewhere, or null
     * @return the job
     * @throws IOException when the file cannot be read, or does not hold together
     */
    public OpenBatch open(Path jobFile, ExternalResultKey external) throws IOException {
        CryptoSupport.require();
        JobPlace place = JobPlace.ofJob(jobFile);
        return opened(jobFile, place, folder.files.read(place), external);
    }

    private OpenBatch opened(Path given, JobPlace place, JobFile job, ExternalResultKey external) {
        return new OpenBatch(machine, folder, reader, given, place, job, external);
    }
}
