package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.Vectors.b64;
import static com.trustedrouter.internal.batches.Vectors.hex;
import static com.trustedrouter.internal.batches.Vectors.utf8;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.trustedrouter.batches.SealedFormatException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** The create's body, written and read, one rule at a time. */
class CreateBodyTest {
    private static final String EPOCH = "04f49e3b0b197fefaffb2b8fb3e29b02";
    private static final String OWNER = "0".repeat(64);
    private static final byte[] ENC = new byte[32];

    private static Header header(String endpoint, String model, int count, PoolTerms pool) throws SealedFormatException {
        return new Header(Suite.X25519, EPOCH, endpoint, model, count, OWNER, new byte[16], Suite.X25519, new byte[32], pool);
    }

    private static String write(Header header, byte[]... requests) throws Exception {
        return Vectors.string(CreateBody.write(header, ENC, index -> requests[index]));
    }

    @Test
    void textsStandLiterallyAndDefaultsOnlyInTheHeader() throws Exception {
        PoolTerms sent = new PoolTerms("5%", "instant", null, null);
        Header header = header("/a", "<&>", 1, sent);
        assertThat(header.encode()).isEqualTo(header("/a", "<&>", 1,
                new PoolTerms("5%", "instant", "spot", "confidential")).encode());
        String body = write(header, new byte[17]);
        assertThat(body).startsWith("{\"endpoint\":\"/a\",\"model\":\"<&>\",\"seal\":{\"v\":1,")
                .contains(",\"count\":1},\"pool\":{\"max_price\":\"5%\",\"finish_within\":\"instant\"},\"requests\":[\"")
                .endsWith("\"" + Bytes.base64(new byte[17]) + "\"]}").doesNotContain(OWNER);
        CreateBody read = CreateBody.parse(utf8(body));
        assertThat(read.pool.minPrivacy).isEqualTo("confidential");
        assertThat(read.pool.onDeadline).isEqualTo("spot");
    }

    @Test
    void theLongestPoolCreateFitsBothBounds() throws Exception {
        String term = "t".repeat(128);
        PoolTerms pool = new PoolTerms(term, term, term, term);
        Header longest = new Header(Suite.XWING, EPOCH, "e".repeat(256), "m".repeat(1024), 50_000, OWNER, new byte[16],
                Suite.XWING, new byte[1216], pool);
        assertThat(longest.encode()).hasSize(3333);
        byte[] item = new byte[17];
        CreateBody read = CreateBody.parse(CreateBody.write(longest, new byte[1120], index -> item));
        assertThat(read.requests).hasSize(50_000);
        assertThat(Header.parse(longest.encode()).pool.asSent()).isEqualTo(pool.asSent());
    }

    /** The number stands in what authenticates a request, so none outside of a batch gets there. */
    @Test
    void onlyTheRequestsOfABatchAreNumbered() throws Exception {
        for (int index : new int[] {0, 1, 49_999}) {
            assertThat(Canonical.itemData(index)).endsWith(Bytes.u64(index));
        }
        for (int index : new int[] {Integer.MIN_VALUE, -1, 50_000, Integer.MAX_VALUE}) {
            refused("invalid_value", "the index of a request", "" + index, () -> Canonical.itemData(index));
        }
    }

    @Test
    void theHeaderAndTheBodyShareOneSnapshot() throws Exception {
        byte[] sealId = new byte[16];
        byte[] resultPublic = new byte[32];
        Header header = new Header(Suite.X25519, EPOCH, "/a", "m", 1, OWNER, sealId, Suite.X25519, resultPublic, null);
        byte[] before = header.encode();
        Arrays.fill(sealId, (byte) 1);
        Arrays.fill(resultPublic, (byte) 1);
        assertThat(header.encode()).isEqualTo(before);
    }

    @Test
    void oneByteOverTenMebibytesIsRefusedWithTheNumberThatFits() throws Exception {
        int max = CreateBody.MAX_BYTES;
        byte[] item = new byte[17];
        int remaining = max - write(header("/a", "a", 2, null), item, item).length();
        String model = "a".repeat(1 + remaining % 4);
        // Leave one padding character in the large request.
        byte[] large = new byte[item.length + remaining / 4 * 3];
        assertThat(write(header("/a", model, 2, null), item, large)).hasSize(max);
        int[] sizes = {item.length - 16, large.length - 16};
        assertThat(CreateBody.fitting(header("/a", model, 2, null), sizes)).isEqualTo(2);
        PoolTerms pool = new PoolTerms("1", "1h", null, null);
        for (Header over : List.of(header("/a", model + "b", 2, null), header("/a", model, 2, pool))) {
            assertThat(CreateBody.fitting(over, sizes)).isEqualTo(1);
            SealedFormatException error = (SealedFormatException) refused("create_too_large", () -> write(over, item, large));
            assertThat(error.getIndex()).isEqualTo(1);
        }
        byte[] whole = new byte[large.length + 21];
        assertThat(CreateBody.fitting(header("/a", model, 1, null), new int[] {whole.length - 16})).isZero();
        refused("create_too_large", () -> write(header("/a", model, 1, null), whole));
        // Sizes whose sum is over 2^31 are added all the same.
        int third = 3 * 1024 * 1024;
        assertThat(CreateBody.fitting(header("/a", "a", 3, null), new int[] {third, third, third})).isEqualTo(2);
        assertThat(CreateBody.fitting(header("/a", "a", 1, null), new int[] {Integer.MAX_VALUE})).isZero();
        refused("invalid_request", () -> write(header("/a", "a", 1, null), new byte[16]));
    }

    private static JsonObject sample() {
        return Vectors.parse(Vectors.cases("sealing.json", "cases").get(0).text("create_body_json"));
    }

    private static byte[] changed(Consumer<JsonObject> edit) {
        JsonObject body = sample();
        edit.accept(body);
        return utf8(body.toString());
    }

    @Test
    void aBodyIsRefusedForOneRuleAtATime() throws Exception {
        assertThat(CreateBody.parse(changed(v -> { })).requests).hasSize(3);
        byte[] spaced = Arrays.copyOf(changed(v -> { }), CreateBody.MAX_BYTES);
        Arrays.fill(spaced, changed(v -> { }).length, spaced.length, (byte) ' ');
        assertThat(CreateBody.parse(spaced).requests).hasSize(3);
        refused("create_too_large", () -> CreateBody.parse(Arrays.copyOf(spaced, spaced.length + 1)));
        refused("create_not_json", () -> CreateBody.parse(utf8("{")));
        refused("create_fields", () -> CreateBody.parse(utf8("[]")));
        refused("create_fields", () -> CreateBody.parse(changed(v -> v.addProperty("more", 1))));
        refused("create_fields", () -> CreateBody.parse(changed(v -> v.remove("model"))));
        refused("create_fields", () -> CreateBody.parse(changed(v -> v.add("requests", new JsonObject()))));
        refused("invalid_value", () -> CreateBody.parse(changed(v -> v.addProperty("endpoint", ""))));
        refused("duplicate_field", () -> CreateBody.parse(utf8(sample().toString().replace("{\"endpoint\":\"",
                "{\"endpoint\":\"/a\",\"endpoint\":\""))));
        for (JsonPrimitive request : List.of(new JsonPrimitive(Bytes.base64(new byte[16])),
                new JsonPrimitive("A".repeat(23) + "B="), new JsonPrimitive(7))) {
            refused("invalid_request", request.isString() ? "at least 17 bytes" : "every request is a string",
                    request.toString(), () -> CreateBody.parse(changed(v -> v.getAsJsonArray("requests").set(1, request))));
        }
        refused("invalid_request", "no escapes", "", () -> CreateBody.parse(
                utf8(sample().toString().replace("\"requests\":[\"", "\"requests\":[\"\\u0041"))));
        refused("invalid_request", "number of requests", "", () -> CreateBody.parse(changed(v -> v.add("requests", new JsonArray()))));
        refused("count_mismatch", () -> CreateBody.parse(changed(v -> v.getAsJsonArray("requests").remove(0))));
    }

    @Test
    void theTermsOfAPoolOrderAreKnownAndComplete() throws Exception {
        JsonObject pool = JsonParser.parseString("{\"max_price\":\"1\",\"finish_within\":\"1h\"}").getAsJsonObject();
        assertThat(PoolTerms.read(pool).asSent()).isEqualTo(pool);
        refused("invalid_value", "must be an object", "", () -> PoolTerms.read(new JsonArray()));
        for (List<String> row : List.of(List.of("invalid_fields", "unknown field", "note", "\"x\""),
                List.of("invalid_value", "min_privacy must not be empty", "min_privacy", "\"\""),
                List.of("invalid_value", "min_privacy must be a string", "min_privacy", "null"),
                List.of("invalid_value", "on_deadline must be a string", "on_deadline", "7"),
                List.of("invalid_value", "max_price is longer than 128", "max_price", "\"" + "1".repeat(129) + "\""))) {
            JsonObject other = pool.deepCopy();
            other.add(row.get(2), JsonParser.parseString(row.get(3)));
            refused(row.get(0), row.get(1), row.get(2), () -> PoolTerms.read(other));
        }
        for (String name : List.of("max_price", "finish_within")) {
            JsonObject other = pool.deepCopy();
            other.remove(name);
            refused("invalid_fields", name + " is required", name, () -> PoolTerms.read(other));
        }
    }

    @Test
    void theVectorsRandomnessGivesNoOtherBatch() throws Exception {
        Vectors.Case entry = Vectors.cases("sealing.json", "cases").get(0);
        byte[] recipient = b64(entry.object("recipient").get("public_b64").getAsString());
        byte[] seed = hex(entry.object("sender_randomness").get("ikm_e_hex").getAsString());
        assertThat(Hpke.begin(recipient, new byte[0], Vectors.fixed(seed)).enc)
                .isEqualTo(Hpke.begin(recipient, new byte[1], Vectors.fixed(seed)).enc)
                .isNotEqualTo(Hpke.begin(recipient, new byte[0], new SecureRandom()).enc);
    }
}
