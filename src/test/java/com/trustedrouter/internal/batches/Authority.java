package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * A certificate authority, a certificate log and a signature log of one leaf, all made here: signed custody
 * lists for the Sigstore library, and for the stand-in of it.
 */
final class Authority {
    private static final SecureRandom RANDOM = new SecureRandom();
    /** ECDSA with SHA-256. */
    private static final byte[] ALGORITHM = sequence(oid("1.2.840.10045.4.3.2"));
    private static final long BEGIN = 946_684_800L;
    private static final long END = 4_070_908_800L;

    /** What a test changes about a signature. */
    static final class Options {
        long at = Holder.NOW;
        /** When the certificate is of another time than the log entry. */
        Long signedAt;
        String identity = CustodyBundle.SIGNER;
        /** A second name in the certificate. */
        String alsoNamed;
        /** What kind of name the identity is: a URI. */
        int kind = 6;
        String issuer = CustodyBundle.ISSUER;
        /** Names the issuer in the newer extension, and there is then no older one. */
        boolean issuerAsDer;
        /** What the older extension names beside the newer one. */
        String alsoIssuedBy;
        /** Names no issuer in either. */
        boolean withoutIssuer;
        boolean brokenTimestamp;
        boolean withTimestamp = true;
        boolean brokenSignature;
        /** Another certificate, which the log entry records. */
        byte[] recorded;
        /** Other bytes, whose digest the log entry records. */
        byte[] logged;
    }

    /** Whom a certificate was made for, and the bytes that its key signed. */
    record Made(byte[] covered) {}

    final KeyPair ca = newPair();
    final KeyPair certificateLog = newPair();
    final KeyPair signatureLog = newPair();
    final byte[] root;
    /** Each signing certificate that was made, by its base64. */
    final Map<String, Made> made = new HashMap<>();
    private final byte[] caId = Arrays.copyOf(Bytes.sha256(spki(ca)), 20);

    Authority() {
        this(END);
    }

    /** One whose own certificate ends at this time. */
    Authority(long end) {
        root = certificate("Unit test", ca, BEGIN, end, serial(), List.of(
                extension("2.5.29.19", true, sequence(der(1, new byte[] {-1}))),
                extension("2.5.29.15", true, der(3, new byte[] {1, (byte) 0x86})),
                extension("2.5.29.14", false, der(4, caId)))).whole();
    }

    // --- DER ----------------------------------------------------------------------------------------------------------

    static byte[] der(int tag, byte[]... parts) {
        byte[] body = Bytes.concat(parts);
        int size = body.length;
        byte[] start = size < 128 ? new byte[] {(byte) tag, (byte) size}
                : size < 256 ? new byte[] {(byte) tag, (byte) 0x81, (byte) size}
                : new byte[] {(byte) tag, (byte) 0x82, (byte) (size >> 8), (byte) size};
        return Bytes.concat(start, body);
    }

    static byte[] sequence(byte[]... parts) {
        return der(0x30, parts);
    }

    static byte[] oid(String text) {
        String[] arcs = text.split("\\.", -1);
        List<Byte> body = new ArrayList<>();
        body.add((byte) (Integer.parseInt(arcs[0]) * 40 + Integer.parseInt(arcs[1])));
        for (int at = 2; at < arcs.length; at++) {
            int arc = Integer.parseInt(arcs[at]);
            for (int shift = 28; shift >= 0; shift -= 7) {
                if (shift == 0 || arc >> shift != 0) {
                    body.add((byte) (((arc >> shift) & 127) | (shift == 0 ? 0 : 128)));
                }
            }
        }
        byte[] raw = new byte[body.size()];
        for (int at = 0; at < raw.length; at++) { raw[at] = body.get(at); }
        return der(6, raw);
    }

    static byte[] extension(String id, boolean critical, byte[] value) {
        return critical ? sequence(oid(id), der(1, new byte[] {-1}), der(4, value)) : sequence(oid(id), der(4, value));
    }

    /** As X.509 has it: a year before 2050 has two digits. */
    private static byte[] time(long seconds) {
        String text = DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)
                .format(Instant.ofEpochSecond(seconds));
        return text.compareTo("2050") < 0 ? der(0x17, Bytes.ascii(text.substring(2))) : der(0x18, Bytes.ascii(text));
    }

    private static byte[] commonName(String name) {
        return name.isEmpty() ? sequence()
                : sequence(der(0x31, sequence(oid("2.5.4.3"), der(0x0c, Vectors.utf8(name)))));
    }

    /** With its length before it, in two bytes, as TLS has it. */
    private static byte[] sized(byte[] data) {
        return Bytes.concat(new byte[] {(byte) (data.length >> 8), (byte) data.length}, data);
    }

    // --- keys and signatures ------------------------------------------------------------------------------------------

    static KeyPair newPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (GeneralSecurityException missing) {
            throw new IllegalStateException(missing);
        }
    }

    static byte[] spki(KeyPair pair) {
        return pair.getPublic().getEncoded();
    }

    private static byte[] signed(KeyPair by, byte[] data) {
        try {
            Signature signature = Signature.getInstance("SHA256withECDSA");
            signature.initSign(by.getPrivate());
            signature.update(data);
            return signature.sign();
        } catch (GeneralSecurityException missing) {
            throw new IllegalStateException(missing);
        }
    }

    private static String pem(byte[] certificate) {
        return "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(certificate)
                + "\n-----END CERTIFICATE-----\n";
    }

    private static byte[] serial() {
        return Bytes.concat(new byte[] {1}, Hpke.randomBytes(RANDOM, 8));
    }

    /** A certificate, and the part of it that is signed. */
    private record Certificate(byte[] signedPart, byte[] whole) {}

    private Certificate certificate(String name, KeyPair pair, long from, long to, byte[] serial,
            List<byte[]> extensions) {
        byte[] part = sequence(der(0xa0, der(2, new byte[] {2})), der(2, serial), ALGORITHM, commonName("Unit test"),
                sequence(time(from), time(to)), commonName(name), spki(pair),
                der(0xa3, sequence(extensions.toArray(new byte[0][]))));
        return new Certificate(part, sequence(part, ALGORITHM, der(3, new byte[1], signed(ca, part))));
    }

    /** A certificate that lasts a minute to each side of its time, with the certificate log's timestamp in it. */
    private Certificate signer(KeyPair pair, long at, Options options) {
        byte[] issuer = Vectors.utf8(options.issuer);
        byte[] first = der(0x80 | options.kind, Vectors.utf8(options.identity));
        List<byte[]> extensions = new ArrayList<>(List.of(
                extension("2.5.29.19", true, sequence()),
                extension("2.5.29.15", true, der(3, new byte[] {7, (byte) 0x80})),
                extension("2.5.29.37", false, sequence(oid("1.3.6.1.5.5.7.3.3"))),
                extension("2.5.29.35", false, sequence(der(0x80, caId))),
                extension("2.5.29.17", true, options.alsoNamed == null ? sequence(first)
                        : sequence(first, der(0x86, Vectors.utf8(options.alsoNamed))))));
        if (options.issuerAsDer) {
            extensions.add(extension("1.3.6.1.4.1.57264.1.8", false, der(0x0c, issuer)));
            if (options.alsoIssuedBy != null) {
                extensions.add(extension("1.3.6.1.4.1.57264.1.1", false, Vectors.utf8(options.alsoIssuedBy)));
            }
        } else if (!options.withoutIssuer) {
            extensions.add(extension("1.3.6.1.4.1.57264.1.1", false, issuer));
        }
        byte[] serial = serial();
        // The log signs the certificate as it is before its timestamps are added.
        Certificate before = certificate("", pair, at - 60, at + 60, serial, extensions);
        if (!options.withTimestamp) { return before; }
        byte[] part = before.signedPart();
        byte[] stamp = Bytes.u64(at * 1000);
        byte[] covered = Bytes.concat(new byte[2], stamp, new byte[] {0, 1}, Bytes.sha256(spki(ca)),
                new byte[] {(byte) (part.length >> 16), (byte) (part.length >> 8), (byte) part.length}, part, new byte[2]);
        byte[] signature = signed(certificateLog,
                options.brokenTimestamp ? Bytes.concat(covered, new byte[1]) : covered);
        byte[] item = Bytes.concat(new byte[1], Bytes.sha256(spki(certificateLog)), stamp, new byte[] {0, 0, 4, 3},
                sized(signature));
        extensions.add(extension("1.3.6.1.4.1.11129.2.4.2", false, der(4, sized(sized(item)))));
        return certificate("", pair, at - 60, at + 60, serial, extensions);
    }

    // --- the trusted root -----------------------------------------------------------------------------------------------

    /** What an update of the root gives where this authority and its two logs are the trusted ones. */
    JsonObject trustedRoot() {
        JsonObject trusted = Vectors.parse("{\"mediaType\":\"application/vnd.dev.sigstore.trustedroot+json;version=0.1\","
                + "\"tlogs\":[],\"certificateAuthorities\":[{\"subject\":{\"organization\":\"Unit\",\"commonName\":\"Unit test\"},"
                + "\"uri\":\"https://test.invalid\",\"certChain\":{\"certificates\":[{}]},"
                + "\"validFor\":{\"start\":\"2000-01-01T00:00:00Z\"}}],\"ctlogs\":[],\"timestampAuthorities\":[]}");
        trusted.getAsJsonArray("certificateAuthorities").get(0).getAsJsonObject().getAsJsonObject("certChain")
                .getAsJsonArray("certificates").get(0).getAsJsonObject().addProperty("rawBytes", Bytes.base64(root));
        trusted.getAsJsonArray("tlogs").add(log(signatureLog));
        trusted.getAsJsonArray("ctlogs").add(log(certificateLog));
        return trusted;
    }

    private static JsonObject log(KeyPair pair) {
        JsonObject log = Vectors.parse("{\"baseUrl\":\"https://test.invalid\",\"hashAlgorithm\":\"SHA2_256\",\"logId\":{},"
                + "\"publicKey\":{\"keyDetails\":\"PKIX_ECDSA_P256_SHA_256\","
                + "\"validFor\":{\"start\":\"2000-01-01T00:00:00Z\"}}}");
        log.getAsJsonObject("logId").addProperty("keyId", Bytes.base64(Bytes.sha256(spki(pair))));
        log.getAsJsonObject("publicKey").addProperty("rawBytes", Bytes.base64(spki(pair)));
        return log;
    }

    // --- bundles --------------------------------------------------------------------------------------------------------

    JsonObject bundle(byte[] raw) {
        return bundle(raw, options -> { });
    }

    /** The bundle of a list's exact bytes, as a value to change and spell out. */
    JsonObject bundle(byte[] raw, Consumer<Options> edit) {
        Options options = new Options();
        edit.accept(options);
        KeyPair pair = newPair();
        byte[] certificate = signer(pair, options.signedAt == null ? options.at : options.signedAt, options).whole();
        byte[] covered = options.brokenSignature ? Bytes.concat(raw, new byte[1]) : raw;
        made.put(Bytes.base64(certificate), new Made(covered));
        String signature = Bytes.base64(signed(pair, covered));
        byte[] recorded = options.recorded == null ? certificate : options.recorded;
        byte[] logged = options.logged == null ? raw : options.logged;
        // JSON with sorted members and no spaces, as both logs sign it.
        String body = Bytes.base64(Vectors.utf8("{\"apiVersion\":\"0.0.1\",\"kind\":\"hashedrekord\",\"spec\":{\"data\":"
                + "{\"hash\":{\"algorithm\":\"sha256\",\"value\":\"" + Bytes.hex(Bytes.sha256(logged)) + "\"}},"
                + "\"signature\":{\"content\":\"" + signature + "\",\"publicKey\":{\"content\":\""
                + Bytes.base64(Bytes.ascii(pem(recorded))) + "\"}}}}"));
        byte[] logId = Bytes.sha256(spki(signatureLog));
        String top = Bytes.base64(Bytes.sha256(new byte[1], Base64.getDecoder().decode(body)));
        String note = "test.invalid\n1\n" + top + "\n";
        String checkpoint = note + "\n\u2014 test.invalid " + Bytes.base64(Bytes.concat(Arrays.copyOf(logId, 4),
                signed(signatureLog, note.getBytes(StandardCharsets.UTF_8)))) + "\n";
        String promise = Bytes.base64(signed(signatureLog, Bytes.ascii("{\"body\":\"" + body + "\",\"integratedTime\":"
                + options.at + ",\"logID\":\"" + Bytes.hex(logId) + "\",\"logIndex\":0}")));

        JsonObject bundle = Vectors.parse("{\"mediaType\":\"application/vnd.dev.sigstore.bundle.v0.3+json\","
                + "\"verificationMaterial\":{\"certificate\":{},\"tlogEntries\":[{\"logIndex\":\"0\",\"logId\":{},"
                + "\"kindVersion\":{\"kind\":\"hashedrekord\",\"version\":\"0.0.1\"},\"inclusionPromise\":{},"
                + "\"inclusionProof\":{\"logIndex\":\"0\",\"treeSize\":\"1\",\"hashes\":[],\"checkpoint\":{}}}]},"
                + "\"messageSignature\":{\"messageDigest\":{\"algorithm\":\"SHA2_256\"}}}");
        certificateIn(bundle).addProperty("rawBytes", Bytes.base64(certificate));
        JsonObject entry = entryIn(bundle);
        entry.getAsJsonObject("logId").addProperty("keyId", Bytes.base64(logId));
        entry.addProperty("integratedTime", Long.toString(options.at));
        entry.getAsJsonObject("inclusionPromise").addProperty("signedEntryTimestamp", promise);
        entry.getAsJsonObject("inclusionProof").addProperty("rootHash", top);
        entry.getAsJsonObject("inclusionProof").getAsJsonObject("checkpoint").addProperty("envelope", checkpoint);
        entry.addProperty("canonicalizedBody", body);
        JsonObject signing = bundle.getAsJsonObject("messageSignature");
        signing.getAsJsonObject("messageDigest").addProperty("digest", Bytes.base64(Bytes.sha256(raw)));
        signing.addProperty("signature", signature);
        return bundle;
    }

    static JsonObject materialIn(JsonObject bundle) {
        return bundle.getAsJsonObject("verificationMaterial");
    }

    static JsonObject certificateIn(JsonObject bundle) {
        return materialIn(bundle).getAsJsonObject("certificate");
    }

    static JsonArray entriesIn(JsonObject bundle) {
        return materialIn(bundle).getAsJsonArray("tlogEntries");
    }

    static JsonObject entryIn(JsonObject bundle) {
        return entriesIn(bundle).get(0).getAsJsonObject();
    }
}
