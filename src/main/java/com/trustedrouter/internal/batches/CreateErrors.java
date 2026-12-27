package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedBatchesNotTakenException;
import com.trustedrouter.batches.SealedCreateException;
import com.trustedrouter.batches.SealedCreateException.Outcome;
import com.trustedrouter.batches.SealedCreateRefusedException;
import com.trustedrouter.batches.SealedCreateUncertainException;
import com.trustedrouter.batches.SealedRequestRejectedException;
import java.util.List;
import java.util.Map;

/**
 * The errors of a create that did not end accepted, and what each tells the caller to do. None of them says that
 * a batch does not exist unless that is known.
 */
final class CreateErrors {
    private static final String MAY_EXIST = "The batch may exist and may be running. The job file is kept as it is with the "
            + "stored body: create it again from the job file (the same bytes), refresh it, or seal the requests again with "
            + "`replaces` (then a second batch may run and be charged beside the first).";
    /** Of a batch whose answer nobody has looked at: the limits, and what can be done about them. */
    static final String TOO_LARGE = "the gateway's answer to a read of it by its id is over a limit of this library, so "
            + "nothing in it was looked at. It may be as large as an eighth of the memory that this Java process may use, up "
            + "to 2 GiB, and have 1,000,000 values in 1,000 nested levels that take a quarter of that memory at most. More "
            + "memory (-Xmx) raises the size, up to 2 GiB with 16 GiB of memory, and what the values may take: refresh() the "
            + "job then. Where large answers are expected, make smaller batches.";
    /** What the gateway takes in a sealed Pool order, by the name that its answer has for the member. */
    private static final Map<String, String> TERMS = Map.of(
            "model", "A Pool order takes a grade as its model: \"advanced\", \"professional\" or \"efficient\", with or "
                    + "without \"trustedrouter/\" in front.",
            "pool.max_price", "A Pool order takes as max_price a percentage in quotes from \"0.01%\" to \"10000%\", with at "
                    + "most two decimal places (\"85%\", say).",
            "pool.finish_within", "A sealed Pool order takes a finish_within from 60 seconds to three days, as a whole "
                    + "number with s, m, h or d (\"4h\", say), and not \"instant\".",
            "pool.on_deadline", "A sealed Pool order needs on_deadline: \"cancel\". Left out, it means \"spot\", which a "
                    + "sealed order cannot have.",
            "pool.min_privacy", "A sealed Pool order takes \"confidential\" as min_privacy, or none.");
    /**
     * Answers after which the same bytes may go through later, once their cause is put right: a key, an access,
     * a route, or a size limit on the way.
     */
    private static final List<Integer> SEND_LATER = List.of(401, 403, 404, 413);
    private static final List<String> LOST = List.of("batch_deleted", "batch_expired", "sealing_key_lost");

    private CreateErrors() {}

    static boolean isTerm(String param) {
        return TERMS.containsKey(param);
    }

    /** No send was settled, and none fits in the time any more. */
    static SealedCreateException timeOver(CreateAnswer last, int status, String jobFile) {
        return new SealedCreateUncertainException("the outcome of the create is not known: the last answer was "
                + last.detail() + ", and no further attempt fits in the time allowed. " + MAY_EXIST, last.reason(), jobFile,
                status, null);
    }

    static SealedCreateException refused(String refusalReason, String jobFile) {
        return new SealedCreateRefusedException("an instance that holds the sealing key refused the batch, under its "
                + "signature (" + refusalReason + "), and a read of the batch by its id found nothing that the epoch signed. "
                + "The library stops and does not seal again. The batch may exist all the same if an earlier attempt got "
                + "through. " + MAY_EXIST, refusalReason, jobFile, 409);
    }

    /** The read that was to settle the outcome gave an answer over a limit. */
    static SealedCreateException notRead(String before, String jobFile) {
        return new SealedCreateUncertainException(before + ". The batch may exist and may have run: " + TOO_LARGE
                + " When its requests are sealed again with `replaces`, a second batch may run and be charged beside it. The "
                + "library removes neither the job file nor the stored body", ApiAnswers.TOO_LARGE, jobFile, 200, null);
    }

    static SealedCreateException rejected(ApiAnswers.Detail detail, String jobFile) {
        return new SealedRequestRejectedException("request " + detail.index() + " is not valid (" + detail.rule() + "): "
                + detail.message(), detail.index(), detail.rule(), detail.message(), jobFile);
    }

    static SealedCreateException unchecked(String reason, String jobFile) {
        return new SealedCreateException("the gateway said a request was not valid, and its answer could not be checked ("
                + reason + "). The library stops and does not seal again.", "detail_unverified", Outcome.UNCHECKED, jobFile,
                400, null);
    }

    /**
     * An instance answered the {@code seal} block as an unknown field, so this sending created nothing. A call
     * knows only its own attempts, so it never says that the files can go.
     */
    static SealedCreateException notTaken(String jobFile, boolean first) {
        String reason = "sealed_batches_not_taken";
        if (first) {
            return new SealedBatchesNotTakenException("the gateway does not take sealed batches from this account: it "
                    + "answered the create's seal block as an unknown field. This sending of the body created nothing. If "
                    + "anything else sent the same body (another call with this job file, or an interceptor of yours that "
                    + "sends a request again), that batch may exist, and reading it takes the job file.", reason, jobFile, 400);
        }
        return new SealedCreateUncertainException("an instance of the gateway answered the create's seal block as an unknown "
                + "field: it does not take sealed batches from this account. This body may have been sent before, without an "
                + "answer that settled it, so another instance may have taken it. " + MAY_EXIST, reason, jobFile, 400, null);
    }

    /**
     * An instance takes no sealed Pool orders from this account now. It says so to a repeated create too, also
     * when the batch exists: the gateway can stop taking such creates while it goes on with the orders that it
     * has. So after an earlier sending nothing is settled, and a read may tell more: how the order stands, or that
     * the time for reading it is over.
     */
    static SealedCreateException poolNotTaken(CreateAnswer answer, String jobFile, boolean first) {
        if (first) {
            return new SealedCreateException("the gateway takes no sealed Pool orders from this account now ("
                    + answer.detail() + "). It did not take this sending of the body, and the library does not seal again by "
                    + "itself. If anything else may have sent the same body (another call with this job file, or an "
                    + "interceptor of yours that sends a request again), an order may exist: refresh() the job first, once no "
                    + "other call is working on its job file. The job file and the stored body are kept. As long as no "
                    + "acceptance is known, create(jobFile) can send the same bytes again once the gateway takes sealed Pool "
                    + "orders. The answer is not signed, so it proves nothing about the batch.", answer.reason(),
                    Outcome.STOPPED, jobFile, 400, answer.param());
        }
        return new SealedCreateUncertainException("an instance of the gateway takes no sealed Pool orders from this account "
                + "now (" + answer.detail() + "). This body may have been sent before, and an earlier sending may have been "
                + "accepted: refresh() the job first, once no other call is working on its job file. " + MAY_EXIST,
                answer.reason(), jobFile, 400, answer.param());
    }

    /** The gateway said no. */
    static SealedCreateException stopped(CreateAnswer answer, int status, BatchView view, String jobFile) {
        boolean later = SEND_LATER.contains(status) && !LOST.contains(answer.reason());
        String again = later
                ? "sending the same body again now would not help, and the library does not seal again by itself. The job file "
                        + "and the stored body are kept: once that is put right, create(jobFile) sends the same bytes again."
                : "sending the same body again would not help, and the library does not seal again by itself.";
        Outcome outcome = answer.kind() == CreateAnswer.Kind.GONE ? Outcome.GONE : Outcome.STOPPED;
        return new SealedCreateException("the gateway said no (" + answer.detail() + "); " + again
                + hint(answer, status, view) + " The answer is not signed, so it proves nothing about the batch.",
                answer.reason(), outcome, jobFile, status, answer.param());
    }

    private static String hint(CreateAnswer answer, int status, BatchView view) {
        if (status == 410 && answer.reason().equals("sealing_key_lost")) { return " " + Codes.KEY_LOST; }
        if (status == 410 && answer.reason().equals("batch_expired")) { return " " + Codes.readWindowClosed(view); }
        String rule = view.parsed.pool == null || answer.param() == null ? null : TERMS.get(answer.param());
        return rule == null ? "" : " " + rule + " The model and the terms are part of what was sealed: to change one, create a "
                + "new batch with a new job file.";
    }

    // --- before a send ----------------------------------------------------------------------------------------------

    /**
     * No batch is sent while a crash could still take the job's files away: without the job file nothing here opens
     * what comes back.
     */
    static SealedCreateException notSynced(String words, String sent, String jobFile) {
        return stoppedHere("the folder of the job file could not be synced (" + words + "), so its files might not outlast a "
                + "crash. " + sent + ". The job file and the stored body are kept: once the folder can be synced, "
                + "create(jobFile) sends the same bytes", "folder_not_synced", jobFile);
    }

    static SealedCreateException anotherOwner(String jobFile) {
        return stoppedHere("this job was sealed for another API key; the gateway takes it from that key only",
                "owner_mismatch", jobFile);
    }

    private static SealedCreateException stoppedHere(String message, String reason, String jobFile) {
        return new SealedCreateException(message, reason, Outcome.STOPPED, jobFile, 0, null);
    }

    static SealedCreateException bodyGone(String jobFile) {
        return new SealedCreateUncertainException("the stored body is gone, so the create cannot be sent again; a read of the "
                + "batch by its id found nothing that the epoch signed. The batch may exist all the same: refresh() the job to "
                + "see what the gateway says of it", "body_missing", jobFile, 0, null);
    }
}
