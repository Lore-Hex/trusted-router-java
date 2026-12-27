package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.trustedrouter.batches.SealedFormatException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The JSON objects of sealed batches that are signed or stored, each with its fields and its size.
 *
 * <p>JSON is read in two ways, and they differ on purpose. Stored bytes are read in their one spelling:
 * the fields in their order and no others, no white space, no escape, integers in decimal, hex in lower
 * case, base64 with its padding. An answer of the API is ordinary JSON ({@link ApiAnswers}). Only an
 * object out of it that the client hashes or verifies is written again, in its one spelling, by
 * {@link #rebuild}, and those are the bytes that it checks.
 */
final class Schema {
    static final int MAX_SEAL_BYTES = 4096;
    static final int MAX_DETAIL_BYTES = 16 * 1024;
    static final int MAX_SUMMARY_BYTES = 4 * 1024 * 1024;
    /** An empty plaintext has its tag, and no request or answer is empty. */
    static final int MIN_CIPHERTEXT_BYTES = 17;

    private interface Check {
        JsonElement check(JsonElement value, String what) throws SealedFormatException;
    }

    private interface Fits {
        boolean test(int length);
    }

    private interface Rules {
        void check(JsonObject value) throws SealedFormatException;
    }

    /** {@code members} is null unless the field holds an object or a list of objects. */
    private record Field(String name, boolean optional, List<Field> members, Check check) {}

    static final Schema SEAL_BLOCK = new Schema("seal", MAX_SEAL_BYTES, Schema::checkSealBlock,
            field("v", version()),
            field("suite", suite()),
            field("key_id", hex(32)),
            field("enc", base64(Schema::isEncLength)),
            field("seal_id", hex(32)),
            object("result_key", field("suite", suite()), field("public_key", base64(Schema::isPublicLength))),
            field("count", integer(1)));

    /** The {@code seal} of a batch object: the epoch's signed receipt. */
    static final Schema API_SEAL = new Schema("seal", MAX_SEAL_BYTES, value -> { },
            field("epoch", hex(32)), field("header_hash", hex(64)), field("receipt", signature()));

    static final Schema SIGNED_REFUSAL = new Schema("signed refusal", MAX_SEAL_BYTES, value -> { },
            field("batch_id", batchId()), field("epoch", hex(32)),
            field("reason", oneOf(Canonical.REFUSAL_REASONS)), field("sig", signature()));

    static final Schema SEALED_DETAIL = new Schema("detail", MAX_DETAIL_BYTES, value -> { },
            field("enc", base64(Schema::isEncLength)),
            field("ciphertext", base64(length -> length >= MIN_CIPHERTEXT_BYTES)), field("sig", signature()));

    static final Schema RETURNED_ANSWER = new Schema("answer", 256 * 1024 * 1024, value -> { },
            field("index", integer(0)), field("run", run(true)), field("enc", base64(Schema::isEncLength)),
            field("ciphertext", base64(length -> length >= MIN_CIPHERTEXT_BYTES)), field("sig", signature()));

    static final Schema FINAL_SUMMARY = new Schema("summary", MAX_SUMMARY_BYTES, Schema::checkSummary,
            field("v", version()),
            field("batch_id", batchId()),
            field("header_hash", hex(64)),
            field("epoch", hex(32)),
            field("status", oneOf(List.of("completed", "expired", "cancelled", "failed"))),
            field("count", integer(0)),
            field("completed", integer(0)),
            field("failed", integer(0)),
            field("created_at", integer(0)),
            field("finalized_at", integer(0)),
            field("ended_at", integer(0)),
            object("usage", field("prompt_tokens", integer(0)), field("completion_tokens", integer(0)),
                    field("cost_microdollars", integer(0)), field("is_byok", trueOrFalse())),
            list("kept", field("run", run(false)), field("items", keptItems())),
            field("sig", signature()));

    private final String what;
    private final int limit;
    private final Rules rules;
    private final List<Field> fields;

    private Schema(String what, int limit, Rules rules, Field... fields) {
        this.what = what;
        this.limit = limit;
        this.rules = rules;
        this.fields = List.of(fields);
    }

    /** Stored bytes in their one spelling: the size first, then the spelling and the values. */
    JsonObject read(byte[] raw) throws SealedFormatException {
        requireSize(raw.length);
        if (!Bytes.isAscii(raw)) { throw refused("not_one_spelling", what + " holds a byte that is not ASCII"); }
        StrictJson.Document document = StrictJson.read(raw);
        if (document == null) { throw refused("not_json", what); }
        if (document.duplicate) { throw refused("duplicate_field", "a member's name appears twice"); }
        JsonObject checked = members(document.value, fields, what);
        rules.check(checked);
        // Values that passed their checks need no escape, and their numbers are whole, so this is the
        // one spelling.
        if (!Arrays.equals(spelled(checked), raw)) { throw refused("not_one_spelling", what); }
        return checked;
    }

    /** An object taken from an API answer, checked and written again in its one spelling. */
    byte[] rebuild(JsonElement value) throws SealedFormatException {
        JsonObject checked = members(inOrder(value, fields), fields, what);
        rules.check(checked);
        byte[] raw = spelled(checked);
        requireSize(raw.length);
        return raw;
    }

    /**
     * The same with only the fields checked: the rules between them, and the size, are left to the check
     * that reads the bytes.
     */
    byte[] rebuildFields(JsonElement value) throws SealedFormatException {
        return spelled(members(inOrder(value, fields), fields, what));
    }

    /** An object taken from an API answer, its fields checked. It is not written again. */
    JsonObject checkFields(JsonElement value) throws SealedFormatException {
        return members(inOrder(value, fields), fields, what);
    }

    void requireSize(long length) throws SealedFormatException {
        if (length > limit) { throw refused("too_large", what + " exceeds " + limit + " bytes"); }
    }

    /** The one spelling. One that is too long is not made: a byte more than the limit stands for it, which no check takes. */
    private byte[] spelled(JsonObject checked) throws SealedFormatException {
        try {
            return JsonText.ascii(checked, limit);
        } catch (JsonText.Refused over) {
            if (over.isTooLong()) { return new byte[limit + 1]; }
            throw refused("not_one_spelling", "an object that was checked cannot be written");
        }
    }

    private static SealedFormatException refused(String reason, String detail) {
        return new SealedFormatException(reason, detail, null);
    }

    private static JsonObject members(JsonElement value, List<Field> fields, String what)
            throws SealedFormatException {
        if (!(value instanceof JsonObject object)) { throw Values.invalid(what + " must be an object"); }
        List<String> wanted = new ArrayList<>();
        for (Field field : fields) {
            if (!field.optional() || object.has(field.name())) { wanted.add(field.name()); }
        }
        if (!wanted.equals(List.copyOf(object.keySet()))) {
            throw refused("invalid_fields", what + " does not have exactly its fields in order");
        }
        JsonObject checked = new JsonObject();
        for (Field field : fields) {
            if (!object.has(field.name())) { continue; }
            String name = what + "." + field.name();
            checked.add(field.name(), field.check().check(object.get(field.name()), name));
        }
        return checked;
    }

    /**
     * Members in the order of the one spelling. Those it does not know come last, where the check of the
     * fields refuses them.
     */
    private static JsonElement inOrder(JsonElement value, List<Field> fields) {
        if (!(value instanceof JsonObject object)) { return value; }
        JsonObject ordered = new JsonObject();
        for (Field field : fields) {
            JsonElement member = object.get(field.name());
            if (member == null) { continue; }
            if (field.members() != null && member instanceof JsonArray entries) {
                JsonArray list = new JsonArray();
                for (JsonElement entry : entries) { list.add(inOrder(entry, field.members())); }
                member = list;
            } else if (field.members() != null) {
                member = inOrder(member, field.members());
            }
            ordered.add(field.name(), member);
        }
        for (String name : object.keySet()) {
            if (!ordered.has(name)) { ordered.add(name, object.get(name)); }
        }
        return ordered;
    }

    // --- the fields ---------------------------------------------------------------------------------

    private static Field field(String name, Check check) {
        return new Field(name, false, null, check);
    }

    private static Field object(String name, Field... members) {
        List<Field> fields = List.of(members);
        return new Field(name, false, fields, (value, what) -> members(value, fields, what));
    }

    /** A list of objects, which is there only when it has one. */
    private static Field list(String name, Field... members) {
        List<Field> fields = List.of(members);
        return new Field(name, true, fields, (value, what) -> {
            if (!(value instanceof JsonArray entries) || entries.isEmpty()) {
                throw Values.invalid(what + " must be a list");
            }
            JsonArray checked = new JsonArray();
            for (JsonElement entry : entries) {
                checked.add(members(entry, fields, what + "[" + checked.size() + "]"));
            }
            return checked;
        });
    }

    private static Check version() {
        return (value, what) -> {
            Long number = Json.whole(value);
            if (number == null || number != 1) { throw Values.invalid(what + " must be 1"); }
            return new JsonPrimitive(1);
        };
    }

    private static Check integer(long minimum) {
        return (value, what) -> {
            Long number = Json.whole(value);
            if (number == null || number < minimum) {
                throw Values.invalid(what + " must be an integer from " + minimum + " to 2^53");
            }
            return new JsonPrimitive(number);
        };
    }

    private static Check hex(int digits) {
        return (value, what) -> new JsonPrimitive(Values.hex(Json.text(value), what, digits));
    }

    private static Check base64(Fits fits) {
        return (value, what) -> {
            String text = Values.base64(Json.text(value), what);
            if (!fits.test(Bytes.base64Length(text))) { throw Values.invalid(what + " has the wrong length"); }
            return value;
        };
    }

    private static Check signature() {
        return base64(length -> length == 64);
    }

    private static boolean isEncLength(int length) {
        return length == Suite.X25519.encLength || length == Suite.XWING.encLength;
    }

    private static boolean isPublicLength(int length) {
        return length == Suite.X25519.publicLength || length == Suite.XWING.publicLength;
    }

    private static Check suite() {
        return oneOf(List.of(Suite.X25519.wire, Suite.XWING.wire));
    }

    private static Check oneOf(List<String> values) {
        return (value, what) -> {
            String text = Json.text(value);
            if (text == null || !values.contains(text)) { throw Values.invalid(what + " is not one of its values"); }
            return value;
        };
    }

    private static Check trueOrFalse() {
        return (value, what) -> {
            if (Json.flag(value) == null) { throw Values.invalid(what + " must be true or false"); }
            return value;
        };
    }

    private static Check batchId() {
        return (value, what) -> new JsonPrimitive(Values.batchId(Json.text(value), what));
    }

    private static Check run(boolean allowEmpty) {
        return (value, what) -> new JsonPrimitive(Values.run(Json.text(value), what, allowEmpty));
    }

    private static Check keptItems() {
        return (value, what) -> {
            Values.eachKept(Json.text(value), (first, last) -> { });
            return value;
        };
    }

    // --- the rules between them ---------------------------------------------------------------------

    private static void checkSealBlock(JsonObject seal) throws SealedFormatException {
        if (Bytes.base64Length(Json.text(seal.get("enc")))
                != Suite.named(Json.text(seal.get("suite"))).encLength) {
            throw Values.invalid("seal.enc does not have its suite's length");
        }
        JsonElement result = seal.get("result_key");
        if (Bytes.base64Length(Json.text(Json.member(result, "public_key")))
                != Suite.named(Json.text(Json.member(result, "suite"))).publicLength) {
            throw Values.invalid("seal.result_key.public_key does not have its suite's length");
        }
    }

    private static void checkSummary(JsonObject summary) throws SealedFormatException {
        if (Json.whole(summary.get("ended_at")) > Json.whole(summary.get("finalized_at"))) {
            throw Values.invalid("ended_at is later than finalized_at");
        }
        if (Values.isPoolBatch(Json.text(summary.get("batch_id"))) != summary.has("kept")) {
            throw Values.invalid("kept is present exactly for a Pool job");
        }
        if (!(summary.get("kept") instanceof JsonArray kept)) { return; }
        Set<String> runs = new HashSet<>();
        for (JsonElement entry : kept) {
            if (!runs.add(Json.text(Json.member(entry, "run")))) { throw Values.invalid("kept names a run twice"); }
        }
        // The record's order: by the first index that each entry names.
        long previous = -1;
        for (JsonElement entry : kept) {
            long first = firstKept(Json.text(Json.member(entry, "items")));
            if (first <= previous) { throw Values.invalid("kept is not in the order of each first index"); }
            previous = first;
        }
    }

    private static long firstKept(String items) throws SealedFormatException {
        long[] first = {-1};
        int end = items.indexOf(',');
        Values.eachKept(end < 0 ? items : items.substring(0, end), (from, to) -> first[0] = from);
        return first[0];
    }
}
