package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refusedAt;
import static com.trustedrouter.internal.batches.Vectors.utf8;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonObject;
import com.trustedrouter.internal.batches.CustodyHistory.Pair;
import com.trustedrouter.internal.batches.Vectors.Case;
import java.security.Signature;
import java.security.SignatureException;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;

/** The vectors' evidence for a sealing key: each case checked whole, at the vectors' time, under a given root. */
final class SealingDocument {
    static final String FILE = "sealing-document.json";
    /** Refused by the library that verifies Sigstore bundles, and by nothing else here. */
    static final Set<String> SEEN_BY_THE_LIBRARY_ALONE =
            Set.of("bundle_whose_ct_log_did_not_sign_its_sct", "bundle_whose_log_did_not_sign_it");

    private SealingDocument() {}

    static JsonObject trustedRoot() {
        return Vectors.parse(Vectors.file(FILE).get("trusted_root_json").getAsString());
    }

    /**
     * What the JDK can verify of a bundle in the library's place: the certificate under the root's authority,
     * and its key's signature of the digest. Neither log is looked at.
     */
    static Sigstore.Root withoutTheLogs() throws Exception {
        X509Certificate authority = StandInSigstore.read(trustedRoot().getAsJsonArray("certificateAuthorities").get(0)
                .getAsJsonObject().getAsJsonObject("certChain").getAsJsonArray("certificates").get(0).getAsJsonObject()
                .get("rawBytes").getAsString());
        return (text, sha256) -> {
            JsonObject bundle = Vectors.parse(text);
            X509Certificate certificate =
                    StandInSigstore.read(Authority.certificateIn(bundle).get("rawBytes").getAsString());
            certificate.verify(authority.getPublicKey());
            Signature signature = Signature.getInstance("NONEwithECDSA");
            signature.initVerify(certificate.getPublicKey());
            signature.update(sha256);
            if (!signature.verify(Vectors.b64(bundle.getAsJsonObject("messageSignature").get("signature").getAsString()))) {
                throw new SignatureException("unit");
            }
            return new Sigstore.Signed(certificate, Authority.entryIn(bundle).get("integratedTime").getAsLong());
        };
    }

    /** Without the library: the two cases that need it get a root that refuses, once the rest has let them pass. */
    static void run(Case entry) throws Exception {
        if (!SEEN_BY_THE_LIBRARY_ALONE.contains(entry.text("variant"))) {
            run(entry, withoutTheLogs());
            return;
        }
        assertThat(check(entry, withoutTheLogs()).choice().epoch().id).isEqualTo(Vectors.epochId());
        run(entry, (bundle, sha256) -> { throw new SignatureException("unit"); });
    }

    private static String member(Case entry, String name) {
        JsonObject from = entry.value().has(name) ? entry.value() : Vectors.file(FILE).getAsJsonObject("valid");
        return from.get(name).getAsString();
    }

    private static CheckedRecipient check(Case entry, Sigstore.Root root) throws Exception {
        JsonObject file = Vectors.file(FILE);
        CustodyHistory history = new CustodyHistory();
        history.use(root);
        Pair pair = new Pair(utf8(member(entry, "custody_list_json")), utf8(member(entry, "custody_bundle_json")));
        return history.check(SealingAnswer.parse(utf8(member(entry, "answer_json"))),
                Vectors.parse(file.get("jwks_json").getAsString()), file.get("now").getAsLong(), List.of(Suite.X25519),
                List.of(pair));
    }

    static void run(Case entry, Sigstore.Root root) throws Exception {
        JsonObject expect = entry.object("expect");
        if (!expect.get("accepted").getAsBoolean()) {
            refusedAt(expect.get("check").getAsInt(), reasonHere(expect), entry.id(), () -> check(entry, root));
            return;
        }
        CheckedRecipient to = check(entry, root);
        assertThat(to.choice().epoch().id).isEqualTo(expect.get("epoch_id").getAsString());
        assertThat(to.imageDigest()).isEqualTo(expect.get("image_digest").getAsString());
        assertThat(to.freshness().list().issuedAt()).isEqualTo(expect.get("list_issued_at").getAsLong());
        assertThat(CustodyBundle.parse(to.evidence().custodyBundle).verify(to.evidence().custodyList, root))
                .isEqualTo(expect.get("integrated_time").getAsLong());
        Machine then = new Machine() {
            @Override
            long now() { return Vectors.file(FILE).get("now").getAsLong(); }
        };
        assertThat(to.freshness().by().decide(to, then, () -> "made")).isEqualTo("made");
    }

    /** The clients name some of the rules less finely than the vectors do, all of them in the same way. */
    private static String reasonHere(JsonObject expect) {
        String rule = expect.get("rule").getAsString();
        return switch (rule) {
            case "answer_members" -> "invalid_envelope";
            case "bundle_form" -> "invalid_custody_bundle";
            case "list_form" -> "invalid_custody_list";
            case "seal_window_margin" -> "seal_window";
            default -> rule.startsWith("bundle_") ? "custody_signature_invalid" : expect.get("reason").getAsString();
        };
    }
}
