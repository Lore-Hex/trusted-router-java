package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import java.util.ArrayList;
import java.util.List;

/** Step 4 on a list that is given: the images that may hold an epoch, as the trust hosts publish them. */
record CustodyList(long issuedAt, long expiresAt, List<String> imageDigests, String sha256) {
    static final int MAX_BYTES = 16 * 1024;
    private static final int MAX_DIGESTS = 64;
    private static final int MAX_LIFETIME = 15 * 86_400;
    private static final int MAX_SKEW = 300;
    private static final Check FORM = new Check(4, "invalid_custody_list");

    CustodyList {
        imageDigests = List.copyOf(imageDigests);
    }

    @Override
    public String toString() { return "CustodyList"; }

    static CustodyList parse(byte[] raw) throws SealingKeyException {
        JsonObject value = FORM.object(raw, MAX_BYTES, "the custody list");
        if (!Check.hasFields(value, "schema", "plane", "issued_at", "expires_at", "image_digests")) {
            throw FORM.refuse("the custody list's fields");
        }
        if (!Json.isText(value.get("schema"), "tr.custody-accepted/1") || !Json.isText(value.get("plane"), "gcp")) {
            throw FORM.refuse("the custody list's schema or plane");
        }
        long issuedAt = FORM.integer(value.get("issued_at"), "issued_at");
        long expiresAt = FORM.integer(value.get("expires_at"), "expires_at");
        long lifetime = expiresAt - issuedAt;
        if (lifetime <= 0 || lifetime > MAX_LIFETIME) { throw FORM.refuse("the custody list's lifetime"); }
        if (!(value.get("image_digests") instanceof JsonArray digests) || digests.isEmpty()
                || digests.size() > MAX_DIGESTS) {
            throw FORM.refuse("image_digests must hold 1 to " + MAX_DIGESTS + " digests");
        }
        List<String> images = new ArrayList<>(digests.size());
        for (JsonElement digest : digests) {
            String image = FORM.imageDigest(digest, "an image digest");
            if (!images.isEmpty() && image.compareTo(images.get(images.size() - 1)) <= 0) {
                throw FORM.refuse("image_digests must be sorted, without duplicates");
            }
            images.add(image);
        }
        return new CustodyList(issuedAt, expiresAt, images, Bytes.hex(Bytes.sha256(raw)));
    }

    /** Its times against the clock. The decision to seal applies them again. */
    void checkClock(long now) throws SealingKeyException {
        if (now >= expiresAt) { throw Check.refuse(4, "custody_list_expired", "the custody list has expired"); }
        if (issuedAt > now + MAX_SKEW) {
            throw Check.refuse(4, "custody_list_future_clock",
                    "the custody list was issued more than 5 minutes ahead of this clock");
        }
    }

    /** The rules on a list, signed at {@code logTime}, that no reading of the clock changes. */
    void checkStanding(long logTime, EpochDocument document) throws SealingKeyException {
        if (issuedAt > logTime + MAX_SKEW) {
            throw Check.refuse(4, "custody_list_future_log_time",
                    "the custody list was issued more than 5 minutes ahead of its log time");
        }
        if (issuedAt < document.listIssuedAt) {
            throw Check.refuse(4, "custody_list_older_than_document",
                    "the custody list is older than the one the document names");
        }
        if (issuedAt == document.listIssuedAt && !sha256.equals(document.listSha256)) {
            throw Check.refuse(4, "custody_list_hash_mismatch",
                    "the custody list differs from the one the document names at its issued_at");
        }
    }

    /** Another list of the same time. */
    boolean conflictsWith(CustodyList other) {
        return issuedAt == other.issuedAt && !sha256.equals(other.sha256);
    }
}
