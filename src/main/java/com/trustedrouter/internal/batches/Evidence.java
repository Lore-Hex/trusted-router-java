package com.trustedrouter.internal.batches;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedFormatException;
import java.io.IOException;

/**
 * What the epoch of a batch has signed in an answer of the API. It never says that a create may be sent
 * again or that a batch does not exist.
 */
final class Evidence {
    /** What a verified answer to a create says. */
    enum Kind {
        /** The batch was accepted: {@link Evidence#receipt} holds the epoch's signature. */
        RECEIPT,
        /**
         * One holder of the epoch's key refused the body: {@link Evidence#refusal} holds its signed words. It
         * says nothing about whether the batch exists.
         */
        REFUSAL,
        /** A request is not valid: {@link Evidence#readDetail} says which. */
        DETAIL,
        /** An error that nothing signs: {@link Evidence#code} is its name. */
        UNSIGNED
    }

    final Kind kind;
    /** The receipt in base64, as the job file holds it. */
    final String receipt;
    /** The refusal, in its one spelling, in base64, as the job file holds it. */
    final String refusal;
    final String refusalReason;
    final String code;
    private final BatchView view;
    private final byte[] detailEnc;
    private final byte[] detailCiphertext;

    private Evidence(Kind kind, String receipt, String refusal, String refusalReason, String code, BatchView view,
                     byte[] detailEnc, byte[] detailCiphertext) {
        this.kind = kind;
        this.receipt = receipt;
        this.refusal = refusal;
        this.refusalReason = refusalReason;
        this.code = code;
        this.view = view;
        this.detailEnc = detailEnc;
        this.detailCiphertext = detailCiphertext;
    }

    private static SealedFormatException refused(String reason, String detail) {
        return new SealedFormatException(reason, detail, null);
    }

    /** Checks the epoch's receipt over the batch id and the header hash, in base64 as the job file holds it. */
    static String storedReceipt(BatchView view, String receipt) throws IOException {
        byte[] signature = Values.decode(receipt, "receipt");
        if (!view.isSigned(Canonical.receipt(view.batchId, view.headerHash), signature)) {
            throw refused("receipt_signature", "the receipt does not verify");
        }
        return receipt;
    }

    /** The receipt in a batch object: a create's reply, a read of a running job, a receipt handed on. */
    static String batchObject(BatchView view, JsonElement document) throws IOException {
        JsonObject seal = Schema.API_SEAL.read(ApiAnswers.seal(document, view.batchId));
        if (!Json.isText(seal.get("header_hash"), view.headerHash)) {
            throw refused("receipt_header_hash", "the seal object names another header");
        }
        if (!Json.isText(seal.get("epoch"), view.epoch)) {
            throw refused("receipt_epoch", "the seal object names another epoch");
        }
        return storedReceipt(view, Json.text(seal.get("receipt")));
    }

    /** A signed refusal in its one spelling. */
    private static Evidence refusal(BatchView view, byte[] raw) throws IOException {
        JsonObject value = Schema.SIGNED_REFUSAL.read(raw);
        if (!Json.isText(value.get("batch_id"), view.batchId)) {
            throw refused("refusal_batch_id", "the refusal names another batch");
        }
        if (!Json.isText(value.get("epoch"), view.epoch)) {
            throw refused("refusal_epoch", "the refusal names another epoch");
        }
        String reason = Json.text(value.get("reason"));
        byte[] message = Canonical.refusal(view.batchId, view.headerHash, reason);
        if (!view.isSigned(message, Values.decode(Json.text(value.get("sig")), "sig"))) {
            throw refused("refusal_signature", "the refusal does not verify");
        }
        return new Evidence(Kind.REFUSAL, null, Bytes.base64(raw), reason, null, view, null, null);
    }

    static Evidence storedRefusal(BatchView view, String encoded) throws IOException {
        return refusal(view, Values.decode(encoded, "refusal"));
    }

    /**
     * A validation error's detail in its one spelling. Its signature is checked here. It is shown only when
     * it opens under the result key as well.
     */
    static Evidence detail(BatchView view, byte[] raw) throws IOException {
        JsonObject value = Schema.SEALED_DETAIL.read(raw);
        byte[] enc = Values.decode(Json.text(value.get("enc")), "enc");
        byte[] ciphertext = Values.decode(Json.text(value.get("ciphertext")), "ciphertext");
        if (enc.length != view.parsed.resultSuite.encLength) {
            throw refused("detail_enc_length", "the detail's enc is not the result suite's");
        }
        byte[] message = Canonical.detail(view.batchId, view.headerHash, enc, ciphertext);
        if (!view.isSigned(message, Values.decode(Json.text(value.get("sig")), "sig"))) {
            throw refused("detail_signature", "the detail does not verify");
        }
        return new Evidence(Kind.DETAIL, null, null, null, null, view, enc, ciphertext);
    }

    /** The plaintext of a detail whose signature has been checked, or null when it does not open. */
    byte[] openDetail(Opener opener) throws IOException {
        return opener.open(detailEnc, Canonical.detailInfo(view.batchId, view.headerHash), detailCiphertext);
    }

    /** What that plaintext says. */
    ApiAnswers.Detail readDetail(byte[] plaintext) throws SealedFormatException {
        if (plaintext == null) { throw refused("detail_open", "the detail does not open"); }
        try {
            return ApiAnswers.detailPlaintext(plaintext, view.parsed.count);
        } catch (SealedFormatException broken) {
            throw refused("detail_plaintext", broken.getReason());
        }
    }

    /**
     * What an answer to a create says, for the statuses that carry evidence. An answer that breaks a rule is
     * a {@link SealedFormatException}: nothing in it is believed.
     */
    static Evidence ofCreate(BatchView view, int status, byte[] body) throws IOException {
        if (status == 200 || status == 202) {
            String receipt = batchObject(view, ApiAnswers.createReply(body));
            return new Evidence(Kind.RECEIPT, receipt, null, null, null, view, null, null);
        }
        if (status == 409) { return refusal(view, ApiAnswers.refusal(body)); }
        if (status != 400) { throw Values.invalid("not a reply that carries evidence"); }
        String code = ApiAnswers.errorCode(ApiAnswers.read(body, ApiAnswers.MAX_REJECTED_BYTES, "answer"));
        if (code == null || code.isEmpty()) { throw Values.invalid("an error without a code"); }
        if (!code.equals("sealed_request_rejected")) {
            return new Evidence(Kind.UNSIGNED, null, null, null, code, view, null, null);
        }
        return detail(view, ApiAnswers.detail(body));
    }
}
