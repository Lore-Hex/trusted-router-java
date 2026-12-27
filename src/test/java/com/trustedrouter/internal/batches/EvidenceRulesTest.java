package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.Vectors.b64;
import static com.trustedrouter.internal.batches.Vectors.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedFormatException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** What an answer to a create proves: one rule at a time, beside the shared vectors. */
class EvidenceRulesTest {
    private static final Vectors.Case SAMPLE = Vectors.cases("receipt-refusal-detail.json", "cases").get(0);
    private static final String HANDED_ON = SAMPLE.object("stored_receipt").get("handed_on_json").getAsString();
    private static final JsonObject REFUSAL =
            Vectors.parse(SAMPLE.list("refusals").get(0).getAsJsonObject().get("json").getAsString());
    private static final JsonObject DETAIL = SAMPLE.object("validation_detail");

    private static BatchView view() throws SealedFormatException {
        return Vectors.view(SAMPLE.object("this_batch"), "epoch");
    }

    private static Opener opener() throws IOException {
        JsonObject job = Vectors.cases("answers.json", "cases").get(0).object("result_key");
        return Vectors.opener(job);
    }

    private static Evidence read(int status, byte[] body) throws IOException {
        return Evidence.ofCreate(view(), status, body);
    }

    private static byte[] error(String code, String name, JsonElement value) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.add(name, value);
        JsonObject body = new JsonObject();
        body.add("error", error);
        return utf8(body.toString());
    }

    private static JsonObject changed(JsonObject value, Consumer<JsonObject> edit) {
        JsonObject copy = value.deepCopy();
        edit.accept(copy);
        return copy;
    }

    @Test
    void onlyTheStatusesOfACreateCarryEvidence() throws Exception {
        assertThat(read(200, utf8(HANDED_ON)).kind).isEqualTo(Evidence.Kind.RECEIPT);
        assertThat(read(202, utf8(HANDED_ON)).kind).isEqualTo(Evidence.Kind.RECEIPT);
        byte[] refusal = error("sealing_key_expired", "refusal", REFUSAL);
        assertThat(read(409, refusal).kind).isEqualTo(Evidence.Kind.REFUSAL);
        // Under any other status nothing counts, whoever signed it.
        for (int code = 0; code < 1000; code++) {
            int status = code;
            if (List.of(200, 202, 400, 409).contains(status)) { continue; }
            refused("invalid_value", "carries evidence", "" + status, () -> read(status, utf8(HANDED_ON)));
            refused("invalid_value", "carries evidence", "" + status, () -> read(status, refusal));
        }
        refused("refusal_answer", () -> read(409, error("sealing_key_unknown", "refusal", REFUSAL)));
        refused("invalid_value", "without a code", "", () -> read(400, utf8("{\"error\":{}}")));
        refused("invalid_value", "without a code", "", () -> read(400, utf8("{\"error\":{\"code\":\"\"}}")));
        assertThat(read(400, utf8("{\"error\":{\"code\":\"unknown_field\"}}")).code).isEqualTo("unknown_field");
    }

    @Test
    void aFieldTooMuchOrOfAnotherFormIsRefused() {
        JsonObject receipt = Vectors.parse(HANDED_ON);
        refused("invalid_fields", () -> read(200, utf8(changed(receipt,
                v -> v.getAsJsonObject("seal").addProperty("added", true)).toString())));
        refused("receipt_epoch", () -> read(202, utf8(changed(receipt,
                v -> v.getAsJsonObject("seal").addProperty("epoch", "0".repeat(32))).toString())));
        refused("refusal_epoch", () -> read(409, error("sealing_key_expired", "refusal",
                changed(REFUSAL, v -> v.addProperty("epoch", "0".repeat(32))))));
        refused("invalid_value", () -> read(409, error("sealing_key_expired", "refusal",
                changed(REFUSAL, v -> v.addProperty("reason", "other")))));
        refused("invalid_fields", () -> read(409, error("sealing_key_expired", "refusal",
                changed(REFUSAL, v -> v.addProperty("added", true)))));
        JsonObject detail = Vectors.parse(DETAIL.get("detail_json").getAsString());
        refused("invalid_fields", () -> read(400, error("sealed_request_rejected", "detail",
                changed(detail, v -> v.addProperty("added", true)))));
        refused("invalid_value", () -> read(400, error("sealed_request_rejected", "detail",
                changed(detail, v -> v.addProperty("ciphertext", Bytes.base64(new byte[16]))))));
        refused("detail_enc_length", () -> read(400, error("sealed_request_rejected", "detail",
                changed(detail, v -> v.addProperty("enc", Bytes.base64(new byte[1120]))))));
        refused("detail_signature", () -> read(400, error("sealed_request_rejected", "detail",
                changed(detail, v -> v.addProperty("enc", Bytes.base64(new byte[32]))))));
    }

    @Test
    void aDetailIsShownOnlyToTheKeyThatItIsSealedTo() throws Exception {
        Evidence held = read(400, utf8(DETAIL.get("answer_400_json").getAsString()));
        assertThat(held.readDetail(held.openDetail(opener())).message()).isEqualTo(DETAIL.get("message").getAsString());
        byte[] unopened = held.openDetail(Opener.withSeed(Suite.X25519, new byte[32]));
        assertThat(unopened).isNull();
        refused("detail_open", () -> held.readDetail(unopened));
        // What a caller's own key throws is the caller's error, and it goes on as it is.
        assertThatThrownBy(() -> held.openDetail((enc, info, ciphertext) -> { throw new IOException("key store offline"); }))
                .isExactlyInstanceOf(IOException.class).hasMessage("key store offline");
    }

    @Test
    void aStoredRefusalAndAStoredReceiptHaveOneSpelling() throws Exception {
        BatchView view = view();
        String receipt = SAMPLE.object("receipt").get("receipt_b64").getAsString();
        assertThat(Evidence.storedReceipt(view, receipt)).isEqualTo(receipt);
        String refusal = REFUSAL.toString();
        JsonObject turned = new JsonObject();
        List<String> names = new ArrayList<>(REFUSAL.keySet());
        Collections.reverse(names);
        names.forEach(name -> turned.add(name, REFUSAL.get(name)));
        refused("invalid_fields", () -> Evidence.storedRefusal(view, Bytes.base64(utf8(turned.toString()))));
        refused("duplicate_field", () -> Evidence.storedRefusal(view,
                Bytes.base64(utf8("{\"reason\":\"other\"," + refusal.substring(1)))));
        refused("invalid_value", () -> Evidence.storedReceipt(view, receipt.substring(0, receipt.length() - 2)));
        refused("receipt_signature", () -> Evidence.storedReceipt(view, Bytes.base64(new byte[65])));
        // The same 64 bytes with other bits in the last letter: another spelling, and refused as one.
        String letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        char last = receipt.charAt(receipt.length() - 3);
        String other = receipt.substring(0, receipt.length() - 3) + letters.charAt(letters.indexOf(last) + 1) + "==";
        assertThat(b64(other)).isEqualTo(b64(receipt));
        refused("invalid_value", () -> Evidence.storedReceipt(view, other));
    }

    // --- a handed-on receipt is small, and a batch object says so by its status ----------------------------------

    private static byte[] large(String members) {
        return utf8("{" + " ".repeat(4096) + members + "," + HANDED_ON.substring(1));
    }

    @Test
    void aStatusAnywhereAtTheTopAdmitsTheLargerBody() throws Exception {
        String deep = "[".repeat(900) + "0" + "]".repeat(900);
        for (String member : List.of("\"status\":false", "\"\\u0073\\u0074\\u0061\\u0074\\u0075\\u0073\" : true",
                "\"status\":0,\"status\":\"running\"", "\"nested\":" + deep + ",\"status\"\r\n\t: null",
                "\"note\":\"{\\\\\\\"}[]\",\"st\\u0061tus\":1")) {
            assertThat(read(200, large(member)).receipt).as(member)
                    .isEqualTo(SAMPLE.object("receipt").get("receipt_b64").getAsString());
        }
        byte[] late = utf8(HANDED_ON.substring(0, HANDED_ON.length() - 1) + " ".repeat(4096) + ",\"status\":null}");
        assertThat(read(200, late).kind).isEqualTo(Evidence.Kind.RECEIPT);
    }

    @Test
    void withoutAStatusTheLargerBodyIsRefused() {
        for (String member : List.of("\"note\":null",
                "\"child\":[{\"status\":true}],\"Status\":\"status\",\"note\":\"\\\"status\\\":1\"", "\"st\\\\u0061tus\":true",
                "\"broken\":\"unterminated", "\"nested\":" + "[".repeat(20_000) + "{\"status\":1}" + "]".repeat(20_000))) {
            refused("too_large", "handed-on", member, () -> read(200, large(member)));
            refused("too_large", "handed-on", member, () -> read(202, large(member)));
        }
        for (String end : List.of("\"status\"", "\"status\" \t\r\n")) {
            byte[] open = utf8("{" + " ".repeat(4096) + end);
            refused("too_large", "handed-on", end, () -> read(200, open));
        }
        byte[] blanks = new byte[65_537];
        Arrays.fill(blanks, (byte) ' ');
        refused("too_large", "create reply", "", () -> read(200, blanks));
        refused("too_large", "handed-on", "64 KiB", () -> read(200, Arrays.copyOf(blanks, 65_536)));
        refused("byte_order_mark", () -> read(200, utf8("\ufeff" + HANDED_ON)));
        refused("not_json", () -> read(200, Bytes.concat(large("\"status\":\"running\""), new byte[1])));
        byte[] status = large("\"status\":1");
        byte[] cut = Arrays.copyOf(status, status.length - 1);
        refused("not_json", () -> read(200, cut));
    }

    @Test
    void aListIsNoBatchObject() {
        JsonArray list = new JsonArray();
        list.add(Vectors.parse(HANDED_ON));
        refused("receipt_batch_id", () -> read(200, utf8(list.toString())));
        refused("receipt_batch_id", () -> read(200, utf8("null")));
        refused("receipt_batch_id", () -> read(200, utf8("\"" + "a".repeat(4094) + "\"")));
    }
}
