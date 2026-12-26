package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;
import java.util.function.Consumer;

/**
 * What a gateway's {@code GET /sealing-key} and the trust hosts answer, all of it made here: an epoch with
 * its keys, the key document, an attestation token over it, and a custody list. Every part takes an edit,
 * so that a test can change one thing and leave the rest as it is.
 */
final class Holder {
    static final long NOW = 1_801_100_000L;
    static final String IMAGE = digestOf("the gateway's image");
    static final Consumer<JsonObject> AS_IT_IS = value -> { };
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final java.security.KeyPair RSA = rsa();

    /** An Ed25519 key pair that signs as an epoch does. */
    static final class Signer {
        private final byte[] seed = Hpke.randomBytes(RANDOM, 32);
        final byte[] publicHalf = publicOf(seed);

        byte[] sign(byte[] message) {
            return Vectors.signWith(seed, message);
        }

        private static byte[] publicOf(byte[] seed) {
            // The JDK gives no public half for a seed, so the pair is made from the same source of bytes.
            try {
                KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");
                generator.initialize(255, Vectors.fixed(seed.clone()));
                byte[] encoded = generator.generateKeyPair().getPublic().getEncoded();
                return Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length);
            } catch (GeneralSecurityException missing) {
                throw new IllegalStateException(missing);
            }
        }
    }

    final Hpke.KeyPair recipient;
    final Signer signer = new Signer();
    final String id = Bytes.hex(Hpke.randomBytes(RANDOM, 16));
    /** The key with which the platform signs the token, and its name. */
    PrivateKey tokenSigner = RSA.getPrivate();
    String kid = "unit-1";

    Holder() {
        try {
            recipient = Hpke.KeyPair.fromSeed(Hpke.randomBytes(RANDOM, 32));
        } catch (GeneralSecurityException missing) {
            throw new IllegalStateException(missing);
        }
    }

    private static java.security.KeyPair rsa() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException missing) {
            throw new IllegalStateException(missing);
        }
    }

    static String digestOf(String name) {
        return "sha256:" + Bytes.hex(Bytes.sha256(Vectors.utf8(name)));
    }

    static byte[] json(JsonElement value) {
        return value.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** The id of the epoch's sealing key. */
    String sealingKeyId() {
        return Canonical.sealingKeyId(Suite.X25519, recipient.publicHalf);
    }

    // --- the custody list -------------------------------------------------------------------------------------------

    byte[] list() {
        return list(AS_IT_IS);
    }

    byte[] list(Consumer<JsonObject> edit) {
        JsonObject value = Vectors.parse("{\"schema\":\"tr.custody-accepted/1\",\"plane\":\"gcp\"}");
        value.addProperty("issued_at", NOW - 3600);
        value.addProperty("expires_at", NOW + 7 * 86_400);
        JsonArray digests = new JsonArray();
        Arrays.stream(new String[] {IMAGE, digestOf("another image")}).sorted().forEach(digests::add);
        value.add("image_digests", digests);
        edit.accept(value);
        return json(value);
    }

    // --- the key document -------------------------------------------------------------------------------------------

    byte[] document() {
        return document(AS_IT_IS, list());
    }

    byte[] document(Consumer<JsonObject> edit) {
        return document(edit, list());
    }

    byte[] document(Consumer<JsonObject> edit, byte[] list) {
        JsonObject key = new JsonObject();
        key.addProperty("key_id", sealingKeyId());
        key.addProperty("suite", Vectors.X25519);
        key.addProperty("public_key", Bytes.base64(recipient.publicHalf));
        JsonArray keys = new JsonArray();
        keys.add(key);
        JsonObject signing = new JsonObject();
        signing.addProperty("alg", "Ed25519");
        signing.addProperty("public_key", Bytes.base64(signer.publicHalf));
        JsonObject epoch = new JsonObject();
        epoch.addProperty("epoch_id", id);
        epoch.addProperty("created_at", NOW - 86_400);
        epoch.addProperty("seal_not_after", NOW + 86_400);
        epoch.addProperty("open_not_after", NOW + 5 * 86_400);
        epoch.addProperty("rule", "unit");
        epoch.addProperty("genesis_digest", IMAGE);
        epoch.addProperty("genesis_list_issued_at", NOW - 90_000);
        epoch.add("keys", keys);
        epoch.add("result_signing_key", signing);
        epoch.addProperty("preferred", true);
        JsonArray epochs = new JsonArray();
        epochs.add(epoch);
        JsonObject named = new JsonObject();
        named.addProperty("issued_at", NOW - 3600);
        named.addProperty("sha256", Bytes.hex(Bytes.sha256(list)));
        JsonObject value = new JsonObject();
        value.addProperty("v", 1);
        value.addProperty("as_of", NOW - 60);
        value.add("custody_list", named);
        value.add("epochs", epochs);
        edit.accept(value);
        return json(value);
    }

    // --- the attestation token ---------------------------------------------------------------------------------------

    static String base64Url(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    private static String unsigned(BigInteger number) {
        byte[] data = number.toByteArray();
        return base64Url(data[0] == 0 ? Arrays.copyOfRange(data, 1, data.length) : data);
    }

    JsonObject keySet() {
        return keySet(AS_IT_IS);
    }

    JsonObject keySet(Consumer<JsonObject> edit) {
        RSAPublicKey signing = (RSAPublicKey) RSA.getPublic();
        JsonObject key = new JsonObject();
        key.addProperty("kty", "RSA");
        key.addProperty("n", unsigned(signing.getModulus()));
        key.addProperty("e", unsigned(signing.getPublicExponent()));
        key.addProperty("kid", kid);
        key.addProperty("alg", "RS256");
        JsonArray keys = new JsonArray();
        keys.add(key);
        JsonObject value = new JsonObject();
        value.add("keys", keys);
        edit.accept(value);
        return value;
    }

    JsonObject claims(byte[] document) {
        JsonObject claims = Vectors.parse("{\"iss\":\"https://confidentialcomputing.googleapis.com\","
                + "\"aud\":\"trustedrouter-sealing-key-v1\",\"swname\":\"CONFIDENTIAL_SPACE\","
                + "\"dbgstat\":\"disabled-since-boot\",\"hwmodel\":\"GCP_INTEL_TDX\",\"google_service_accounts\":["
                + "\"quill-workload@quill-cloud-proxy.iam.gserviceaccount.com\"],\"submods\":{\"confidential_space\":{"
                + "\"support_attributes\":[\"LATEST\",\"STABLE\",\"USABLE\"]},\"gce\":{\"project_number\":\"44325983244\","
                + "\"instance_id\":\"1\",\"zone\":\"unit\"},\"container\":{}}}");
        claims.addProperty("iat", NOW - 60);
        claims.addProperty("nbf", NOW - 60);
        claims.addProperty("exp", NOW + 3000);
        claims.addProperty("eat_nonce", EpochDocument.binding(document));
        claims.getAsJsonObject("submods").getAsJsonObject("container").addProperty("image_digest", IMAGE);
        return claims;
    }

    JsonObject tokenHeader() {
        JsonObject header = Vectors.parse("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
        header.addProperty("kid", kid);
        return header;
    }

    String token(byte[] document) {
        return token(document, AS_IT_IS);
    }

    String token(byte[] document, Consumer<JsonObject> edit) {
        JsonObject claims = claims(document);
        edit.accept(claims);
        return token(json(tokenHeader()), json(claims));
    }

    /** The three parts are made and joined here, each time. */
    String token(byte[] header, byte[] claims) {
        String signed = base64Url(header) + "." + base64Url(claims);
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(tokenSigner);
            signature.update(Bytes.ascii(signed));
            return signed + "." + base64Url(signature.sign());
        } catch (GeneralSecurityException missing) {
            throw new IllegalStateException(missing);
        }
    }

    // --- the answer --------------------------------------------------------------------------------------------------

    /** The body of a 200 answer to {@code GET /sealing-key}. */
    byte[] answer() {
        byte[] document = document();
        return answer(document, token(document));
    }

    static byte[] answer(byte[] document, String token) {
        JsonObject answer = new JsonObject();
        answer.addProperty("document", Bytes.base64(document));
        answer.addProperty("att", token);
        answer.addProperty("att_kind", "gcp-cs-jwt");
        return json(answer);
    }
}
