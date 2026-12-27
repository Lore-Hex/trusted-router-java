package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.trustedrouter.batches.SealedFormatException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The shared vectors of sealed batches, copied from the gateway's repository. {@code
 * sealed-batches.source.json} names the commit and the SHA-256 of each file.
 */
final class Vectors {
    private static final Path ROOT = Path.of("src/test/resources/sealed-batches");
    static final String X25519 = "x25519-hkdf-sha256-aes-256-gcm";

    private Vectors() {}

    /** One case of a set: the name it is reported under, and its object. */
    record Case(String id, JsonObject value) {
        String text(String name) { return value.get(name).getAsString(); }
        int number(String name) { return value.get(name).getAsInt(); }
        JsonObject object(String name) { return value.getAsJsonObject(name); }
        JsonArray list(String name) { return value.getAsJsonArray(name); }
        /** Its position in a set that is a list. */
        int place() { return Integer.parseInt(id.substring(0, id.indexOf(':'))); }
    }

    static List<String> files() throws IOException {
        try (Stream<Path> all = Files.walk(ROOT)) {
            return all.filter(Files::isRegularFile).map(file -> ROOT.relativize(file).toString().replace('\\', '/'))
                    .sorted().toList();
        }
    }

    static byte[] bytes(String name) throws IOException {
        return Files.readAllBytes(ROOT.resolve(name));
    }

    static JsonObject record() throws IOException {
        return JsonParser.parseString(Files.readString(Path.of("src/test/resources/sealed-batches.source.json")))
                .getAsJsonObject();
    }

    private static final Map<String, JsonObject> READ = new ConcurrentHashMap<>();

    static JsonObject file(String name) {
        return READ.computeIfAbsent(name, file -> {
            try (InputStream in = Files.newInputStream(ROOT.resolve(file))) {
                return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        });
    }

    static JsonObject parse(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    static JsonElement at(String name, String path) {
        return within(file(name), path);
    }

    static JsonElement within(JsonElement whole, String path) {
        JsonElement value = whole;
        for (String part : path.split("\\.")) { value = value.getAsJsonObject().get(part); }
        return value;
    }

    /** How many cases a set has, as the file itself says. */
    static int size(JsonElement set) {
        return set instanceof JsonObject members ? members.size() : set.getAsJsonArray().size();
    }

    /** The cases of a set, each by its place and its name, or by its member's name. */
    static List<Case> cases(String name, String path) {
        return cases(at(name, path));
    }

    static List<Case> cases(JsonElement set) {
        List<Case> cases = new ArrayList<>();
        if (set instanceof JsonObject members) {
            members.entrySet().forEach(member -> cases.add(new Case(member.getKey(), member.getValue().getAsJsonObject())));
            return cases;
        }
        for (JsonElement entry : set.getAsJsonArray()) {
            JsonObject value = entry.getAsJsonObject();
            String label = Stream.of("name", "variant", "object", "mode").filter(value::has).findFirst()
                    .map(key -> value.get(key).getAsString()).orElse("");
            cases.add(new Case(cases.size() + ":" + label, value));
        }
        return cases;
    }

    /** Every set of cases in a file, by its dotted path: a list of objects, or an object of objects. */
    static List<String> sets(JsonElement value, String path) {
        if (value instanceof JsonArray list) {
            boolean isSet = !list.isEmpty() && list.asList().stream().allMatch(JsonElement::isJsonObject);
            return isSet ? List.of(path) : List.of();
        }
        if (!(value instanceof JsonObject object)) { return List.of(); }
        boolean isSet = !path.isEmpty() && !object.isEmpty()
                && object.asMap().values().stream().allMatch(JsonElement::isJsonObject);
        if (isSet) { return List.of(path); }
        List<String> sets = new ArrayList<>();
        object.entrySet().forEach(member ->
                sets.addAll(sets(member.getValue(), path.isEmpty() ? member.getKey() : path + "." + member.getKey())));
        return sets;
    }

    /** A job file, read within the limits of one that is opened. */
    static JobFile jobOf(byte[] raw) throws IOException {
        return JobFile.decode(raw, JobFile.Limits.OPENED.memory());
    }

    /** The stored body of a create. */
    static CreateBody bodyOf(byte[] raw) throws SealedFormatException {
        try {
            return CreateBody.parse(raw, StrictJson.MAX_MEMORY);
        } catch (StrictJson.TooMuch over) {
            throw new AssertionError(over);
        }
    }

    static byte[] b64(String text) {
        return Base64.getDecoder().decode(text);
    }

    static byte[] hex(String text) {
        return Bytes.fromHex(text);
    }

    static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static String string(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static JsonObject epoch(String name) {
        return file("epochs.json").getAsJsonObject("epochs").getAsJsonObject(name);
    }

    /** The id that the epochs of the vectors have. */
    static String epochId() {
        return epoch("epoch").getAsJsonObject("record").get("epoch_id").getAsString();
    }

    /** The public half of the key with which an epoch of the vectors signs. */
    static byte[] signing(String name) {
        return b64(epoch(name).getAsJsonObject("result_signing").get("public_b64").getAsString());
    }

    /** Signs as an epoch of the vectors does. */
    static byte[] sign(String name, byte[] message) {
        return signWith(hex(epoch(name).getAsJsonObject("result_signing").get("seed_hex").getAsString()), message);
    }

    static byte[] signWith(byte[] seed, byte[] message) {
        try {
            PrivateKey key = KeyFactory.getInstance("Ed25519").generatePrivate(
                    new PKCS8EncodedKeySpec(Bytes.concat(hex("302e020100300506032b657004220420"), seed)));
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(key);
            signer.update(message);
            return signer.sign();
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    /** A batch of the vectors, as a client that holds its header and its encapsulation sees it. */
    static BatchView view(JsonObject batch, String signer) throws SealedFormatException {
        return new BatchView(b64(batch.get("header_b64").getAsString()), b64(batch.get("enc_b64").getAsString()),
                epochId(), signing(signer));
    }

    /** A JSON text with blanks after it until it has so many bytes. */
    static byte[] filled(byte[] text, int bytes) {
        byte[] all = Arrays.copyOf(text, bytes);
        Arrays.fill(all, text.length, bytes, (byte) ' ');
        return all;
    }

    /** Randomness that repeats the given bytes, each part for one call that asks for its length. */
    static SecureRandom fixed(byte[]... parts) {
        return new SecureRandom() {
            private static final long serialVersionUID = 1L;
            private transient int next;

            @Override
            public void nextBytes(byte[] bytes) {
                if (next >= parts.length || parts[next].length != bytes.length) {
                    throw new AssertionError("randomness that no vector gives: " + bytes.length + " bytes");
                }
                System.arraycopy(parts[next++], 0, bytes, 0, bytes.length);
            }
        };
    }

    /** The key pair of a case's result key, from its seed. Null when it is for X-Wing. */
    static Hpke.KeyPair resultKey(JsonObject resultKey) throws GeneralSecurityException {
        if (!X25519.equals(resultKey.get("suite").getAsString())) { return null; }
        return Hpke.KeyPair.fromSeed(hex(resultKey.get("seed_hex").getAsString()));
    }

    /** Opens with the result key of a case, from its seed. Null when it is for X-Wing. */
    static Opener opener(JsonObject resultKey) throws IOException {
        if (!X25519.equals(resultKey.get("suite").getAsString())) { return null; }
        return Opener.withSeed(Suite.X25519, hex(resultKey.get("seed_hex").getAsString()));
    }

    /** Opens with a private half as it is, as a caller does whose result key is kept elsewhere. */
    static Opener openerWith(byte[] privateHalf) {
        return (enc, info, ciphertext) -> {
            try {
                return Hpke.open(Hpke.decapsulate(Hpke.KeyPair.ofPrivate(privateHalf), enc), info, new byte[0], ciphertext);
            } catch (GeneralSecurityException unopened) {
                return null;
            }
        };
    }

    /**
     * What the gateway makes of a sealed create: each request, or null for one that does not open. Request
     * i is the i-th message of one HPKE context.
     */
    static List<byte[]> openCreate(byte[] body, String owner, byte[] recipientPrivate) throws Exception {
        CreateBody create = bodyOf(body);
        SealBlock seal = create.seal;
        byte[] header = new Header(seal.suite, seal.epoch, create.endpoint, create.model, seal.count, owner,
                seal.sealId, seal.resultSuite, seal.resultPublic, create.pool).encode();
        byte[] shared = Hpke.decapsulate(Hpke.KeyPair.ofPrivate(recipientPrivate), seal.enc);
        Hpke.Schedule schedule = new Hpke.Schedule(shared, header);
        List<byte[]> opened = new ArrayList<>();
        for (int at = 0; at < create.requests.size(); at++) {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(schedule.key, "AES"),
                    new GCMParameterSpec(128, schedule.nonce(at)));
            cipher.updateAAD(Canonical.itemData(at));
            try {
                opened.add(cipher.doFinal(create.requests.get(at)));
            } catch (AEADBadTagException other) {
                opened.add(null);
            }
        }
        return opened;
    }

    static Map<String, String> digests() throws IOException {
        Map<String, String> digests = new TreeMap<>();
        for (String file : files()) { digests.put(file, Bytes.hex(Bytes.sha256(bytes(file)))); }
        return digests;
    }

    static Map<String, String> textMap(JsonObject object) {
        Map<String, String> map = new LinkedHashMap<>();
        object.entrySet().forEach(entry -> map.put(entry.getKey(), entry.getValue().getAsString()));
        return map;
    }
}
