package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedFormatException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The values that the formats of sealed batches are made of, and the rule of each. */
final class Values {
    static final int MAX_ENDPOINT_BYTES = 256;
    static final int MAX_MODEL_BYTES = 1024;
    static final int MAX_POOL_TEXT_BYTES = 128;

    private static final Pattern BATCH_ID = Pattern.compile("batch_(?:pool_)?[0-9a-f]{32}");
    private static final Pattern RUN = Pattern.compile("(0|[1-9][0-9]{0,18})-([1-9][0-9]{0,18})");
    private static final Pattern ITEM = Pattern.compile("(0|[1-9][0-9]{0,15})(?:-(0|[1-9][0-9]{0,15}))?");
    /** 2^63 - 1. A text of as many digits is larger exactly when it comes later in the alphabet. */
    private static final String MAX_INT64 = "9223372036854775807";

    /** Takes the first and the last index of a range. */
    interface Range {
        void accept(long first, long last) throws SealedFormatException;
    }

    private Values() {}

    static SealedFormatException invalid(String detail) {
        return new SealedFormatException("invalid_value", detail, null);
    }

    /** A text: printable ASCII other than the quotation mark and the backslash. */
    static String text(String value, String what, int limit) throws SealedFormatException {
        if (value == null) { throw invalid(what + " must be a string"); }
        if (value.isEmpty()) { throw invalid(what + " must not be empty"); }
        for (int at = 0; at < value.length(); at++) {
            char c = value.charAt(at);
            if (c < ' ' || c > '~' || c == '"' || c == '\\') {
                throw invalid(what + " holds a character a text may not hold");
            }
        }
        if (value.length() > limit) { throw invalid(what + " is longer than " + limit + " bytes"); }
        return value;
    }

    static String hex(String value, String what, int digits) throws SealedFormatException {
        if (!Bytes.isHex(value, digits)) { throw invalid(what + " must be " + digits + " lowercase hex digits"); }
        return value;
    }

    /** Standard base64 with padding, in the one spelling of its bytes. */
    static String base64(String value, String what) throws SealedFormatException {
        if (value == null || value.isEmpty()) { throw invalid(what + " must be non-empty base64"); }
        if (Bytes.base64Length(value) < 0) { throw invalid(what + " is not canonical base64"); }
        return value;
    }

    static byte[] decode(String value, String what) throws SealedFormatException {
        return Bytes.fromBase64(base64(value, what));
    }

    static boolean isBatchId(String value) {
        return value != null && BATCH_ID.matcher(value).matches();
    }

    static String batchId(String value, String what) throws SealedFormatException {
        if (!isBatchId(value)) { throw invalid(what + " is not a well-formed batch id"); }
        return value;
    }

    static boolean isPoolBatch(String batchId) throws SealedFormatException {
        return batchId(batchId, "batch_id").startsWith("batch_pool_");
    }

    /** A Pool run's name, {@code <generation>-<n>}. A managed job's answers have the empty one. */
    static String run(String value, String what, boolean allowEmpty) throws SealedFormatException {
        if (allowEmpty && value != null && value.isEmpty()) { return value; }
        if (value != null) {
            Matcher parts = RUN.matcher(value);
            if (parts.matches() && isInt64(parts.group(1)) && isInt64(parts.group(2))) { return value; }
        }
        throw invalid(what + " is not a well-formed run name");
    }

    private static boolean isInt64(String digits) {
        return digits.length() < MAX_INT64.length() || digits.compareTo(MAX_INT64) <= 0;
    }

    /** {@code items} of a kept entry: ascending {@code a} or {@code a-b}, neither overlapping nor adjacent. */
    static void eachKept(String items, Range range) throws SealedFormatException {
        if (items == null) { throw invalid("kept items"); }
        long previous = -2;
        int at = 0;
        while (at <= items.length()) {
            int comma = items.indexOf(',', at);
            int end = comma < 0 ? items.length() : comma;
            // Of any length, so it is measured before it is matched: two numbers have 33 characters.
            Matcher part = ITEM.matcher(end - at > 33 ? "" : items.substring(at, end));
            if (!part.matches()) { throw invalid("kept items"); }
            long first = Long.parseLong(part.group(1));
            long last = part.group(2) == null ? first : Long.parseLong(part.group(2));
            if (part.group(2) != null && first >= last) { throw invalid("kept items range"); }
            if (first <= previous + 1) { throw invalid("kept items order"); }
            range.accept(first, last);
            previous = last;
            at = end + 1;
        }
    }
}
