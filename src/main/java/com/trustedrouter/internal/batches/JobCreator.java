package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.Batches.ExternalResultKey;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import com.trustedrouter.batches.SealedFormatException;
import com.trustedrouter.batches.SealedJobFileException;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Makes a sealed batch: checks the sealing key, seals, puts the stored body and the job file in place, and only
 * then sends. After a check that fails neither file has its name, and no batch is sent.
 */
final class JobCreator {
    private static final List<Suite> SUITES = List.of(Suite.X25519);

    private final Machine machine;
    private final Gateway gateway;
    final RecipientChecker checker;
    private final JobFolder folder;
    private final JobReader reader;
    private final CreateSender sender;

    JobCreator(Machine machine, Gateway gateway, RecipientChecker checker, JobFolder folder, JobReader reader) {
        this.machine = machine;
        this.gateway = gateway;
        this.checker = checker;
        this.folder = folder;
        this.reader = reader;
        this.sender = new CreateSender(machine, gateway, folder, reader);
    }

    // --- what is sealed ---------------------------------------------------------------------------------------------

    /** The requests in the form that is sealed, in their order. */
    static final class Requests {
        final List<byte[]> texts = new ArrayList<>();
        /** The caller's names for them, or null when the job file is not to keep those. */
        final List<String> customIds;
        private final List<Integer> sizes = new ArrayList<>();
        private long held;

        Requests(Iterable<RequestItem> given, boolean keepCustomIds) throws IOException {
            customIds = keepCustomIds ? new ArrayList<>() : null;
            for (RequestSource source = new RequestSource(given); source.hasNext(); ) {
                RequestItem item = source.next();
                int index = sizes.size();
                if (index >= Header.MAX_REQUESTS) {
                    throw invalid("more than " + Header.MAX_REQUESTS + " requests", null);
                }
                if (item == null) { throw invalid("a request must be an object", index); }
                if (item.text == null && !item.tooLong) { throw invalid("a request that is not JSON", index); }
                sizes.add(item.tooLong ? CreateBody.MAX_BYTES : item.text.length);
                keep(item, sizes.get(index));
            }
            if (sizes.isEmpty()) { throw invalid("a batch needs at least one request", null); }
        }

        /**
         * Requests that together are longer than a create are only counted: they are refused for that in the end. Each
         * name is in its request's text too, so the limit of the texts is one for the names as well.
         */
        private void keep(RequestItem item, int size) {
            held += size;
            if (held < CreateBody.MAX_BYTES) {
                texts.add(item.text);
                if (customIds != null) { customIds.add(item.customId); }
            } else {
                texts.clear();
                if (customIds != null) { customIds.clear(); }
            }
        }

        private static SealedFormatException invalid(String detail, Integer index) {
            return new SealedFormatException("invalid_request", detail, index);
        }

        int count() { return sizes.size(); }

        int[] sizes() { return sizes.stream().mapToInt(size -> size).toArray(); }
    }

    /** All of a new batch that does not depend on the sealing key. */
    private static final class Draft {
        final String owner;
        final String endpoint;
        final String model;
        final PoolTerms pool;
        final JobFile.ResultKey resultKey;
        final Requests requests;
        final byte[] sealId;

        Draft(String owner, String endpoint, String model, PoolTerms pool, JobFile.ResultKey resultKey, Requests requests,
              byte[] sealId) {
            this.owner = owner;
            this.endpoint = endpoint;
            this.model = model;
            this.pool = pool;
            this.resultKey = resultKey;
            this.requests = requests;
            this.sealId = sealId;
        }

        Header header(Suite suite, String sealingKeyId) throws SealedFormatException {
            return new Header(suite, sealingKeyId, endpoint, model, requests.count(), owner, sealId, resultKey.suite,
                    resultKey.publicHalf, pool);
        }

        /** Every sealing key's id has one length, so the size is known before the key is. */
        void requireFitting() throws SealedFormatException {
            int fitting = CreateBody.fitting(header(Suite.X25519, "0".repeat(32)), requests.sizes());
            if (fitting < requests.count()) {
                throw new SealedFormatException("create_too_large", "the sealed body would exceed the create's 10 MiB; the "
                        + "first " + fitting + " of the " + requests.count() + " requests fit", null);
            }
        }
    }

    /** The key that was decided on, with the header and the sender context that belong to it. */
    private record Decided(CheckedRecipient key, Header header, Hpke.Sender sender) {}

    /** A new job whose files are both on the disk, with the body as it was read from there. */
    private static final class Made {
        final JobFile job;
        final byte[] stored;

        Made(JobFile job, byte[] stored) {
            this.job = job;
            this.stored = stored;
        }
    }

    /** The batch that a create's header belongs to: the SHA-256 of the API key that it goes with. */
    private String owner() throws SealedFormatException {
        String apiKey = gateway.apiKey();
        if (apiKey == null || apiKey.isEmpty()) {
            throw new SealedFormatException("api_key_missing", "a sealed batch needs the API key it belongs to", null);
        }
        try {
            return Header.ownerOf(apiKey);
        } catch (SealedFormatException refused) {
            throw new SealedFormatException("api_key_invalid",
                    "the API key holds white space or a character a header cannot carry", null);
        }
    }

    /** The key that the answers are sealed to: made from a new seed, or the caller's, whose public half is read once. */
    private JobFile.ResultKey resultKey(ExternalResultKey external) throws IOException {
        if (external == null) {
            byte[] seed = Hpke.randomBytes(machine.random(), 32);
            return new JobFile.ResultKey(Suite.X25519, Opener.publicOf(Suite.X25519, seed), seed, null);
        }
        Suite suite = Suite.named(external.getSuite());
        Opener.requireUsable(suite);
        byte[] publicHalf = external.getPublicKey();
        String name = external.getName();
        if (publicHalf == null || name == null || name.isEmpty()) {
            throw new IllegalArgumentException("a result key needs its public half and a name that is not empty");
        }
        JobFile.ResultKey key = new JobFile.ResultKey(suite, publicHalf, null, name);
        Opener.requireUsable(suite, key.publicHalf);
        return key;
    }

    // --- the sealing key --------------------------------------------------------------------------------------------

    private CheckedRecipient checkedKey() throws IOException {
        Reply reply = gateway.sealingKey();
        if (reply.status() != 200) {
            String got = reply.isAnswer() ? "status " + reply.status() : "no answer (" + reply.failure() + ")";
            throw new SealingKeyException("the sealing key could not be fetched: " + got + "; nothing was sealed",
                    "sealing_key_unavailable", 1);
        }
        if (reply.isCoded()) {
            throw Check.refuse(1, "invalid_envelope", "the /sealing-key answer has a content coding, and none was asked for");
        }
        return checker.check(reply.body(), machine.now(), SUITES);
    }

    /**
     * The key step, then the final decision to seal with its key and the encapsulation to it, in one piece. When
     * the decision fails, because the evidence expired or was superseded since it was checked, the key step is made
     * once more, and only once. Two lists that differ at one time end the call: a new fetch may see only one side of
     * a disagreement that is known.
     */
    private Decided decided(Draft draft) throws IOException {
        boolean again = false;
        while (true) {
            CheckedRecipient key = checkedKey();
            EpochDocument.Recipient to = key.choice().recipient();
            Header header = draft.header(key.choice().suite(), to.id);
            byte[] info = header.encode();
            try {
                return new Decided(key, header, checker.decide(key, machine,
                        () -> Hpke.begin(to.publicHalf, info, machine.random())));
            } catch (SealingKeyException refused) {
                if (again || refused.getReason().equals("custody_list_conflict")) { throw refused; }
                again = true;
            } catch (GeneralSecurityException refused) {
                throw new SealedFormatException("public_key_unusable", "the suite cannot seal to this public key", null);
            }
        }
    }

    /** The create's body. One sender context serves the whole batch, and request i is its message i. */
    private static byte[] sealed(Decided to, List<byte[]> texts) throws IOException {
        return CreateBody.write(to.header, to.sender.enc, index -> {
            try {
                return to.sender.seal(Canonical.itemData(index), texts.get(index));
            } catch (GeneralSecurityException failed) {
                throw CryptoSupport.unavailable("AES-256-GCM");
            }
        });
    }

    // --- a new batch --------------------------------------------------------------------------------------------------

    /**
     * Makes a batch and settles its create. By the time that it is sent, the library has let go of its own list of the
     * requests, of the job file's bytes and of the first copy of the body: the rest of the work needs that memory. What
     * the caller gave is still held.
     */
    JobFile create(JobPlace place, JobPlace replaces, NewBatch batch, Duration allowed) throws IOException {
        Made made = made(place, replaces, batch);
        return sender.send(place, made.job, made.stored, batch.resultKey, allowed, true);
    }

    /**
     * Makes a batch, up to its two files on the disk.
     *
     * <p>Everything that can wait, or fail for other reasons, comes first: the files' names, what the check of the
     * key needs, the result key, the requests in their form and their size, and the body's file under a temporary
     * name. From the final decision to the first send nothing waits.
     */
    private Made made(JobPlace place, JobPlace replaces, NewBatch batch) throws IOException {
        String owner = owner();
        String endpoint = Values.text(batch.endpoint, "endpoint", Values.MAX_ENDPOINT_BYTES);
        String model = Values.text(batch.model, "model", Values.MAX_MODEL_BYTES);
        PoolTerms pool = batch.pool == null ? null : PoolTerms.read(batch.pool);
        requireFree(place.file(), place, place.given());
        requireFree(place.body(), place, place.body().toString());
        JobFile.Replaces replaced = replaces == null ? null : replaceable(replaces);
        checker.ready();
        JobFile.ResultKey resultKey = resultKey(batch.resultKey);
        Requests requests = new Requests(batch.requests, batch.keepCustomIds);
        Draft draft = new Draft(owner, endpoint, model, pool, resultKey, requests, Hpke.randomBytes(machine.random(), 16));
        draft.requireFitting();

        JobFile job;
        byte[] body;
        byte[] encoded;
        Disk.Info original;
        NewFile written = new NewFile(folder.disk, place.body(), place.body().toString());
        try {
            Decided to = decided(draft);
            body = sealed(to, requests.texts);
            EpochDocument.Epoch epoch = to.key.choice().epoch();
            BatchView view = new BatchView(to.header.encode(), to.sender.enc, epoch.id, epoch.resultSigningKey);
            job = JobFile.sealed(view, resultKey, epoch.sealNotAfter, epoch.openNotAfter, to.key.evidence(),
                    JobPlace.bodyName(place.file()), replaced, requests.customIds);
            encoded = folder.files.ofNew(place, job);
            original = written.write(body);
            if (replaces != null) { requireStillReplaceable(replaces, replaced); }
            written.publish();
        } finally {
            written.discard();
        }
        // The body's name is synced before the job file gets its own. When that fails, the job file is written all the
        // same: the two together are a job, and a body alone is of no use.
        IOException unsynced = folder.disk.syncFolder(place.body());
        writeJobFile(place, job, encoded, original);
        requireSynced(unsynced == null ? folder.disk.syncFolder(place.file()) : unsynced, place, "The batch was not sent");
        return new Made(job, storedAgain(place, body, encoded, original));
    }

    /** A new batch takes no name that anything has, and a link has its name wherever it leads. */
    private void requireFree(Path taken, JobPlace place, String shown) throws SealedJobFileException {
        Disk.Info info = folder.look(taken);
        if (info == null) { return; }
        if (info.isRegular() && info.size() == 0) { throw JobFiles.empty(taken, place); }
        throw new SealedJobFileException(taken.getFileName() + " exists already; a new batch needs new files (to send a "
                + "stored body again, pass the job file alone)", "job_file_exists", shown);
    }

    /** What a new job keeps of the one that it replaces, whose path it records as the caller spelled it. */
    private JobFile.Replaces replaceable(JobPlace place) throws IOException {
        JobFile old = folder.files.read(place);
        if (old.isAccepted()) {
            throw new SealedJobFileException("the job to replace was accepted already, so that batch exists: `replaces` names "
                    + "only a job whose acceptance is not known. To run its requests again all the same, create a new job "
                    + "without `replaces` (both batches may then be charged)", "already_accepted", place.given());
        }
        return new JobFile.Replaces(old.view, place.given());
    }

    /**
     * The job that {@code replaces} names, read once more when everything is prepared and nothing is published or
     * sent: the caller's own code runs while the requests are read, and can have sent that job meanwhile. This makes
     * the window smaller. Another process can still send that job between this reading and the send.
     */
    private void requireStillReplaceable(JobPlace place, JobFile.Replaces before) throws IOException {
        BatchView now = replaceable(place).view();
        if (!now.batchId.equals(before.view().batchId) || !now.isSameEpoch(before.view())) {
            throw new SealedJobFileException("the job to replace changed while this one was prepared; the new job was never "
                    + "published or sent", "job_file_changed", place.given());
        }
    }

    /** Puts the job file at its name. If that fails, the body goes: without its job file it is of no use. */
    private void writeJobFile(JobPlace place, JobFile job, byte[] encoded, Disk.Info original) throws IOException {
        try {
            folder.files.writeNew(place, encoded);
        } catch (IOException | RuntimeException | Error failed) {
            // With the job file at its name the two are a job, which a later create(jobFile) sends.
            if (!holds(place.file(), encoded)) {
                try {
                    folder.removeBody(place.body(), job, original);
                } catch (IOException left) {
                    failed.addSuppressed(left);
                }
            }
            throw failed;
        }
    }

    private boolean holds(Path file, byte[] data) {
        Disk.Read read = folder.disk.read(file, data.length);
        return read.kind == Disk.Kind.READ && Arrays.equals(read.data, data);
    }

    private static void requireSynced(IOException failure, JobPlace place, String sent) throws IOException {
        if (failure != null) { throw CreateErrors.notSynced(Disk.words(failure), sent, place.given()); }
    }

    /** The body as it is on the disk, once both files have been read back and are what was written. */
    private byte[] storedAgain(JobPlace place, byte[] body, byte[] encoded, Disk.Info original) throws IOException {
        Disk.Read stored = folder.disk.read(place.body(), CreateBody.MAX_BYTES);
        if (stored.kind == Disk.Kind.MISSING) { throw changedBody("the body just sealed is gone", "body_missing", place); }
        if (stored.kind != Disk.Kind.READ) { throw changedBody("the stored body cannot be read", "body_invalid", place); }
        if (!Arrays.equals(stored.data, body)) {
            throw changedBody("the stored body differs from the bytes just sealed", "body_mismatch", place);
        }
        if (!original.isSameFile(stored.info)) {
            throw changedBody("the body just sealed was replaced", "body_changed", place);
        }
        if (!holds(place.file(), encoded)) {
            throw new SealedJobFileException("the job file changed before the first send", "job_file_changed", place.given());
        }
        return stored.data;
    }

    private static SealedJobFileException changedBody(String message, String reason, JobPlace place) {
        return new SealedJobFileException(message, reason, place.body().toString());
    }

    // --- a stored create ----------------------------------------------------------------------------------------------

    /**
     * A create whose outcome is not known, sent again from the stored body, byte for byte. Without that body the
     * batch is read by its id instead.
     */
    JobFile resend(JobPlace place, ExternalResultKey external, Duration allowed) throws IOException {
        JobFile job = folder.files.read(place);
        if (job.isAccepted()) { return job; }
        if (!owner().equals(job.view.parsed.owner)) { throw CreateErrors.anotherOwner(place.given()); }
        Disk.Read stored = job.body == null ? null : folder.body(place.body(), job);
        if (stored != null) {
            // The create that wrote the files may have ended before it synced their names.
            requireSynced(folder.disk.syncFolder(place.file()), place, "This call sent nothing");
            return sender.send(place, job, stored.data, external, allowed, false);
        }
        JobReader.Proof found;
        try {
            found = reader.proofOf(job.view);
        } catch (SealedFormatException tooLarge) {
            throw CreateErrors.notRead("the stored body is gone, so the create cannot be sent again", place.given());
        }
        if (found == null) { throw CreateErrors.bodyGone(place.given()); }
        return folder.accept(place, job, found.receipt());
    }
}
