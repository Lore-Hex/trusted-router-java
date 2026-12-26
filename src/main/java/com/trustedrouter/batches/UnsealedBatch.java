package com.trustedrouter.batches;

/** A new batch that is not sealed. {@link Batches#createUnsealed(UnsealedBatch)} makes it. */
public final class UnsealedBatch {
    final String endpoint;
    final String model;
    final Iterable<BatchRequest> requests;
    final BatchPool pool;

    private UnsealedBatch(Builder builder) {
        if (builder.endpoint == null || builder.model == null || builder.requests == null) {
            throw new IllegalStateException("endpoint, model and requests are required");
        }
        endpoint = builder.endpoint;
        model = builder.model;
        requests = builder.requests;
        pool = builder.pool;
    }

    /**
     * Creates a builder for a new batch that is not sealed.
     *
     * @return a new builder
     */
    public static Builder builder() { return new Builder(); }

    /** Builds a new batch that is not sealed. */
    public static final class Builder {
        private String endpoint;
        private String model;
        private Iterable<BatchRequest> requests;
        private BatchPool pool;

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
         * The requests.
         *
         * @param value the requests, which can be made while they are gone through
         * @return this builder
         */
        public Builder requests(Iterable<BatchRequest> value) { requests = value; return this; }

        /**
         * Makes the batch an order in the Pool. The terms go to the gateway as you give them, for it to judge.
         *
         * @param value the terms, or null for a batch that is no Pool order
         * @return this builder
         */
        public Builder pool(BatchPool value) { pool = value; return this; }

        /**
         * Builds the batch. Nothing is checked or sent yet.
         *
         * @return the batch
         * @throws IllegalStateException when the endpoint, the model or the requests are missing
         */
        public UnsealedBatch build() { return new UnsealedBatch(this); }
    }
}
