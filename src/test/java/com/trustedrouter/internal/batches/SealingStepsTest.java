package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Holder.IMAGE;
import static com.trustedrouter.internal.batches.Holder.NOW;
import static com.trustedrouter.internal.batches.Holder.digestOf;
import static com.trustedrouter.internal.batches.Holder.json;
import static com.trustedrouter.internal.batches.Refusals.refusedAt;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The six steps of the check of the sealing key on evidence that is given: every rule alone. */
class SealingStepsTest {
    private final Holder holder = new Holder();
    private final byte[] document = holder.document();

    // --- step 1 -----------------------------------------------------------------------------------------------------

    private byte[] answer(Consumer<JsonObject> edit) {
        JsonObject answer = Vectors.parse(Vectors.string(holder.answer()));
        edit.accept(answer);
        return json(answer);
    }

    private static void answerRefused(String what, String reason, byte[] raw) {
        refusedAt(1, reason, what, () -> SealingAnswer.parse(raw));
    }

    @Test
    void anAnswerMustBeOneSmallJsonObject() throws Exception {
        String text = Vectors.string(holder.answer());
        SealingAnswer.parse(Vectors.filled(holder.answer(), 1024 * 1024));
        answerRefused("over 1 MiB", "invalid_envelope", Vectors.filled(holder.answer(), 1024 * 1024 + 1));
        answerRefused("not JSON", "invalid_envelope", Vectors.utf8("no"));
        answerRefused("a list", "invalid_envelope", Vectors.utf8("[]"));
        answerRefused("not UTF-8", "invalid_envelope",
                text.replace("\"att\":\"", "\"att\":\"\u00ff").getBytes(StandardCharsets.ISO_8859_1));
        answerRefused("a member twice", "invalid_envelope", Vectors.utf8(text.replaceFirst("\\{", "{\"att\":\"x\",")));
    }

    @Test
    void anAnswerHasItsThreeMembers() {
        answerRefused("another member", "invalid_envelope", answer(v -> v.addProperty("note", 1)));
        answerRefused("a missing member", "invalid_envelope", answer(v -> v.remove("att")));
        answerRefused("an empty attestation", "invalid_envelope", answer(v -> v.addProperty("att", "")));
        answerRefused("a document that is not base64", "invalid_envelope", answer(v -> v.addProperty("document", "*")));
        answerRefused("a document in another spelling", "invalid_envelope",
                answer(v -> v.addProperty("document", "YR==")));
    }

    @Test
    void anAnswerNamesItsKindOfAttestation() {
        answerRefused("another kind", "invalid_att_kind", answer(v -> v.addProperty("att_kind", "other")));
    }

    // --- step 2 -----------------------------------------------------------------------------------------------------

    private static void tokenRefused(String what, String reason, String token, JsonElement keySet) {
        refusedAt(2, reason, what, () -> Attestation.verify(token, keySet, NOW));
    }

    private void tokenRefused(String what, String reason, String token) {
        tokenRefused(what, reason, token, holder.keySet());
    }

    private void headerRefused(String what, String reason, Consumer<JsonObject> edit) {
        JsonObject header = holder.tokenHeader();
        edit.accept(header);
        tokenRefused(what, reason, holder.token(json(header), json(holder.claims(document))));
    }

    private void claimRefused(String what, String reason, Consumer<JsonObject> edit) {
        tokenRefused(what, reason, holder.token(document, edit));
    }

    private void keysRefused(String what, String reason, Consumer<JsonObject> edit) {
        tokenRefused(what, reason, holder.token(document), holder.keySet(edit));
    }

    /** An edit of the only entry of a key set. */
    private static Consumer<JsonObject> entry(Consumer<JsonObject> edit) {
        return set -> edit.accept(set.getAsJsonArray("keys").get(0).getAsJsonObject());
    }

    private static JsonArray listOf(String... texts) {
        JsonArray list = new JsonArray();
        for (String text : texts) { list.add(text); }
        return list;
    }

    @Test
    void aTokenHasThreeParts() {
        String token = holder.token(document);
        String[] parts = token.split("\\.");
        tokenRefused("a letter outside ASCII", "invalid_token", token + "\u00e9");
        tokenRefused("a token over 64 KiB", "token_too_large", "a".repeat(65_537));
        tokenRefused("one segment of 64 KiB", "invalid_token", "a".repeat(65_536));
        tokenRefused("two segments", "invalid_token", parts[0] + "." + parts[1]);
        tokenRefused("an empty segment", "invalid_token", parts[0] + "." + parts[1] + ".");
        tokenRefused("four segments", "invalid_token", token + ".x");
    }

    @Test
    void aTokensHeaderNamesItsAlgorithmAndItsSigner() {
        String[] parts = holder.token(document).split("\\.");
        tokenRefused("not base64url", "invalid_token_header", "+" + String.join(".", parts));
        tokenRefused("no object", "invalid_token_header", "W10." + parts[1] + "." + parts[2]);
        headerRefused("a critical header", "unsupported_critical_header", v -> v.add("crit", new JsonArray()));
        headerRefused("another algorithm", "invalid_token_alg", v -> v.addProperty("alg", "RS384"));
        headerRefused("no algorithm", "invalid_token_alg", v -> v.addProperty("alg", "none"));
        headerRefused("no name", "missing_kid", v -> v.addProperty("kid", ""));
        headerRefused("a name that is not in the set", "unknown_kid", v -> v.addProperty("kid", "other"));
    }

    @Test
    void aTokenIsSignedByTheNamedEntryOfTheKeySet() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(1024);
        KeyPair small = generator.generateKeyPair();
        generator.initialize(2048);
        KeyPair other = generator.generateKeyPair();
        keysRefused("a set without a list", "unknown_kid", v -> v.add("keys", new JsonObject()));
        keysRefused("no modulus", "invalid_jwk", entry(v -> v.remove("n")));
        keysRefused("a modulus that is not base64url", "invalid_jwk",
                entry(v -> v.addProperty("n", v.get("n").getAsString() + "=")));
        byte[] wide = new byte[2049];
        Arrays.fill(wide, (byte) 1);
        keysRefused("16385 bits", "invalid_jwk", entry(v -> v.addProperty("n", Holder.base64Url(wide))));
        wide[0] = 0;
        wide[1] = -1;
        keysRefused("16384 bits", "invalid_signature", entry(v -> v.addProperty("n", Holder.base64Url(wide))));
        keysRefused("no RSA", "invalid_signature", entry(v -> v.addProperty("kty", "EC")));
        keysRefused("no exponent", "invalid_signature", entry(v -> v.remove("e")));
        keysRefused("an exponent of two", "invalid_signature", entry(v -> v.addProperty("e", "Ag")));
        keysRefused("an entry that is none", "invalid_signature", v -> v.getAsJsonArray("keys").add(1));
        tokenRefused("a signature that is not base64url", "invalid_signature", holder.token(document) + "=");

        byte[] modulus = ((RSAPublicKey) small.getPublic()).getModulus().toByteArray();
        JsonObject shorter = holder.keySet(entry(v -> v.addProperty("n",
                Holder.base64Url(Arrays.copyOfRange(modulus, modulus.length - 128, modulus.length)))));
        holder.tokenSigner = small.getPrivate();
        tokenRefused("1024 bits", "rsa_key_too_small", holder.token(document), shorter);
        holder.tokenSigner = other.getPrivate();
        tokenRefused("another signer", "invalid_signature", holder.token(document));
    }

    @Test
    void anExponentOfOneSignsNothing() {
        String[] parts = holder.token(document).split("\\.");
        // PKCS #1's padding of a hash, which is its own signature when the exponent is 1.
        byte[] padded = Bytes.fromHex("0001" + "ff".repeat(202) + "003031300d060960864801650304020105000420"
                + Bytes.hex(Bytes.sha256(Bytes.ascii(parts[0] + "." + parts[1]))));
        tokenRefused("an exponent of one", "invalid_signature",
                parts[0] + "." + parts[1] + "." + Holder.base64Url(padded),
                holder.keySet(entry(v -> v.addProperty("e", "AQ"))));
    }

    @Test
    void aTokensClaimsAreOneJsonObject() {
        byte[] header = json(holder.tokenHeader());
        String claims = holder.claims(document).toString();
        tokenRefused("not JSON", "invalid_token_payload", holder.token(header, Vectors.utf8("no")));
        tokenRefused("a claim twice", "invalid_token_payload",
                holder.token(header, Vectors.utf8(claims.replaceFirst("\\{", "{\"iss\":\"x\","))));
        tokenRefused("a time spelled as a fraction", "invalid_token_time",
                holder.token(header, Vectors.utf8(claims.replace("\"exp\":" + (NOW + 3000), "\"exp\":" + (NOW + 3000) + ".0"))));
    }

    @Test
    void aTokenIsForThisUse() {
        claimRefused("another issuer", "invalid_issuer", v -> v.addProperty("iss", v.get("iss").getAsString() + "/"));
        claimRefused("another audience", "invalid_audience", v -> v.addProperty("aud", "other"));
        claimRefused("two audiences", "invalid_audience",
                v -> v.add("aud", listOf(v.get("aud").getAsString(), v.get("aud").getAsString())));
        claimRefused("two nonces", "invalid_nonce",
                v -> v.add("eat_nonce", listOf(v.get("eat_nonce").getAsString(), v.get("eat_nonce").getAsString())));
        claimRefused("a nonce in upper case", "invalid_nonce", v -> v.addProperty("eat_nonce", "A".repeat(64)));
    }

    @Test
    void aTokenIsReadAtItsTime() {
        claimRefused("an expiry as text", "invalid_token_time", v -> v.addProperty("exp", v.get("exp").getAsString()));
        claimRefused("no issue time", "invalid_token_time", v -> v.remove("iat"));
        claimRefused("a start that is null", "invalid_token_time", v -> v.add("nbf", JsonNull.INSTANCE));
        claimRefused("an expiry that has come", "token_expired", v -> v.addProperty("exp", NOW));
        claimRefused("61 seconds ahead", "token_from_future", v -> v.addProperty("iat", NOW + 61));
        claimRefused("older than two hours", "token_too_old", v -> v.addProperty("iat", NOW - 7201));
        claimRefused("a start 61 seconds ahead", "token_not_yet_valid", v -> v.addProperty("nbf", NOW + 61));
    }

    @Test
    void aTokenIsOfAProductionWorkload() {
        Consumer<JsonObject> none = v -> { };
        assertThat(holder.token(document, none)).isNotEmpty();
        claimRefused("other software", "invalid_swname", v -> v.addProperty("swname", "GCE"));
        claimRefused("debugging", "debug_enabled", v -> v.addProperty("dbgstat", "enabled"));
        claimRefused("no submods", "invalid_submods", v -> v.add("submods", new JsonArray()));
        claimRefused("an image that is not stable", "missing_stable_attribute",
                in("confidential_space", v -> v.add("support_attributes", listOf("USABLE"))));
        claimRefused("attributes as text", "missing_stable_attribute",
                in("confidential_space", v -> v.addProperty("support_attributes", "STABLE")));
        claimRefused("other hardware", "invalid_hardware", v -> v.addProperty("hwmodel", "GCP_SHIELDED_VM"));
        claimRefused("another project", "invalid_project_number", in("gce", v -> v.addProperty("project_number", "1")));
        claimRefused("the project as a number", "invalid_project_number",
                in("gce", v -> v.addProperty("project_number", 44325983244L)));
        claimRefused("another account", "invalid_service_account",
                v -> v.add("google_service_accounts", listOf("other")));
        claimRefused("an image in upper case", "invalid_image_digest",
                in("container", v -> v.addProperty("image_digest", "SHA256:" + "A".repeat(64))));
        claimRefused("no instance", "missing_vm_identity", in("gce", v -> v.remove("instance_id")));
        claimRefused("an empty zone", "missing_vm_identity", in("gce", v -> v.addProperty("zone", "")));
    }

    @Test
    void aTokenMayNameEachKindOfConfidentialHardware() throws Exception {
        for (String model : List.of("GCP_AMD_SEV", "GCP_AMD_SEV_ES", "GCP_INTEL_TDX")) {
            String token = holder.token(document, v -> v.addProperty("hwmodel", model));
            assertThat(Attestation.verify(token, holder.keySet(), NOW).imageDigest()).as(model).isEqualTo(IMAGE);
        }
    }

    private static Consumer<JsonObject> in(String submod, Consumer<JsonObject> edit) {
        return v -> edit.accept(v.getAsJsonObject("submods").getAsJsonObject(submod));
    }

    @Test
    void aTokenMayGiveOneAudienceAndOneNonceInAList() throws Exception {
        String token = holder.token(document, v -> {
            v.add("aud", listOf(v.get("aud").getAsString()));
            v.add("eat_nonce", listOf(v.get("eat_nonce").getAsString()));
            v.remove("nbf");
            v.getAsJsonObject("submods").getAsJsonObject("gce").remove("zone");
            v.addProperty("other", 1.5);
        });
        Attestation.Claims claims = Attestation.verify(token, holder.keySet(), NOW);
        assertThat(claims).isEqualTo(new Attestation.Claims(new Attestation.Times(NOW - 60, NOW + 3000, null), IMAGE,
                EpochDocument.binding(document)));
    }

    @Test
    void aTokensTimesHoldAtTheirLimits() throws Exception {
        for (Consumer<JsonObject> edit : List.<Consumer<JsonObject>>of(
                v -> v.addProperty("exp", NOW + 1), v -> v.addProperty("iat", NOW + 60),
                v -> v.addProperty("iat", NOW - 7200), v -> v.addProperty("nbf", NOW + 60))) {
            assertThat(Attestation.verify(holder.token(document, edit), holder.keySet(), NOW).imageDigest())
                    .isEqualTo(IMAGE);
        }
    }

    // --- step 3 -----------------------------------------------------------------------------------------------------

    @Test
    void theTokensNonceIsTheBindingOfTheDocument() throws Exception {
        byte[] other = holder.document(v -> v.addProperty("as_of", NOW - 61));
        refusedAt(3, "document_binding_mismatch", "a token over other bytes", () -> SealingAnswer
                .parse(Holder.answer(other, holder.token(document))).attested(holder.keySet(), NOW));
        JsonObject vector = Vectors.file("sealing-document.json").getAsJsonObject("valid");
        assertThat(EpochDocument.binding(Vectors.utf8(vector.get("document_json").getAsString())))
                .isEqualTo(vector.get("binding_hex").getAsString());
        SealingAnswer.Attested attested = SealingAnswer.parse(holder.answer()).attested(holder.keySet(), NOW);
        assertThat(attested.document().epochs).hasSize(1);
        assertThat(attested.answer().document).isEqualTo(document);
    }

    private static void documentRefused(String what, byte[] raw) {
        refusedAt(3, "invalid_document", what, () -> EpochDocument.parse(raw));
    }

    private void documentRefused(String what, Consumer<JsonObject> edit) {
        documentRefused(what, holder.document(edit));
    }

    private void epochRefused(String what, Consumer<JsonObject> edit) {
        documentRefused(what, v -> edit.accept(epochOf(v)));
    }

    private void respelled(String what, UnaryOperator<String> edit) {
        String text = Vectors.string(document);
        assertThat(edit.apply(text)).isNotEqualTo(text);
        documentRefused(what, Vectors.utf8(edit.apply(text)));
    }

    private static JsonObject epochOf(JsonObject value) {
        return value.getAsJsonArray("epochs").get(0).getAsJsonObject();
    }

    private static JsonObject keyOf(JsonObject epoch) {
        return epoch.getAsJsonArray("keys").get(0).getAsJsonObject();
    }

    @Test
    void aDocumentIsInItsForm() throws Exception {
        documentRefused("not JSON", Vectors.utf8("no"));
        assertThat(EpochDocument.parse(Vectors.filled(document, 1024 * 1024)).epochs).hasSize(1);
        documentRefused("over 1 MiB", Vectors.filled(document, 1024 * 1024 + 1));
        respelled("a member twice, deep inside", v -> v.replace("\"alg\":\"Ed25519\"", "\"alg\":\"Ed25519\",\"alg\":\"Ed25519\""));
        documentRefused("another version", v -> v.addProperty("v", 2));
        respelled("a version spelled as a fraction", v -> v.replace("\"v\":1,", "\"v\":1.0,"));
        documentRefused("no list", v -> v.add("custody_list", new JsonArray()));
        documentRefused("a list hash in upper case",
                v -> v.getAsJsonObject("custody_list").addProperty("sha256", "A".repeat(64)));
        documentRefused("no list time", v -> v.getAsJsonObject("custody_list").remove("issued_at"));
        documentRefused("no time of its own", v -> v.addProperty("as_of", -1));
        documentRefused("epochs that are no list", v -> v.add("epochs", new JsonObject()));
        documentRefused("an epoch that is no object", v -> v.getAsJsonArray("epochs").add(1));
        documentRefused("two preferred epochs", v -> {
            JsonObject second = epochOf(v).deepCopy();
            second.addProperty("epoch_id", "0".repeat(32));
            v.getAsJsonArray("epochs").add(second);
        });
        documentRefused("an epoch twice", v -> {
            JsonObject second = epochOf(v).deepCopy();
            second.addProperty("preferred", false);
            v.getAsJsonArray("epochs").add(second);
        });
    }

    @Test
    void anEpochIsInItsForm() {
        epochRefused("an id of another form", v -> v.addProperty("epoch_id", "x"));
        respelled("a time over 2^53", v -> v.replace("\"seal_not_after\":" + (NOW + 86_400),
                "\"seal_not_after\":9007199254740993"));
        epochRefused("times out of order", v -> v.add("seal_not_after", v.get("created_at")));
        epochRefused("an end before the seal window's", v -> v.add("open_not_after", v.get("seal_not_after")));
        epochRefused("no keys", v -> v.add("keys", new JsonArray()));
        epochRefused("a key that is no object", v -> v.getAsJsonArray("keys").add("x"));
        epochRefused("a key id of another form", v -> keyOf(v).addProperty("key_id", "A".repeat(32)));
        epochRefused("a key without a suite", v -> keyOf(v).addProperty("suite", ""));
        epochRefused("a public half that is not base64", v -> keyOf(v).addProperty("public_key", "*"));
        epochRefused("a preference that is not true or false", v -> v.addProperty("preferred", "yes"));
        epochRefused("no rule", v -> v.remove("rule"));
        epochRefused("a genesis digest of another form", v -> v.addProperty("genesis_digest", "x"));
        epochRefused("no genesis list time", v -> v.remove("genesis_list_issued_at"));
        epochRefused("another kind of signer", v -> v.getAsJsonObject("result_signing_key").addProperty("alg", "ES256"));
        epochRefused("a short signer", v -> v.getAsJsonObject("result_signing_key").addProperty("public_key", "AAAA"));
    }

    @Test
    void membersThatADocumentsReaderDoesNotKnowAreIgnored() throws Exception {
        EpochDocument read = EpochDocument.parse(holder.document(v -> {
            v.addProperty("note", 1.5);
            epochOf(v).add("note", new JsonPrimitive(1e3));
            epochOf(v).remove("preferred");
        }));
        assertThat(read.epochs.get(0).preferred).isFalse();
    }

    // --- step 4, the list itself --------------------------------------------------------------------------------------

    private void listRefused(String what, Consumer<JsonObject> edit) {
        refusedAt(4, "invalid_custody_list", what, () -> CustodyList.parse(holder.list(edit)));
    }

    private static JsonArray digests(int count) {
        return listOf(IntStream.range(0, count).mapToObj(at -> digestOf(Integer.toString(at))).sorted()
                .toArray(String[]::new));
    }

    @Test
    void aCustodyListIsInItsForm() throws Exception {
        CustodyList.parse(Vectors.filled(holder.list(), 16 * 1024));
        refusedAt(4, "invalid_custody_list", "over 16 KiB",
                () -> CustodyList.parse(Vectors.filled(holder.list(), 16 * 1024 + 1)));
        listRefused("another member", v -> v.addProperty("note", 1));
        listRefused("a missing member", v -> v.remove("plane"));
        listRefused("another schema", v -> v.addProperty("schema", "tr.custody-accepted/2"));
        listRefused("another plane", v -> v.addProperty("plane", "aws"));
        listRefused("a time as text", v -> v.addProperty("issued_at", v.get("issued_at").getAsString()));
        listRefused("an end at its start", v -> v.add("expires_at", v.get("issued_at")));
        listRefused("over 15 days", v -> v.addProperty("expires_at", v.get("issued_at").getAsLong() + 15 * 86_400 + 1));
        listRefused("no digests", v -> v.add("image_digests", new JsonArray()));
        listRefused("65 digests", v -> v.add("image_digests", digests(65)));
        listRefused("something that is no digest", v -> v.add("image_digests", listOf("x")));
        listRefused("digests out of order", v -> {
            JsonArray sorted = v.getAsJsonArray("image_digests");
            v.add("image_digests", listOf(sorted.get(1).getAsString(), sorted.get(0).getAsString()));
        });
        listRefused("a digest twice", v -> v.add("image_digests", listOf(IMAGE, IMAGE)));
        assertThat(CustodyList.parse(holder.list(v -> {
            v.addProperty("expires_at", v.get("issued_at").getAsLong() + 15 * 86_400);
            v.add("image_digests", digests(64));
        })).imageDigests()).hasSize(64);
    }

    private static CustodyList changed(CustodyList list, long issuedAt, long expiresAt, String sha256) {
        return new CustodyList(issuedAt, expiresAt, list.imageDigests(), sha256);
    }

    @Test
    void aCustodyListIsWithinItsTimes() throws Exception {
        CustodyList list = CustodyList.parse(holder.list());
        refusedAt(4, "custody_list_expired", "an end that has come",
                () -> changed(list, NOW - 3600, NOW, "x").checkClock(NOW));
        refusedAt(4, "custody_list_future_clock", "301 seconds ahead of the clock",
                () -> changed(list, NOW + 301, NOW + 900, "x").checkClock(NOW));
        changed(list, NOW - 3600, NOW + 1, "x").checkClock(NOW);
        changed(list, NOW + 300, NOW + 900, "x").checkClock(NOW);
    }

    @Test
    void aCustodyListStandsBesideItsLogTimeAndTheDocument() throws Exception {
        CustodyList list = CustodyList.parse(holder.list());
        EpochDocument read = EpochDocument.parse(document);
        long issued = list.issuedAt();
        refusedAt(4, "custody_list_future_log_time", "301 seconds ahead of its log time",
                () -> list.checkStanding(issued - 301, read));
        refusedAt(4, "custody_list_older_than_document", "older than the document's",
                () -> changed(list, issued - 1, list.expiresAt(), list.sha256()).checkStanding(NOW, read));
        refusedAt(4, "custody_list_hash_mismatch", "other bytes at the document's time",
                () -> changed(list, issued, list.expiresAt(), "0".repeat(64)).checkStanding(NOW, read));
        list.checkStanding(issued - 300, read);
        changed(list, issued + 1, list.expiresAt(), "0".repeat(64)).checkStanding(NOW, read);
    }

    // --- step 6 -----------------------------------------------------------------------------------------------------

    private EpochDocument.Choice choose(Consumer<JsonObject> edit) throws Exception {
        return EpochDocument.parse(holder.document(edit)).choose(NOW, List.of(Suite.X25519));
    }

    @Test
    void thePreferredEpochCanStillBeSealedTo() throws Exception {
        refusedAt(6, "no_preferred_epoch", "no preferred epoch",
                () -> choose(v -> epochOf(v).addProperty("preferred", false)));
        refusedAt(6, "seal_window", "a window that ends in a minute",
                () -> choose(v -> epochOf(v).addProperty("seal_not_after", NOW + 60)));
        refusedAt(6, "no_usable_suite", "no suite of this client", () -> EpochDocument.parse(document)
                .choose(NOW, List.of(Suite.XWING)));
        assertThat(choose(v -> epochOf(v).addProperty("seal_not_after", NOW + 61)).epoch().id).isEqualTo(holder.id);
    }

    @Test
    void theChosenPublicHalfIsTheOneThatItsIdNames() throws Exception {
        refusedAt(3, "invalid_document", "another id",
                () -> choose(v -> keyOf(epochOf(v)).addProperty("key_id", "0".repeat(32))));
        refusedAt(3, "invalid_document", "another length",
                () -> choose(v -> keyOf(epochOf(v)).addProperty("public_key", "AAAA")));
        refusedAt(3, "invalid_document", "another length, under the id that it has", () -> choose(v -> {
            keyOf(epochOf(v)).addProperty("public_key", "AAAA");
            keyOf(epochOf(v)).addProperty("key_id", Canonical.sealingKeyId(Suite.X25519, new byte[3]));
        }));
    }

    @Test
    void theFirstSuiteThatTheClientNamesIsUsed() throws Exception {
        EpochDocument.Choice choice = EpochDocument.parse(holder.document(v -> {
            JsonObject later = new JsonObject();
            later.addProperty("key_id", "0".repeat(32));
            later.addProperty("suite", "of a later version");
            later.addProperty("public_key", "AAAA");
            JsonArray keys = new JsonArray();
            keys.add(later);
            keys.addAll(epochOf(v).getAsJsonArray("keys"));
            epochOf(v).add("keys", keys);
        })).choose(NOW, List.of(Suite.XWING, Suite.X25519));
        assertThat(choice.suite()).isEqualTo(Suite.X25519);
        assertThat(choice.recipient().publicHalf).isEqualTo(holder.recipient.publicHalf);
        assertThat(choice.epoch().resultSigningKey).isEqualTo(holder.signer.publicHalf);
    }

    @Test
    void theProductionPolicyIsTheOneOfTheSharedVectors() throws Exception {
        JsonObject file = Vectors.file("sealing-document.json");
        JsonObject policy = file.getAsJsonObject("policy");
        JsonObject claims = holder.claims(document);
        assertThat(claims.get("iss")).isEqualTo(policy.get("issuer"));
        assertThat(claims.get("aud")).isEqualTo(policy.get("audience"));
        assertThat(claims.getAsJsonObject("submods").getAsJsonObject("gce").get("project_number"))
                .isEqualTo(policy.get("project_number"));
        assertThat(claims.getAsJsonArray("google_service_accounts").get(0)).isEqualTo(policy.get("service_account"));
        assertThat(Attestation.HARDWARE).isEqualTo(
                policy.getAsJsonArray("hwmodels").asList().stream().map(JsonElement::getAsString).toList());
        assertThat(CustodyBundle.SIGNER).isEqualTo(policy.get("custody_signer_identity").getAsString());
        assertThat(CustodyBundle.ISSUER).isEqualTo(policy.get("custody_signer_issuer").getAsString());
        // Of each of these the library takes one text alone, and it takes the vectors' own evidence.
        byte[][] valid = Stream.of("answer_json", "custody_list_json", "custody_bundle_json")
                .map(name -> Vectors.utf8(file.getAsJsonObject("valid").get(name).getAsString())).toArray(byte[][]::new);
        SealingAnswer.parse(valid[0]);
        CustodyList.parse(valid[1]);
        CustodyBundle.parse(valid[2]);
        JsonObject list = Vectors.parse(Vectors.string(valid[1]));
        assertThat(Vectors.parse(Vectors.string(valid[0])).get("att_kind")).isEqualTo(policy.get("att_kind"));
        assertThat(list.get("schema")).isEqualTo(policy.get("custody_list_schema"));
        assertThat(list.get("plane")).isEqualTo(policy.get("custody_list_plane"));
        assertThat(Vectors.parse(Vectors.string(valid[2])).get("mediaType")).isEqualTo(policy.get("bundle_media_type"));
        long margin = policy.get("seal_window_margin_seconds").getAsLong();
        refusedAt(6, "seal_window", "the policy's margin", () -> choose(v -> epochOf(v).addProperty("seal_not_after", NOW + margin)));
        assertThat(choose(v -> epochOf(v).addProperty("seal_not_after", NOW + margin + 1)).epoch().id).isEqualTo(holder.id);
        assertThat(policy.keySet()).hasSize(12);
        assertThat(ProductionChecker.HOSTS)
                .containsExactly("https://trust.trustedrouter.com", "https://trust.quill.lorehex.co");
    }
}
