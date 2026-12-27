package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.trustedrouter.batches.SealedFormatException;
import com.trustedrouter.internal.SingleSender;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * A stand-in gateway for the tests of sealed batches, without a network. It opens a sealed create with its
 * epoch's private half, as the enclave does, and signs receipts, refusals, validation details, answers and
 * summaries with the epoch's key. A test gives it the answers to come, one at a time, to play an instance
 * without the epoch, one that signs with another key, a lost answer, and so on.
 */
final class StandInGateway implements Gateway {
    static final String CREATE = "POST /api/beta/batches";
    static final String KEY = "GET /sealing-key";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** What the gateway says to one request. */
    interface Answer {
        Reply to(byte[] body, BatchView view) throws Exception;
    }

    /** A batch as the enclave holds it. */
    static final class Job {
        final BatchView view;
        final Holder.Signer by;
        final List<byte[]> requests;
        boolean ended;

        private Job(BatchView view, Holder.Signer by, List<byte[]> requests) {
            this.view = view;
            this.by = by;
            this.requests = requests;
        }
    }

    Holder epoch = new Holder();
    final List<Holder> epochs = new ArrayList<>(List.of(epoch));
    final Map<String, Job> jobs = new LinkedHashMap<>();
    final List<String> asked = new ArrayList<>();
    /** The body of each create that came, and what it was sent for. */
    final List<byte[]> bodies = new ArrayList<>();
    final Deque<Answer> keyAnswers = new ArrayDeque<>();
    final Deque<Answer> createAnswers = new ArrayDeque<>();
    final Deque<Answer> readAnswers = new ArrayDeque<>();
    /** Runs when a create arrives, before it is answered. */
    Consumer<byte[]> onCreate = body -> { };
    /** Runs when the answer to a read is here, before the client looks at anything in it. */
    Runnable onAnswerHere = () -> { };
    String apiKey = "unit-caller";
    /** What a read may take, which is the same here whatever memory the tests have. */
    int readLimit;
    long readMemory;
    /** The run that gives the answers of a Pool order. */
    String run = "9-1";

    StandInGateway() { usualLimits(); }

    /** More than any read of the tests needs. */
    void usualLimits() {
        readLimit = 1 << 26;
        readMemory = 1L << 28;
    }

    /** A new epoch, whose key is answered from now on. The gateway still opens for the earlier ones. */
    void renew() {
        epoch = new Holder();
        epochs.add(epoch);
    }

    // --- answers -----------------------------------------------------------------------------------------------------

    static Reply reply(int status, JsonElement document) {
        return Reply.answer(status, null, Holder.json(document));
    }

    static Reply reply(int status, String text) {
        return Reply.answer(status, null, Vectors.utf8(text));
    }

    static Reply reply(int status, JsonElement document, double retryAfter) {
        return Reply.answer(status, retryAfter, Holder.json(document));
    }

    static JsonObject error(String code) {
        return error(code, null);
    }

    static JsonObject error(String code, String param) {
        JsonObject error = Vectors.parse("{\"message\":\"words of the gateway\",\"type\":\"invalid_request_error\"}");
        error.add("param", param == null ? JsonNull.INSTANCE : new JsonPrimitive(param));
        error.addProperty("code", code);
        error.addProperty("source", "router");
        JsonObject answer = new JsonObject();
        answer.add("error", error);
        return answer;
    }

    static Reply refuse(int status, String code) {
        return reply(status, error(code));
    }

    static Answer always(Reply reply) {
        return (body, view) -> reply;
    }

    static Answer lost() {
        return always(Reply.none("SocketException"));
    }

    // --- what the enclave does -----------------------------------------------------------------------------------------

    /** Opens a sealed create. The same bytes twice are one batch. */
    Job open(byte[] body) {
        try {
            CreateBody create = CreateBody.parse(body);
            SealBlock seal = create.seal;
            Holder holder = epochs.stream().filter(one -> one.sealingKeyId().equals(seal.epoch)).findFirst().orElseThrow();
            String owner = Header.ownerOf(apiKey);
            byte[] header = new Header(seal.suite, seal.epoch, create.endpoint, create.model, seal.count, owner,
                    seal.sealId, seal.resultSuite, seal.resultPublic, create.pool).encode();
            List<byte[]> requests = Vectors.openCreate(body, owner, holder.recipient.privateHalf);
            if (requests.contains(null)) { throw new AssertionError("a request does not open"); }
            BatchView view = new BatchView(header, seal.enc, holder.id, holder.signer.publicHalf);
            return jobs.computeIfAbsent(view.batchId, id -> new Job(view, holder.signer, requests));
        } catch (AssertionError refused) {
            throw refused;
        } catch (Exception refused) {
            throw new AssertionError("the create does not open", refused);
        }
    }

    static JsonObject seal(Job job) {
        return seal(job, job.by);
    }

    static JsonObject seal(Job job, Holder.Signer by) {
        JsonObject seal = new JsonObject();
        seal.addProperty("epoch", job.view.epoch);
        seal.addProperty("header_hash", job.view.headerHash);
        try {
            seal.addProperty("receipt", Bytes.base64(by.sign(Canonical.receipt(job.view.batchId, job.view.headerHash))));
        } catch (SealedFormatException impossible) {
            throw new AssertionError(impossible);
        }
        return seal;
    }

    static JsonObject batch(Job job, String status) {
        JsonObject batch = new JsonObject();
        batch.addProperty("id", job.view.batchId);
        batch.addProperty("object", "batch");
        batch.addProperty("status", status);
        batch.addProperty("sealed", true);
        return batch;
    }

    static JsonObject accepted(Job job) {
        JsonObject batch = batch(job, "validating");
        batch.add("seal", seal(job));
        return batch;
    }

    static JsonObject running(Job job) {
        JsonObject batch = batch(job, "in_progress");
        batch.add("request_counts", Vectors.parse("{\"total\":" + job.requests.size() + ",\"completed\":0,\"failed\":0}"));
        batch.add("seal", seal(job));
        return batch;
    }

    Reply accept(byte[] body) {
        return reply(202, accepted(open(body)));
    }

    /** A 409 with a signed refusal. */
    Reply refusal(byte[] body, Consumer<JsonObject> edit) {
        Job job = open(body);
        return refusal(job, job.by, edit);
    }

    static Reply refusal(Job job, Holder.Signer by, Consumer<JsonObject> edit) {
        JsonObject refusal = new JsonObject();
        refusal.addProperty("batch_id", job.view.batchId);
        refusal.addProperty("epoch", job.view.epoch);
        refusal.addProperty("reason", "seal_window_closed");
        try {
            refusal.addProperty("sig", Bytes.base64(by.sign(
                    Canonical.refusal(job.view.batchId, job.view.headerHash, "seal_window_closed"))));
        } catch (SealedFormatException impossible) {
            throw new AssertionError(impossible);
        }
        edit.accept(refusal);
        JsonObject answer = error("sealing_key_expired");
        answer.getAsJsonObject("error").add("refusal", refusal);
        return reply(409, answer);
    }

    private static JsonObject sealedTo(byte[] recipient, byte[] info, byte[] plaintext) {
        try {
            Hpke.Sender sender = Hpke.begin(recipient, info, RANDOM);
            JsonObject sealed = new JsonObject();
            sealed.addProperty("enc", Bytes.base64(sender.enc));
            sealed.addProperty("ciphertext", Bytes.base64(sender.seal(new byte[0], plaintext)));
            return sealed;
        } catch (GeneralSecurityException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static byte[] b64(JsonObject value, String name) {
        return Vectors.b64(value.get(name).getAsString());
    }

    /** A 400 with a sealed and signed detail. */
    static Reply detail(Job job, String plaintext, Holder.Signer by, Consumer<JsonObject> edit) {
        try {
            BatchView view = job.view;
            JsonObject detail = sealedTo(view.parsed.resultPublic, Canonical.detailInfo(view.batchId, view.headerHash),
                    Vectors.utf8(plaintext));
            detail.addProperty("sig", Bytes.base64(by.sign(Canonical.detail(view.batchId, view.headerHash,
                    b64(detail, "enc"), b64(detail, "ciphertext")))));
            edit.accept(detail);
            JsonObject answer = error("sealed_request_rejected");
            answer.getAsJsonObject("error").add("detail", detail);
            return reply(400, answer);
        } catch (SealedFormatException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** The answer to request {@code index} before it is sealed. */
    static String plaintext(Job job, int index) {
        JsonObject request = Vectors.parse(Vectors.string(job.requests.get(index)));
        JsonObject body = new JsonObject();
        body.add("echo", request.get("body"));
        JsonObject response = new JsonObject();
        response.addProperty("status_code", 200);
        response.add("body", body);
        JsonObject answer = new JsonObject();
        answer.add("custom_id", request.get("custom_id"));
        answer.add("response", response);
        answer.add("error", JsonNull.INSTANCE);
        return answer.toString();
    }

    private String runOf(Job job) {
        return job.view.parsed.pool == null ? "" : run;
    }

    /** Answer {@code index}, sealed to the job's result key, and signed. */
    JsonObject answerOf(Job job, int index) {
        return answerOf(job, index, job.by, runOf(job), plaintext(job, index), job.view.parsed.resultPublic);
    }

    static JsonObject answerOf(Job job, int index, Holder.Signer by, String run, String plaintext, byte[] to) {
        try {
            BatchView view = job.view;
            int count = view.parsed.count;
            JsonObject sealed = sealedTo(to, Canonical.answerInfo(view.batchId, view.headerHash, index, count, run),
                    Vectors.utf8(plaintext));
            byte[] signature = by.sign(Canonical.answer(view.batchId, view.headerHash, index, count, run,
                    b64(sealed, "enc"), b64(sealed, "ciphertext")));
            JsonObject answer = new JsonObject();
            answer.addProperty("index", index);
            answer.addProperty("run", run);
            answer.add("enc", sealed.get("enc"));
            answer.add("ciphertext", sealed.get("ciphertext"));
            answer.addProperty("sig", Bytes.base64(signature));
            return answer;
        } catch (SealedFormatException impossible) {
            throw new AssertionError(impossible);
        }
    }

    JsonArray answersOf(Job job) {
        JsonArray answers = new JsonArray();
        for (int index = 0; index < job.requests.size(); index++) { answers.add(answerOf(job, index)); }
        return answers;
    }

    JsonObject summaryOf(Job job) {
        return summaryOf(job, job.by, Holder.AS_IT_IS);
    }

    JsonObject summaryOf(Job job, Holder.Signer by, Consumer<JsonObject> edit) {
        int count = job.view.parsed.count;
        JsonObject usage = Vectors.parse("{\"prompt_tokens\":10,\"completion_tokens\":20,\"cost_microdollars\":30,"
                + "\"is_byok\":false}");
        JsonObject summary = new JsonObject();
        summary.addProperty("v", 1);
        summary.addProperty("batch_id", job.view.batchId);
        summary.addProperty("header_hash", job.view.headerHash);
        summary.addProperty("epoch", job.view.epoch);
        summary.addProperty("status", "completed");
        summary.addProperty("count", count);
        summary.addProperty("completed", count);
        summary.addProperty("failed", 0);
        summary.addProperty("created_at", Holder.NOW);
        summary.addProperty("finalized_at", Holder.NOW + 600);
        summary.addProperty("ended_at", Holder.NOW + 600);
        summary.add("usage", usage);
        if (job.view.parsed.pool != null) {
            JsonObject kept = new JsonObject();
            kept.addProperty("run", run);
            kept.addProperty("items", count == 1 ? "0" : "0-" + (count - 1));
            JsonArray all = new JsonArray();
            all.add(kept);
            summary.add("kept", all);
        }
        summary.addProperty("sig", Bytes.base64(new byte[64]));
        edit.accept(summary);
        try {
            byte[] raw = Schema.FINAL_SUMMARY.rebuildFields(summary);
            summary.addProperty("sig", Bytes.base64(by.sign(Canonical.summary(job.view.batchId, raw))));
        } catch (SealedFormatException broken) {
            throw new AssertionError(broken);
        }
        return summary;
    }

    JsonObject finished(Job job) {
        return finished(job, summaryOf(job), answersOf(job));
    }

    /** What a client reads of an answer has these limits. */
    enum Limit { BYTES, LEVELS, VALUES, MEMORY }

    /** What an answer over this limit is refused with. */
    String told(Limit limit) {
        return switch (limit) {
            case BYTES -> " answer exceeds " + readLimit + " bytes";
            case LEVELS -> " answer has more than 1000 nested levels";
            case VALUES -> " answer has more than 1000000 values";
            case MEMORY -> " answer has values that would take more than " + readMemory + " bytes of memory";
        };
    }

    /** What these values take by the estimate of {@link StrictJson}, written down here once more. */
    static long memoryOf(JsonElement value) {
        long memory = 100;
        if (value instanceof JsonArray list) {
            memory += 100;
            for (JsonElement one : list) { memory += memoryOf(one); }
        } else if (value instanceof JsonObject object) {
            memory += 100;
            for (String name : object.keySet()) { memory += 200 + ofText(name) + memoryOf(object.get(name)); }
        } else if (value instanceof JsonPrimitive primitive && !primitive.isBoolean()) {
            String text = primitive.getAsString();
            memory += primitive.isString() ? ofText(text) : text.length();
        }
        return memory;
    }

    /** An ASCII text has its length. One with an escape has eight times that. */
    private static long ofText(String text) {
        for (int at = 0; at < text.length(); at++) {
            if (text.charAt(at) < ' ') { return 8L * text.length(); }
        }
        return text.length();
    }

    private static int valuesOf(JsonElement value) {
        int count = 1;
        if (value instanceof JsonArray list) {
            for (JsonElement one : list) { count += valuesOf(one); }
        } else if (value instanceof JsonObject object) {
            for (String name : object.keySet()) { count += valuesOf(object.get(name)); }
        }
        return count;
    }

    /** This answer to a read, brought to a limit, or as little over it as can be. What it said before is all in it. */
    Reply atLimit(Limit limit, boolean over, JsonObject answer) {
        int more = over ? 1 : 0;
        usualLimits();
        JsonArray unknown = new JsonArray();
        if (limit == Limit.LEVELS) {
            for (int level = 2; level < StrictJson.MAX_DEPTH + more; level++) {
                JsonArray outer = new JsonArray();
                outer.add(unknown);
                unknown = outer;
            }
        } else if (limit == Limit.VALUES) {
            for (int count = valuesOf(answer) + 1; count < StrictJson.MAX_VALUES + more; count++) { unknown.add(0); }
        } else if (limit == Limit.MEMORY) {
            unknown.add("\n" + "x".repeat(1000));
        }
        answer.add("unknown", unknown);
        Reply reply = reply(200, answer);
        if (limit == Limit.BYTES) { readLimit = reply.body().length - more; }
        if (limit == Limit.MEMORY) { readMemory = memoryOf(answer) - more; }
        return reply;
    }

    static JsonObject finished(Job job, JsonObject summary, JsonArray answers) {
        JsonObject batch = batch(job, "completed");
        batch.add("final", summary);
        batch.add("results", answers);
        return batch;
    }

    // --- the routes ----------------------------------------------------------------------------------------------------

    @Override
    public String apiKey() {
        return apiKey;
    }

    /** The client asks for it once an answer to a read is here. */
    @Override
    public int readLimit() {
        onAnswerHere.run();
        return readLimit;
    }

    @Override
    public long readMemory() {
        return readMemory;
    }

    private Reply answered(String request, byte[] body, BatchView view, Answer answer) throws IOException {
        // As the real sender: nothing goes out after an interrupt, and what comes after one is dropped.
        SingleSender.requireRunning();
        asked.add(request);
        // A client that asks without end is told no, so that its test ends.
        if (asked.size() > 1000) { return refuse(418, "unit"); }
        Reply reply;
        try {
            reply = answer.to(body, view);
        } catch (IOException | RuntimeException failed) {
            throw failed;
        } catch (Exception failed) {
            throw new AssertionError(failed);
        }
        SingleSender.requireRunning();
        return reply;
    }

    @Override
    public Reply sealingKey() throws IOException {
        Answer next = keyAnswers.poll();
        return answered(KEY, null, null, next != null ? next : (body, view) -> Reply.answer(200, null, epoch.answer()));
    }

    @Override
    public Reply create(byte[] body) throws IOException {
        SingleSender.requireRunning();
        bodies.add(body.clone());
        onCreate.accept(body);
        Answer next = createAnswers.poll();
        return answered(CREATE, body, null, next != null ? next : (sent, view) -> accept(sent));
    }

    @Override
    public Reply read(BatchView view) throws IOException {
        Answer next = readAnswers.poll();
        return answered("GET /api/beta/batches/" + view.batchId, null, view, next != null ? next : (body, asked) -> {
            Job job = jobs.get(view.batchId);
            boolean own = job != null && job.view.parsed.owner.equals(Header.ownerOf(apiKey));
            return own ? reply(200, job.ended ? finished(job) : running(job)) : refuse(404, "not_found");
        });
    }
}
