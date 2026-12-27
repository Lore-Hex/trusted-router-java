package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedFormatException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** The body of a create with a {@code seal} block. */
final class CreateBody {
    /** The full serialized body, with everything around the requests. */
    static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final byte[] END = Bytes.ascii("]}");

    final String endpoint;
    final String model;
    final SealBlock seal;
    /** The terms with their defaults, or null. */
    final PoolTerms pool;
    final List<byte[]> requests;

    private CreateBody(String endpoint, String model, SealBlock seal, PoolTerms pool, List<byte[]> requests) {
        this.endpoint = endpoint;
        this.model = model;
        this.seal = seal;
        this.pool = pool;
        this.requests = requests;
    }

    /** Gives the sealed requests one after the other. */
    interface Requests {
        byte[] sealed(int index) throws IOException;
    }

    private static byte[] prefix(Header header, byte[] enc) throws SealedFormatException {
        JsonObject result = new JsonObject();
        result.addProperty("suite", header.resultSuite.wire);
        result.addProperty("public_key", Bytes.base64(header.resultPublic));
        JsonObject seal = new JsonObject();
        seal.addProperty("v", 1);
        seal.addProperty("suite", header.suite.wire);
        seal.addProperty("key_id", header.epoch);
        seal.addProperty("enc", Bytes.base64(enc));
        seal.addProperty("seal_id", Bytes.hex(header.sealId));
        seal.add("result_key", result);
        seal.addProperty("count", header.count);
        // The schema checks each field, its place and the size.
        byte[] block = Schema.SEAL_BLOCK.rebuild(seal);
        byte[] pool = header.pool == null ? new byte[0]
                : Bytes.concat(Bytes.ascii(",\"pool\":"), written(header.pool.asSent()));
        return Bytes.concat(Bytes.ascii("{\"endpoint\":\"" + header.endpoint + "\",\"model\":\"" + header.model
                + "\",\"seal\":"), block, pool, Bytes.ascii(",\"requests\":["));
    }

    private static byte[] written(JsonElement value) throws SealedFormatException {
        try {
            return JsonText.ascii(value);
        } catch (JsonText.Refused impossible) {
            throw Values.invalid("a create that was checked cannot be written");
        }
    }

    /** What a sealed request takes in the body: its base64, its quotation marks, and a comma after the first. */
    private static long sizeOf(long ciphertext, int index) {
        return (index == 0 ? 2 : 3) + 4 * ((ciphertext + 2) / 3);
    }

    /** Of requests of these sizes before they are sealed, how many fit in the body, from the first. */
    static int fitting(Header header, int[] sizes) throws SealedFormatException {
        long used = prefix(header, new byte[header.suite.encLength]).length + (long) END.length;
        for (int at = 0; at < sizes.length; at++) {
            used += sizeOf((long) sizes[at] + 16, at);
            if (used > MAX_BYTES) { return at; }
        }
        return sizes.length;
    }

    /** The whole body. It has as many requests as the header says, and it is never over its limit. */
    static byte[] write(Header header, byte[] enc, Requests requests) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(prefix(header, enc));
        for (int at = 0; at < header.count; at++) {
            byte[] sealed = requests.sealed(at);
            if (sealed.length < Schema.MIN_CIPHERTEXT_BYTES) { throw invalidRequest("a sealed request is too short"); }
            if (out.size() + sizeOf(sealed.length, at) + END.length > MAX_BYTES) {
                throw new SealedFormatException("create_too_large", "the create is over 10 MiB", at);
            }
            if (at > 0) { out.write(','); }
            out.write('"');
            out.write(Bytes.ascii(Bytes.base64(sealed)));
            out.write('"');
        }
        out.write(END);
        return out.toByteArray();
    }

    /**
     * A create with a {@code seal} block, read as the gateway reads it: the fields in their fixed order, the
     * {@code seal} block in its one spelling, every request a string without escapes. White space between
     * the other tokens is allowed. Its values may take {@code memory} bytes.
     */
    static CreateBody parse(byte[] raw, long memory) throws SealedFormatException {
        if (raw.length > MAX_BYTES) { throw new SealedFormatException("create_too_large", "", null); }
        StrictJson.Document document;
        try {
            document = StrictJson.within(raw, memory);
        } catch (StrictJson.TooMuch over) {
            throw new SealedFormatException(ApiAnswers.TOO_LARGE, "the stored body " + over.limit, null);
        }
        if (document == null) { throw new SealedFormatException("create_not_json", "", null); }
        if (document.duplicate) {
            throw new SealedFormatException("duplicate_field", "a member's name appears twice", null);
        }
        if (!(document.value instanceof JsonObject body)) { throw fields(""); }
        List<String> names = body.has("pool") ? List.of("endpoint", "model", "seal", "pool", "requests")
                : List.of("endpoint", "model", "seal", "requests");
        if (!names.equals(List.copyOf(body.keySet()))) { throw fields("endpoint, model, seal, pool if any, requests"); }
        String endpoint = Values.text(Json.text(body.get("endpoint")), "endpoint", Values.MAX_ENDPOINT_BYTES);
        String model = Values.text(Json.text(body.get("model")), "model", Values.MAX_MODEL_BYTES);
        SealBlock seal = SealBlock.parse(document.spelled("seal"));
        PoolTerms pool = body.has("pool") ? PoolTerms.read(body.get("pool")).expanded() : null;
        if (!(body.get("requests") instanceof JsonArray list)) { throw fields("requests"); }
        for (byte one : document.spelled("requests")) {
            if (one == '\\') { throw invalidRequest("a sealed request has no escapes"); }
        }
        List<byte[]> requests = new ArrayList<>();
        for (JsonElement request : list) {
            String text = Json.text(request);
            if (text == null) { throw invalidRequest("with a seal block every request is a string"); }
            if (Bytes.base64Length(text) < Schema.MIN_CIPHERTEXT_BYTES) {
                throw invalidRequest("a sealed request is base64 of at least 17 bytes");
            }
            requests.add(Bytes.fromBase64(text));
        }
        if (requests.isEmpty() || requests.size() > Header.MAX_REQUESTS) {
            throw invalidRequest("the number of requests");
        }
        if (seal.count != requests.size()) { throw new SealedFormatException("count_mismatch", "", null); }
        return new CreateBody(endpoint, model, seal, pool, requests);
    }

    private static SealedFormatException fields(String detail) {
        return new SealedFormatException("create_fields", detail, null);
    }

    private static SealedFormatException invalidRequest(String detail) {
        return new SealedFormatException("invalid_request", detail, null);
    }
}
