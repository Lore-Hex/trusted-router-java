package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedFormatException;
import com.trustedrouter.batches.SealedJobFileException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * The job file of a sealed batch: one JSON file that holds everything needed to fetch, check and open the
 * batch's answers. It is the same file in every client of sealed batches.
 *
 * <p>The result key's private half is {@code private_seed}, 32 bytes in the clear. It is as secret as the
 * answers, and it never goes into an error or a log. A result key that is kept elsewhere is named by
 * {@code external} instead. Nothing here has a text form of its own, so that none can show the seed.
 */
final class JobFile {
    static final int VERSION = 1;
    static final int MAX_BYTES = 64 * 1024 * 1024;
    /** The room for an outcome. It adds less to a file and to its values: the longest refusal that is read takes under 6 KiB. */
    static final int ROOM = 8 * 1024;
    private static final String INVALID = "job_file_invalid";

    /**
     * How long a job file may be in every process, and how much memory its values may take in this one, by the estimate
     * of {@link StrictJson}. In the library's own spelling no job file is longer than its estimate, so the memory bounds the
     * length too.
     *
     * <p>Before anything is sent a file has to fit with room for its outcome. Afterwards the bound is one that no job can
     * reach that was let in, since an acceptance that is not saved can lead to a second batch.
     */
    record Limits(int bytes, long memory) {
        /**
         * For a file that is opened. Its values may take a sixteenth of the memory that this process may use: while the
         * outcome of a batch is saved, its job is held several times over, as a file and as values, and the largest answer
         * that a read may bring can be there beside it.
         */
        static final Limits OPENED = new Limits(MAX_BYTES, StrictJson.MAX_MEMORY / 4);

        /** For the file of a new batch: whatever becomes of the batch, a process of the same size opens the file. */
        Limits forNew() {
            return new Limits(bytes, memory - ROOM);
        }
    }

    /** The result key: its private seed, or the name of a key that is kept elsewhere. */
    static final class ResultKey {
        final Suite suite;
        final byte[] publicHalf;
        /** Null when {@link #external} names the key. */
        final byte[] seed;
        /** Null when the seed is here. */
        final String external;

        ResultKey(Suite suite, byte[] publicHalf, byte[] seed, String external) {
            this.suite = suite;
            this.publicHalf = publicHalf.clone();
            this.seed = seed == null ? null : seed.clone();
            this.external = external;
        }
    }

    /**
     * What a job made by sealing another job's requests again keeps of that job: enough to read its batch and
     * check the answer, and nothing of its result key.
     */
    record Replaces(BatchView view, String jobFile) {}

    /** The batch: the header and all that it says, the encapsulation, and the epoch with its signing key. */
    final BatchView view;
    final ResultKey resultKey;
    final long sealNotAfter;
    final long openNotAfter;
    final SealingEvidence evidence;
    final SealedBatchState state;
    /** The name of the body file, or null. */
    final String body;
    /** The epoch's receipt in base64, or null. */
    final String receipt;
    /** The epoch's signed refusal in its one spelling, in base64, or null. */
    final String refusal;
    /** Null unless this job replaces another. */
    final Replaces replaces;
    /** Null unless the job keeps them. */
    final List<String> customIds;

    private JobFile(BatchView view, ResultKey resultKey, long sealNotAfter, long openNotAfter,
                    SealingEvidence evidence, SealedBatchState state, String body, String receipt, String refusal,
                    Replaces replaces, List<String> customIds) {
        this.view = view;
        this.resultKey = resultKey;
        this.sealNotAfter = sealNotAfter;
        this.openNotAfter = openNotAfter;
        this.evidence = evidence;
        this.state = state;
        this.body = body;
        this.receipt = receipt;
        this.refusal = refusal;
        this.replaces = replaces;
        this.customIds = customIds == null ? null : Collections.unmodifiableList(new ArrayList<>(customIds));
    }

    /** A job whose create has not been answered. */
    static JobFile sealed(BatchView view, ResultKey resultKey, long sealNotAfter, long openNotAfter,
                          SealingEvidence evidence, String body, Replaces replaces, List<String> customIds) {
        return new JobFile(view, resultKey, sealNotAfter, openNotAfter, evidence, SealedBatchState.SEALED, body, null,
                null, replaces, customIds);
    }

    /** The same job, accepted. A read of a finished batch gives no receipt, and its signed summary is the proof. */
    JobFile accepted(String receipt) {
        return new JobFile(view, resultKey, sealNotAfter, openNotAfter, evidence, SealedBatchState.ACCEPTED, null,
                receipt, null, replaces, customIds);
    }

    /** The same job with a signed refusal. Its body stays. */
    JobFile refused(String refusal) {
        return new JobFile(view, resultKey, sealNotAfter, openNotAfter, evidence, SealedBatchState.REFUSED, body, null,
                refusal, replaces, customIds);
    }

    boolean isAccepted() {
        return state == SealedBatchState.ACCEPTED;
    }

    // --- writing ------------------------------------------------------------------------------------------------

    /** Every client writes the file in ASCII, compact, with the same escapes and the members in this order. */
    byte[] encode() {
        try {
            return JsonText.ascii(document());
        } catch (JsonText.Refused impossible) {
            throw new IllegalStateException("a job file has only texts and whole numbers");
        }
    }

    private JsonObject document() {
        JsonObject key = new JsonObject();
        key.addProperty("suite", resultKey.suite.wire);
        key.addProperty("public_key", Bytes.base64(resultKey.publicHalf));
        if (resultKey.seed != null) { key.addProperty("private_seed", Bytes.base64(resultKey.seed)); }
        if (resultKey.external != null) { key.addProperty("external", resultKey.external); }
        JsonObject epoch = epochOf(view);
        epoch.addProperty("seal_not_after", sealNotAfter);
        epoch.addProperty("open_not_after", openNotAfter);
        JsonObject kept = new JsonObject();
        kept.addProperty("document", Bytes.base64(evidence.document));
        kept.addProperty("att", evidence.attestation);
        kept.addProperty("custody_list", Bytes.base64(evidence.custodyList));
        kept.addProperty("custody_bundle", Bytes.base64(evidence.custodyBundle));
        JsonObject document = new JsonObject();
        document.addProperty("v", VERSION);
        document.addProperty("batch_id", view.batchId);
        document.addProperty("endpoint", view.parsed.endpoint);
        document.addProperty("model", view.parsed.model);
        document.addProperty("count", view.parsed.count);
        document.addProperty("header", Bytes.base64(view.header));
        document.addProperty("enc", Bytes.base64(view.enc));
        document.add("result_key", key);
        document.add("epoch", epoch);
        document.add("key_evidence", kept);
        document.addProperty("state", state.toString());
        if (body != null) { document.addProperty("body", body); }
        if (receipt != null) { document.addProperty("receipt", receipt); }
        if (refusal != null) { document.addProperty("refusal", refusal); }
        if (replaces != null) {
            JsonObject old = new JsonObject();
            old.addProperty("batch_id", replaces.view.batchId);
            old.addProperty("header", Bytes.base64(replaces.view.header));
            old.addProperty("enc", Bytes.base64(replaces.view.enc));
            old.add("epoch", epochOf(replaces.view));
            old.addProperty("job_file", replaces.jobFile);
            document.add("replaces", old);
        }
        if (customIds != null) {
            JsonArray ids = new JsonArray(customIds.size());
            customIds.forEach(ids::add);
            document.add("custom_ids", ids);
        }
        return document;
    }

    private static JsonObject epochOf(BatchView view) {
        JsonObject epoch = new JsonObject();
        epoch.addProperty("id", view.epoch);
        epoch.addProperty("result_signing_key", Bytes.base64(view.signingKey));
        return epoch;
    }

    /**
     * Refuses a job whose file is too long with room for its outcome. What counts is the library's own spelling, without
     * the state and without a refusal that is in it: every state of a job has the same number then, or a smaller one, so a
     * job that was let in once is let in again. With a receipt in it a file stays as it is. The text is counted and not
     * made.
     */
    void requireRoom(Limits limits) throws SealedJobFileException {
        if (receipt != null) { return; }
        JsonObject lasting = document();
        lasting.remove("state");
        lasting.remove("refusal");
        int length;
        try {
            length = JsonText.asciiLength(lasting, limits.bytes - ROOM);
        } catch (JsonText.Refused over) {
            throw invalid("the job file is too large: it leaves no room for what becomes of the batch");
        }
        // Its values take more than that. This way a small process need not make the text first.
        if (length > limits.memory) { throw tooLong(limits.memory); }
    }

    /** For a file with more bytes than the memory that its values may take. */
    static SealedJobFileException tooLong(long memory) {
        return refusal("the job file has more than " + memory + " bytes", ApiAnswers.TOO_LARGE);
    }

    /**
     * The job file's bytes, read back before they are written: a job that would not open again as itself, with values that
     * take no more than {@code memory}, is refused here, before anything is written or sent.
     */
    byte[] checkedBytes(long memory) throws IOException {
        byte[] raw = encode();
        JobFile reopened;
        try {
            reopened = decode(raw, memory);
        } catch (SealedJobFileException broken) {
            if (broken.getReason().equals(ApiAnswers.TOO_LARGE)) { throw broken; } // nothing in it is broken
            throw refusal("the job file would not reopen (" + broken.getMessage() + "); it is not written",
                    broken.getReason());
        }
        // Every member is written, so two jobs with the same bytes are the same job.
        if (!Arrays.equals(raw, reopened.encode())) {
            throw invalid("the job file would not reopen as it was written; it is not written");
        }
        return raw;
    }

    // --- reading ------------------------------------------------------------------------------------------------

    private static SealedJobFileException refusal(String message, String reason) {
        return new SealedJobFileException(message, reason, null);
    }

    private static SealedJobFileException invalid(String message) {
        return refusal(message, INVALID);
    }

    private static SealedJobFileException mismatch(String message) {
        return refusal(message, "job_file_mismatch");
    }

    /** JSON whose values take no more memory than this, or null for what is no JSON. One that takes more is not called broken. */
    private static StrictJson.Document json(byte[] raw, long memory, String what) throws SealedJobFileException {
        try {
            return StrictJson.within(raw, memory);
        } catch (StrictJson.TooMuch over) {
            throw refusal(what + " " + over.limit, ApiAnswers.TOO_LARGE);
        }
    }

    private static JsonObject object(JsonElement value, String what, List<String> required, List<String> optional)
            throws SealedJobFileException {
        if (!(value instanceof JsonObject object)) { throw invalid(what + " must be an object"); }
        Set<String> names = object.keySet();
        if (!names.containsAll(required)
                || names.stream().anyMatch(name -> !required.contains(name) && !optional.contains(name))) {
            throw invalid(what + " must hold " + String.join(", ", required)
                    + (optional.isEmpty() ? "" : " and may hold " + String.join(", ", optional)));
        }
        return object;
    }

    private static String text(JsonElement value, String what) throws SealedJobFileException {
        String text = Json.text(value);
        if (text == null || text.isEmpty()) { throw invalid(what + " must be a non-empty string"); }
        return text;
    }

    private static long whole(JsonElement value, String what) throws SealedJobFileException {
        Long number = Json.integer(value);
        if (number == null) { throw invalid(what + " must be a whole number"); }
        return number;
    }

    private static byte[] bytes(JsonElement value, String what) throws SealedJobFileException {
        byte[] data = Bytes.fromBase64(Json.text(value));
        if (data == null) { throw invalid(what + " must be standard base64"); }
        return data;
    }

    private static byte[] bytes(JsonElement value, String what, int size) throws SealedJobFileException {
        byte[] data = bytes(value, what);
        if (data.length != size) { throw invalid(what + " must be " + size + " bytes"); }
        return data;
    }

    private static String hex(JsonElement value, String what) throws SealedJobFileException {
        String text = Json.text(value);
        if (!Bytes.isHex(text, 32)) { throw invalid(what + " must be 32 lowercase hex digits"); }
        return text;
    }

    private static String bareName(JsonElement value, String what) throws SealedJobFileException {
        String name = Json.text(value);
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0
                || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            throw invalid(what + " must be a bare file name beside the job file");
        }
        return name;
    }

    /**
     * A job file, checked to hold together: the id is the hash of the header and {@code enc}; the endpoint,
     * model, count and result key are the header's; the seed gives the public half; the epoch and the header's
     * sealing key agree with the document in {@code key_evidence}; the state agrees with {@code body}, {@code
     * receipt} and {@code refusal}, whose signatures verify; {@code replaces} names another batch. As in
     * ordinary JSON, the last of a repeated member counts. Its values may take {@code memory} bytes. How long the file may
     * be is known before it is read.
     */
    static JobFile decode(byte[] raw, long memory) throws IOException {
        StrictJson.Document read = json(raw, memory, "the job file");
        if (read == null) { throw invalid("the job file is not JSON"); }
        if (!(read.value instanceof JsonObject document)) { throw invalid("the job file must be an object"); }
        if (document.has("v")) { checkVersion(Json.integer(document.get("v"))); }
        JsonObject top = object(document, "the job file",
                List.of("v", "batch_id", "endpoint", "model", "count", "header", "enc", "result_key", "epoch",
                        "key_evidence", "state"),
                List.of("body", "receipt", "refusal", "replaces", "custom_ids"));
        byte[] header = bytes(top.get("header"), "header");
        byte[] enc = bytes(top.get("enc"), "enc");
        Header parsed;
        String batchId;
        try {
            parsed = Header.parse(header);
            batchId = BatchView.idOf(parsed, header, enc);
        } catch (SealedFormatException broken) {
            throw invalid("the header or enc is not a sealed batch's: " + broken.getReason());
        }
        String named = Json.text(top.get("batch_id"));
        if (named == null) { throw invalid("batch_id must be a string"); }
        if (!named.equals(batchId)) { throw mismatch("batch_id is not the hash of the header and enc"); }
        checkCopies(top, parsed);
        ResultKey resultKey = resultKey(top.get("result_key"));
        if (resultKey.suite != parsed.resultSuite || !Arrays.equals(resultKey.publicHalf, parsed.resultPublic)) {
            throw mismatch("the result key is not the header's");
        }
        JsonObject held = object(top.get("epoch"), "epoch",
                List.of("id", "result_signing_key", "seal_not_after", "open_not_after"), List.of());
        String epoch = hex(held.get("id"), "epoch.id");
        byte[] signingKey = bytes(held.get("result_signing_key"), "epoch.result_signing_key", 32);
        long sealNotAfter = whole(held.get("seal_not_after"), "epoch.seal_not_after");
        long openNotAfter = whole(held.get("open_not_after"), "epoch.open_not_after");
        JsonObject kept = object(top.get("key_evidence"), "key_evidence",
                List.of("document", "att", "custody_list", "custody_bundle"), List.of());
        SealingEvidence evidence = new SealingEvidence(bytes(kept.get("document"), "key_evidence.document"),
                text(kept.get("att"), "key_evidence.att"), bytes(kept.get("custody_list"), "key_evidence.custody_list"),
                bytes(kept.get("custody_bundle"), "key_evidence.custody_bundle"));
        if (evidence.document.length <= EpochDocument.MAX_BYTES) {
            json(evidence.document, memory, "key_evidence.document"); // to the next check it would be no document at all
        }
        checkEpoch(evidence, parsed, epoch, signingKey, sealNotAfter, openNotAfter);
        BatchView view = new BatchView(header, enc, epoch, signingKey);
        SealedBatchState state = state(Json.text(top.get("state")));
        String body = top.has("body") ? bareName(top.get("body"), "body") : null;
        String receipt = top.has("receipt") ? Bytes.base64(bytes(top.get("receipt"), "receipt", 64)) : null;
        String refusal = top.has("refusal") ? Bytes.base64(bytes(top.get("refusal"), "refusal")) : null;
        checkState(view, state, body, receipt, refusal);
        List<String> customIds = top.has("custom_ids") ? customIds(top.get("custom_ids"), parsed.count) : null;
        Replaces replaces = top.has("replaces") ? replaces(top.get("replaces"), batchId) : null;
        return new JobFile(view, resultKey, sealNotAfter, openNotAfter, evidence, state, body, receipt, refusal, replaces,
                customIds);
    }

    private static void checkVersion(Long version) throws SealedJobFileException {
        if (version != null && version == VERSION) { return; }
        throw refusal(version != null && version > VERSION
                ? "this job file is version " + version + ", newer than this library's version " + VERSION
                : "this library reads job files of version " + VERSION, "job_file_version");
    }

    private static void checkCopies(JsonObject top, Header parsed) throws SealedJobFileException {
        String endpoint = Json.text(top.get("endpoint"));
        String model = Json.text(top.get("model"));
        Long count = Json.integer(top.get("count"));
        if (endpoint == null || model == null || count == null) {
            throw invalid("endpoint, model and count must be strings and a whole number");
        }
        if (!endpoint.equals(parsed.endpoint) || !model.equals(parsed.model) || count != parsed.count) {
            throw mismatch("the endpoint, model or count is not the header's");
        }
    }

    private static ResultKey resultKey(JsonElement value) throws IOException {
        JsonObject held = object(value, "result_key", List.of("suite", "public_key"), List.of("private_seed", "external"));
        Suite suite = Suite.find(Json.text(held.get("suite")));
        if (suite == null) { throw invalid("result_key.suite is not a suite of sealed batches"); }
        byte[] publicHalf = bytes(held.get("public_key"), "result_key.public_key", suite.publicLength);
        if (held.has("private_seed") == held.has("external")) {
            throw invalid("result_key holds exactly one of private_seed and external");
        }
        if (held.has("external")) {
            return new ResultKey(suite, publicHalf, null, text(held.get("external"), "result_key.external"));
        }
        byte[] seed = bytes(held.get("private_seed"), "result_key.private_seed", 32);
        if (!Arrays.equals(Opener.publicOf(suite, seed), publicHalf)) {
            throw refusal("the job file's private_seed does not give its public_key; the file is refused",
                    "job_file_seed_mismatch");
        }
        return new ResultKey(suite, publicHalf, seed, null);
    }

    private static void checkEpoch(SealingEvidence evidence, Header parsed, String epoch, byte[] signingKey,
                                   long sealNotAfter, long openNotAfter) throws SealedJobFileException {
        EpochDocument document;
        try {
            document = EpochDocument.parse(evidence.document);
        } catch (SealingKeyException broken) {
            throw invalid("key_evidence.document is not a sealing-key document");
        }
        EpochDocument.Epoch named = document.epochs.stream().filter(entry -> entry.id.equals(epoch)).findFirst()
                .orElse(null);
        if (named == null) { throw mismatch("epoch is not named in key_evidence.document"); }
        if (!Arrays.equals(named.resultSigningKey, signingKey)) {
            throw mismatch("epoch.result_signing_key is not key_evidence.document's");
        }
        if (named.sealNotAfter != sealNotAfter || named.openNotAfter != openNotAfter) {
            throw mismatch("epoch times are not key_evidence.document's");
        }
        List<EpochDocument.Recipient> recipients = named.recipients.stream()
                .filter(key -> key.suite.equals(parsed.suite.wire) && key.id.equals(parsed.epoch)).toList();
        if (recipients.isEmpty()) { throw mismatch("the header's sealing key is not in the epoch"); }
        if (!recipients.stream().allMatch(EpochDocument.Recipient::isNamed)) {
            throw mismatch("the epoch's sealing key does not match its key_id");
        }
    }

    private static SealedBatchState state(String word) throws SealedJobFileException {
        for (SealedBatchState state : SealedBatchState.values()) {
            if (state.toString().equals(word)) { return state; }
        }
        throw invalid("state must be sealed, accepted or refused");
    }

    private static void checkState(BatchView view, SealedBatchState state, String body, String receipt, String refusal)
            throws IOException {
        if (state == SealedBatchState.SEALED) {
            if (body == null || receipt != null || refusal != null) {
                throw invalid("a sealed job file must hold body and neither receipt nor refusal");
            }
        } else if (state == SealedBatchState.ACCEPTED) {
            if (body != null || refusal != null) { throw invalid("an accepted job file must not hold body or refusal"); }
            if (receipt == null) { return; }
            try {
                Evidence.storedReceipt(view, receipt);
            } catch (SealedFormatException broken) {
                throw invalid("receipt does not verify");
            }
        } else {
            if (body == null || refusal == null || receipt != null) {
                throw invalid("a refused job file must hold body and refusal, and no receipt");
            }
            try {
                Evidence.storedRefusal(view, refusal);
            } catch (SealedFormatException broken) {
                if (broken.getReason().equals("refusal_epoch")) { throw mismatch("refusal names another epoch"); }
                throw invalid("refusal is not a valid signed refusal for this batch in its one spelling");
            }
        }
    }

    private static List<String> customIds(JsonElement value, int count) throws SealedJobFileException {
        List<String> ids = new ArrayList<>();
        if (value instanceof JsonArray list) {
            for (JsonElement id : list) {
                if (Json.text(id) != null) { ids.add(Json.text(id)); }
            }
            if (list.size() == count && ids.size() == count) { return ids; }
        }
        throw invalid("custom_ids must be one string for each request");
    }

    private static Replaces replaces(JsonElement value, String current) throws SealedJobFileException {
        JsonObject held = object(value, "replaces", List.of("batch_id", "header", "enc", "epoch", "job_file"), List.of());
        byte[] header = bytes(held.get("header"), "replaces.header");
        byte[] enc = bytes(held.get("enc"), "replaces.enc");
        String named = Json.text(held.get("batch_id"));
        String batchId;
        try {
            batchId = BatchView.idOf(Header.parse(header), header, enc);
            Values.batchId(named, "batch_id");
        } catch (SealedFormatException broken) {
            throw invalid("replaces does not hold a sealed batch's header and enc");
        }
        if (!batchId.equals(named)) { throw mismatch("replaces.batch_id is not the hash of its header and enc"); }
        if (batchId.equals(current)) { throw mismatch("replaces must not name this batch itself"); }
        JsonObject epoch = object(held.get("epoch"), "replaces.epoch", List.of("id", "result_signing_key"), List.of());
        String id = hex(epoch.get("id"), "replaces.epoch.id");
        byte[] signingKey = bytes(epoch.get("result_signing_key"), "replaces.epoch.result_signing_key", 32);
        String jobFile = text(held.get("job_file"), "replaces.job_file");
        try {
            return new Replaces(new BatchView(header, enc, id, signingKey), jobFile);
        } catch (SealedFormatException broken) {
            throw invalid("replaces does not hold a sealed batch's header and enc");
        }
    }
}
