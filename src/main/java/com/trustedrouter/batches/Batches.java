package com.trustedrouter.batches;

import com.google.gson.JsonObject;
import com.trustedrouter.errors.TrustedRouterException;
import com.trustedrouter.internal.batches.BatchRuntime;
import com.trustedrouter.internal.batches.NewBatch;
import com.trustedrouter.internal.batches.RequestItem;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Iterator;

/**
 * Batches of requests. {@code client.batches()} gives the calls. {@link #create(NewSealedBatch)} makes a <b>sealed</b>
 * batch, which this library encrypts, request by request, on your machine.
 *
 * <p>Before it seals, the library checks the gateway's sealing key: when the key's attestation token was minted, an
 * enclave held the key's private half, and it was running an image on the signed custody list. Each answer comes back
 * signed by the key's epoch and sealed to a result key that stays with you. What each call checks is in its own
 * comment.
 *
 * <p><b>The job file is the job.</b> {@code create} writes it, and the sealed body beside it, before it sends the
 * batch. For a result key that the library made it holds the key's private seed in the clear: whoever has the file can
 * read the answers, and without it nobody can. On Linux and macOS the library makes both files readable by their owner
 * only. Windows and some file systems do not keep that mode, so keep them there in a folder that only you can read. Let
 * one program at a time work on a job file: nothing locks it for the others.
 *
 * <p>An interrupted write or a failed cleanup can leave temporary files in the job's folder, even if the job file never
 * got its name, and also when the call went well. When you clear the seed, look for every file like {@code
 * .orders-2026-12.sealed.json.<hex>.tmp}: each can hold all that the job file holds, the seed too.
 *
 * <p>Making a new sealed batch needs one more library in the application, {@code dev.sigstore:sigstore-java:2.4.0}, for
 * the signature of the custody list. Everything else works without it. On Android a new sealed batch cannot be made for
 * now, since the library fetches the evidence for the sealing key with the certificate authorities of the Java
 * runtime's own file alone, which Android does not have; opening a job file, following its job and reading its answers
 * work there where the platform has X25519 and Ed25519.
 *
 * <p>Sealed batches cover the gateway's four batch endpoints, and sealed Pool orders all of them but {@code
 * /v1/embeddings}. Save finished results before the time for reading ends: it is 28 days from the signed summary's
 * {@link SealedBatchSummary#getEndedAt()}, or 25 for a Pool order.
 *
 * <p>An <b>unsealed</b> batch ({@link #createUnsealed(UnsealedBatch)}) is encrypted at rest with the cloud's key
 * service, as the plain batch API has it. A batch says which it is in its {@code sealed} member.
 */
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
         * @throws IOException when the key cannot be used. It goes to the caller of the library as it is, unless
         *     that call was ended meanwhile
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
     * Makes a sealed batch.
     *
     * <p>By default, each request goes to a confidential provider. Its body can allow others, in {@code
     * provider.min_privacy}. If it goes to one that is not confidential, that provider sees the request and its
     * answer, and TrustedRouter may be able to see them through its account with that provider.
     *
     * <p>The library gets the sealing key and checks it, seals, writes the job file and the sealed body beside it
     * (its name with {@code .body}), sends the create, checks the signed receipt, marks the job file accepted, and
     * then removes the stored body if it can. If a check of the key fails ({@link
     * SealedBatchException.SealingKeyException}), neither file gets its name, and no batch is sent.
     *
     * <p>After no answer, and after most answers that settle nothing, the create is sent again, the same bytes, if the
     * batch's {@code timeout} allows. When its outcome stays unknown, {@link SealedCreateUncertainException} says that
     * the batch may exist, and the library removes neither file. {@link #create(Path)} then sends the stored body
     * again.
     *
     * <p><b>A Pool order</b> has a grade as its model ({@code professional}, say) and terms, such as a {@code
     * max_price} of {@code "85%"}, a {@code finish_within} of {@code "4h"} and {@code "cancel"} as {@code
     * on_deadline}. For now a sealed order takes a {@code finish_within} from 60 seconds to three days, and not
     * {@code "instant"}. Its {@code on_deadline} has to be given, as {@code "cancel"}: left out, it means
     * {@code "spot"}, which a sealed order cannot have. Its {@code min_privacy} is {@code "confidential"}, or left
     * out. The terms are sent as you give them. Terms without a valid form end the call with {@link
     * SealedFormatException} before anything is sealed or sent. A term that the gateway does not take ends it with
     * {@link SealedCreateException}, whose {@link SealedCreateException#getParam()} names it. The create does not
     * check the credit for the order. If the gateway records a refusal for too little credit, the job ends as
     * {@code failed}. If it first records that the time to place the order is over (one hour from the create, or
     * {@code finish_within} if that is shorter), the job ends as {@code expired}. Neither costs anything.
     *
     * <p><b>{@code replaces}</b> names the job file of a batch whose requests these are, sealed again on your word:
     * a second batch may then run and be charged beside the first. It names only a job that is not known to be
     * accepted.
     *
     * <p>What goes wrong with the batch is a {@link SealedBatchException} of one kind or another. After an error of
     * another family, such as that of a call that was ended or of a job file that could not be written, the batch may
     * exist if an attempt was made before it: keep the files that are there, and go on with {@link #create(Path)}.
     *
     * @param batch the batch
     * @return the job, whose create was accepted
     * @throws SealedBatchException.SealingKeyException when the sealing key could not be got, or fails a check
     * @throws SealedFormatException when the batch does not have its form, or does not fit in one create
     * @throws SealedJobFileException when one of the two names is taken, or a file is not what was written, or the job
     *     file would be longer or take more memory than it may
     * @throws SealedCreateException when the create did not end accepted
     * @throws SealedCryptoUnavailableException when this platform lacks what sealing needs
     * @throws IOException when the system cannot write the files, or the call was ended
     */
    public SealedBatchJob create(NewSealedBatch batch) throws IOException {
        return new SealedBatchJob(runtime.create(new NewBatch(batch.jobFile, batch.endpoint, batch.model,
                items(batch.requests), batch.pool == null ? null : batch.pool.toJson(), batch.keepCustomIds, batch.replaces,
                batch.resultKey, batch.timeout)));
    }

    /** The requests as the engine takes them, each made only when it is asked for. */
    private static Iterable<RequestItem> items(Iterable<BatchRequest> requests) {
        return () -> {
            Iterator<BatchRequest> given = requests.iterator();
            return new Iterator<RequestItem>() {
                @Override
                public boolean hasNext() { return given.hasNext(); }

                @Override
                public RequestItem next() {
                    BatchRequest next = given.next();
                    return next == null ? null : next.item;
                }
            };
        };
    }

    /**
     * Sends the stored body of a create again whose outcome is not known, byte for byte, with no new look at the
     * sealing key. The gateway makes one batch of them at most, however often they come. When the stored body is gone,
     * the batch is looked for by its id. A job that is accepted already is given as it is.
     *
     * @param jobFile the job file
     * @return the job, whose create was accepted
     * @throws SealedJobFileException when a file cannot be read or does not hold together, or the body is another
     *     batch's
     * @throws SealedCreateException when the create is not known to be accepted, or the client has another API key
     * @throws SealedCryptoUnavailableException when this platform lacks what the job needs
     * @throws IOException when the system cannot write the files, or the call was ended
     */
    public SealedBatchJob create(Path jobFile) throws IOException {
        return create(StoredSealedBatch.builder().jobFile(jobFile).build());
    }

    /**
     * Sends the stored body of a create again: see {@link #create(Path)}.
     *
     * @param batch the stored batch
     * @return the job, whose create was accepted
     * @throws SealedJobFileException when a file cannot be read or does not hold together, or the body is another
     *     batch's
     * @throws SealedCreateException when the create is not known to be accepted, or the client has another API key
     * @throws SealedCryptoUnavailableException when this platform lacks what the job needs
     * @throws IOException when the system cannot write the files, or the call was ended
     */
    public SealedBatchJob create(StoredSealedBatch batch) throws IOException {
        return new SealedBatchJob(runtime.create(batch.jobFile, batch.resultKey, batch.timeout));
    }

    /**
     * Opens a job file, which is checked to hold together. No network.
     *
     * @param jobFile the job file
     * @return the job
     * @throws SealedJobFileException when there is no such file, or it cannot be read or does not hold together
     * @throws SealedCryptoUnavailableException when this platform lacks what the job needs
     * @throws IOException only as one of the kinds above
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
     * @throws SealedJobFileException when there is no such file, or it cannot be read or does not hold together
     * @throws SealedCryptoUnavailableException when this platform lacks what the job needs
     * @throws IOException only as one of the kinds above
     */
    public SealedBatchJob open(Path jobFile, ExternalResultKey resultKey) throws IOException {
        return new SealedBatchJob(runtime.open(jobFile, resultKey));
    }

    /**
     * Makes a batch that is not sealed: no job file and no seal. The gateway encrypts it at rest with the cloud's
     * key service.
     *
     * <p>The create is sent once. When it ends without an answer that the library can read, also after a status that
     * says that it went well, the batch may have been made all the same: making it again can be charged a second time.
     *
     * @param batch the batch
     * @return the batch object, whose {@code id} {@link #retrieveUnsealed(String)} takes
     * @throws IllegalArgumentException when JSON cannot say the batch, or it does not fit in one create (10 MiB).
     *     Nothing was sent
     * @throws TrustedRouterException when the gateway did not take it, or no answer came that can be read
     */
    public JsonObject createUnsealed(UnsealedBatch batch) throws TrustedRouterException {
        return runtime.createUnsealed(batch.endpoint, batch.model, items(batch.requests),
                batch.pool == null ? null : batch.pool.toJson());
    }

    /**
     * Reads a batch that is not sealed by its id, with its results once it has ended.
     *
     * @param batchId the batch's id
     * @return the batch object
     * @throws IllegalArgumentException when that is no batch id. Nothing was sent
     * @throws TrustedRouterException when the gateway did not give it, or no answer came that can be read
     */
    public JsonObject retrieveUnsealed(String batchId) throws TrustedRouterException {
        return runtime.retrieveUnsealed(batchId);
    }
}
