package com.trustedrouter.internal.batches;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One place in the six checks of the sealing key: the step, and the reason that a broken value has there.
 *
 * <ol>
 *   <li>The answer to {@code GET /sealing-key} and its form.
 *   <li>The attestation token: its signature by Google's key set, the issuer, the audience, its times and
 *       the claims of a production Confidential Space.
 *   <li>The token's one nonce is the binding of the exact document bytes, and the document is in its form.
 *   <li>A signed custody list: not expired, not issued ahead of the clock or of its log time, and no older
 *       than the list that the document names.
 *   <li>The token's image digest is on that list.
 *   <li>The preferred epoch can still be sealed to, with a minute to spare.
 * </ol>
 *
 * <p>No option, no environment variable and no setting changes a step or leaves one out.
 */
record Check(int step, String reason) {
    private static final Pattern IMAGE_DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");

    static SealingKeyException refuse(int step, String reason, String message) {
        return new SealingKeyException("sealing key check " + step + " refused (" + reason + "): " + message, reason,
                step);
    }

    SealingKeyException refuse(String message) {
        return refuse(step, reason, message);
    }

    /** One JSON object of at most {@code limit} bytes, with no member given twice. */
    JsonObject object(byte[] raw, int limit, String what) throws SealingKeyException {
        if (raw.length > limit) { throw refuse(what + " exceeds " + limit + " bytes"); }
        StrictJson.Document document = StrictJson.read(raw);
        if (document == null || document.duplicate || !(document.value instanceof JsonObject object)) {
            throw refuse(what + " is not one JSON object");
        }
        return object;
    }

    /** A number counts only when it is spelled as an integer. */
    long integer(JsonElement value, String what) throws SealingKeyException {
        Long number = Json.integer(value);
        if (number == null) { throw refuse(what + " must be an integer from 0 to 2^53"); }
        return number;
    }

    String text(JsonElement value, String what) throws SealingKeyException {
        String text = Json.text(value);
        if (text == null || text.isEmpty()) { throw refuse(what + " must be a non-empty string"); }
        return text;
    }

    byte[] base64(JsonElement value, String what) throws SealingKeyException {
        byte[] data = Bytes.fromBase64(Json.text(value));
        if (data == null) { throw refuse(what + " is not canonical base64"); }
        return data;
    }

    /** A part of a token. */
    byte[] base64Url(String value) throws SealingKeyException {
        byte[] data = Bytes.fromBase64Url(value);
        if (data == null) { throw refuse("not canonical base64url"); }
        return data;
    }

    String hex(JsonElement value, int digits, String what) throws SealingKeyException {
        String text = Json.text(value);
        if (!Bytes.isHex(text, digits)) { throw refuse(what + " must be " + digits + " lowercase hex digits"); }
        return text;
    }

    String imageDigest(JsonElement value, String what) throws SealingKeyException {
        String text = Json.text(value);
        if (text == null || !IMAGE_DIGEST.matcher(text).matches()) {
            throw refuse(what + " is not a sha256 image digest");
        }
        return text;
    }

    /** The object has these members and no others. */
    static boolean hasFields(JsonObject value, String... names) {
        return value.keySet().equals(Set.of(names));
    }
}
