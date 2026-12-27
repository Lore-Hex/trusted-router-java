package com.trustedrouter.internal.batches;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;

/** The answer to {@code GET /sealing-key}: the document of the epochs, and an attestation token over it. */
final class SealingAnswer {
    private static final Check FORM = new Check(1, "invalid_envelope");

    /** What steps 1 to 3 made sure of. */
    record Attested(SealingAnswer answer, Attestation.Claims claims, EpochDocument document) {}

    /** The document's exact bytes. */
    final byte[] document;
    final String attestation;

    private SealingAnswer(byte[] document, String attestation) {
        this.document = document;
        this.attestation = attestation;
    }

    /** Step 1. */
    static SealingAnswer parse(byte[] raw) throws SealingKeyException {
        JsonObject value = FORM.object(raw, EpochDocument.MAX_BYTES, "the /sealing-key answer");
        if (!Check.hasFields(value, "document", "att", "att_kind")) {
            throw FORM.refuse("the answer must hold exactly document, att, att_kind");
        }
        if (!Json.isText(value.get("att_kind"), "gcp-cs-jwt")) {
            throw Check.refuse(1, "invalid_att_kind", "att_kind must be gcp-cs-jwt");
        }
        String attestation = FORM.text(value.get("att"), "att");
        return new SealingAnswer(FORM.base64(value.get("document"), "document"), attestation);
    }

    /** Steps 2 and 3. */
    Attested attested(JsonElement keySet, long now) throws SealingKeyException {
        Attestation.Claims claims = Attestation.verify(attestation, keySet, now);
        if (!claims.nonce().equals(EpochDocument.binding(document))) {
            throw Check.refuse(3, "document_binding_mismatch", "the token's nonce is not the binding of the document");
        }
        return new Attested(this, claims, EpochDocument.parse(document));
    }
}
