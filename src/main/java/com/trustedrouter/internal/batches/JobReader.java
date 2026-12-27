package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.Batches.ExternalResultKey;
import com.trustedrouter.batches.ReplacedBatch;
import com.trustedrouter.batches.SealedBatchException;
import com.trustedrouter.batches.SealedBatchReadException;
import com.trustedrouter.batches.SealedBatchReadException.Outcome;
import com.trustedrouter.batches.SealedBatchResult;
import com.trustedrouter.batches.SealedBatchResults;
import com.trustedrouter.batches.SealedBatchStatus;
import com.trustedrouter.batches.SealedBatchSummary;
import com.trustedrouter.batches.SealedCheckException;
import com.trustedrouter.batches.SealedFormatException;
import com.trustedrouter.batches.SealedJobFileException;
import com.trustedrouter.internal.SingleSender;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;

/** Reads of a job: how it stands, its results, and what an answer proves about it. */
final class JobReader {
    private static final long FIRST_PAUSE = 1_000;
    private static final long LONGEST_PAUSE = 30_000;
    private static final long FIRST_WAIT = 2_000;
    private static final long LONGEST_WAIT = 60_000;
    /** Three numbers have less. Something longer under their name is not kept, since another answer can be read beside it. */
    private static final int MAX_COUNTS_BYTES = 4096;
    /** Another instance, or a later moment, can answer better than these. */
    private static final List<Integer> AGAIN = List.of(429, 502, 503, 504);

    /** Something that the epoch signed for a batch, verified. {@code receipt} is null for any other kind. */
    record Proof(String kind, String receipt) {
        @Override
        public String toString() { return "Proof[" + kind + ']'; }
    }

    /**
     * The batch that a job replaces, and what was first found to show that it was accepted. It is kept for
     * the life of a job object, since a read that finds nothing later proves nothing.
     */
    static final class History {
        final JobFile.Replaces original;
        private String evidence;

        History(JobFile.Replaces original) {
            this.original = original;
        }

        synchronized String evidence(Proof found) {
            if (evidence == null && found != null) { evidence = found.kind; }
            return evidence;
        }
    }

    /** An answer to a read, and the server's hint for the next one. The bytes that it came in are not held any more. */
    private record Answer(JsonElement document, Double retryAfter) {
        @Override
        public String toString() { return "Answer[]"; }
    }

    /** What is at the path that a job has for the file of the one that it replaces. */
    private enum Found {
        ITS_FILE,
        /** It takes more memory than it may here, so nobody has looked at what is in it. */
        NOT_READ,
        NOTHING
    }

    /**
     * How a job stands after a read of its own: what is told of the answer, and the job file as it is by then. The answer
     * itself can be large, and it is gone before that of another batch is read.
     */
    private static final class Standing {
        private JobFile job;
        private String status;
        private JsonElement counts;
        private SealedBatchSummary summary;
        private boolean receiptVerified;
        private Double retryAfter;
        /** The batch that the job replaces, or null. */
        private ReplacedBatch replaced;
        /** What its report has no word for. */
        private Found replacedFile;

        private Standing(JobFile job) {
            this.job = job;
        }

        private SealedBatchStatus shown() {
            return new SealedBatchStatus(job.view.batchId, job.state, status, counts, summary, receiptVerified, replaced,
                    retryAfter);
        }
    }

    /** What a wait goes on with after one read: how the job has ended, or, without that, the job file for the next read. */
    private static final class Waited {
        private final JobFile job;
        private final SealedBatchStatus ended;

        private Waited(JobFile job, SealedBatchStatus ended) {
            this.job = job;
            this.ended = ended;
        }
    }

    private final Machine machine;
    private final Gateway gateway;
    private final JobFolder folder;

    JobReader(Machine machine, Gateway gateway, JobFolder folder) {
        this.machine = machine;
        this.gateway = gateway;
        this.folder = folder;
    }

    /** An answer to a read, live or saved, within the limits of one. */
    private JsonElement read(byte[] body, String what) throws SealedFormatException {
        return ApiAnswers.read(body, gateway.readLimit(), gateway.readMemory(), what);
    }

    /** The same for a reply, or null for one that is no 200. Nobody holds its bytes after this. */
    private JsonElement read(Reply reply) throws SealedFormatException {
        return reply.status() == 200 ? read(reply.body(), "read answer") : null;
    }

    // --- what an answer proves ------------------------------------------------------------------------------------

    /**
     * A receipt, a final summary or one answer in a read, each checked on its own with the key that the
     * client holds. No key and no statement is taken from the answer. Null when there is none.
     */
    static Proof proofIn(JsonElement document, BatchView view) throws IOException {
        if (!Json.isTrue(Json.member(document, "sealed"))) { return null; }
        String receipt = Codes.unlessRefused(() -> Evidence.batchObject(view, document));
        if (receipt != null) { return new Proof("receipt", receipt); }
        if (Codes.unlessRefused(() -> FinishedJob.checkSummary(ApiAnswers.summary(document), view)) != null) {
            return new Proof("summary", null);
        }
        if (Json.member(document, "results") instanceof JsonArray results) {
            for (JsonElement result : results) {
                SingleSender.requireRunning(); // there can be many, and none that is genuine
                Boolean verified = Codes.unlessRefused(() -> {
                    FinishedJob.checkSingle(ReturnedAnswer.of(result), view);
                    return true;
                });
                if (verified != null) { return new Proof("answer", null); }
            }
        }
        return null;
    }

    /**
     * What one read of a batch proves, or null. Whatever else it says is left out. An answer over a limit is not
     * looked at, which says nothing about what it proves: for that alone this throws a {@link SealedFormatException}.
     */
    Proof proofOf(BatchView view) throws IOException {
        JsonElement document;
        try {
            document = read(gateway.read(view));
        } catch (SealedFormatException refused) {
            if (refused.getReason().equals(ApiAnswers.TOO_LARGE)) { throw refused; }
            return null;
        }
        return document == null ? null : proofIn(document, view);
    }

    /** The job is accepted when anything in the read is signed for it. */
    private JobFile acceptProven(JobPlace place, JobFile job, JsonElement document) throws IOException {
        Proof found = proofIn(document, job.view);
        return found == null ? job : folder.accept(place, job, found.receipt);
    }

    // --- one read -------------------------------------------------------------------------------------------------

    /** Why a read that got another answer than 200 has ended. */
    private static SealedBatchReadException gone(Reply reply, JobFile job) throws IOException {
        String code = Codes.of(reply);
        int status = reply.status();
        if (status == 410 && "batch_deleted".equals(code)) {
            return ended("the batch was deleted; its answers are gone", code, Outcome.DELETED, status);
        }
        if (status == 410 && "batch_expired".equals(code)) {
            return ended(Codes.readWindowClosed(job.view), code, Outcome.EXPIRED, status);
        }
        if (status == 410 && "sealing_key_lost".equals(code)) {
            return ended(Codes.KEY_LOST, code, Outcome.KEY_LOST, status);
        }
        if (status == 404) {
            boolean proven = job.isAccepted() && job.receipt != null;
            String known = "A 404 is not signed and proves nothing: whether the batch exists is still not known";
            if (proven) {
                known = "The job file holds proof, signed by the epoch, that the batch was accepted: storage may have "
                        + "removed it since";
            } else if (job.isAccepted()) {
                known = "The file records an accepted batch without a saved receipt";
            }
            return new SealedBatchReadException("the gateway says it has no such batch. " + known, "not_found",
                    Outcome.NOT_FOUND, status, proven, null);
        }
        return ended("the read was answered " + Codes.describe(reply), code == null ? Integer.toString(status) : code,
                Outcome.STOPPED, status);
    }

    private static SealedBatchReadException ended(String message, String reason, Outcome outcome, int status) {
        return new SealedBatchReadException(message, reason, outcome, status, false, null);
    }

    /**
     * One read of the batch, made again while its answer says that another instance or a later moment answers
     * better, and while the next read would start in time. Anything but a 200 ends it with an error.
     */
    private Answer readAnswering(JobFile job, CallTime time) throws IOException {
        long pause = FIRST_PAUSE;
        while (true) {
            Reply reply = gateway.read(job.view);
            JsonElement document = read(reply);
            if (document != null) { return new Answer(document, reply.retryAfter()); }
            if (reply.isAnswer() && !AGAIN.contains(reply.status())) { throw gone(reply, job); }
            if (!time.allowsAfter(CallTime.pause(reply.retryAfter(), pause))) {
                throw ended("the read gave no usable answer, and no further one fits in the time allowed: "
                        + Codes.describe(reply), "unavailable", Outcome.UNAVAILABLE, reply.status());
            }
            pause = Math.min(pause * 2, LONGEST_PAUSE);
        }
    }

    // --- how the job stands -----------------------------------------------------------------------------------------

    /** One read of the job, and one of the batch that it replaces. The job file says afterwards what was proven. */
    SealedBatchStatus refresh(JobPlace place, JobFile held, CallTime time, History history) throws IOException {
        return standing(place, held, time, history).shown();
    }

    private Standing standing(JobPlace place, JobFile held, CallTime time, History history) throws IOException {
        Standing own = new Standing(held);
        try {
            readOwn(place, own, time);
        } catch (SealedBatchReadException | SealedFormatException unusable) {
            if (history.original == null) { throw unusable; }
            // The job has no usable answer of its own. What is known of the batch that it replaces is
            // reported all the same.
            readReplaced(place, own, history);
            throw withReplaced(unusable, own);
        }
        if (history.original != null) { readReplaced(place, own, history); }
        return own;
    }

    /**
     * The job's own read. If the summary fails its check, any other proof of the acceptance is saved, where that can be
     * done, before the error goes on.
     */
    private void readOwn(JobPlace place, Standing own, CallTime time) throws IOException {
        Answer answer = readAnswering(own.job, time);
        JsonElement document = answer.document;
        if (document instanceof JsonObject read && read.has("final")) {
            try {
                own.summary = FinishedJob.checkSummary(ApiAnswers.summary(document), own.job.view).summary;
            } catch (SealedFormatException refused) {
                own.job = acceptProven(place, own.job, document);
                throw refused;
            }
            own.job = folder.accept(place, own.job, null);
        } else {
            Proof found = proofIn(document, own.job.view);
            own.receiptVerified = found != null && found.receipt != null;
            if (found != null) { own.job = folder.accept(place, own.job, found.receipt); }
        }
        own.status = own.summary == null ? Json.text(Json.member(document, "status")) : own.summary.getStatus().toString();
        own.counts = countsOf(document);
        own.retryAfter = answer.retryAfter;
    }

    private static JsonElement countsOf(JsonElement document) {
        JsonElement counts = Json.present(Json.member(document, "request_counts"));
        try {
            JsonText.ascii(counts, MAX_COUNTS_BYTES);
            return counts;
        } catch (JsonText.Refused tooLong) {
            return null;
        }
    }

    /** The same error, with what was found of the batch that the job replaces. */
    private static SealedBatchException withReplaced(SealedBatchException error, Standing own) {
        ReplacedBatch report = own.replaced;
        String where;
        if (own.replacedFile == Found.ITS_FILE) {
            where = "its job file is " + report.getJobFile();
        } else if (own.replacedFile == Found.NOT_READ) {
            where = "the file at " + report.getJobFile() + ", where its job file was, takes too much memory to be looked at in "
                    + "this process";
        } else {
            where = "its job file (" + report.getJobFile() + ") cannot be found: to open that batch's answers put the original "
                    + "job file back, and supply its result key if that was kept elsewhere";
        }
        String more;
        if (report.isAccepted()) {
            more = " The batch this job replaces (" + report.getBatchId() + ") was accepted after all, by something its epoch "
                    + "signed; " + where + ". This job's own state is still " + own.job.state + ".";
        } else if (report.isAnswerTooLarge()) {
            more = " Whether the batch this job replaces (" + report.getBatchId() + ") was accepted is not known: "
                    + CreateErrors.TOO_LARGE;
        } else {
            more = " Nothing that its epoch signed was found for the batch this job replaces (" + report.getBatchId() + ").";
        }
        SealedBatchException fuller;
        if (error instanceof SealedBatchReadException read) {
            fuller = new SealedBatchReadException(read.getMessage() + more, read.getReason(), read.getOutcome(),
                    read.getStatusCode(), read.isProofOfAcceptance(), report);
        } else if (error instanceof SealedCheckException check) {
            fuller = new SealedCheckException(check.getCheck(), check.getReason(), check.getDetail(), check.getIndex(), more,
                    report);
        } else if (error instanceof SealedFormatException format) {
            fuller = new SealedFormatException(format.getReason(), format.getDetail(), format.getIndex(), more, report);
        } else {
            return error;
        }
        fuller.setStackTrace(error.getStackTrace());
        return fuller;
    }

    /**
     * The batch that this job replaces, read by its id with its own header and encapsulation and checked with
     * its own epoch's key. Its files stay as they are.
     */
    private void readReplaced(JobPlace place, Standing own, History history) throws IOException {
        JobFile.Replaces replaces = history.original;
        Proof proof = null;
        boolean tooLarge = false;
        try {
            proof = proofOf(replaces.view());
        } catch (SealedFormatException notRead) {
            tooLarge = true;
        }
        String evidence = history.evidence(proof);
        // Beside this job, or from the process's own folder. The system resolves both.
        own.replacedFile = jobFile(place.file().getParent(), replaces);
        if (own.replacedFile != Found.ITS_FILE) {
            Found fromHere = jobFile(Path.of(""), replaces);
            if (fromHere != Found.NOTHING) { own.replacedFile = fromHere; }
        }
        own.replaced = new ReplacedBatch(replaces.view().batchId, replaces.jobFile(), evidence != null,
                own.replacedFile != Found.NOTHING, evidence, tooLarge);
    }

    private Found jobFile(Path from, JobFile.Replaces replaces) {
        try {
            // An absolute path stays what it is. This process may never have opened the file, so it has its limits.
            JobFile old = folder.files.read(JobPlace.of(from.resolve(replaces.jobFile())));
            boolean isIts = replaces.view().batchId.equals(old.view.batchId) && replaces.view().isSameEpoch(old.view);
            return isIts ? Found.ITS_FILE : Found.NOTHING;
        } catch (SealedJobFileException notOpened) {
            // A file that takes more memory than it may here is in its place, and nobody has to put another one there.
            return notOpened.getReason().equals(ApiAnswers.TOO_LARGE) ? Found.NOT_READ : Found.NOTHING;
        } catch (IOException | InvalidPathException notThatFile) {
            return Found.NOTHING;
        }
    }

    /** Reads until the job has ended, by one deadline for the whole call. The first read is always made. */
    SealedBatchStatus awaitEnd(JobPlace place, String batchId, CallTime time, History history) throws IOException {
        long pause = FIRST_WAIT;
        Waited waited = new Waited(folder.files.read(place, batchId), null);
        while (waited.ended == null) {
            waited = readAndPause(place, waited.job, time, history, pause);
            pause = Math.min(pause * 3 / 2, LONGEST_WAIT);
        }
        return waited.ended;
    }

    /** One read of a wait, and the pause before the next one. A status that is no end is gone before that comes. */
    private Waited readAndPause(JobPlace place, JobFile job, CallTime time, History history, long pause) throws IOException {
        Standing own = standing(place, job, time, history);
        SealedBatchStatus status = own.shown();
        if (status.isEnded()) { return new Waited(job, status); }
        JobFile next = null;
        if (time.allowsAfter(CallTime.pause(status.getRetryAfterSeconds(), pause))) {
            // The file is read again for each read, and that takes time too.
            next = folder.files.read(place, job.view.batchId);
        }
        if (next == null || time.isOver()) {
            SealedBatchReadException error = ended("the job had not ended, and no further read fits in the time allowed "
                    + "(its status was " + Codes.named(status.getStatus()) + ", as the gateway said it; not signed)",
                    "timeout", Outcome.TIMEOUT, 0);
            throw own.replaced == null ? error : withReplaced(error, own);
        }
        return new Waited(next, null);
    }

    // --- the results -------------------------------------------------------------------------------------------------

    /**
     * Every answer in request order. Nothing is given before the summary and the whole set of answers have
     * passed checks 1 to 3. Each answer is then opened as it is handed out.
     */
    SealedBatchResults results(JobPlace place, String batchId, CallTime time, ExternalResultKey external)
            throws IOException {
        JobFile job = folder.files.read(place, batchId);
        JsonElement document = readAnswering(job, time).document;
        if (!(document instanceof JsonObject read) || !read.has("final")) {
            throw ended("the job has not ended (its status is " + Codes.named(Json.text(Json.member(document, "status")))
                    + ", as the gateway says it; not signed); its answers are served once it has", "not_finished",
                    Outcome.NOT_FINISHED, 0);
        }
        FinishedJob finished;
        try {
            finished = FinishedJob.check(ApiAnswers.finished(document), job.view, machine::requireRunning);
        } catch (SealedFormatException refused) {
            acceptProven(place, job, document);
            throw refused;
        }
        folder.accept(place, job, null);
        Opener opener = openerOf(folder.files.read(place, batchId), external);
        return new SealedBatchResults(finished.answers.size(),
                index -> opened(finished.answers.get(index), job.view, opener));
    }

    /** Opens with the job file's seed, or with the caller's key. */
    static Opener openerOf(JobFile job, ExternalResultKey external) throws IOException {
        JobFile.ResultKey key = job.resultKey;
        if (key.seed != null) { return Opener.withSeed(key.suite, key.seed); }
        if (external == null) {
            throw new SealedJobFileException("the job's result key is kept elsewhere (" + key.external
                    + "); pass it as the result key to open its answers", "result_key_missing", null);
        }
        return Opener.withExternal(external);
    }

    private SealedBatchResult opened(ReturnedAnswer answer, BatchView view, Opener opener) throws IOException {
        machine.requireRunning(); // since the answer before was given
        byte[] plaintext;
        try {
            plaintext = FinishedJob.open(answer, view, opener);
        } catch (IOException | RuntimeException failed) {
            machine.requireRunning(); // while this one was opened, whatever came of it
            throw failed;
        }
        machine.requireRunning();
        // The caller gets the text whatever comes of this, and it is held more than once by then. Its values come on top.
        StrictJson.Document read = StrictJson.read(plaintext, Integer.MAX_VALUE, gateway.readMemory() - plaintext.length);
        JsonElement item = read == null ? null : read.value;
        return new SealedBatchResult((int) answer.index, Json.text(Json.member(item, "custom_id")),
                Json.object(Json.member(item, "response")), Json.object(Json.member(item, "error")), answer.run, plaintext);
    }

    /**
     * Checks 1 to 3 on the saved answer to a read of a finished job, without the network. Nothing is opened,
     * so a job whose result key is elsewhere verifies too.
     */
    SealedBatchSummary verify(JobPlace place, String batchId, byte[] saved) throws IOException {
        ApiAnswers.FinishedRead answer = ApiAnswers.finished(read(saved, "saved answer"));
        return FinishedJob.check(answer, folder.files.read(place, batchId).view).summary;
    }
}
