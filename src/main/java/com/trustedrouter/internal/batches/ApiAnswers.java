package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedFormatException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Reads answers of the API as stock JSON parsers do. The bytes must be valid UTF-8 without a byte order
 * mark. Members come in any order, of a member given twice the last counts, and a number is its binary64
 * value. No key and no signature is used here: what comes out has a form and no more.
 */
final class ApiAnswers {
    /** The reason for an answer over a limit of this client. It was not looked at, so nothing is known of it. */
    static final String TOO_LARGE = "too_large";
    static final int MAX_CREATE_REPLY_BYTES = 64 * 1024;
    static final int MAX_HANDED_ON_BYTES = 4096;
    static final int MAX_REFUSAL_BYTES = 4096;
    /** The detail and what the gateway writes around it. */
    static final int MAX_REJECTED_BYTES = Schema.MAX_DETAIL_BYTES
            + "{\"error\":{\"code\":\"sealed_request_rejected\",\"detail\":}}".length();
    private static final int MAX_DETAIL_PLAINTEXT_BYTES = 8 * 1024;
    private static final int MAX_DETAIL_MESSAGE_BYTES = 4096;
    private static final Pattern DETAIL_RULE = Pattern.compile("[a-z0-9_]{1,64}");

    /** What a read of a finished job holds. */
    static final class FinishedRead {
        /** In its one spelling. */
        final byte[] summary;
        final List<ReturnedAnswer> answers;

        private FinishedRead(byte[] summary, List<ReturnedAnswer> answers) {
            this.summary = summary;
            this.answers = answers;
        }
    }

    /** What the detail of a validation error says once it is open. */
    record Detail(int index, String rule, String message) {
        @Override
        public String toString() { return "Detail[" + index + ']'; }
    }

    private ApiAnswers() {}

    private static SealedFormatException refused(String reason, String detail) {
        return new SealedFormatException(reason, detail, null);
    }

    /** An API answer: its size first, then its bytes, then ordinary JSON. */
    static JsonElement read(byte[] raw, long limit, String what) throws SealedFormatException {
        return read(raw, limit, StrictJson.MAX_MEMORY, what);
    }

    /** The same with a memory of its own for the values. */
    static JsonElement read(byte[] raw, long limit, long memory, String what) throws SealedFormatException {
        requireSize(raw, limit, what);
        requireText(raw, what);
        try {
            return StrictJson.parse(raw, StrictJson.MAX_VALUES, memory).value;
        } catch (StrictJson.TooMuch over) {
            throw refused(TOO_LARGE, what + " " + over.limit);
        } catch (StrictJson.NotJson other) {
            throw refused("not_json", what);
        }
    }

    static void requireSize(byte[] raw, long limit, String what) throws SealedFormatException {
        if (raw.length > limit) { throw refused(TOO_LARGE, what + " exceeds " + limit + " bytes"); }
    }

    private static void requireText(byte[] raw, String what) throws SealedFormatException {
        if (!Bytes.isUtf8(raw)) { throw refused("not_utf8", what); }
        if (raw.length >= 3 && raw[0] == (byte) 0xef && raw[1] == (byte) 0xbb && raw[2] == (byte) 0xbf) {
            throw refused("byte_order_mark", what);
        }
    }

    /** {@code error.code} of an error answer, or null when there is none that is a string. */
    static String errorCode(JsonElement document) {
        return Json.text(Json.member(Json.member(document, "error"), "code"));
    }

    private static byte[] errorMember(byte[] raw, int limit, String code, String name, Schema schema, String reason)
            throws SealedFormatException {
        JsonElement document = read(raw, limit, reason.replace('_', ' '));
        JsonElement member = Json.member(Json.member(document, "error"), name);
        if (!code.equals(errorCode(document)) || member == null) {
            throw refused(reason, "not the body of " + code);
        }
        return schema.rebuild(member);
    }

    /** The signed refusal of a {@code 409 sealing_key_expired} body, in its one spelling. */
    static byte[] refusal(byte[] raw) throws SealedFormatException {
        return errorMember(raw, MAX_REFUSAL_BYTES, "sealing_key_expired", "refusal", Schema.SIGNED_REFUSAL,
                "refusal_answer");
    }

    /** The sealed detail of a {@code 400 sealed_request_rejected} body, in its one spelling. */
    static byte[] detail(byte[] raw) throws SealedFormatException {
        return errorMember(raw, MAX_REJECTED_BYTES, "sealed_request_rejected", "detail", Schema.SEALED_DETAIL,
                "rejected_answer");
    }

    /**
     * The {@code seal} object of a batch object of this id (the reply to a create, a read of a running job,
     * a stored receipt handed on), in its one spelling.
     */
    static byte[] seal(JsonElement document, String batchId) throws SealedFormatException {
        if (!Json.isText(Json.member(document, "id"), batchId)) {
            throw refused("receipt_batch_id", "not an answer about this batch");
        }
        requireSealed(document);
        JsonElement seal = Json.member(document, "seal");
        return Schema.API_SEAL.rebuild(seal == null ? JsonNull.INSTANCE : seal);
    }

    private static void requireSealed(JsonElement document) throws SealedFormatException {
        if (!Json.isTrue(Json.member(document, "sealed"))) {
            throw refused("not_sealed", "the answer does not say that the batch is sealed");
        }
    }

    /** The {@code final} summary of a read, in its one spelling. Its rules and its size are left to check 1. */
    static byte[] summary(JsonElement document) throws SealedFormatException {
        if (!(document instanceof JsonObject)) { throw refused("read_answer", "not a read of a batch"); }
        requireSealed(document);
        if (!(Json.member(document, "final") instanceof JsonObject summary)) { throw refused("read_answer", "final"); }
        return Schema.FINAL_SUMMARY.rebuildFields(summary);
    }

    static FinishedRead finished(JsonElement document) throws SealedFormatException {
        byte[] summary = summary(document);
        if (!(Json.member(document, "results") instanceof JsonArray results)) {
            throw refused("read_answer", "final and results");
        }
        List<ReturnedAnswer> answers = new ArrayList<>(results.size());
        for (JsonElement result : results) { answers.add(ReturnedAnswer.of(result)); }
        return new FinishedRead(summary, answers);
    }

    /**
     * The plaintext of a validation error's detail: ordinary JSON, not in one spelling. Members that it does
     * not know are ignored.
     */
    static Detail detailPlaintext(byte[] raw, int count) throws SealedFormatException {
        JsonElement value = read(raw, MAX_DETAIL_PLAINTEXT_BYTES, "detail plaintext");
        if (!(value instanceof JsonObject)) { throw Values.invalid("detail plaintext must be an object"); }
        for (String name : List.of("index", "rule", "message")) {
            if (Json.member(value, name) == null) { throw refused("invalid_fields", "detail plaintext lacks " + name); }
        }
        Long index = Json.whole(Json.member(value, "index"));
        if (index == null || index >= count) { throw Values.invalid("detail index"); }
        String rule = Json.text(Json.member(value, "rule"));
        if (rule == null || !DETAIL_RULE.matcher(rule).matches()) { throw Values.invalid("detail rule"); }
        String message = Json.text(Json.member(value, "message"));
        if (message == null) { throw Values.invalid("detail message"); }
        // Each half of a surrogate pair that stands alone is read as U+FFFD.
        String wellFormed = Bytes.wellFormed(message);
        if (wellFormed.getBytes(StandardCharsets.UTF_8).length > MAX_DETAIL_MESSAGE_BYTES) {
            throw Values.invalid("detail message is longer than 4096 bytes");
        }
        return new Detail(index.intValue(), rule, wellFormed);
    }

    /**
     * The reply to a create. It can be a batch object of 64 KiB, or a receipt of 4 KiB that another
     * instance handed on. For a larger body, a look for a member {@code status} at the top comes before
     * anything is parsed: a handed-on receipt has none.
     */
    static JsonElement createReply(byte[] raw) throws SealedFormatException {
        String what = "create reply";
        boolean large = raw.length > MAX_HANDED_ON_BYTES;
        if (large && raw.length <= MAX_CREATE_REPLY_BYTES) {
            requireText(raw, what);
            if (!hasStatusName(raw)) { throw refused(TOO_LARGE, "a handed-on answer exceeds 4096 bytes"); }
        }
        JsonElement document = read(raw, MAX_CREATE_REPLY_BYTES, what);
        if (large && document instanceof JsonObject reply && !reply.has("status")) {
            throw refused(TOO_LARGE, "a handed-on answer exceeds 4096 bytes");
        }
        return document;
    }

    /**
     * Whether a member {@code status} seems to stand in the outermost object. It skips quoted text and
     * nested containers in one pass. The parser stays responsible for the syntax and the values.
     */
    private static boolean hasStatusName(byte[] raw) {
        int depth = 0;
        for (int at = 0; at < raw.length; at++) {
            if (raw[at] == '{' || raw[at] == '[') { depth++; }
            if (raw[at] == '}' || raw[at] == ']') { depth--; }
            if (raw[at] != '"') { continue; }
            int start = at++;
            while (at < raw.length && raw[at] != '"') { at += raw[at] == '\\' ? 2 : 1; }
            // Its six letters have 36 characters when each of them is an escape.
            if (depth != 1 || at >= raw.length || at - start > 37) { continue; }
            StrictJson.Document name = StrictJson.read(Arrays.copyOfRange(raw, start, at + 1));
            if (name == null || !Json.isText(name.value, "status")) { continue; }
            int next = at + 1;
            while (next < raw.length && (raw[next] == ' ' || raw[next] == '\t' || raw[next] == '\n'
                    || raw[next] == '\r')) { next++; }
            if (next < raw.length && raw[next] == ':') { return true; }
        }
        return false;
    }
}
