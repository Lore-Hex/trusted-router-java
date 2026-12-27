package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Authority.certificateIn;
import static com.trustedrouter.internal.batches.Authority.entriesIn;
import static com.trustedrouter.internal.batches.Authority.entryIn;
import static com.trustedrouter.internal.batches.Authority.materialIn;
import static com.trustedrouter.internal.batches.Holder.NOW;
import static com.trustedrouter.internal.batches.Holder.digestOf;
import static com.trustedrouter.internal.batches.Holder.json;
import static com.trustedrouter.internal.batches.Refusals.refusedAt;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.trustedrouter.internal.batches.Authority.Options;
import com.trustedrouter.internal.batches.CheckedRecipient.Freshness;
import com.trustedrouter.internal.batches.CustodyHistory.Pair;
import com.trustedrouter.internal.batches.Sigstore.Signed;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * The custody list: its bundle's form, what is compared beside the library's own verification, the choice
 * between the two hosts' lists, the history of accepted ones, and the decision to seal. The library has a
 * stand-in here.
 */
class CustodyHistoryTest {
    static final Consumer<JsonObject> AS_IT_IS = bundle -> { };
    static final Consumer<Options> USUAL = options -> { };

    private final Authority authority = new Authority();
    private final Holder holder = new Holder();
    private final byte[] list = holder.list();

    static byte[] followedBySpace(byte[] raw) {
        return Bytes.concat(raw, Vectors.utf8(" "));
    }

    private Pair pair(byte[] raw, Consumer<Options> options, Consumer<JsonObject> edit) {
        JsonObject bundle = authority.bundle(raw, options);
        edit.accept(bundle);
        return new Pair(raw, json(bundle));
    }

    private Pair pair(byte[] raw) {
        return pair(raw, USUAL, AS_IT_IS);
    }

    private CustodyHistory history() {
        CustodyHistory history = new CustodyHistory();
        history.use(StandInSigstore.rootOf(authority));
        return history;
    }

    private CheckedRecipient check(CustodyHistory history, Pair... pairs) throws Exception {
        return check(history, holder.answer(), NOW, pairs);
    }

    private CheckedRecipient check(CustodyHistory history, byte[] answer, long now, Pair... pairs) throws Exception {
        return history.check(SealingAnswer.parse(answer), holder.keySet(), now, List.of(Suite.X25519), List.of(pairs));
    }

    /** A list that was issued this many seconds after the usual one. */
    private byte[] listAt(long seconds, Consumer<JsonObject> edit) {
        return holder.list(value -> {
            value.addProperty("issued_at", NOW - 3600 + seconds);
            edit.accept(value);
        });
    }

    private byte[] listAt(long seconds) {
        return listAt(seconds, AS_IT_IS);
    }

    static Consumer<JsonObject> digest(JsonElement value) {
        return bundle -> bundle.getAsJsonObject("messageSignature").getAsJsonObject("messageDigest").add("digest", value);
    }

    static Consumer<JsonObject> digestText(String text) {
        return digest(new JsonPrimitive(text));
    }

    static Consumer<JsonObject> digestFor(byte[] raw) {
        return digestText(Bytes.base64(Bytes.sha256(raw)));
    }

    static final Consumer<JsonObject> NO_DIGEST =
            bundle -> bundle.getAsJsonObject("messageSignature").remove("messageDigest");
    static final Consumer<JsonObject> NULL_DIGEST =
            bundle -> bundle.getAsJsonObject("messageSignature").add("messageDigest", JsonNull.INSTANCE);

    // --- the form of a bundle ----------------------------------------------------------------------------------------

    private void formRefused(String what, Consumer<JsonObject> edit) {
        refusedAt(4, "invalid_custody_bundle", what, () -> check(history(), pair(list, USUAL, edit)));
    }

    @Test
    void aBundleHasTheOneFormThatIsTaken() throws Exception {
        byte[] bundle = pair(list).bundle;
        check(history(), new Pair(list, Vectors.filled(bundle, 65_536)));
        refusedAt(4, "invalid_custody_bundle", "over 64 KiB",
                () -> check(history(), new Pair(list, Vectors.filled(bundle, 65_537))));
        formRefused("another version",
                v -> v.addProperty("mediaType", "application/vnd.dev.sigstore.bundle+json;version=0.2"));
        formRefused("another member", v -> v.addProperty("note", 1));
        formRefused("no signature", v -> v.remove("messageSignature"));
        formRefused("an envelope in place of a signature", v -> {
            v.add("dsseEnvelope", new JsonObject());
            v.remove("messageSignature");
        });
        formRefused("a signature that is a list", v -> v.add("messageSignature", new JsonArray()));
        formRefused("no material", v -> v.add("verificationMaterial", JsonNull.INSTANCE));
        formRefused("a public key", v -> materialIn(v).add("publicKey", new JsonObject()));
        formRefused("no certificate", v -> materialIn(v).remove("certificate"));
        formRefused("a chain of certificates", v -> {
            JsonArray certificates = new JsonArray();
            certificates.add(certificateIn(v));
            JsonObject chain = new JsonObject();
            chain.add("certificates", certificates);
            materialIn(v).add("x509CertificateChain", chain);
            materialIn(v).remove("certificate");
        });
    }

    @Test
    void aBundleSignsADigestOfSha256() {
        formRefused("another member", v -> v.getAsJsonObject("messageSignature").addProperty("note", 1));
        formRefused("another digest", v -> v.getAsJsonObject("messageSignature").getAsJsonObject("messageDigest")
                .addProperty("algorithm", "SHA2_512"));
        formRefused("a digest of no algorithm", v -> v.getAsJsonObject("messageSignature")
                .getAsJsonObject("messageDigest").remove("algorithm"));
        formRefused("a digest that is text", v -> v.getAsJsonObject("messageSignature").addProperty("messageDigest", "x"));
    }

    @Test
    void aBundleHasOneLogEntry() {
        formRefused("none", v -> materialIn(v).remove("tlogEntries"));
        formRefused("an empty list", v -> materialIn(v).add("tlogEntries", new JsonArray()));
        formRefused("two", v -> entriesIn(v).add(entryIn(v)));
        formRefused("one that is no object", v -> entriesIn(v).set(0, new JsonPrimitive("x")));
    }

    @Test
    void aLogEntryHasAPromiseAndATime() {
        formRefused("no promise", v -> entryIn(v).remove("inclusionPromise"));
        formRefused("a promise that is text", v -> entryIn(v).addProperty("inclusionPromise", "x"));
        formRefused("no time", v -> entryIn(v).remove("integratedTime"));
        for (String at : List.of("0", "-1", "01", "1e9", "", "9007199254740993")) {
            formRefused("the time \"" + at + "\"", v -> entryIn(v).addProperty("integratedTime", at));
        }
        for (Number at : List.<Number>of(0, -1, 9_007_199_254_740_994L)) {
            formRefused("the time " + at, v -> entryIn(v).addProperty("integratedTime", at));
        }
        formRefused("a time that is true", v -> entryIn(v).addProperty("integratedTime", true));
    }

    @Test
    void aBundleIsStrictJson() {
        String text = Vectors.string(pair(list).bundle);
        for (String changed : List.of("", "[]", text.substring(1), text.replaceFirst("\\{", "{\"mediaType\":\"x\","),
                text.replace("\"integratedTime\":\"" + NOW + "\"", "\"integratedTime\":" + NOW + ".0"))) {
            assertThat(changed).isNotEqualTo(text);
            refusedAt(4, "invalid_custody_bundle", changed.length() + " characters",
                    () -> check(history(), new Pair(list, Vectors.utf8(changed))));
        }
    }

    @Test
    void aListMustFitBeforeItsSignatureIsLookedAt() {
        byte[] none = Vectors.utf8("no bundle");
        for (byte[] raw : List.of(new byte[0], Vectors.filled(list, 16 * 1024 + 1))) {
            assertThat(refusedAt(4, "invalid_custody_list", raw.length + " bytes",
                    () -> check(history(), new Pair(raw, none)))).hasMessageContaining("16 KiB");
        }
        refusedAt(4, "invalid_custody_bundle", "16 KiB", () -> check(history(), new Pair(Vectors.filled(list, 16 * 1024), none)));
    }

    // --- beside the library -------------------------------------------------------------------------------------------

    private void unsigned(String what, Consumer<Options> options, Consumer<JsonObject> edit) {
        assertThat(refusedAt(4, "custody_signature_invalid", what, () -> check(history(), pair(list, options, edit))))
                .hasMessageEndingWith(": the signed list could not be verified");
    }

    @Test
    void aSignedListVerifiesAndItsExactBytesAreTheEvidence() throws Exception {
        for (Consumer<JsonObject> edit : List.of(AS_IT_IS, NO_DIGEST, NULL_DIGEST,
                v -> entryIn(v).addProperty("integratedTime", NOW),
                v -> materialIn(v).add("timestampVerificationData", new JsonObject()))) {
            Pair pair = pair(list, USUAL, edit);
            CheckedRecipient to = check(history(), pair);
            assertThat(to.evidence().custodyList).isEqualTo(pair.list);
            assertThat(to.evidence().custodyBundle).isEqualTo(pair.bundle);
            assertThat(to.freshness().list().sha256()).isEqualTo(Bytes.hex(Bytes.sha256(list)));
            assertThat(to.choice().epoch().id).isEqualTo(holder.id);
            assertThat(to.imageDigest()).isEqualTo(Holder.IMAGE);
        }
    }

    @Test
    void aListThatTheLibraryDoesNotVerifyIsRefused() {
        unsigned("other bytes", options -> options.brokenSignature = true, AS_IT_IS);
        Pair signed = pair(list);
        CustodyHistory history = new CustodyHistory();
        history.use((bundle, sha256) -> { throw new NoClassDefFoundError(bundle); });
        assertThat(refusedAt(4, "custody_signature_invalid", "a library that is not whole", () -> check(history, signed)))
                .hasMessageEndingWith("(custody_signature_invalid): the signed list could not be verified");
        history.use(StandInSigstore.rootOf(new Authority()));
        refusedAt(4, "custody_signature_invalid", "another authority", () -> check(history, signed));
        refusedAt(4, "custody_signature_invalid", "another list's bundle",
                () -> check(history(), new Pair(followedBySpace(list), signed.bundle)));
    }

    @Test
    void theSignersNameIsComparedExactly() throws Exception {
        String signer = CustodyBundle.SIGNER;
        unsigned("another workflow", v -> v.identity = signer.replace("custody-list-gcp", "another"), AS_IT_IS);
        unsigned("a name that the signer's matches as a pattern",
                v -> v.identity = signer.replace("github.com", "githubxcom"), AS_IT_IS);
        unsigned("a name that starts with the signer's", v -> v.identity = signer + "-2", AS_IT_IS);
        unsigned("a second name", v -> v.alsoNamed = "https://test.invalid", AS_IT_IS);
        // The same text as another kind of name: an e-mail address, or a host's.
        for (int kind : new int[] {1, 2}) { unsigned("a name of the kind " + kind, v -> v.kind = kind, AS_IT_IS); }
        check(history(), pair(list, v -> v.identity = signer, AS_IT_IS));
    }

    @Test
    void theIssuersNameIsComparedExactly() throws Exception {
        String issuer = CustodyBundle.ISSUER;
        for (boolean asDer : new boolean[] {false, true}) {
            unsigned("another issuer", v -> {
                v.issuer = issuer + "/";
                v.issuerAsDer = asDer;
            }, AS_IT_IS);
            check(history(), pair(list, v -> v.issuerAsDer = asDer, AS_IT_IS));
        }
        unsigned("no issuer", v -> v.withoutIssuer = true, AS_IT_IS);
        // Where a certificate has both extensions, the newer one says who it is.
        unsigned("the issuer in the older one alone", v -> {
            v.issuer = issuer + "/";
            v.issuerAsDer = true;
            v.alsoIssuedBy = issuer;
        }, AS_IT_IS);
        check(history(), pair(list, v -> {
            v.issuerAsDer = true;
            v.alsoIssuedBy = issuer + "/";
        }, AS_IT_IS));
    }

    @Test
    void theLogEntrysTimeIsTheOneThatTheLibraryVerified() throws Exception {
        Pair signed = pair(list);
        Sigstore.Root verifying = StandInSigstore.rootOf(authority);
        CustodyHistory history = new CustodyHistory();
        history.use((bundle, sha256) -> new Signed(verifying.verify(bundle, sha256).certificate(), NOW + 1));
        refusedAt(4, "custody_signature_invalid", "another time", () -> check(history, signed));
        history.use((bundle, sha256) -> new Signed(verifying.verify(bundle, sha256).certificate(), NOW));
        check(history, signed);
    }

    @Test
    void theLogEntryRecordsTheCertificateThatSigned() {
        unsigned("another certificate", v -> v.recorded = authority.root, AS_IT_IS);
        for (String body : List.of("", "*", Bytes.base64(Vectors.utf8("no")), Bytes.base64(Vectors.utf8("{}")),
                Bytes.base64(Vectors.utf8("{\"spec\":{\"signature\":{\"publicKey\":{\"content\":\"AAAA\"}}}}")))) {
            unsigned("the body " + body, USUAL, v -> entryIn(v).addProperty("canonicalizedBody", body));
        }
    }

    @Test
    void aLogEntryHasItsProofAndItsLogsSignature() {
        // The library takes an entry without that signature when a separate timestamp is there.
        unsigned("no proof", USUAL, v -> entryIn(v).remove("inclusionProof"));
        unsigned("a proof that is text", USUAL, v -> entryIn(v).addProperty("inclusionProof", "x"));
        unsigned("an empty promise", USUAL, v -> entryIn(v).add("inclusionPromise", new JsonObject()));
        for (String empty : List.of("", "=", " ", "====", "A")) {
            unsigned("the promise \"" + empty + "\"", USUAL,
                    v -> entryIn(v).getAsJsonObject("inclusionPromise").addProperty("signedEntryTimestamp", empty));
        }
    }

    @Test
    void theDigestBesideTheSignatureIsTheListsOwn() {
        unsigned("the digest of other bytes", USUAL, digestFor(followedBySpace(list)));
        unsigned("an empty digest", USUAL, digestText(""));
        unsigned("no value", USUAL,
                v -> v.getAsJsonObject("messageSignature").getAsJsonObject("messageDigest").remove("digest"));
        unsigned("no padding", USUAL, digestText(Bytes.base64(Bytes.sha256(list)).replace("=", "")));
        JsonArray one = new JsonArray();
        one.add(Bytes.base64(Bytes.sha256(list)));
        unsigned("a list of one", USUAL, digest(one));
        unsigned("another member", USUAL,
                v -> v.getAsJsonObject("messageSignature").getAsJsonObject("messageDigest").addProperty("unit", 1));
    }

    private static JsonObject spellings() throws Exception {
        return Vectors.parse(Files.readString(Path.of("src/test/resources/digest-spellings.json"), StandardCharsets.UTF_8));
    }

    /** The file says how it was made. */
    @Test
    void aDigestsTextIsReadAsPythonReadsIt() throws Exception {
        int cases = 0;
        for (JsonElement each : spellings().getAsJsonArray("cases")) {
            JsonObject one = each.getAsJsonObject();
            byte[] read = CustodyBundle.asPythonReads(one.get("digest").getAsString());
            assertThat(read == null ? JsonNull.INSTANCE : new JsonPrimitive(Bytes.hex(read)))
                    .as(one.get("name").getAsString()).isEqualTo(one.get("bytes"));
            cases++;
        }
        assertThat(cases).isEqualTo(16);
        assertThat(CustodyBundle.asPythonReads(null)).isNull();
    }

    @Test
    void aListCountsOrIsPassedOverAsPythonReadsTheDigestOfItsBundle() throws Exception {
        JsonObject file = spellings();
        byte[] raw = Vectors.utf8(file.get("list").getAsString());
        String own = Bytes.hex(Bytes.sha256(raw));
        Set<Boolean> seen = new HashSet<>();
        for (JsonElement each : file.getAsJsonArray("cases")) {
            JsonObject one = each.getAsJsonObject();
            boolean counts = one.get("bytes").equals(new JsonPrimitive(own));
            Pair older = pair(list);
            Pair newer = pair(raw, USUAL, digest(one.get("digest")));
            for (Pair[] pairs : List.of(new Pair[] {older, newer}, new Pair[] {newer, older})) {
                CheckedRecipient to = check(history(), pairs);
                assertThat(to.evidence().custodyList).as(one.get("name").getAsString()).isEqualTo(counts ? raw : list);
                assertThat(to.freshness().standing()).hasSize(counts ? 2 : 1);
            }
            seen.add(counts);
        }
        assertThat(seen).containsExactlyInAnyOrder(true, false);
    }

    // --- the choice between the lists ---------------------------------------------------------------------------------

    @Test
    void theNewestListThatPassesIsUsedWhicheverHostHasIt() throws Exception {
        Pair older = pair(list);
        for (Consumer<JsonObject> edit : List.of(AS_IT_IS, NO_DIGEST, NULL_DIGEST,
                digestText(Bytes.base64(Bytes.sha256(listAt(100))) + "\n"))) {
            Pair newer = pair(listAt(100), USUAL, edit);
            for (Pair[] pairs : List.of(new Pair[] {older, newer}, new Pair[] {newer, older}, new Pair[] {newer},
                    new Pair[] {newer, new Pair(newer.list, followedBySpace(newer.bundle))})) {
                SealingEvidence evidence = check(history(), pairs).evidence();
                assertThat(evidence.custodyList).isEqualTo(newer.list);
                assertThat(evidence.custodyBundle).isEqualTo(newer.bundle);
            }
        }
    }

    @Test
    void aListThatDoesNotVerifyIsPassedOver() throws Exception {
        Pair good = pair(listAt(100));
        Pair bad = pair(listAt(200), options -> options.identity = "https://test.invalid", AS_IT_IS);
        for (Pair[] pairs : List.of(new Pair[] {bad, good}, new Pair[] {good, bad})) {
            CheckedRecipient to = check(history(), pairs);
            assertThat(to.evidence().custodyList).isEqualTo(good.list);
            assertThat(to.freshness().standing()).hasSize(1);
        }
    }

    @Test
    void twoListsOfOneTimeThatDifferAreRefused() {
        // The document names the first one's bytes, so both must be newer to stand.
        refusedAt(4, "custody_list_hash_mismatch", "other bytes at the document's time",
                () -> check(history(), pair(followedBySpace(list))));
        assertThat(refusedAt(4, "custody_list_conflict", "two newer ones",
                () -> check(history(), pair(listAt(100)), pair(followedBySpace(listAt(100))))))
                .hasMessageEndingWith("the mirrors disagree at one time");
    }

    @Test
    void withoutAUsableListTheLastHostsRefusalIsGiven() {
        assertThat(refusedAt(4, "custody_list_unavailable", "no pair", () -> check(history())))
                .hasMessageEndingWith("neither trust host returned a pair");
        Pair expired = pair(listAt(1, v -> v.addProperty("expires_at", NOW)));
        Pair unsigned = pair(list, options -> options.issuer = "x", AS_IT_IS);
        refusedAt(4, "custody_list_expired", "the second has expired", () -> check(history(), unsigned, expired));
        refusedAt(4, "custody_signature_invalid", "the second is not signed", () -> check(history(), expired, unsigned));
    }

    @Test
    void theTokensImageIsOnTheChosenList() {
        // The older list still has the image. The newer one decides.
        Pair removed = pair(listAt(100, v -> {
            JsonArray other = new JsonArray();
            other.add(digestOf("another image"));
            v.add("image_digests", other);
        }));
        for (Pair[] pairs : List.of(new Pair[] {pair(list), removed}, new Pair[] {removed, pair(list)})) {
            refusedAt(5, "image_digest_not_in_custody_list", "a removed image", () -> check(history(), pairs));
        }
    }

    @Test
    void aRefusalNamesARootThatIsAFallback() {
        Pair expired = pair(listAt(1, v -> v.addProperty("expires_at", NOW)));
        Pair unsigned = pair(list, options -> options.issuer = "x", AS_IT_IS);
        String note = ". The Sigstore root could not be updated: the root in use may be outdated";
        CustodyHistory history = history();
        history.updateFailed();
        assertThat(refusedAt(4, "custody_signature_invalid", "unsigned", () -> check(history, unsigned)))
                .hasMessageEndingWith("could not be verified" + note);
        assertThat(refusedAt(4, "custody_list_expired", "one is unsigned", () -> check(history, unsigned, expired)))
                .hasMessageEndingWith("has expired" + note);
        assertThat(refusedAt(4, "custody_list_expired", "none is unsigned", () -> check(history, expired)))
                .hasMessageEndingWith("has expired");
        history.use(StandInSigstore.rootOf(authority));
        assertThat(refusedAt(4, "custody_signature_invalid", "a new root", () -> check(history, unsigned)))
                .hasMessageEndingWith("could not be verified");
        // It is the root that this check went by, whatever comes of another check's update meanwhile.
        Sigstore.Root verifying = StandInSigstore.rootOf(authority);
        for (boolean isFallback : new boolean[] {true, false}) {
            CustodyHistory shared = new CustodyHistory();
            shared.use((bundle, sha256) -> {
                if (isFallback) { shared.use(verifying); } else { shared.updateFailed(); }
                return verifying.verify(bundle, sha256);
            });
            if (isFallback) { shared.updateFailed(); }
            assertThat(refusedAt(4, "custody_signature_invalid", "an update meanwhile", () -> check(shared, unsigned)))
                    .hasMessageEndingWith("could not be verified" + (isFallback ? note : ""));
        }
    }

    @Test
    void withoutARootNothingIsChecked() {
        CustodyHistory history = new CustodyHistory();
        history.updateFailed();
        assertThat(history.hasRoot()).isFalse();
        assertThat(refusedAt(4, "sigstore_root_unavailable", "no root", () -> check(history, pair(list))))
                .hasMessageContaining("the Sigstore trust root could not be updated");
    }

    @Test
    void theClientsTimeIsWithinTheFormats() {
        for (long now : new long[] {-1, Json.MAX_INTEGER + 1, Long.MAX_VALUE, Long.MIN_VALUE}) {
            refusedAt(4, "invalid_clock", Long.toString(now),
                    () -> check(history(), holder.answer(), now, pair(list)));
        }
    }

    // --- the history --------------------------------------------------------------------------------------------------

    @Test
    void anOlderListIsRefusedAfterANewerOne() throws Exception {
        CustodyHistory history = history();
        Pair older = pair(list);
        Pair newer = pair(listAt(100));
        check(history, older);
        check(history, newer);
        check(history, newer, older);
        refusedAt(4, "custody_list_rollback", "an older one", () -> check(history, older));
        assertThat(refusedAt(4, "custody_list_conflict", "other bytes of its time",
                () -> check(history, pair(followedBySpace(listAt(100)))))).hasMessageEndingWith("the accepted list changed");
        // The history lasts when the root is updated.
        history.use(StandInSigstore.rootOf(authority));
        refusedAt(4, "custody_list_rollback", "an older one under a new root", () -> check(history, older));
    }

    @Test
    void aNewerListCountsEvenWhenItNoLongerHasTheImage() throws Exception {
        Pair removed = pair(listAt(100, v -> {
            JsonArray other = new JsonArray();
            other.add(digestOf("another image"));
            v.add("image_digests", other);
        }));
        CustodyHistory history = history();
        check(history, pair(listAt(300), options -> options.issuer = "x", AS_IT_IS), pair(list));
        refusedAt(5, "image_digest_not_in_custody_list", "a removed image", () -> check(history, removed, pair(list)));
        refusedAt(4, "custody_list_rollback", "the list from before", () -> check(history, pair(list)));
    }

    @Test
    void anAnswerThatTheTokenDoesNotCoverMovesNothing() throws Exception {
        CustodyHistory history = history();
        byte[] answer = Holder.answer(holder.document(v -> v.addProperty("as_of", NOW - 61)),
                holder.token(holder.document()));
        refusedAt(3, "document_binding_mismatch", "another document",
                () -> check(history, answer, NOW, pair(listAt(100))));
        check(history, pair(list));
    }

    @Test
    void aListThatVerifiedUnderARootThatIsNoLongerInUseIsNotRemembered() throws Exception {
        CustodyHistory history = new CustodyHistory();
        Sigstore.Root verifying = StandInSigstore.rootOf(authority);
        history.use((bundle, sha256) -> {
            // Another check brings a new root meanwhile.
            history.use(verifying);
            return verifying.verify(bundle, sha256);
        });
        CheckedRecipient to = check(history, pair(listAt(100)));
        refusedAt(4, "sigstore_root_changed", "the decision", () -> history.decide(to, at(NOW, NOW), () -> "made"));
        check(history, pair(list));
    }

    @Test
    void aCheckKeepsEveryListThatVerifiedAndStands() throws Exception {
        Pair ahead = pair(listAt(3600 + 301), options -> options.at = NOW + 60, AS_IT_IS);
        Freshness fresh = check(history(), ahead, pair(list)).freshness();
        assertThat(fresh.standing().stream().map(CustodyList::issuedAt)).containsExactly(NOW + 301, NOW - 3600);
        assertThat(fresh.list().issuedAt()).isEqualTo(NOW - 3600);
        // One that is older than the document's list does not stand.
        assertThat(check(history(), pair(listAt(-1)), pair(list)).freshness().standing()).hasSize(1);
    }

    // --- the decision -------------------------------------------------------------------------------------------------

    /** A machine whose clock gives these readings, one after the other. */
    private static Machine at(long... readings) {
        Deque<Long> left = new ArrayDeque<>(Arrays.stream(readings).boxed().toList());
        return new Machine() {
            @Override
            long now() { return left.remove(); }
        };
    }

    private static CheckedRecipient with(CheckedRecipient to, Freshness freshness) {
        return new CheckedRecipient(to.choice(), to.imageDigest(), to.evidence(), freshness);
    }

    private static CustodyList issued(CustodyList list, long issuedAt, long expiresAt, String sha256) {
        return new CustodyList(issuedAt, expiresAt, list.imageDigests(), sha256);
    }

    @Test
    void theDecisionReadsTheClockBeforeTheEncapsulationAndAfterIt() throws Exception {
        CustodyHistory history = history();
        CheckedRecipient to = check(history, pair(list));
        List<String> order = new ArrayList<>();
        Machine clock = new Machine() {
            @Override
            long now() {
                order.add("clock");
                return NOW;
            }
        };
        assertThat(history.decide(to, clock, () -> {
            order.add("encapsulation");
            return "made";
        })).isEqualTo("made");
        assertThat(order).containsExactly("clock", "encapsulation", "clock");
    }

    /** Refused at a late reading, before the encapsulation or during it. */
    private void lapses(String what, int step, String reason, CustodyHistory history, CheckedRecipient to, long late) {
        List<String> made = new ArrayList<>();
        refusedAt(step, reason, what + ", before it", () -> history.decide(to, at(late), () -> made.add("early")));
        assertThat(made).as(what).isEmpty();
        refusedAt(step, reason, what + ", during it", () -> history.decide(to, at(NOW, late), () -> made.add("late")));
        assertThat(made).as(what).containsExactly("late");
    }

    @Test
    void theDecisionIsRefusedWhenTheTokenLapses() throws Exception {
        CustodyHistory history = history();
        CheckedRecipient to = check(history, pair(list));
        lapses("the token expires", 2, "token_expired", history, to, NOW + 3000);
        lapses("the clock goes back before it", 2, "token_from_future", history, to, NOW - 121);
        Freshness fresh = to.freshness();
        lapses("the token grows too old", 2, "token_too_old", history, with(to, new Freshness(history,
                new Attestation.Times(NOW, NOW + 9000, null), fresh.list(), fresh.root(), fresh.standing())), NOW + 7201);
        lapses("the token has not begun", 2, "token_not_yet_valid", history, with(to, new Freshness(history,
                new Attestation.Times(NOW - 200, NOW + 9000, NOW), fresh.list(), fresh.root(), fresh.standing())), NOW - 61);
    }

    @Test
    void theDecisionIsRefusedWhenTheListOrTheEpochLapses() throws Exception {
        CustodyHistory history = history();
        CheckedRecipient expiring = check(history, pair(listAt(1, v -> v.addProperty("expires_at", NOW + 100))));
        lapses("the list expires", 4, "custody_list_expired", history, expiring, NOW + 100);
        CustodyHistory second = history();
        byte[] answer = holder.answer();
        CheckedRecipient recent = check(second, answer, NOW, pair(listAt(3600)));
        Freshness fresh = recent.freshness();
        lapses("the clock goes back before the list", 4, "custody_list_future_clock", second, with(recent,
                new Freshness(second, new Attestation.Times(NOW - 600, NOW + 9000, null), fresh.list(), fresh.root(),
                        fresh.standing())), NOW - 301);
        byte[] closing = holder.document(v -> v.getAsJsonArray("epochs").get(0).getAsJsonObject()
                .addProperty("seal_not_after", NOW + 100));
        CustodyHistory third = history();
        CheckedRecipient to = check(third, Holder.answer(closing, holder.token(closing)), NOW, pair(list));
        lapses("the seal window closes", 6, "seal_window", third, to, NOW + 40);
        assertThat(third.decide(to, at(NOW, NOW + 39), () -> "made")).isEqualTo("made");
    }

    @Test
    void theDecisionChoosesTheNewestListAgain() throws Exception {
        CustodyHistory history = history();
        Pair ahead = pair(listAt(3600 + 301), options -> options.at = NOW + 60, AS_IT_IS);
        CheckedRecipient to = check(history, ahead, pair(list));
        assertThat(history.decide(to, at(NOW, NOW), () -> "made")).isEqualTo("made");
        refusedAt(4, "custody_list_newer", "a newer one is within its times",
                () -> history.decide(to, at(NOW, NOW + 1), () -> "made"));
        // It became the newest known one there.
        refusedAt(4, "custody_list_superseded", "a second decision", () -> history.decide(to, at(NOW), () -> "made"));
        refusedAt(4, "custody_list_rollback", "a check of the old one", () -> check(history, pair(list)));
    }

    @Test
    void theDecisionPassesOverListsThatDoNotCount() throws Exception {
        CustodyHistory history = history();
        CheckedRecipient to = check(history, pair(list));
        Freshness fresh = to.freshness();
        CustodyList chosen = fresh.list();
        String other = "1".repeat(64);
        CustodyList past = issued(chosen, NOW - 10, NOW, other);
        CustodyList older = issued(chosen, chosen.issuedAt() - 1, chosen.expiresAt(), other);
        assertThat(history.decide(with(to, new Freshness(history, fresh.times(), chosen, fresh.root(),
                List.of(past, older))), at(NOW, NOW), () -> "made")).isEqualTo("made");
        CustodyList same = issued(chosen, chosen.issuedAt(), chosen.expiresAt(), other);
        assertThat(refusedAt(4, "custody_list_conflict", "another one of its time", () -> history.decide(with(to,
                new Freshness(history, fresh.times(), chosen, fresh.root(), List.of(same))), at(NOW), () -> "made")))
                .hasMessageEndingWith("the trust hosts' lists differ at one time");
    }

    @Test
    void theDecisionHoldsTheHistoryAsItIsAtThatMoment() throws Exception {
        CustodyHistory history = history();
        CheckedRecipient first = check(history, pair(list));
        assertThat(history.decide(first, at(NOW, NOW), () -> "made")).isEqualTo("made");
        CheckedRecipient second = check(history, pair(listAt(100)));
        refusedAt(4, "custody_list_superseded", "a newer one was accepted",
                () -> history.decide(first, at(NOW), () -> "made"));
        assertThat(history.decide(second, at(NOW, NOW), () -> "made")).isEqualTo("made");
        // A newer list during the encapsulation. The lock keeps other checks out, but not this very thread.
        refusedAt(4, "custody_list_superseded", "a newer one during it", () -> history.decide(second, at(NOW, NOW), () -> {
            try {
                return check(history, pair(listAt(200)));
            } catch (Exception impossible) {
                throw new AssertionError(impossible);
            }
        }));
        // The newest known list is another one of the time of a list of the key's own check.
        Freshness fresh = first.freshness();
        CustodyList same = issued(fresh.list(), NOW - 3600 + 200, NOW + 900, "2".repeat(64));
        assertThat(refusedAt(4, "custody_list_conflict", "it changed", () -> history.decide(with(first,
                new Freshness(history, fresh.times(), fresh.list(), fresh.root(), List.of(same))), at(NOW), () -> "made")))
                .hasMessageEndingWith("the accepted list changed");
    }

    @Test
    void aKeyIsDecidedOnUnderTheRootThatVerifiedItsList() throws Exception {
        CustodyHistory history = history();
        CheckedRecipient to = check(history, pair(list));
        history.updateFailed();
        assertThat(history.decide(to, at(NOW, NOW), () -> "made")).isEqualTo("made");
        history.use(StandInSigstore.rootOf(authority));
        refusedAt(4, "sigstore_root_changed", "a new root",
                () -> history.decide(to, at(), () -> { throw new AssertionError("it ran"); }));
        refusedAt(4, "no_evidence", "another checker's key",
                () -> history().decide(to, at(), () -> { throw new AssertionError("it ran"); }));
        refusedAt(4, "no_evidence", "a checker that has checked nothing",
                () -> new CustodyHistory().decide(to, at(), () -> { throw new AssertionError("it ran"); }));
    }

    @Test
    void whatTheEncapsulationThrowsGoesOnAsItIs() throws Exception {
        CustodyHistory history = history();
        CheckedRecipient to = check(history, pair(list));
        GeneralSecurityException failure = new GeneralSecurityException("unit");
        assertThatThrownBy(() -> history.decide(to, at(NOW, NOW), () -> { throw failure; })).isSameAs(failure);
    }

    @Test
    void withoutTheLibraryNothingIsLoaded() {
        assertThat(refusedAt(4, "sigstore_missing", "no library", Sigstore::load))
                .hasMessageContaining("dev.sigstore:sigstore-java");
    }
}
