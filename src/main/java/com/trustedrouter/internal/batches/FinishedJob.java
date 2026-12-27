package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedBatchSummary;
import com.trustedrouter.batches.SealedBatchUsage;
import com.trustedrouter.batches.SealedCheckException;
import com.trustedrouter.batches.SealedFormatException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The checks of a finished job: 1 the signed summary, 2 one answer for every index, 3 each answer's
 * signature, 4 each answer opens under the result key.
 */
final class FinishedJob {
    final SealedBatchSummary summary;
    /** In the order of the requests: answer i is that of request i. */
    final List<ReturnedAnswer> answers;

    private FinishedJob(SealedBatchSummary summary, List<ReturnedAnswer> answers) {
        this.summary = summary;
        this.answers = answers;
    }

    /** A summary that passed check 1. */
    static final class Checked {
        final SealedBatchSummary summary;
        /** For every index the run whose answer counts, which is the empty one unless it is a Pool job. */
        private final List<String> runs;

        private Checked(SealedBatchSummary summary, List<String> runs) {
            this.summary = summary;
            this.runs = runs;
        }
    }

    private static SealedCheckException refused(int check, String reason, String detail, Long index) {
        // An index is below the batch's count here, or it is shown nowhere.
        Integer place = index == null || index >= Header.MAX_REQUESTS ? null : Integer.valueOf(index.intValue());
        return new SealedCheckException(check, reason, detail, place);
    }

    /** Check 1, of the summary's stored bytes. */
    static Checked checkSummary(byte[] raw, BatchView view) throws IOException {
        JsonObject value;
        try {
            value = Schema.FINAL_SUMMARY.read(raw);
        } catch (SealedFormatException broken) {
            throw refused(1, "summary_spelling", broken.getReason(), null);
        }
        if (!Json.isText(value.get("batch_id"), view.batchId)) { throw refused(1, "summary_batch_id", "", null); }
        if (!Json.isText(value.get("header_hash"), view.headerHash)) {
            throw refused(1, "summary_header_hash", "", null);
        }
        if (!Json.isText(value.get("epoch"), view.epoch)) { throw refused(1, "summary_epoch", "", null); }
        if (integer(value, "count") != view.parsed.count) { throw refused(1, "summary_count", "", null); }
        if (!view.isSigned(Canonical.summary(view.batchId, raw), Values.decode(Json.text(value.get("sig")), "sig"))) {
            throw refused(1, "summary_signature", "", null);
        }
        List<String> runs;
        try {
            runs = view.parsed.pool == null ? Collections.nCopies(view.parsed.count, "")
                    : keptRuns(value.get("kept"), view.parsed.count);
        } catch (SealedFormatException broken) {
            throw refused(1, "summary_kept", broken.getDetail(), null);
        }
        JsonElement usage = value.get("usage");
        SealedBatchSummary summary = new SealedBatchSummary(status(Json.text(value.get("status"))), view.parsed.count,
                integer(value, "completed"), integer(value, "failed"), integer(value, "created_at"),
                integer(value, "finalized_at"), integer(value, "ended_at"),
                new SealedBatchUsage(integer(usage, "prompt_tokens"), integer(usage, "completion_tokens"),
                        integer(usage, "cost_microdollars"), Json.isTrue(Json.member(usage, "is_byok"))));
        return new Checked(summary, runs);
    }

    /** A number of a summary that was read in its one spelling. */
    private static long integer(JsonElement object, String name) {
        return Json.whole(Json.member(object, name));
    }

    private static SealedBatchSummary.Status status(String word) throws SealedCheckException {
        for (SealedBatchSummary.Status status : SealedBatchSummary.Status.values()) {
            if (status.toString().equals(word)) { return status; }
        }
        throw refused(1, "summary_spelling", "", null);
    }

    /** The run that {@code kept} names for each index, each exactly once. */
    static List<String> keptRuns(JsonElement value, int count) throws SealedFormatException {
        if (!(value instanceof JsonArray kept)) { throw Values.invalid("kept must be a list"); }
        String[] runs = new String[count];
        int[] named = {0};
        for (JsonElement entry : kept) {
            if (!(entry instanceof JsonObject)) { throw Values.invalid("kept entry"); }
            String run = Values.run(Json.text(Json.member(entry, "run")), "kept run", false);
            Values.eachKept(Json.text(Json.member(entry, "items")), (first, last) -> {
                if (last >= count) { throw Values.invalid("kept names an index beyond count"); }
                for (int index = (int) first; index <= last; index++) {
                    if (runs[index] != null) { throw Values.invalid("kept names an index twice"); }
                    runs[index] = run;
                    named[0]++;
                }
            });
        }
        if (named[0] != count) { throw Values.invalid("kept does not name every index"); }
        return List.of(runs);
    }

    /** Check 3 of one answer: its run, then its encapsulation's length, then its signature. */
    private static void checkSigned(ReturnedAnswer answer, BatchView view, boolean runFits) throws IOException {
        if (!runFits) { throw refused(3, "answer_run", "", answer.index); }
        if (answer.enc.length != view.parsed.resultSuite.encLength) {
            throw refused(3, "answer_enc_length", "", answer.index);
        }
        byte[] message = Canonical.answer(view.batchId, view.headerHash, answer.index, view.parsed.count, answer.run,
                answer.enc, answer.ciphertext);
        if (!view.isSigned(message, answer.signature)) { throw refused(3, "answer_signature", "", answer.index); }
    }

    /** What a call does between two answers. */
    interface Between {
        void run() throws IOException;
    }

    /** Checks 1 to 3 over the whole set. Nothing is opened, and nothing comes out before all have passed. */
    static FinishedJob check(ApiAnswers.FinishedRead read, BatchView view) throws IOException {
        return check(read, view, () -> { });
    }

    /** The same for a call that can be ended meanwhile: with 50,000 answers, check 3 takes the JDK a minute or more. */
    static FinishedJob check(ApiAnswers.FinishedRead read, BatchView view, Between between) throws IOException {
        Checked checked = checkSummary(read.summary, view);
        List<ReturnedAnswer> sorted = new ArrayList<>(Collections.nCopies(view.parsed.count, (ReturnedAnswer) null));
        for (ReturnedAnswer answer : read.answers) {
            if (answer.index >= view.parsed.count || sorted.set((int) answer.index, answer) != null) {
                throw refused(2, "answer_set", "not exactly one answer for every index", null);
            }
        }
        if (sorted.contains(null)) { throw refused(2, "answer_set", "not exactly one answer for every index", null); }
        for (ReturnedAnswer answer : read.answers) {
            between.run();
            checkSigned(answer, view, answer.run.equals(checked.runs.get((int) answer.index)));
        }
        return new FinishedJob(checked.summary, Collections.unmodifiableList(sorted));
    }

    /**
     * One answer on its own, as evidence that the batch was accepted. Without a summary a Pool job's own run
     * is the one that its signature must bind.
     */
    static void checkSingle(ReturnedAnswer answer, BatchView view) throws IOException {
        if (answer.index >= view.parsed.count) { throw refused(2, "answer_index", "", answer.index); }
        checkSigned(answer, view, answer.run.isEmpty() == (view.parsed.pool == null));
    }

    /** Check 4 of an answer that passed the others. */
    static byte[] open(ReturnedAnswer answer, BatchView view, Opener opener) throws IOException {
        byte[] info = Canonical.answerInfo(view.batchId, view.headerHash, answer.index, view.parsed.count, answer.run);
        byte[] plaintext = opener.open(answer.enc, info, answer.ciphertext);
        if (plaintext == null) { throw refused(4, "answer_open", "", answer.index); }
        return plaintext;
    }
}
