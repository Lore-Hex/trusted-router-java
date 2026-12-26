package com.trustedrouter.batches;

import com.trustedrouter.batches.Batches.ExternalResultKey;
import java.nio.file.Path;
import java.time.Duration;

/** A sealed batch whose create has no known outcome yet. {@link Batches#create(StoredSealedBatch)} sends it again. */
public final class StoredSealedBatch {
    final Path jobFile;
    final ExternalResultKey resultKey;
    final Duration timeout;

    private StoredSealedBatch(Builder builder) {
        if (builder.jobFile == null) { throw new IllegalStateException("jobFile is required"); }
        jobFile = builder.jobFile;
        resultKey = builder.resultKey;
        timeout = builder.timeout;
    }

    /**
     * Creates a builder for a stored batch.
     *
     * @return a new builder
     */
    public static Builder builder() { return new Builder(); }

    /** Builds a stored batch. */
    public static final class Builder {
        private Path jobFile;
        private ExternalResultKey resultKey;
        private Duration timeout = NewSealedBatch.CREATE_TIMEOUT;

        private Builder() {}

        /**
         * The job file. The stored body is beside it.
         *
         * @param value the path
         * @return this builder
         */
        public Builder jobFile(Path value) { jobFile = value; return this; }

        /**
         * The result key of a batch that was sealed to one of your own.
         *
         * @param value the result key, or null when the job file has it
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
         * Builds the stored batch. Nothing is read or sent yet.
         *
         * @return the stored batch
         * @throws IllegalStateException when the job file is missing
         */
        public StoredSealedBatch build() { return new StoredSealedBatch(this); }
    }
}
