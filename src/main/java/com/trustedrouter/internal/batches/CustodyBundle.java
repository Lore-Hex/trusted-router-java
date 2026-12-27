package com.trustedrouter.internal.batches;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import java.io.ByteArrayInputStream;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The Sigstore bundle of a custody list, in the one form that is taken. The library that verifies bundles
 * knows more forms, and leaves some things to its caller. So the form comes before it, and what it verified is
 * looked at after it.
 */
final class CustodyBundle {
    static final int MAX_BYTES = 64 * 1024;
    /** The only workflow whose signature a list can carry, on its main branch, and who vouches for its name. */
    static final String SIGNER =
            "https://github.com/Lore-Hex/quill-cloud-proxy/.github/workflows/custody-list-gcp.yml@refs/heads/main";
    static final String ISSUER = "https://token.actions.githubusercontent.com";

    private static final String MEDIA_TYPE = "application/vnd.dev.sigstore.bundle.v0.3+json";
    private static final String DIGEST = "SHA2_256";
    private static final Check FORM = new Check(4, "invalid_custody_bundle");
    private static final Pattern LOG_TIME = Pattern.compile("[1-9][0-9]{0,15}");
    /** Where a certificate of Sigstore's names the issuer: as DER text, and in older ones as it is. */
    private static final String ISSUER_AS_DER = "1.3.6.1.4.1.57264.1.8";
    private static final String ISSUER_AS_IT_IS = "1.3.6.1.4.1.57264.1.1";
    private static final int NAME_IS_URI = 6;

    private final JsonObject document;
    private final JsonObject signature;
    /** What the bundle says of the list's digest, or null when it says nothing. */
    private final JsonElement digest;
    private final JsonObject entry;
    /** The log time that the log's signed promise covers. */
    private final long logTime;

    private CustodyBundle(JsonObject document) throws SealingKeyException {
        this.document = document;
        if (document.size() != 3 || !Json.isText(document.get("mediaType"), MEDIA_TYPE)
                || !(document.get("messageSignature") instanceof JsonObject signed)
                || !(document.get("verificationMaterial") instanceof JsonObject material)
                || !hasOnly(material, "certificate", "tlogEntries", "timestampVerificationData")
                || !(material.get("certificate") instanceof JsonObject)) {
            throw FORM.refuse("expected a v0.3 certificate bundle");
        }
        signature = signed;
        digest = Json.present(signed.get("messageDigest"));
        if (!hasOnly(signed, "messageDigest", "signature")
                || (digest != null && !Json.isText(Json.member(digest, "algorithm"), DIGEST))) {
            throw FORM.refuse("expected a SHA-256 message signature");
        }
        if (!(material.get("tlogEntries") instanceof JsonArray entries) || entries.size() != 1
                || !(entries.get(0) instanceof JsonObject logged)) {
            throw FORM.refuse("expected one log entry");
        }
        entry = logged;
        // The decimal text of protobuf's JSON, or the same as a JSON integer.
        JsonElement given = logged.get("integratedTime");
        String at = Json.number(given) == null ? Json.text(given) : Json.number(given);
        long time = at != null && LOG_TIME.matcher(at).matches() ? Long.parseLong(at) : Long.MAX_VALUE;
        if (!(logged.get("inclusionPromise") instanceof JsonObject) || time > Json.MAX_INTEGER) {
            throw FORM.refuse("missing signed log time");
        }
        logTime = time;
    }

    static CustodyBundle parse(byte[] raw) throws SealingKeyException {
        return new CustodyBundle(FORM.object(raw, MAX_BYTES, "the custody bundle"));
    }

    private static boolean hasOnly(JsonObject value, String... names) {
        return Set.of(names).containsAll(value.keySet());
    }

    /** The list's log time, once {@code root} has verified the bundle for exactly these bytes, by the signer. */
    long verify(byte[] list, Sigstore.Root root) throws SealingKeyException {
        boolean verified;
        try {
            byte[] sha256 = Bytes.sha256(list);
            verified = namesDigest(sha256) && isLogged() && isOurs(root.verify(naming(sha256), sha256));
        } catch (Exception | LinkageError failed) {
            // Nothing of the library's error, which can quote the bundle, goes on.
            verified = false;
        }
        if (!verified) {
            throw Check.refuse(4, "custody_signature_invalid", "the signed list could not be verified");
        }
        return logTime;
    }

    // --- before the library -----------------------------------------------------------------------------------------

    /**
     * Whether the digest beside the signature is the list's own. Nothing signs that member, and a bundle may
     * leave it out. One that is given has its two members and no other, and its text is read as the Python
     * client reads it: if only one client took a spelling, the two could go by different lists.
     */
    private boolean namesDigest(byte[] sha256) {
        if (digest == null) { return true; }
        return digest instanceof JsonObject given && hasOnly(given, "algorithm", "digest")
                && Arrays.equals(sha256, asPythonReads(Json.text(given.get("digest"))));
    }

    /**
     * Whether the entry has the log's signature over its time, and its proof. Without that signature the
     * library would go by a separate timestamp, and nothing would vouch for the entry's time.
     */
    private boolean isLogged() {
        JsonElement promise = Json.member(entry.get("inclusionPromise"), "signedEntryTimestamp");
        return Bytes.base64Length(Json.text(promise)) > 0 && entry.get("inclusionProof") instanceof JsonObject;
    }

    /** The bundle's JSON, with the digest of the list itself in the usual spelling. */
    private String naming(byte[] sha256) {
        JsonObject own = new JsonObject();
        own.addProperty("algorithm", DIGEST);
        own.addProperty("digest", Bytes.base64(sha256));
        JsonObject signed = signature.deepCopy();
        signed.add("messageDigest", own);
        JsonObject named = document.deepCopy();
        named.add("messageSignature", signed);
        return named.toString();
    }

    /**
     * The bytes that the Python client reads in a base64 text, or null where it refuses the text. It reads
     * with {@code base64.b64decode}, as Python 3.13.15 has it: what is not in the standard alphabet is passed
     * over, "-" and "_" too, and so is a "=" that a letter follows. The last group needs its padding, and may
     * have more of it. Bits that are left over count for nothing. (Some older versions, 3.12.3 for one, read
     * no further than the first complete padding.)
     */
    static byte[] asPythonReads(String text) {
        if (text == null || !Bytes.isAscii(text)) { return null; }
        StringBuilder letters = new StringBuilder(text.length());
        int pads = 0; // since the last letter
        for (int at = 0; at < text.length(); at++) {
            char c = text.charAt(at);
            if (c == '=') {
                pads++;
            } else if (Character.isLetterOrDigit(c) || c == '+' || c == '/') {
                letters.append(c);
                pads = 0;
            }
        }
        int last = letters.length() % 4;
        if (last == 1 || (last > 1 && last + pads < 4)) { return null; }
        return Base64.getDecoder().decode(letters.toString());
    }

    // --- after the library ------------------------------------------------------------------------------------------

    /** The names are compared here too, exactly, and so are the time and the certificate of the log entry. */
    private boolean isOurs(Sigstore.Signed signed) throws CertificateException {
        X509Certificate certificate = signed.certificate();
        return namesSigner(certificate) && namesIssuer(certificate) && signed.logTime() == logTime
                && isRecorded(certificate);
    }

    private static boolean namesSigner(X509Certificate certificate) throws CertificateException {
        Collection<List<?>> names = certificate.getSubjectAlternativeNames();
        return names != null && names.size() == 1
                && names.iterator().next().equals(List.of(NAME_IS_URI, SIGNER));
    }

    private static boolean namesIssuer(X509Certificate certificate) {
        // Each length fits in one byte, as DER has it up to 127.
        byte[] issuer = Bytes.ascii(ISSUER);
        byte[] named = certificate.getExtensionValue(ISSUER_AS_DER);
        if (named != null) {
            byte[] start = {4, (byte) (issuer.length + 2), 12, (byte) issuer.length};
            return Arrays.equals(named, Bytes.concat(start, issuer));
        }
        return Arrays.equals(certificate.getExtensionValue(ISSUER_AS_IT_IS),
                Bytes.concat(new byte[] {4, (byte) issuer.length}, issuer));
    }

    /** Whether the certificate that the log entry records is this one. */
    private boolean isRecorded(X509Certificate certificate) throws CertificateException {
        byte[] body = Bytes.fromBase64(Json.text(entry.get("canonicalizedBody")));
        StrictJson.Document read = body == null ? null : StrictJson.read(body);
        if (read == null) { return false; }
        JsonElement signer = Json.member(Json.member(Json.member(read.value, "spec"), "signature"), "publicKey");
        byte[] recorded = Bytes.fromBase64(Json.text(Json.member(signer, "content")));
        if (recorded == null) { return false; }
        Certificate logged = CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(recorded));
        return Arrays.equals(logged.getEncoded(), certificate.getEncoded());
    }
}
