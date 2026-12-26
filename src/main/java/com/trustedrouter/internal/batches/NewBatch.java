package com.trustedrouter.internal.batches;

import com.google.gson.JsonObject;
import com.trustedrouter.batches.Batches.ExternalResultKey;
import java.nio.file.Path;
import java.time.Duration;

/** A new sealed batch, as the caller gave it. Internal class with no compatibility guarantees. */
public final class NewBatch {
    final Path jobFile;
    final String endpoint;
    final String model;
    /** They are gone through once, and only when everything before them holds. */
    final Iterable<RequestItem> requests;
    /** The terms of a Pool order, or null. */
    final JsonObject pool;
    final boolean keepCustomIds;
    /** The job file of the batch whose requests these are, or null. */
    final Path replaces;
    /** Null when the library makes the result key. */
    final ExternalResultKey resultKey;
    final Duration timeout;

    /**
     * A new sealed batch.
     *
     * @param jobFile where its job file goes
     * @param endpoint the endpoint
     * @param model the model
     * @param requests the requests
     * @param pool the terms of a Pool order, or null
     * @param keepCustomIds whether the job file keeps the caller's names for the requests
     * @param replaces the job file of the batch whose requests these are, or null
     * @param resultKey the result key when it is kept elsewhere, or null
     * @param timeout the time from the first send within which another one may start
     */
    public NewBatch(Path jobFile, String endpoint, String model, Iterable<RequestItem> requests, JsonObject pool,
                    boolean keepCustomIds, Path replaces, ExternalResultKey resultKey, Duration timeout) {
        this.jobFile = jobFile;
        this.endpoint = endpoint;
        this.model = model;
        this.requests = requests;
        this.pool = pool;
        this.keepCustomIds = keepCustomIds;
        this.replaces = replaces;
        this.resultKey = resultKey;
        this.timeout = timeout;
    }
}
