package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import java.util.ArrayList;
import java.util.List;

/** The document that a gateway publishes of its epochs and their keys. Members that it does not know are ignored. */
final class EpochDocument {
    /** The limit of the document, and of the answer that carries it. */
    static final int MAX_BYTES = 1024 * 1024;
    private static final Check FORM = new Check(3, "invalid_document");
    private static final Check WINDOW = new Check(6, "seal_window");
    /** A create must be able to begin this many seconds before the epoch's seal window ends. */
    private static final int SEAL_WINDOW_SPARE = 60;

    /** A public key that an epoch can be sealed to. */
    static final class Recipient {
        final String id;
        final String suite;
        final byte[] publicHalf;

        private Recipient(JsonElement value) throws SealingKeyException {
            if (!(value instanceof JsonObject key)) { throw FORM.refuse("an epoch key must be an object"); }
            id = FORM.hex(key.get("key_id"), 32, "key_id");
            suite = FORM.text(key.get("suite"), "suite");
            publicHalf = FORM.base64(key.get("public_key"), "public_key");
        }

        /** Whether the public half has its suite's length and is the one that the id names. */
        boolean isNamed() {
            Suite known = Suite.find(suite);
            return known != null && publicHalf.length == known.publicLength
                    && Canonical.sealingKeyId(known, publicHalf).equals(id);
        }
    }

    /** One epoch: its keys, its times and the key that signs its results. */
    static final class Epoch {
        final String id;
        final long sealNotAfter;
        final long openNotAfter;
        final List<Recipient> recipients;
        final byte[] resultSigningKey;
        final boolean preferred;

        private Epoch(JsonElement value) throws SealingKeyException {
            if (!(value instanceof JsonObject epoch)) { throw FORM.refuse("an epoch must be an object"); }
            id = FORM.hex(epoch.get("epoch_id"), 32, "epoch_id");
            long createdAt = FORM.integer(epoch.get("created_at"), "created_at");
            sealNotAfter = FORM.integer(epoch.get("seal_not_after"), "seal_not_after");
            openNotAfter = FORM.integer(epoch.get("open_not_after"), "open_not_after");
            if (createdAt >= sealNotAfter || sealNotAfter >= openNotAfter) {
                throw FORM.refuse("an epoch's times are out of order");
            }
            if (!(epoch.get("keys") instanceof JsonArray keys) || keys.isEmpty()) {
                throw FORM.refuse("an epoch's keys must be a non-empty list");
            }
            recipients = new ArrayList<>(keys.size());
            for (JsonElement key : keys) { recipients.add(new Recipient(key)); }
            Boolean flag = epoch.has("preferred") ? Json.flag(epoch.get("preferred")) : Boolean.FALSE;
            if (flag == null) { throw FORM.refuse("preferred must be true or false"); }
            preferred = flag;
            // Three members that nothing here uses, held to their form all the same.
            FORM.text(epoch.get("rule"), "rule");
            FORM.imageDigest(epoch.get("genesis_digest"), "genesis_digest");
            FORM.integer(epoch.get("genesis_list_issued_at"), "genesis_list_issued_at");
            JsonElement signing = epoch.get("result_signing_key");
            if (!Json.isText(Json.member(signing, "alg"), "Ed25519")) {
                throw FORM.refuse("result_signing_key must be an Ed25519 key");
            }
            resultSigningKey = FORM.base64(Json.member(signing, "public_key"), "result_signing_key");
            if (resultSigningKey.length != 32) { throw FORM.refuse("result_signing_key must be 32 bytes"); }
        }
    }

    /** What a create seals to. */
    record Choice(Epoch epoch, Recipient recipient, Suite suite) {}

    final long listIssuedAt;
    final String listSha256;
    final List<Epoch> epochs;

    private EpochDocument(JsonObject value) throws SealingKeyException {
        if (!Long.valueOf(1).equals(Json.integer(value.get("v")))) { throw FORM.refuse("the document's v must be 1"); }
        JsonElement custody = value.get("custody_list");
        listSha256 = FORM.hex(Json.member(custody, "sha256"), 64, "custody_list.sha256");
        if (!(value.get("epochs") instanceof JsonArray list)) { throw FORM.refuse("epochs must be a list"); }
        epochs = new ArrayList<>(list.size());
        for (JsonElement epoch : list) { epochs.add(new Epoch(epoch)); }
        if (epochs.stream().filter(epoch -> epoch.preferred).count() > 1) {
            throw FORM.refuse("at most one epoch may be preferred");
        }
        if (epochs.stream().map(epoch -> epoch.id).distinct().count() != epochs.size()) {
            throw FORM.refuse("an epoch is named twice");
        }
        FORM.integer(value.get("as_of"), "as_of");
        listIssuedAt = FORM.integer(Json.member(custody, "issued_at"), "custody_list.issued_at");
    }

    static EpochDocument parse(byte[] document) throws SealingKeyException {
        return new EpochDocument(FORM.object(document, MAX_BYTES, "the sealing-key document"));
    }

    /** The binding of a document's exact bytes, which is the token's nonce. */
    static String binding(byte[] document) {
        return Bytes.hex(Bytes.sha256(Canonical.labelled("sealing-key-document", document)));
    }

    static void checkSealWindow(Epoch epoch, long now) throws SealingKeyException {
        if (now + SEAL_WINDOW_SPARE >= epoch.sealNotAfter) {
            throw WINDOW.refuse("the preferred epoch's seal window ends within a minute");
        }
    }

    /** Step 6: of the preferred epoch's keys, the first of {@code suites}. */
    Choice choose(long now, List<Suite> suites) throws SealingKeyException {
        Epoch epoch = epochs.stream().filter(entry -> entry.preferred).findFirst().orElse(null);
        if (epoch == null) {
            throw Check.refuse(6, "no_preferred_epoch", "the document names no preferred epoch");
        }
        checkSealWindow(epoch, now);
        for (Suite suite : suites) {
            for (Recipient recipient : epoch.recipients) {
                if (!recipient.suite.equals(suite.wire)) { continue; }
                if (!recipient.isNamed()) { throw FORM.refuse("an epoch key does not match its key id"); }
                return new Choice(epoch, recipient, suite);
            }
        }
        throw Check.refuse(6, "no_usable_suite", "the preferred epoch has no key of a suite this client has");
    }
}
