package com.trustedrouter.internal.batches;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedFormatException;

/** The {@code seal} block of a create. */
final class SealBlock {
    final Suite suite;
    final String epoch;
    final byte[] enc;
    final byte[] sealId;
    final Suite resultSuite;
    final byte[] resultPublic;
    final long count;

    private SealBlock(JsonObject seal) throws SealedFormatException {
        JsonElement result = seal.get("result_key");
        suite = Suite.named(Json.text(seal.get("suite")));
        epoch = Json.text(seal.get("key_id"));
        enc = Bytes.fromBase64(Json.text(seal.get("enc")));
        sealId = Bytes.fromHex(Json.text(seal.get("seal_id")));
        resultSuite = Suite.named(Json.text(Json.member(result, "suite")));
        resultPublic = Bytes.fromBase64(Json.text(Json.member(result, "public_key")));
        count = Json.whole(seal.get("count"));
    }

    static SealBlock parse(byte[] raw) throws SealedFormatException {
        return new SealBlock(Schema.SEAL_BLOCK.read(raw));
    }
}
