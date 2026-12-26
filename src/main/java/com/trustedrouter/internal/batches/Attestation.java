package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Step 2: the attestation token of the workload that published the epochs. Its signature comes first,
 * then every claim at its documented place.
 */
final class Attestation {
    /** Who may have minted a sealing-key token. Compiled in, not an option. */
    private static final String ISSUER = "https://confidentialcomputing.googleapis.com";
    private static final String AUDIENCE = "trustedrouter-sealing-key-v1";
    private static final String PROJECT_NUMBER = "44325983244";
    private static final String SERVICE_ACCOUNT = "quill-workload@quill-cloud-proxy.iam.gserviceaccount.com";
    private static final List<String> HARDWARE = List.of("GCP_AMD_SEV", "GCP_AMD_SEV_ES", "GCP_INTEL_TDX");

    private static final int MAX_BYTES = 64 * 1024;
    private static final int MAX_SKEW = 60;
    private static final int MAX_AGE = 2 * 3600;
    private static final Pattern NONCE = Pattern.compile("[0-9a-f]{64}");
    private static final Check PAYLOAD = new Check(2, "invalid_token_payload");
    private static final Check TIME = new Check(2, "invalid_token_time");
    private static final Check IDENTITY = new Check(2, "missing_vm_identity");

    /** A token's times, in Unix seconds. The last is null when the token has none. */
    record Times(long issuedAt, long expiresAt, Long notBefore) {
        /** Every rule on them. The decision to seal applies them again. */
        void check(long now) throws SealingKeyException {
            if (expiresAt <= now) { throw refuse("token_expired", "the token's exp is not in the future"); }
            if (issuedAt > now + MAX_SKEW) {
                throw refuse("token_from_future", "the token's iat is more than 60s ahead");
            }
            if (now - issuedAt > MAX_AGE) {
                throw refuse("token_too_old", "the token's iat is older than 2 hours");
            }
            if (notBefore != null && notBefore > now + MAX_SKEW) {
                throw refuse("token_not_yet_valid", "the token's nbf is more than 60s ahead");
            }
        }
    }

    /** What a token says that later steps use. */
    record Claims(Times times, String imageDigest, String nonce) {
        @Override
        public String toString() { return "Claims"; }
    }

    private Attestation() {}

    private static SealingKeyException refuse(String reason, String message) {
        return Check.refuse(2, reason, message);
    }

    static Claims verify(String token, JsonElement keySet, long now) throws SealingKeyException {
        if (!Bytes.isAscii(token)) { throw refuse("invalid_token", "the token is not ASCII"); }
        if (token.length() > MAX_BYTES) {
            throw refuse("token_too_large", "the token exceeds " + MAX_BYTES + " bytes");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            throw refuse("invalid_token", "a compact JWT has 3 non-empty segments");
        }
        Check form = new Check(2, "invalid_token_header");
        JsonObject header = form.object(form.base64Url(parts[0]), MAX_BYTES, "the token header");
        if (header.has("crit")) {
            throw refuse("unsupported_critical_header", "a critical JWT header is refused");
        }
        if (!Json.isText(header.get("alg"), "RS256")) {
            throw refuse("invalid_token_alg", "the token's alg must be RS256");
        }
        String kid = Json.text(header.get("kid"));
        if (kid == null || kid.isEmpty()) { throw refuse("missing_kid", "the token header must name a kid"); }
        byte[] input = Bytes.ascii(parts[0] + "." + parts[1]);
        if (!isSigned(keySet, kid, input, parts[2])) {
            throw refuse("invalid_signature", "the token's RS256 signature does not verify");
        }
        return claims(PAYLOAD.object(PAYLOAD.base64Url(parts[1]), MAX_BYTES, "the token's claims"), now);
    }

    /** By the key that the token's header names, from the key set and never from the token. */
    private static boolean isSigned(JsonElement keySet, String kid, byte[] input, String signature)
            throws SealingKeyException {
        JsonObject key = null;
        boolean onlyKeys = true;
        if (Json.member(keySet, "keys") instanceof JsonArray keys) {
            for (JsonElement entry : keys) {
                if (!(entry instanceof JsonObject candidate)) {
                    onlyKeys = false;
                } else if (key == null && Json.isText(candidate.get("kid"), kid)) {
                    key = candidate;
                }
            }
        }
        if (key == null) { throw refuse("unknown_kid", "the token names a key that is not in the key set"); }
        Check form = new Check(2, "invalid_jwk");
        String n = Json.text(key.get("n"));
        if (n == null) { throw form.refuse("the key's modulus"); }
        BigInteger modulus = new BigInteger(1, form.base64Url(n));
        int bits = modulus.bitLength();
        if (bits < 2048) { throw refuse("rsa_key_too_small", "an RSA key of " + bits + " bits"); }
        if (bits > 16_384) { throw form.refuse("an RSA key of " + bits + " bits"); }
        byte[] signed = new Check(2, "invalid_signature").base64Url(signature);
        byte[] e = Bytes.fromBase64Url(Json.text(key.get("e")));
        if (!Json.isText(key.get("kty"), "RSA") || e == null || !onlyKeys) { return false; }
        BigInteger exponent = new BigInteger(1, e);
        // With the exponent 1 anyone can write a signature.
        if (exponent.compareTo(BigInteger.valueOf(3)) < 0) { return false; }
        try {
            PublicKey publicKey = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent));
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(publicKey);
            verifier.update(input);
            return verifier.verify(signed);
        } catch (GeneralSecurityException notValid) {
            return false;
        }
    }

    /** One string, or a list of exactly one. */
    private static String single(JsonElement value) {
        return Json.text((value instanceof JsonArray list && list.size() == 1) ? list.get(0) : value);
    }

    private static boolean holds(JsonElement value, String entry) {
        if (!(value instanceof JsonArray list)) { return false; }
        for (JsonElement each : list) {
            if (Json.isText(each, entry)) { return true; }
        }
        return false;
    }

    private static Claims claims(JsonObject payload, long now) throws SealingKeyException {
        if (!Json.isText(payload.get("iss"), ISSUER)) { throw refuse("invalid_issuer", "an unexpected token issuer"); }
        if (!AUDIENCE.equals(single(payload.get("aud")))) {
            throw refuse("invalid_audience", "the audience must be " + AUDIENCE);
        }
        long expiresAt = TIME.integer(payload.get("exp"), "exp");
        long issuedAt = TIME.integer(payload.get("iat"), "iat");
        Times times = new Times(issuedAt, expiresAt,
                payload.has("nbf") ? Long.valueOf(TIME.integer(payload.get("nbf"), "nbf")) : null);
        times.check(now);
        String nonce = single(payload.get("eat_nonce"));
        if (nonce == null || !NONCE.matcher(nonce).matches()) {
            throw refuse("invalid_nonce", "eat_nonce must be one string of 64 lowercase hex");
        }
        if (!Json.isText(payload.get("swname"), "CONFIDENTIAL_SPACE")) {
            throw refuse("invalid_swname", "swname must be CONFIDENTIAL_SPACE");
        }
        if (!Json.isText(payload.get("dbgstat"), "disabled-since-boot")) {
            throw refuse("debug_enabled", "dbgstat must be disabled-since-boot");
        }
        if (!(payload.get("submods") instanceof JsonObject submods)) {
            throw refuse("invalid_submods", "submods must be an object");
        }
        if (!holds(Json.member(submods.get("confidential_space"), "support_attributes"), "STABLE")) {
            throw refuse("missing_stable_attribute", "support_attributes must contain STABLE");
        }
        String hardware = Json.text(payload.get("hwmodel"));
        if (hardware == null || !HARDWARE.contains(hardware)) {
            throw refuse("invalid_hardware", "hwmodel is not a confidential hardware model");
        }
        JsonElement gce = submods.get("gce");
        if (!Json.isText(Json.member(gce, "project_number"), PROJECT_NUMBER)) {
            throw refuse("invalid_project_number", "submods.gce.project_number");
        }
        if (!holds(payload.get("google_service_accounts"), SERVICE_ACCOUNT)) {
            throw refuse("invalid_service_account", "google_service_accounts");
        }
        String image = new Check(2, "invalid_image_digest")
                .imageDigest(Json.member(submods.get("container"), "image_digest"), "submods.container.image_digest");
        IDENTITY.text(Json.member(gce, "instance_id"), "submods.gce.instance_id");
        if (gce instanceof JsonObject machine && machine.has("zone")) {
            IDENTITY.text(machine.get("zone"), "submods.gce.zone");
        }
        return new Claims(times, image, nonce);
    }
}
