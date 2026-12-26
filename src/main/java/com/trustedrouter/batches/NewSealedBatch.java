package com.trustedrouter.batches;

import com.trustedrouter.batches.Batches.ExternalResultKey;
import java.nio.file.Path;
import java.time.Duration;

/** A new sealed batch. {@link Batches#create(NewSealedBatch)} makes it. */
public final class NewSealedBatch {
    static final Duration CREATE_TIMEOUT = Duration.ofMinutes(5);

    final String endpoint;
    final String model;
    final Iterable<BatchRequest> requests;
    final Path jobFile;
    final BatchPool pool;
    final boolean keepCustomIds;
    final Path replaces;
    final ExternalResultKey resultKey;
    final Duration timeout;

    private NewSealedBatch(Builder builder) {
        if (builder.endpoint == null || builder.model == null || builder.requests == null || builder.jobFile == null) {
            throw new IllegalStateException("endpoint, model, requests and jobFile are required");
        }
        endpoint = builder.endpoint;
        model = builder.model;
        requests = builder.requests;
        jobFile = builder.jobFile;
        pool = builder.pool;
        keepCustomIds = builder.keepCustomIds;
        replaces = builder.replaces;
        resultKey = builder.resultKey;
        timeout = builder.timeout;
    }

    /**
     * Creates a builder for a new sealed batch.
     *
     * @return a new builder
     */
    public static Builder builder() { return new Builder(); }

    /** Builds a new sealed batch. */
    public static final class Builder {
        private String endpoint;
        private String model;
        private Iterable<BatchRequest> requests;
        private Path jobFile;
        private BatchPool pool;
        private boolean keepCustomIds = true;
        private Path replaces;
        private ExternalResultKey resultKey;
        private Duration timeout = CREATE_TIMEOUT;

        private Builder() {}

        /**
         * The endpoint that every request is for.
         *
         * @param value {@code /v1/chat/completions}, say
         * @return this builder
         */
        public Builder endpoint(String value) { endpoint = value; return this; }

        /**
         * The model of the batch. In a Pool order it is a grade.
         *
         * @param value the model
         * @return this builder
         */
        public Builder model(String value) { model = value; return this; }

        /**
         * The requests, from 1 to 50,000. The create goes through them once, when everything that comes before
         * them holds.
         *
         * @param value the requests, which can be made while they are gone through
         * @return this builder
         */
        public Builder requests(Iterable<BatchRequest> value) { requests = value; return this; }

        /**
         * Where the job file goes. Nothing may be there yet, nor at the same name with {@code .body} in place of
         * {@code .json}, and the folder has to be there.
         *
         * @param value a path of the default file system that ends with the file's name
         * @return this builder
         */
        public Builder jobFile(Path value) { jobFile = value; return this; }

        /**
         * Makes the batch an order in the Pool, with a grade as its model.
         *
         * @param value the terms, or null for a batch that is no Pool order
         * @return this builder
         */
        public Builder pool(BatchPool value) { pool = value; return this; }

        /**
         * Whether the job file keeps the list of your names for the requests. It does unless you say otherwise.
         *
         * @param value false to leave them out
         * @return this builder
         */
        public Builder keepCustomIds(boolean value) { keepCustomIds = value; return this; }

        /**
         * Names the job file of a batch whose requests these are, sealed again on your word: a second batch may
         * then run and be charged beside the first.
         *
         * @param value the job file of a batch that is not known to be accepted, or null
         * @return this builder
         */
        public Builder replaces(Path value) { replaces = value; return this; }

        /**
         * Seals the answers to a key of your own. Without one the library makes a key, and the job file holds it.
         *
         * @param value the result key, or null
         * @return this builder
         */
        public Builder resultKey(ExternalResultKey value) { resultKey = value; return this; }

        /**
         * How long the create may be sent again while its outcome is not known: 300 seconds unless you say
         * otherwise.
         *
         * @param value the time from the first send within which another one may start. The first one is always
         *     made, and one that is under way is not cut short
         * @return this builder
         */
        public Builder timeout(Duration value) { timeout = value; return this; }

        /**
         * Builds the batch. Nothing is read, checked or sent yet.
         *
         * @return the batch
         * @throws IllegalStateException when the endpoint, the model, the requests or the job file are missing
         */
        public NewSealedBatch build() { return new NewSealedBatch(this); }
    }
}
