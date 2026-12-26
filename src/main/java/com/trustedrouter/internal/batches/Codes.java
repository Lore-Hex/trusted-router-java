package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedFormatException;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.util.List;

/**
 * What an answer says by its status and its code. Nothing signs that, so a code that is not on the list
 * here is named only as unknown, and the text of an answer never goes into an error.
 */
final class Codes {
    static final String UNKNOWN = "unknown_code";
    private static final List<String> NAMED = List.of("bad_request", "batch_creates_closed", "batch_deleted",
            "batch_expired", "batch_format_newer", "batch_format_old", "batch_id_conflict", "batch_not_finished",
            "batch_state_invalid", "batch_too_large", "invalid_api_key", "not_found", "pool_rule_refused",
            "pool_unavailable", "result_key_unusable", "sealed_header_required", "sealed_model_unavailable",
            "sealed_pool_unavailable", "sealed_request_invalid", "sealed_request_rejected", "sealing_key_expired",
            "sealing_key_lost", "sealing_key_unavailable", "sealing_key_unknown", "unsupported_endpoint");
    private static final List<String> STATUSES = List.of("validating", "in_progress", "finalizing", "completed",
            "failed", "expired", "cancelling", "cancelled");
    static final String KEY_LOST = "The gateway reports that the sealing key was lost before the batch finished. Keep the "
            + "job file and any saved body private. As the owner, contact support with the batch ID to request a refund of "
            + "all charges for this job. If you still need results after confirming the loss, submit a new batch with a new "
            + "job file. The library will not resubmit automatically.";

    interface Reading<T> {
        T read() throws IOException;
    }

    private Codes() {}

    /** What {@code reading} gives, or null when what it reads is refused. */
    static <T> T unlessRefused(Reading<T> reading) throws IOException {
        try {
            return reading.read();
        } catch (SealedFormatException refused) {
            return null;
        }
    }

    /** The answer's code, {@link #UNKNOWN} for one that is not on the list, or null when there is none. */
    static String of(Reply reply, int limit) throws IOException {
        String code = unlessRefused(() -> ApiAnswers.errorCode(ApiAnswers.read(reply.body(), limit, "answer")));
        return code == null || NAMED.contains(code) ? code : UNKNOWN;
    }

    static String of(Reply reply) throws IOException {
        return of(reply, ApiAnswers.MAX_CREATE_REPLY_BYTES);
    }

    /** The answer in a few words that quote nothing of it. */
    static String describe(Reply reply) throws IOException {
        if (!reply.isAnswer()) { return "no answer (" + reply.failure() + ")"; }
        String code = of(reply);
        if (UNKNOWN.equals(code)) { return reply.status() + " with a code that this library does not name"; }
        return code == null ? Integer.toString(reply.status()) : reply.status() + " " + code;
    }

    /** The status of a batch as an answer gives it, or {@code unknown} for a word that is not on the list. */
    static String named(String status) {
        return status != null && STATUSES.contains(status) ? status : "unknown";
    }

    /** What {@code 410 batch_expired} says of a batch. A Pool order can be read for a shorter time than the others. */
    static String readWindowClosed(BatchView view) {
        return "The " + (view.parsed.pool == null ? 28 : 25) + "-day read window from endedAt has closed. The gateway no "
                + "longer serves the results. Keep the job file and any results you saved.";
    }
}
