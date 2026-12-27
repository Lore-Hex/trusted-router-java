package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.Vectors.b64;
import static com.trustedrouter.internal.batches.Vectors.utf8;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.trustedrouter.batches.SealedBatchException;
import com.trustedrouter.batches.SealedCheckException;
import com.trustedrouter.batches.SealedFormatException;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

/**
 * The rules of the byte formats and of the checks, one at a time: each case is right but for one thing. The
 * shared vectors give whole objects, and do not reach every rule alone.
 */
class FormatRulesTest {
    private static final String ID = "batch_" + "0123456789abcdef".repeat(2);
    private static final String POOL_ID = ID.replace("batch_", "batch_pool_");
    private static final String ZEROS = "0".repeat(32);

    private interface Reads {
        Object read(String value) throws SealedFormatException;
    }

    private static void oneForm(Reads reads, List<String> right, List<String> wrong) throws Exception {
        for (String value : right) { assertThat(reads.read(value)).isEqualTo(value); }
        for (String value : wrong) { refused("invalid_value", "", value, () -> reads.read(value)); }
        refused("invalid_value", () -> reads.read(null));
    }

    // --- values --------------------------------------------------------------------------------------------

    @Test
    void aTextIsPrintableAsciiOfItsLength() throws Exception {
        oneForm(value -> Values.text(value, "text", 5), List.of(" ", "~a/b,", "<&>'"),
                List.of("", "a\"", "a\\", "a\n", "a\u007f", "\u00e9", "123456", "\ud800"));
    }

    @Test
    void hexadecimalHasItsLengthAndLowerCase() throws Exception {
        oneForm(value -> Values.hex(value, "id", 32), List.of("0123456789abcdef".repeat(2)),
                List.of("", "0".repeat(31), "0".repeat(33), "A".repeat(32), "g".repeat(32)));
    }

    @Test
    void aBatchIdHasOneForm() throws Exception {
        oneForm(value -> Values.batchId(value, "id"), List.of(ID, POOL_ID), List.of("", ID.substring(1),
                ID.substring(0, ID.length() - 1), ID + "0", ID + "\n", "x" + ID, ID.toUpperCase(Locale.ROOT),
                ID.replace("_", "_other_")));
        assertThat(Values.isPoolBatch(POOL_ID)).isTrue();
        assertThat(Values.isPoolBatch(ID)).isFalse();
    }

    @Test
    void aRunIsNamedByTwoNumbersOf64Bits() throws Exception {
        String most = "9223372036854775807";
        String more = "9223372036854775808";
        oneForm(value -> Values.run(value, "run", false), List.of("0-1", "1-12", most + "-" + most),
                List.of("", "1", "1-0", "01-1", "1-01", "-1-1", "1-1-1", "a-1", more + "-1", "1-" + more, "1-1" + "0".repeat(19)));
        assertThat(Values.run("", "run", true)).isEmpty();
    }

    @Test
    void base64OfAFormatIsNotEmpty() throws Exception {
        assertThat(Values.decode("YQ==", "bytes")).containsExactly('a');
        for (String value : List.of("", "YQ", "YR==", "YQ==\n", "-_-_")) {
            refused("invalid_value", "", value, () -> Values.decode(value, "bytes"));
        }
    }

    private static List<List<Long>> kept(String items) throws SealedFormatException {
        List<List<Long>> ranges = new ArrayList<>();
        Values.eachKept(items, (first, last) -> ranges.add(List.of(first, last)));
        return ranges;
    }

    @Test
    void theKeptItemsOfARunAscendAndNeitherOverlapNorTouch() throws Exception {
        assertThat(kept("0")).containsExactly(List.of(0L, 0L));
        assertThat(kept("0-2,4,6-9007199254740993")).containsExactly(List.of(0L, 2L), List.of(4L, 4L),
                List.of(6L, 9007199254740993L));
        assertThat(kept("9999999999999998-9999999999999999")).hasSize(1);
        for (String items : new String[] {null, "", "a", "01", "1-", "-1", "1,,3", "0,", ",0", "0 ", "10000000000000000",
                "2-1", "1-1", "3,1", "0,1", "0-2,2", "0-2,3-4", "1-2-3", "0-10000000000000000", "0".repeat(100)}) {
            refused("invalid_value", "", items, () -> kept(items));
        }
    }

    private static JsonArray keptList(String... runsAndItems) {
        JsonArray list = new JsonArray();
        for (int at = 0; at < runsAndItems.length; at += 2) {
            JsonObject entry = new JsonObject();
            if (runsAndItems[at] != null) { entry.addProperty("run", runsAndItems[at]); }
            entry.addProperty("items", runsAndItems[at + 1]);
            list.add(entry);
        }
        return list;
    }

    @Test
    void theKeptRunsNameEachIndexOnce() throws Exception {
        assertThat(FinishedJob.keptRuns(keptList("1-1", "0,2", "2-1", "1"), 3)).containsExactly("1-1", "2-1", "1-1");
        JsonArray number = new JsonArray();
        number.add(1);
        Map<String, JsonElement> cases = new LinkedHashMap<>();
        cases.put("must be a list", new JsonObject());
        cases.put("kept entry", number);
        cases.put("run name", keptList(null, "0-2"));
        cases.put("kept run is not a well-formed run name", keptList("", "0-2"));
        cases.put("beyond count", keptList("1-1", "0-3"));
        cases.put("twice", keptList("1-1", "0-1", "2-1", "1-2"));
        cases.put("every index", keptList("1-1", "0-1"));
        cases.forEach((detail, value) -> refused("invalid_value", detail, detail, () -> FinishedJob.keptRuns(value, 3)));
    }

    // --- the header -----------------------------------------------------------------------------------------

    private static Vectors.Case headerCase(String name) {
        return Vectors.cases("header-and-id.json", "cases").stream().filter(entry -> entry.text("name").equals(name))
                .findFirst().orElseThrow();
    }

    /** The fields of the Pool case's header, with one of them changed. */
    private static byte[] headerWith(int place, byte[] value) throws SealedFormatException {
        Header header = Header.parse(b64(headerCase("pool-x25519").text("header_b64")));
        byte[][] fields = {Bytes.u64(1), utf8(header.suite.wire), utf8(header.epoch), utf8(header.endpoint),
                utf8(header.model), Bytes.u64(header.count), utf8(header.owner), header.sealId,
                utf8(header.resultSuite.wire), header.resultPublic, header.pool.headerBlock()};
        if (place >= 0) { fields[place] = value; }
        return Canonical.canonical("header", fields);
    }

    @Test
    void aHeaderIsRefusedForOneFieldAtATime() throws Exception {
        byte[] header = b64(headerCase("pool-x25519").text("header_b64"));
        assertThat(headerWith(-1, null)).isEqualTo(header);
        byte[] otherLabel = header.clone();
        otherLabel[0] = 'x';
        byte[] cutLength = headerWith(10, new byte[0]);
        byte[] threeTerms = Canonical.canonical("header-pool", utf8("1"), utf8("1h"), utf8("spot"));
        Map<byte[], String> cases = new LinkedHashMap<>();
        cases.put(otherLabel, "label");
        cases.put(new byte[0], "label");
        cases.put(Arrays.copyOf(cutLength, cutLength.length - 1), "truncated length");
        cases.put(Arrays.copyOf(header, header.length - 1), "truncated field");
        cases.put(Arrays.copyOf(header, header.length + 1), "trailing bytes");
        cases.put(headerWith(0, Bytes.u64(2)), "invalid_header: v");
        cases.put(headerWith(0, new byte[] {1}), "8 bytes");
        cases.put(headerWith(5, new byte[] {1}), "8 bytes");
        cases.put(headerWith(1, utf8("other")), "breaks its rule");
        cases.put(headerWith(2, utf8("A".repeat(32))), "breaks its rule");
        cases.put(headerWith(3, new byte[0]), "breaks its rule");
        cases.put(headerWith(4, utf8("\u00e9")), "breaks its rule");
        cases.put(headerWith(5, Bytes.u64(0)), "breaks its rule");
        cases.put(headerWith(5, Bytes.u64(50_001)), "breaks its rule");
        cases.put(headerWith(5, Bytes.u64(-1)), "breaks its rule");
        cases.put(headerWith(5, Bytes.u64((1L << 32) + 3)), "breaks its rule");
        cases.put(headerWith(6, utf8("0".repeat(63))), "breaks its rule");
        cases.put(headerWith(7, new byte[15]), "breaks its rule");
        cases.put(headerWith(8, utf8(Suite.XWING.wire)), "breaks its rule");
        cases.put(headerWith(9, new byte[33]), "breaks its rule");
        cases.put(headerWith(10, threeTerms), "truncated");
        cases.put(headerWith(10, Canonical.canonical("header-pool", utf8("1"), utf8("1h"), utf8("spot"), utf8(""))),
                "breaks its rule");
        cases.forEach((raw, detail) -> refused("invalid_header", detail, detail, () -> Header.parse(raw)));
        // A length of 2^32 - 1 asks for no memory.
        byte[] huge = headerWith(0, Bytes.u64(1));
        Arrays.fill(huge, Canonical.canonical("header").length, Canonical.canonical("header").length + 4, (byte) 0xff);
        refused("invalid_header", "truncated field", "", () -> Header.parse(huge));
        refused("header_too_large", () -> Header.parse(Arrays.copyOf(header, 4097)));
        refused("invalid_header", "trailing", "", () -> Header.parse(Arrays.copyOf(header, 4096)));
    }

    @Test
    void aViewIsMadeOfPartsThatFit() throws Exception {
        Vectors.Case entry = headerCase("pool-x25519");
        byte[] header = b64(entry.text("header_b64"));
        byte[] enc = b64(entry.text("enc_b64"));
        byte[] signer = Vectors.signing("epoch");
        BatchView view = new BatchView(header, enc, ZEROS, signer);
        assertThat(view.batchId).isEqualTo(entry.text("batch_id"));
        refused("invalid_value", "enc", "", () -> new BatchView(header, Arrays.copyOf(enc, 31), ZEROS, signer));
        refused("invalid_value", "32 bytes", "", () -> new BatchView(header, enc, ZEROS, Arrays.copyOf(signer, 31)));
        refused("invalid_value", "epoch", "", () -> new BatchView(header, enc, "0", signer));
        // It is a copy, so nothing that is done to the bytes later changes what is checked.
        header[0] = 0;
        enc[0] ^= 1;
        assertThat(Canonical.batchId(view.header, view.enc, true)).isEqualTo(view.batchId);
    }

    @Test
    void anOwnerIsMadeOfEveryByteOfAPrintableBearer() throws Exception {
        StringBuilder every = new StringBuilder();
        for (char c = '!'; c <= '~'; c++) { every.append(c); }
        assertThat(Header.ownerOf(every.toString())).isEqualTo(Bytes.hex(Bytes.sha256(utf8(every.toString()))));
        for (String bearer : new String[] {null, "", "a b", "a\n", "a\u007f", "\u00e0"}) {
            SealedBatchException error = refused("invalid_value", () -> Header.ownerOf(bearer));
            assertThat(error.getMessage()).isEqualTo("invalid_value: the API key must be printable ASCII without spaces");
        }
    }

    // --- objects in one spelling ------------------------------------------------------------------------------

    private static JsonObject sample(String object) {
        return Vectors.cases("spelling.json", "objects").stream().filter(entry -> entry.text("object").equals(object))
                .map(entry -> StrictJson.read(utf8(entry.text("valid_json"))).value.getAsJsonObject()).findFirst()
                .orElseThrow();
    }

    private static JsonObject changed(JsonObject value, Consumer<JsonObject> edit) {
        JsonObject copy = value.deepCopy();
        edit.accept(copy);
        return copy;
    }

    @Test
    void anObjectIsRefusedForOneRuleAtATime() throws Exception {
        JsonObject summary = sample("final summary");
        JsonObject seal = sample("seal block of a create");
        JsonObject answer = sample("answer as returned");
        JsonObject detail = sample("sealed detail of a validation error");
        long finalized = summary.get("finalized_at").getAsLong();
        JsonObject otherKey = seal.getAsJsonObject("result_key").deepCopy();
        otherKey.addProperty("public_key", Bytes.base64(new byte[1216]));
        otherKey.addProperty("suite", Suite.X25519.wire);
        record Row(String detail, Schema schema, JsonObject value) {}
        for (Row row : List.of(
                new Row("v must be 1", Schema.FINAL_SUMMARY, changed(summary, v -> v.addProperty("v", 2))),
                new Row("completed", Schema.FINAL_SUMMARY, changed(summary, v -> v.addProperty("completed", (1L << 53) + 2))),
                new Row("failed", Schema.FINAL_SUMMARY, changed(summary, v -> v.addProperty("failed", -1))),
                new Row("failed", Schema.FINAL_SUMMARY, changed(summary, v -> v.addProperty("failed", 0.5))),
                new Row("status", Schema.FINAL_SUMMARY, changed(summary, v -> v.addProperty("status", "running"))),
                new Row("is_byok", Schema.FINAL_SUMMARY,
                        changed(summary, v -> v.getAsJsonObject("usage").addProperty("is_byok", 1))),
                new Row("usage must be an object", Schema.FINAL_SUMMARY, changed(summary, v -> v.add("usage", new JsonArray()))),
                new Row("kept must be a list", Schema.FINAL_SUMMARY, changed(summary, v -> v.add("kept", new JsonArray()))),
                new Row("ended_at", Schema.FINAL_SUMMARY, changed(summary, v -> v.addProperty("ended_at", finalized + 1))),
                new Row("exactly for a Pool job", Schema.FINAL_SUMMARY, changed(summary, v -> v.addProperty("batch_id", ID))),
                new Row("run twice", Schema.FINAL_SUMMARY, changed(summary, v -> v.add("kept", keptList("1-1", "0", "1-1", "2")))),
                new Row("order", Schema.FINAL_SUMMARY, changed(summary, v -> v.add("kept", keptList("1-1", "2", "2-1", "0")))),
                new Row("order", Schema.FINAL_SUMMARY, changed(summary, v -> v.add("kept", keptList("1-1", "0", "2-1", "0-1")))),
                new Row("enc does not have", Schema.SEAL_BLOCK,
                        changed(seal, v -> v.addProperty("enc", Bytes.base64(new byte[1120])))),
                new Row("public_key does not have", Schema.SEAL_BLOCK, changed(seal, v -> v.add("result_key", otherKey))),
                new Row("count must be an integer from 1", Schema.SEAL_BLOCK, changed(seal, v -> v.addProperty("count", 0))),
                new Row("suite", Schema.SEAL_BLOCK, changed(seal, v -> v.addProperty("suite", "other"))),
                new Row("wrong length", Schema.SEALED_DETAIL,
                        changed(detail, v -> v.addProperty("ciphertext", Bytes.base64(new byte[16])))),
                new Row("wrong length", Schema.RETURNED_ANSWER,
                        changed(answer, v -> v.addProperty("enc", Bytes.base64(new byte[33])))),
                new Row("wrong length", Schema.RETURNED_ANSWER,
                        changed(answer, v -> v.addProperty("ciphertext", Bytes.base64(new byte[16])))),
                new Row("wrong length", Schema.RETURNED_ANSWER,
                        changed(answer, v -> v.addProperty("sig", Bytes.base64(new byte[63])))))) {
            refused("invalid_value", row.detail(), row.detail(), () -> row.schema().rebuild(row.value()));
            refused("invalid_value", row.detail(), row.detail(), () -> row.schema().read(JsonText.ascii(row.value())));
        }
        // The least that a ciphertext can hold is one byte, and its tag.
        JsonObject least = changed(detail, v -> v.addProperty("ciphertext", Bytes.base64(new byte[17])));
        assertThat(Schema.SEALED_DETAIL.read(Schema.SEALED_DETAIL.rebuild(least))).isEqualTo(least);
    }

    private static byte[] latin1(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void storedBytesAreRefusedByWhatBreaksTheirSpelling() throws Exception {
        JsonObject summary = sample("final summary");
        String text = new String(JsonText.ascii(summary), StandardCharsets.US_ASCII);
        assertThat(Schema.FINAL_SUMMARY.read(latin1(text))).isEqualTo(summary);
        refused("not_one_spelling", "not ASCII", "", () -> Schema.FINAL_SUMMARY.read(
                latin1(text.replace("completed", "completed\u00e9"))));
        refused("not_json", () -> Schema.FINAL_SUMMARY.read(latin1(text.substring(1))));
        refused("duplicate_field", () -> Schema.FINAL_SUMMARY.read(latin1(text.replace("\"v\":1", "\"v\":1,\"v\":1"))));
        refused("invalid_fields", () -> Schema.FINAL_SUMMARY.read(
                latin1(text.replaceFirst("\"v\":1,(\"batch_id\":\"[^\"]+\")", "$1,\"v\":1"))));
        refused("invalid_fields", () -> Schema.FINAL_SUMMARY.read(latin1(text.replace("\"v\":1", "\"v\":1,\"w\":1"))));
        refused("invalid_fields", () -> Schema.FINAL_SUMMARY.read(latin1(text.replace("\"v\":1,", ""))));
        refused("invalid_value", "must be an object", "", () -> Schema.FINAL_SUMMARY.read(latin1("[]")));
        refused("too_large", () -> Schema.FINAL_SUMMARY.read(new byte[Schema.MAX_SUMMARY_BYTES + 1]));
        for (List<String> change : List.of(List.of("\"v\":1", "\"v\":1.0"), List.of("\"v\":1", "\"v\":1e0"),
                List.of("\"failed\":1", "\"failed\":-0"), List.of(",", ", "), List.of("completed", "\\u0063ompleted"),
                List.of("\"completed\":", "\"\\u0063ompleted\":"))) {
            assertThat(text).contains(change.get(0));
            refused("not_one_spelling", "", change.get(1),
                    () -> Schema.FINAL_SUMMARY.read(latin1(text.replaceFirst(Pattern.quote(change.get(0)),
                            Matcher.quoteReplacement(change.get(1))))));
        }
    }

    /** What comes in an answer of the API may have been written by a program that spells a number in its own way. */
    @Test
    void aWholeNumberInAnySpellingIsWrittenInTheOneOfItsFormat() throws Exception {
        String text = new String(JsonText.ascii(sample("final summary")), StandardCharsets.US_ASCII);
        for (String spelled : List.of("1.0", "1e0", "10e-1")) {
            String other = text.replace("\"failed\":1", "\"failed\":" + spelled);
            assertThat(other).isNotEqualTo(text);
            assertThat(Schema.FINAL_SUMMARY.rebuild(StrictJson.read(latin1(other)).value)).isEqualTo(latin1(text));
        }
    }

    @Test
    void anObjectThatIsWrittenAgainHasItsSizeAsWell() throws Exception {
        JsonObject detail = sample("sealed detail of a validation error");
        detail.addProperty("ciphertext", Bytes.base64(new byte[13 * 1024]));
        refused("too_large", () -> Schema.SEALED_DETAIL.rebuild(detail));
        assertThat(Schema.SEALED_DETAIL.rebuildFields(detail)).hasSizeGreaterThan(Schema.MAX_DETAIL_BYTES);
    }

    /** Every other index from ten million on, as a kept entry names them, in a text of this length. */
    static String items(int length) {
        StringBuilder items = new StringBuilder(length);
        long index = 10_000_000;
        for (; length - items.length() > 16; index += 2) { items.append(index).append(','); }
        // The last one takes the 8 to 16 characters that are left.
        int left = length - items.length();
        return items.append(left == 8 ? String.valueOf(index) : "1" + "0".repeat(left - 1)).toString();
    }

    /** Of a summary over its limit no more is held than shows its size, whatever an answer says. */
    @Test
    void anObjectOverItsLimitIsNotWrittenAgain() throws Exception {
        int most = Schema.MAX_SUMMARY_BYTES;
        JsonObject summary = sample("final summary");
        JsonObject kept = Vectors.parse("{\"run\":\"9-1\",\"items\":\"\"}");
        JsonArray all = new JsonArray();
        all.add(kept);
        summary.add("kept", all);
        int items = most - JsonText.ascii(summary).length;
        kept.addProperty("items", items(items));
        assertThat(Schema.FINAL_SUMMARY.rebuildFields(summary)).hasSize(most).startsWith('{');
        for (int more : new int[] {1, 2 * most}) {
            kept.addProperty("items", items(items + more));
            byte[] over = Schema.FINAL_SUMMARY.rebuildFields(summary);
            assertThat(Arrays.equals(over, new byte[most + 1])).isTrue();
            refused("too_large", () -> Schema.FINAL_SUMMARY.read(over));
        }
    }

    /** Written here once more, field by field. That it is what the other clients write is shown by the shared vectors. */
    private static byte[] fields(String label, byte[]... fields) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.write(utf8("trustedrouter-sealed-v1/batch-" + label));
        out.write(0);
        for (byte[] field : fields) {
            out.writeInt(field.length);
            out.write(field);
        }
        return bytes.toByteArray();
    }

    @Test
    void whatIsSignedOrBoundHasALabelAndEveryFieldInItsPlace() throws Exception {
        String headerHash = "0123456789abcdef".repeat(4);
        byte[] id = utf8(ID);
        byte[] hash = Bytes.fromHex(headerHash);
        byte[] enc = {1};
        byte[] text = {2};
        byte[] sums = Bytes.concat(Bytes.sha256(enc), Bytes.sha256(text));
        byte[] encSum = Arrays.copyOf(sums, 32);
        byte[] textSum = Arrays.copyOfRange(sums, 32, 64);
        assertThat(Canonical.receipt(ID, headerHash)).isEqualTo(fields("receipt", id, hash));
        assertThat(Canonical.refusal(ID, headerHash, "seal_window_closed"))
                .isEqualTo(fields("refusal", id, hash, utf8("seal_window_closed")));
        assertThat(Canonical.detailInfo(ID, headerHash)).isEqualTo(fields("create-error", id, hash));
        assertThat(Canonical.detail(ID, headerHash, enc, text))
                .isEqualTo(fields("create-error-sig", id, hash, encSum, textSum));
        assertThat(Canonical.answerInfo(ID, headerHash, 3, 5, "1-2"))
                .isEqualTo(fields("answer", id, hash, Bytes.u64(3), Bytes.u64(5), utf8("1-2")));
        assertThat(Canonical.answer(ID, headerHash, 3, 5, "1-2", enc, text)).isEqualTo(
                fields("answer-sig", id, hash, Bytes.u64(3), Bytes.u64(5), utf8("1-2"), encSum, textSum));
        assertThat(Canonical.summary(ID, utf8("{\"v\":1,\"sig\":\"a\"}")))
                .isEqualTo(fields("final", id, Bytes.sha256(utf8("{\"v\":1}"))));
        assertThat(Canonical.itemData(4)).isEqualTo(fields("item", Bytes.u64(4)));
        String digest = Bytes.hex(Bytes.sha256(fields("id", text, enc))).substring(0, 32);
        assertThat(Canonical.batchId(text, enc, false)).isEqualTo("batch_" + digest);
        assertThat(Canonical.batchId(text, enc, true)).isEqualTo("batch_pool_" + digest);
    }

    @Test
    void aSummaryHasOneSignature() {
        refused("invalid_value", () -> Canonical.summary(ID, utf8("{\"v\":1,\"sig\":\"a\",\"sig\":\"b\"}")));
        refused("invalid_value", () -> Canonical.summary(ID, utf8("{\"v\":1}")));
        refused("invalid_value", () -> Canonical.refusal(ID, "0".repeat(64), "other"));
        refused("invalid_value", () -> Canonical.receipt("other", "0".repeat(64)));
        refused("invalid_value", () -> Canonical.receipt(ID, "0".repeat(63)));
    }

    // --- answers of the API --------------------------------------------------------------------------------------

    @Test
    void anAnswerIsReadForItsSizeThenItsBytesThenItsJson() throws Exception {
        assertThat(ApiAnswers.read(utf8("{}"), 2, "answer")).isEqualTo(new JsonObject());
        refused("too_large", () -> ApiAnswers.read(utf8("{} "), 2, "answer"));
        refused("not_utf8", () -> ApiAnswers.read(new byte[] {'"', (byte) 0xff, '"'}, 9, "answer"));
        refused("byte_order_mark", () -> ApiAnswers.read(utf8("\ufeff{}"), 9, "answer"));
        refused("byte_order_mark", () -> ApiAnswers.read(utf8("\ufeff"), 9, "answer"));
        refused("not_json", () -> ApiAnswers.read(utf8("{}x"), 9, "answer"));
        assertThat(ApiAnswers.errorCode(JsonParser.parseString("{\"error\":{\"code\":\"a\"}}"))).isEqualTo("a");
        for (String none : List.of("{\"error\":{\"code\":1}}", "{\"error\":[]}", "[]", "{}", "{\"error\":{}}", "null")) {
            assertThat(ApiAnswers.errorCode(JsonParser.parseString(none))).as(none).isNull();
        }
    }

    @Test
    void aDetailNamesARequestOfTheBatchAndARule() throws Exception {
        JsonObject detail = JsonParser.parseString("{\"index\":2,\"rule\":\"a_1\",\"message\":\"m\",\"more\":1}").getAsJsonObject();
        assertThat(ApiAnswers.detailPlaintext(utf8(detail.toString()), 3)).isEqualTo(new ApiAnswers.Detail(2, "a_1", "m"));
        for (List<String> row : List.of(List.of("index", "3"), List.of("index", "-1"), List.of("index", "0.5"),
                List.of("index", "\"1\""), List.of("rule", "\"\""), List.of("rule", "\"a b\""), List.of("rule", "\"A\""),
                List.of("rule", "\"" + "a".repeat(65) + "\""), List.of("rule", "1"), List.of("message", "1"),
                List.of("message", "\"" + "a".repeat(4097) + "\""))) {
            byte[] other = utf8(changed(detail, v -> v.add(row.get(0), JsonParser.parseString(row.get(1)))).toString());
            refused("invalid_value", "detail " + row.get(0), row.toString(), () -> ApiAnswers.detailPlaintext(other, 3));
        }
        for (String name : List.of("index", "rule", "message")) {
            refused("invalid_fields", "lacks " + name, "",
                    () -> ApiAnswers.detailPlaintext(utf8(changed(detail, v -> v.remove(name)).toString()), 3));
        }
        refused("invalid_value", "an object", "", () -> ApiAnswers.detailPlaintext(utf8("[]"), 3));
        String most = detail + " ".repeat(8192 - detail.toString().length());
        assertThat(ApiAnswers.detailPlaintext(utf8(most), 3).index()).isEqualTo(2);
        refused("too_large", () -> ApiAnswers.detailPlaintext(utf8(most + " "), 3));
    }

    @Test
    void anErrorAnswerIsReadForItsOwnCode() throws Exception {
        JsonObject refusal = sample("signed refusal");
        assertThat(ApiAnswers.refusal(utf8("{\"error\":{\"code\":\"sealing_key_expired\",\"refusal\":" + refusal + "}}")))
                .isEqualTo(JsonText.ascii(refusal));
        for (String error : List.of("\"code\":\"other\",\"refusal\":" + refusal, "\"code\":\"sealing_key_expired\"",
                "\"refusal\":" + refusal)) {
            refused("refusal_answer", "", error, () -> ApiAnswers.refusal(utf8("{\"error\":{" + error + "}}")));
        }
    }

    @Test
    void aReadHasASummaryAndAListOfAnswers() throws Exception {
        JsonObject read = new JsonObject();
        read.addProperty("sealed", true);
        read.add("final", sample("final summary"));
        JsonArray results = new JsonArray();
        results.add(sample("answer as returned"));
        read.add("results", results);
        assertThat(ApiAnswers.finished(read).answers).hasSize(1);
        refused("read_answer", () -> ApiAnswers.finished(changed(read, v -> v.add("results", new JsonObject()))));
        refused("read_answer", () -> ApiAnswers.finished(changed(read, v -> v.add("final", new JsonArray()))));
        refused("read_answer", () -> ApiAnswers.finished(changed(read, v -> v.remove("final"))));
        refused("read_answer", () -> ApiAnswers.finished(new JsonArray()));
        for (JsonElement flag : List.of(new JsonPrimitive(false), new JsonPrimitive("true"), new JsonPrimitive(1), JsonNull.INSTANCE)) {
            refused("not_sealed", () -> ApiAnswers.finished(changed(read, v -> v.add("sealed", flag))));
        }
        refused("not_sealed", () -> ApiAnswers.finished(changed(read, v -> v.remove("sealed"))));
    }

    // --- the checks, on what an epoch signed ------------------------------------------------------------------------

    /** A batch of the vectors, in an epoch with another name that signs with the vectors' key. */
    private static BatchView view(String name) throws SealedFormatException {
        Vectors.Case entry = headerCase(name);
        return new BatchView(b64(entry.text("header_b64")), b64(entry.text("enc_b64")), ZEROS, Vectors.signing("epoch"));
    }

    private static String signed(byte[] message) {
        return Bytes.base64(Vectors.sign("epoch", message));
    }

    @Test
    void aReceiptAndARefusalNameTheJobsEpochWhichTheirSignaturesDoNotCover() throws Exception {
        BatchView view = view("managed-x25519");
        JsonObject seal = new JsonObject();
        seal.addProperty("epoch", ZEROS);
        seal.addProperty("header_hash", view.headerHash);
        seal.addProperty("receipt", signed(Canonical.receipt(view.batchId, view.headerHash)));
        JsonObject object = new JsonObject();
        object.addProperty("id", view.batchId);
        object.addProperty("sealed", true);
        object.add("seal", seal);
        assertThat(Evidence.batchObject(view, object)).isEqualTo(seal.get("receipt").getAsString());
        refused("receipt_epoch", () -> Evidence.batchObject(view,
                changed(object, v -> v.getAsJsonObject("seal").addProperty("epoch", "1".repeat(32)))));
        refused("receipt_header_hash", () -> Evidence.batchObject(view,
                changed(object, v -> v.getAsJsonObject("seal").addProperty("header_hash", "1".repeat(64)))));
        refused("receipt_batch_id", () -> Evidence.batchObject(view, changed(object, v -> v.addProperty("id", ID))));
        refused("not_sealed", () -> Evidence.batchObject(view, changed(object, v -> v.addProperty("sealed", false))));
        refused("invalid_value", () -> Evidence.batchObject(view, changed(object, v -> v.remove("seal"))));

        String reason = Canonical.REFUSAL_REASONS.get(0);
        JsonObject refusal = new JsonObject();
        refusal.addProperty("batch_id", view.batchId);
        refusal.addProperty("epoch", ZEROS);
        refusal.addProperty("reason", reason);
        refusal.addProperty("sig", signed(Canonical.refusal(view.batchId, view.headerHash, reason)));
        assertThat(Evidence.storedRefusal(view, Bytes.base64(JsonText.ascii(refusal))).refusalReason).isEqualTo(reason);
        refused("refusal_epoch", () -> Evidence.storedRefusal(view,
                Bytes.base64(JsonText.ascii(changed(refusal, v -> v.addProperty("epoch", "1".repeat(32)))))));
        refused("refusal_batch_id", () -> Evidence.storedRefusal(view,
                Bytes.base64(JsonText.ascii(changed(refusal, v -> v.addProperty("batch_id", ID))))));
    }

    private static ReturnedAnswer answer(BatchView view, long index, String run, byte[] enc) throws IOException {
        byte[] ciphertext = new byte[17];
        JsonObject answer = new JsonObject();
        answer.addProperty("index", index);
        answer.addProperty("run", run);
        answer.addProperty("enc", Bytes.base64(enc));
        answer.addProperty("ciphertext", Bytes.base64(ciphertext));
        answer.addProperty("sig", signed(Canonical.answer(view.batchId, view.headerHash, index, view.parsed.count, run, enc,
                ciphertext)));
        return ReturnedAnswer.of(answer);
    }

    private static void refusedCheck(int check, String reason, ThrowingCallable call) {
        assertThat(((SealedCheckException) refused(reason, call)).getCheck()).isEqualTo(check);
    }

    @Test
    void oneAnswerIsEvidenceOnlyAtAnIndexAndInARunThatTheJobCanHave() throws Exception {
        BatchView managed = view("managed-x25519");
        BatchView pool = view("pool-x25519");
        byte[] enc = new byte[32];
        FinishedJob.checkSingle(answer(managed, managed.parsed.count - 1, "", enc), managed);
        FinishedJob.checkSingle(answer(pool, 0, "1-1", enc), pool);
        refusedCheck(2, "answer_index", () -> FinishedJob.checkSingle(answer(managed, managed.parsed.count, "", enc), managed));
        refusedCheck(3, "answer_run", () -> FinishedJob.checkSingle(answer(managed, 0, "1-1", enc), managed));
        refusedCheck(3, "answer_run", () -> FinishedJob.checkSingle(answer(pool, 0, "", enc), pool));
        refusedCheck(3, "answer_enc_length", () -> FinishedJob.checkSingle(answer(managed, 0, "", new byte[1120]), managed));
        ReturnedAnswer signed = answer(managed, 0, "", enc);
        signed.ciphertext[0] ^= 1;
        refusedCheck(3, "answer_signature", () -> FinishedJob.checkSingle(signed, managed));
        // An error says an index that some batch can have, and no other.
        for (long index : new long[] {49_999, 50_000, 1L << 40}) {
            SealedBatchException error = refused("answer_index",
                    () -> FinishedJob.checkSingle(answer(managed, index, "", enc), managed));
            assertThat(((SealedCheckException) error).getIndex()).isEqualTo(index == 49_999 ? 49_999 : null);
        }
    }

    @Test
    void theOrderAndTheSizeOfAReturnedAnswer() throws Exception {
        JsonObject answer = sample("answer as returned");
        ReturnedAnswer read = ReturnedAnswer.of(answer);
        assertThat(read.index).isEqualTo(answer.get("index").getAsLong());
        JsonObject turned = new JsonObject();
        List<String> names = new ArrayList<>(answer.keySet());
        Collections.reverse(names);
        names.forEach(name -> turned.add(name, answer.get(name)));
        assertThat(ReturnedAnswer.of(turned)).usingRecursiveComparison().isEqualTo(read);
        refused("invalid_fields", () -> ReturnedAnswer.of(changed(answer, v -> v.addProperty("more", 1))));
        refused("invalid_fields", () -> ReturnedAnswer.of(changed(answer, v -> v.remove("run"))));
        refused("invalid_value", () -> ReturnedAnswer.of(new JsonPrimitive(1)));
    }
}
