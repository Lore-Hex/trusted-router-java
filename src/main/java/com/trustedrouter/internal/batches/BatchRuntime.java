package com.trustedrouter.internal.batches;

import com.google.gson.JsonObject;
import com.trustedrouter.batches.Batches.ExternalResultKey;
import com.trustedrouter.errors.TrustedRouterException;
import com.trustedrouter.internal.Transport;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

/**
 * What {@code com.trustedrouter.batches} does for one client. Internal class with no compatibility guarantees.
 */
public final class BatchRuntime {
    private final Machine machine;
    private final JobFolder folder;
    private final JobReader reader;
    final JobCreator creator;
    private final PlainBatches plain;

    /**
     * Creates a BatchRuntime.
     *
     * @param transport the client's own transport
     */
    public BatchRuntime(Transport transport) {
        this(Machine.REAL, new LiveGateway(transport.singleSender()), ProductionChecker.OF_THIS_PROCESS,
                new PlainBatches(transport));
    }

    private BatchRuntime(Machine machine, Gateway gateway, RecipientChecker checker, PlainBatches plain) {
        this.machine = machine;
        this.folder = new JobFolder(machine.disk());
        this.reader = new JobReader(machine, gateway, folder);
        this.creator = new JobCreator(machine, gateway, checker, folder, reader);
        this.plain = plain;
    }

    /**
     * A runtime that goes by another checker than production's, and by another machine and gateway. It is for tests
     * of this package, and nothing outside the package can call it. It has no batches that are not sealed.
     */
    static BatchRuntime withoutProductionTrust(Machine machine, Gateway gateway, RecipientChecker checker) {
        return new BatchRuntime(machine, gateway, checker, null);
    }

    /**
     * Makes a sealed batch.
     *
     * @param batch the batch
     * @return the job, whose create was accepted
     * @throws IOException when it was not, or nothing was sent
     */
    public OpenBatch create(NewBatch batch) throws IOException {
        Duration allowed = CallTime.checked(batch.timeout);
        CryptoSupport.require();
        machine.requireRunning();
        JobPlace place = JobPlace.of(batch.jobFile);
        JobPlace replaces = batch.replaces == null ? null : JobPlace.ofJob(batch.replaces);
        JobFile created = creator.create(place, replaces, batch, allowed);
        return opened(batch.jobFile, place, created, batch.resultKey);
    }

    /**
     * Sends the stored create of a sealed batch again.
     *
     * @param jobFile the job file
     * @param external the result key when it is kept elsewhere, or null
     * @param timeout the time from the first send within which another one may start
     * @return the job, which is accepted
     * @throws IOException when it is not known to be accepted
     */
    public OpenBatch create(Path jobFile, ExternalResultKey external, Duration timeout) throws IOException {
        Duration allowed = CallTime.checked(timeout);
        CryptoSupport.require();
        machine.requireRunning();
        JobPlace place = JobPlace.ofJob(jobFile);
        return opened(jobFile, place, creator.resend(place, external, allowed), external);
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
        return new OpenBatch(machine, folder, reader, jobFile, place, folder.files.read(place), external);
    }

    /**
     * Makes a batch that is not sealed.
     *
     * @param endpoint the endpoint
     * @param model the model
     * @param requests the requests
     * @param pool the terms of a Pool order, or null
     * @return the batch object
     * @throws TrustedRouterException when the gateway did not take it, or no answer came
     */
    public JsonObject createUnsealed(String endpoint, String model, Iterable<RequestItem> requests, JsonObject pool)
            throws TrustedRouterException {
        return plain.create(endpoint, model, requests, pool);
    }

    /**
     * Reads a batch that is not sealed.
     *
     * @param batchId its id
     * @return the batch object
     * @throws TrustedRouterException when the gateway did not give it, or no answer came
     */
    public JsonObject retrieveUnsealed(String batchId) throws TrustedRouterException {
        return plain.retrieve(batchId);
    }

    /** The job that a create left, from its file. */
    private OpenBatch opened(Path jobFile, JobPlace place, JobFile created, ExternalResultKey external)
            throws IOException {
        JobFile job = folder.files.read(place, created.view.batchId);
        return new OpenBatch(machine, folder, reader, jobFile, place, job, external);
    }
}
