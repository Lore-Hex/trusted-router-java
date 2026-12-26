package com.trustedrouter.batches;

import com.trustedrouter.internal.batches.BatchRuntime;
import java.io.IOException;
import java.nio.file.Path;

/** Batches of requests. */
public final class Batches {
    /**
     * A result key whose private half is kept elsewhere, in a hardware key store say. The job file then
     * keeps its name and its public half only.
     */
    public interface ExternalResultKey {
        /**
         * The key's suite.
         *
         * @return {@code x25519-hkdf-sha256-aes-256-gcm}
         */
        String getSuite();

        /**
         * The public half, which goes to the gateway in the batch's header.
         *
         * @return the raw bytes, 32 for X25519
         */
        byte[] getPublicKey();

        /**
         * What the job file calls the key. It is not secret.
         *
         * @return a name of your own
         */
        String getName();

        /**
         * The KEM's shared secret for an encapsulation.
         *
         * @param enc the encapsulated key
         * @return 32 bytes
         * @throws IOException when the key cannot be used. It goes to the caller of the library as it is
         */
        byte[] decapsulate(byte[] enc) throws IOException;
    }

    private final BatchRuntime runtime;

    /**
     * Creates a Batches. {@code client.batches()} gives it.
     *
     * @param runtime the client's own runtime
     */
    public Batches(BatchRuntime runtime) {
        this.runtime = runtime;
    }

    /**
     * Opens a job file, which is checked to hold together. No network.
     *
     * @param jobFile the job file
     * @return the job
     * @throws SealedJobFileException when there is no such file, or it does not hold together
     * @throws SealedCryptoUnavailableException when this platform lacks what the job needs
     * @throws IOException when the system cannot read it
     */
    public SealedBatchJob open(Path jobFile) throws IOException {
        return open(jobFile, null);
    }

    /**
     * Opens a job file whose result key is kept elsewhere. No network.
     *
     * @param jobFile the job file
     * @param resultKey the result key, or null when the job file has it
     * @return the job
     * @throws SealedJobFileException when there is no such file, or it does not hold together
     * @throws SealedCryptoUnavailableException when this platform lacks what the job needs
     * @throws IOException when the system cannot read it
     */
    public SealedBatchJob open(Path jobFile, ExternalResultKey resultKey) throws IOException {
        return new SealedBatchJob(runtime.open(jobFile, resultKey));
    }
}
