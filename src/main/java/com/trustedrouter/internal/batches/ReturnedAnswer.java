package com.trustedrouter.internal.batches;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedFormatException;

/** An answer as a read returns it, its members checked for their form. */
final class ReturnedAnswer {
    final long index;
    final String run;
    final byte[] enc;
    final byte[] ciphertext;
    final byte[] signature;

    private ReturnedAnswer(JsonObject answer) {
        index = Json.whole(answer.get("index"));
        run = Json.text(answer.get("run"));
        enc = Bytes.fromBase64(Json.text(answer.get("enc")));
        ciphertext = Bytes.fromBase64(Json.text(answer.get("ciphertext")));
        signature = Bytes.fromBase64(Json.text(answer.get("sig")));
    }

    /**
     * The signature covers the hashes of the decoded members, so an answer, which can be large, is not
     * written again here. Its size is that of its one spelling all the same.
     */
    static ReturnedAnswer of(JsonElement value) throws SealedFormatException {
        JsonObject answer = Schema.RETURNED_ANSWER.checkFields(value);
        String around = "{\"index\":,\"run\":\"\",\"enc\":\"\",\"ciphertext\":\"\",\"sig\":\"\"}" + Json.whole(answer.get("index"));
        long spelled = around.length();
        for (String name : new String[] {"run", "enc", "ciphertext", "sig"}) {
            spelled += Json.text(answer.get(name)).length();
        }
        Schema.RETURNED_ANSWER.requireSize(spelled);
        return new ReturnedAnswer(answer);
    }
}
