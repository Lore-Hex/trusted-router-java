package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Vectors.X25519;
import static com.trustedrouter.internal.batches.Vectors.b64;
import static com.trustedrouter.internal.batches.Vectors.hex;
import static com.trustedrouter.internal.batches.Vectors.parse;
import static com.trustedrouter.internal.batches.Vectors.string;
import static com.trustedrouter.internal.batches.Vectors.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedBatchException;
import com.trustedrouter.batches.SealedCheckException;
import com.trustedrouter.batches.SealedCryptoUnavailableException;
import com.trustedrouter.batches.SealedFormatException;
import com.trustedrouter.internal.batches.Vectors.Case;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * The shared vectors of sealed batches, run by this library. {@link #RUNNERS} has every set of cases and {@link
 * #INSIDE} those inside of a case, and {@link #everySet} shows every case of each one by its name. None can be left out:
 * {@link #theInventoryIsComplete} looks for the sets in the files themselves, and names what is not run with its reason,
 * and {@link #everyCaseOfEverySetIsRun} runs them all and counts them.
 */
class SharedVectorsTest {
    interface Runner {
        void run(Case entry) throws Exception;
    }

    private static final Map<String, Runner> RUNNERS = new LinkedHashMap<>();

    static {
        RUNNERS.put("epochs.json epochs", SharedVectorsTest::epoch);
        RUNNERS.put("header-and-id.json cases", SharedVectorsTest::headerAndId);
        RUNNERS.put("header-and-id.json refused_inputs", SharedVectorsTest::refusedHeaderInput);
        RUNNERS.put("sealing.json cases", SharedVectorsTest::sealing);
        RUNNERS.put("sealing.json bodies_that_are_refused", SharedVectorsTest::refusedBody);
        RUNNERS.put("receipt-refusal-detail.json cases", SharedVectorsTest::receiptRefusalDetail);
        RUNNERS.put("receipt-refusal-detail.json detail_plaintexts", SharedVectorsTest::detailPlaintext);
        RUNNERS.put("receipt-refusal-detail.json answers_as_received", SharedVectorsTest::answerAsReceived);
        RUNNERS.put("receipt-refusal-detail.json replies_as_received", SharedVectorsTest::answerAsReceived);
        RUNNERS.put("answers.json cases", SharedVectorsTest::finishedJob);
        RUNNERS.put("answers.json run_names", SharedVectorsTest::runName);
        RUNNERS.put("answers.json reads_as_received", SharedVectorsTest::readAsReceived);
        RUNNERS.put("answers.json partial_read.expect.opened", SharedVectorsTest::partialOpened);
        RUNNERS.put("answers.json partial_read.expect.reported", SharedVectorsTest::partialReported);
        RUNNERS.put("spelling.json objects", SharedVectorsTest::oneSpelling);
        RUNNERS.put("job-file.json cases", SharedVectorsTest::jobFile);
        RUNNERS.put("sealing-document.json cases", entry -> SealingDocument.run(entry, newFolder()));
        RUNNERS.put("primitives/hpke-rfc9180.json vectors", SharedVectorsTest::rfc9180);
        RUNNERS.put("tool.json create_dry_run", entry -> VectorJobs.dryRun(entry, newFolder()));
        RUNNERS.put("tool.json results.cases", entry -> VectorJobs.results(entry, newFolder()));
        RUNNERS.put("tool.json verify.cases", entry -> VectorJobs.verify(entry, newFolder()));
        RUNNERS.put("gateway/pool-job.json cases", entry -> VectorJobs.poolJob(entry, newFolder()));
    }

    @TempDir
    static Path folder;

    private static Path newFolder() throws IOException {
        return Files.createTempDirectory(folder, "job");
    }

    /** Files and sets that no runner has, each with its reason. */
    private static final Map<String, String> NOT_RUN = Map.of(
            "README.md", "the vectors' documentation",
            "deletion-marker.json", "a stored object that only the gateway reads",
            "primitives/hpke-pq.json", "ML-KEM-768 and X-Wing, which this library does not carry",
            "primitives/mlkem768-accumulated.json", "ML-KEM-768, which this library does not carry");
    /** The members of the files that are no sets of cases. */
    private static final Map<String, Set<String>> MEMBERS = Map.of(
            "epochs.json", Set.of("set", "about", "epochs"),
            "header-and-id.json", Set.of("set", "about", "cases", "refused_inputs"),
            "sealing.json", Set.of("set", "about", "cases", "bodies_that_are_refused"),
            "receipt-refusal-detail.json", Set.of("set", "about", "cases", "detail_plaintexts",
                    "answers_as_received", "replies_as_received"),
            "answers.json", Set.of("set", "about", "cases", "run_names", "reads_as_received", "partial_read"),
            "spelling.json", Set.of("set", "about", "objects"),
            "job-file.json", Set.of("set", "about", "cases"),
            "sealing-document.json", Set.of("set", "about", "now", "policy", "jwks_json", "trusted_root_json", "valid",
                    "cases"),
            "tool.json", Set.of("set", "about", "create_dry_run", "results", "verify"),
            "gateway/pool-job.json", Set.of("set", "about", "cases"));
    /**
     * The cases of which a part is left out here: it needs X-Wing, or the Sigstore library (whose own tests run it), or
     * it is about what only the gateway stores.
     */
    private static final Set<String> IN_PART = Set.of("""
            epochs.json epochs epoch
            epochs.json epochs other-epoch
            sealing.json cases 1:managed-xwing
            sealing.json cases 3:pool-xwing
            sealing.json cases 4:managed-xwing-result-x25519
            sealing.json bodies_that_are_refused 11:result_key_xwing_mlkem_not_reduced
            sealing.json bodies_that_are_refused 12:result_key_xwing_x25519_half_of_small_order
            receipt-refusal-detail.json cases 1:managed-xwing
            receipt-refusal-detail.json cases 3:pool-xwing
            receipt-refusal-detail.json answers_as_received 39:400_with_another_member
            receipt-refusal-detail.json answers_as_received 43:400_with_an_escape_in_a_member_name
            receipt-refusal-detail.json answers_as_received 44:400_in_its_one_spelling
            receipt-refusal-detail.json answers_as_received 45:400_in_another_order
            receipt-refusal-detail.json answers_as_received 46:400_sig_given_twice_last_right
            answers.json cases 1:managed-xwing
            answers.json cases 3:pool-xwing
            job-file.json cases 6:xwing_sealed
            job-file.json cases 7:xwing_accepted
            job-file.json cases 8:xwing_refused
            job-file.json cases 9:xwing_external
            job-file.json cases 10:xwing_replaces
            job-file.json cases 11:xwing_seed_not_of_its_public_key
            tool.json create_dry_run 0:create_dry_run_xwing
            tool.json create_dry_run 2:create_dry_run_xwing_with_an_x25519_result_key
            gateway/pool-job.json cases 1:pool-xwing-refused
            sealing-document.json cases 35:bundle_whose_ct_log_did_not_sign_its_sct
            sealing-document.json cases 39:bundle_whose_log_did_not_sign_it
            spelling.json objects 2:stored receipt
            spelling.json objects 5:manifest, v 2
            spelling.json objects 6:stored answer
            spelling.json objects 9:deletion marker
            """.split("\n"));
    /** The sets of cases that the cases of a set have inside, by their paths there. */
    private static final Map<String, List<String>> INSIDE = Map.of(
            "epochs.json epochs", List.of("suites"),
            "sealing.json cases", List.of("requests", "bodies_that_must_not_open"),
            "receipt-refusal-detail.json cases", List.of("receipts_that_must_not_verify",
                    "handed_on_that_must_not_be_accepted", "answers_with_a_member_given_twice", "refusals",
                    "refusal_signatures_that_must_not_verify", "refusals_that_must_not_be_accepted",
                    "validation_detail.details_that_must_not_be_shown"),
            "answers.json cases", List.of("answers", "reads_with_a_member_given_twice", "extra_answers_hpke",
                    "client_checks"),
            "spelling.json objects", List.of("invalid"),
            "gateway/pool-job.json cases", List.of("expect.answers"));
    /** Those of them that are not run at all: without X-Wing nothing opens there, or only the gateway reads them. */
    private static final Set<String> NOT_RUN_INSIDE = Set.of("""
            sealing.json cases 1:managed-xwing bodies_that_must_not_open
            sealing.json cases 3:pool-xwing bodies_that_must_not_open
            sealing.json cases 4:managed-xwing-result-x25519 bodies_that_must_not_open
            gateway/pool-job.json cases 1:pool-xwing-refused expect.answers
            spelling.json objects 2:stored receipt invalid
            spelling.json objects 5:manifest, v 2 invalid
            spelling.json objects 6:stored answer invalid
            spelling.json objects 9:deletion marker invalid
            """.split("\n"));
    /** Objects of spelling.json that only the gateway reads or writes. */
    private static final Set<String> STORAGE_ONLY =
            Set.of("stored receipt", "manifest, v 2", "stored answer", "deletion marker");
    private static final Map<String, Schema> SCHEMAS = Map.of(
            "seal block of a create", Schema.SEAL_BLOCK,
            "seal object in the API's answers", Schema.API_SEAL,
            "signed refusal", Schema.SIGNED_REFUSAL,
            "sealed detail of a validation error", Schema.SEALED_DETAIL,
            "answer as returned", Schema.RETURNED_ANSWER,
            "final summary", Schema.FINAL_SUMMARY);

    /** Each case whose runner came to its end, after the name of its set. */
    private static final Set<String> TAKEN = new TreeSet<>();
    /** Those of them that this library takes only in part. */
    private static final Set<String> TAKEN_IN_PART = new TreeSet<>();
    /** Each case inside of a case, after the names of both and of its set. */
    private static final Set<String> TAKEN_INSIDE = new TreeSet<>();
    /** The case that runs now. */
    private static String current = "";

    @TestFactory
    Stream<DynamicContainer> everySet() {
        return RUNNERS.entrySet().stream().map(set -> DynamicContainer.dynamicContainer(set.getKey(),
                Vectors.cases(casesOf(set.getKey())).stream().map(entry -> DynamicTest.dynamicTest(entry.id(), () -> {
                    current = set.getKey() + " " + entry.id();
                    set.getValue().run(entry);
                    TAKEN.add(current);
                }))));
    }

    private static JsonElement casesOf(String set) {
        String[] place = set.split(" ", 2);
        return Vectors.at(place[0], place[1]);
    }

    /** Runs each case of a set that stands inside the case that runs now. */
    static void each(Case entry, String path, Runner runner) throws Exception {
        for (Case inner : Vectors.cases(Vectors.within(entry.value(), path))) {
            runner.run(inner);
            TAKEN_INSIDE.add(current + " " + path + " " + inner.id());
        }
    }

    /** For a runner that leaves out a part of its case: {@link #IN_PART} says why. */
    static void inPart() {
        TAKEN_IN_PART.add(current);
    }

    /**
     * All of them once more in one test: every case of every set, by the files' own numbers, and only those that are named
     * here in part. A factory passes without a word when it gives nothing, or when nobody calls it any more.
     */
    @Test
    void everyCaseOfEverySetIsRun() throws Throwable {
        for (Set<String> names : List.of(TAKEN, TAKEN_IN_PART, TAKEN_INSIDE)) { names.clear(); }
        for (DynamicContainer set : everySet().toList()) {
            for (DynamicNode one : set.getChildren().toList()) { ((DynamicTest) one).getExecutable().execute(); }
        }
        Set<String> notRun = new TreeSet<>();
        for (String set : RUNNERS.keySet()) {
            JsonElement cases = casesOf(set);
            assertThat(Vectors.size(cases)).as(set).isPositive();
            taken(TAKEN, set, cases);
            for (Case entry : Vectors.cases(cases)) {
                for (String path : INSIDE.getOrDefault(set, List.of())) {
                    String inside = set + " " + entry.id() + " " + path;
                    if (NOT_RUN_INSIDE.contains(inside)) {
                        notRun.add(inside);
                        taken(TAKEN_INSIDE, inside, new JsonArray());
                    } else {
                        taken(TAKEN_INSIDE, inside, Vectors.within(entry.value(), path));
                    }
                }
            }
        }
        assertThat(TAKEN_IN_PART).containsExactlyInAnyOrderElementsOf(IN_PART);
        assertThat(notRun).containsExactlyInAnyOrderElementsOf(NOT_RUN_INSIDE);
    }

    private static void taken(Set<String> names, String set, JsonElement cases) {
        assertThat(names.stream().filter(name -> name.startsWith(set + " "))).as(set).hasSize(Vectors.size(cases));
    }

    @Test
    void theCopyIsTheRecordedOneWhole() throws IOException {
        JsonObject record = Vectors.record();
        assertThat(record.get("commit").getAsString()).matches("[0-9a-f]{40}");
        assertThat(Vectors.digests()).isEqualTo(Vectors.textMap(record.getAsJsonObject("files")));
    }

    @Test
    void theInventoryIsComplete() throws IOException {
        Set<String> known = new TreeSet<>(NOT_RUN.keySet());
        Set<String> found = new TreeSet<>();
        for (String name : Vectors.files()) {
            if (NOT_RUN.containsKey(name)) { continue; }
            JsonObject file = Vectors.file(name);
            if (MEMBERS.containsKey(name)) {
                assertThat(file.keySet()).as(name).containsExactlyInAnyOrderElementsOf(MEMBERS.get(name));
            }
            for (String path : Vectors.sets(file, "")) {
                if (!known.remove(name + " " + path)) { found.add(name + " " + path); }
            }
            known.add(name);
        }
        assertThat(known).containsExactlyInAnyOrderElementsOf(Vectors.files());
        assertThat(RUNNERS.keySet()).containsExactlyInAnyOrderElementsOf(found);
        for (String set : RUNNERS.keySet()) {
            Set<String> inside = new TreeSet<>();
            for (Case entry : Vectors.cases(casesOf(set))) { inside.addAll(Vectors.sets(entry.value(), "")); }
            assertThat(inside).as(set).containsExactlyInAnyOrderElementsOf(INSIDE.getOrDefault(set, List.of()));
        }
        List<String> objects = Vectors.cases("spelling.json", "objects").stream()
                .map(entry -> entry.text("object")).toList();
        assertThat(objects).containsExactlyInAnyOrderElementsOf(
                Stream.concat(SCHEMAS.keySet().stream(), STORAGE_ONLY.stream()).toList());
    }

    /** Runs the call, which must refuse with exactly this reason. */
    static SealedBatchException refused(String reason, ThrowingCallable call) {
        return refused(reason, "", call);
    }

    static SealedBatchException refused(String reason, String what,
                                        ThrowingCallable call) {
        List<SealedBatchException> caught = new ArrayList<>();
        assertThatThrownBy(call).as(what).isInstanceOfSatisfying(SealedBatchException.class, caught::add);
        assertThat(caught.get(0).getReason()).as(what).isEqualTo(reason);
        return caught.get(0);
    }

    private static void refusedAsXwing(ThrowingCallable call) {
        inPart();
        assertThatThrownBy(call).isInstanceOf(SealedCryptoUnavailableException.class)
                .hasMessageContaining("X-Wing").hasMessageContaining("ML-KEM-768");
        refused("xwing_unavailable", call);
    }

    // --- epochs ---------------------------------------------------------------------------------------

    private static void epoch(Case epoch) throws Exception {
        JsonObject record = epoch.object("record");
        byte[] encoded = Canonical.labelled("epoch", Bytes.u64(record.get("version").getAsLong()),
                hex(record.get("epoch_id").getAsString()), Bytes.u64(record.get("created_at").getAsLong()),
                Bytes.u64(record.get("seal_not_after").getAsLong()), Bytes.u64(record.get("open_not_after").getAsLong()),
                utf8(record.get("rule").getAsString()), utf8(record.get("genesis_digest").getAsString()),
                Bytes.u64(record.get("genesis_list_issued_at").getAsLong()));
        assertThat(Bytes.hex(encoded)).isEqualTo(epoch.text("record_canonical_hex"));
        assertThat(epoch.object("suites").keySet()).containsExactlyInAnyOrder(Suite.X25519.wire, Suite.XWING.wire);
        each(epoch, "suites", key -> {
            Suite suite = Suite.named(key.id());
            byte[] publicHalf = b64(key.text("public_b64"));
            byte[] seed = hex(key.text("derive_ikm_hex"));
            assertThat(Canonical.sealingKeyId(suite, publicHalf)).isEqualTo(key.text("id"));
            if (suite == Suite.XWING) {
                refusedAsXwing(() -> Opener.publicOf(suite, seed));
                return;
            }
            assertPair(Hpke.KeyPair.fromSeed(seed), key.value());
            assertThat(Opener.publicOf(suite, seed)).isEqualTo(publicHalf);
        });
        JsonObject signing = epoch.object("result_signing");
        assertThat(signing.get("alg").getAsString()).isEqualTo("Ed25519");
        byte[] signature = Vectors.signWith(hex(signing.get("seed_hex").getAsString()), encoded);
        assertThat(CryptoSupport.isSigned(b64(signing.get("public_b64").getAsString()), encoded, signature)).isTrue();
    }

    /** What a file says of the two halves of an X25519 key is this pair. */
    static void assertPair(Hpke.KeyPair pair, JsonObject said) {
        assertThat(Bytes.hex(pair.privateHalf)).isEqualTo(said.get("private_hex").getAsString());
        assertThat(Bytes.base64(pair.publicHalf)).isEqualTo(said.get("public_b64").getAsString());
    }

    // --- the header and the batch id --------------------------------------------------------------------

    private static Header header(JsonObject inputs) throws SealedFormatException {
        JsonElement pool = inputs.get("pool_as_sent");
        return new Header(Suite.named(inputs.get("suite").getAsString()), inputs.get("key_id").getAsString(),
                inputs.get("endpoint").getAsString(), inputs.get("model").getAsString(),
                inputs.get("count").getAsLong(), inputs.get("owner").getAsString(),
                hex(inputs.get("seal_id").getAsString()), Suite.named(inputs.get("result_suite").getAsString()),
                b64(inputs.get("result_public_b64").getAsString()), pool.isJsonNull() ? null : PoolTerms.read(pool));
    }

    private static JsonElement terms(PoolTerms pool) {
        return pool == null ? JsonNull.INSTANCE : pool.asSent();
    }

    private static void headerAndId(Case entry) throws Exception {
        JsonObject inputs = entry.object("inputs");
        assertThat(Header.ownerOf(inputs.get("api_key_preimage").getAsString()))
                .isEqualTo(inputs.get("owner").getAsString());
        byte[] header = header(inputs).encode();
        assertThat(Bytes.hex(header)).isEqualTo(entry.text("header_hex"));
        assertThat(Bytes.base64(header)).isEqualTo(entry.text("header_b64"));
        assertThat(Bytes.hex(Bytes.sha256(header))).isEqualTo(entry.text("header_hash_hex"));
        byte[] enc = b64(entry.text("enc_b64"));
        assertThat(Bytes.hex(Bytes.sha256(Canonical.canonical("id", header, enc))))
                .isEqualTo(entry.text("batch_id_input_sha256_hex"));
        BatchView view = new BatchView(header, enc, Vectors.epochId(), Vectors.signing("epoch"));
        assertThat(view.batchId).isEqualTo(entry.text("batch_id"));
        assertThat(terms(view.parsed.pool)).isEqualTo(entry.value().get("pool_terms"));
        assertThat(Bytes.hex(view.parsed.pool == null ? new byte[0] : view.parsed.pool.headerBlock()))
                .isEqualTo(entry.text("pool_block_hex"));
        assertThat(view.parsed.encode()).isEqualTo(header);
        assertThat(view.parsed.count).isEqualTo(inputs.get("count").getAsInt());
    }

    private static void refusedHeaderInput(Case entry) {
        assertThat(entry.text("expect")).isEqualTo("refused");
        assertThatThrownBy(() -> header(entry.object("inputs"))).isInstanceOf(SealedFormatException.class);
    }

    // --- sealing ------------------------------------------------------------------------------------------

    private static void sealing(Case entry) throws Exception {
        byte[] raw = utf8(entry.text("create_body_json"));
        byte[] info = hex(entry.text("info_hex"));
        Header parsed = Header.parse(info);
        assertThat(Bytes.hex(Bytes.sha256(info))).isEqualTo(entry.text("header_hash_hex"));
        assertThat(Canonical.batchId(info, b64(entry.text("enc_b64")), parsed.pool != null))
                .isEqualTo(entry.text("batch_id"));
        CreateBody body = Vectors.bodyOf(raw);
        List<Case> requests = Vectors.cases(entry.list("requests"));
        assertThat(body.requests).hasSameSizeAs(requests);
        each(entry, "requests", request -> {
            assertThat(request.number("index")).isEqualTo(request.place());
            assertThat(body.requests.get(request.place())).isEqualTo(b64(request.text("ciphertext_b64")));
        });
        SealBlock alone = SealBlock.parse(utf8(entry.text("seal_block_json")));
        for (SealBlock seal : List.of(body.seal, alone)) {
            assertThat(seal.enc).isEqualTo(b64(entry.text("enc_b64")));
            byte[] again = new Header(seal.suite, seal.epoch, body.endpoint, body.model, seal.count,
                    entry.text("owner"), seal.sealId, seal.resultSuite, seal.resultPublic, body.pool).encode();
            assertThat(again).isEqualTo(info);
        }
        JsonObject recipient = entry.object("recipient");
        assertThat(body.seal.suite.wire).isEqualTo(recipient.get("suite").getAsString());
        assertThat(body.seal.epoch).isEqualTo(recipient.get("key_id").getAsString());
        JsonObject key = Vectors.epoch(recipient.get("epoch").getAsString()).getAsJsonObject("suites")
                .getAsJsonObject(body.seal.suite.wire);
        assertThat(recipient.get("key_id")).isEqualTo(key.get("id"));
        for (String half : List.of("private_hex", "public_b64")) { assertThat(recipient.get(half)).isEqualTo(key.get(half)); }
        // The library seals to X25519, and it seals and opens nothing for X-Wing.
        if (!X25519.equals(recipient.get("suite").getAsString())) {
            refusedAsXwing(() -> Opener.requireUsable(Suite.XWING));
            return;
        }
        sealedAgain(entry, body, requests);
        each(entry, "bodies_that_must_not_open", variant -> {
            List<byte[]> opened = Vectors.openCreate(utf8(variant.text("body_json")), variant.text("owner"),
                    hex(recipient.get("private_hex").getAsString()));
            JsonObject expect = variant.object("expect");
            assertThat(expect.get("opens").getAsBoolean()).isFalse();
            assertThat(opened.indexOf(null)).as(variant.id()).isEqualTo(expect.get("first_failing_index").getAsInt());
        });
    }

    /** With the randomness of the vector, the client makes the same bytes. */
    private static void sealedAgain(Case entry, CreateBody read, List<Case> requests) throws Exception {
        JsonObject recipient = entry.object("recipient");
        SealBlock seal = read.seal;
        // The terms as they were sent, without the defaults.
        JsonElement pool = parse(entry.text("create_body_json")).get("pool");
        Header header = new Header(seal.suite, seal.epoch, read.endpoint, read.model, seal.count, entry.text("owner"),
                seal.sealId, seal.resultSuite, seal.resultPublic, pool == null ? null : PoolTerms.read(pool));
        SecureRandom random = Vectors.fixed(hex(entry.object("sender_randomness").get("ikm_e_hex").getAsString()));
        Hpke.Sender sender = Hpke.begin(b64(recipient.get("public_b64").getAsString()), header.encode(), random);
        assertThat(CreateBody.fitting(header, requests.stream().mapToInt(one -> utf8(one.text("plaintext")).length)
                .toArray())).isEqualTo(requests.size());
        byte[] body = CreateBody.write(header, sender.enc, index -> {
            Case request = requests.get(index);
            assertThat(Bytes.hex(Canonical.itemData(index))).isEqualTo(request.text("aad_hex"));
            try {
                return sender.seal(Canonical.itemData(index), utf8(request.text("plaintext")));
            } catch (GeneralSecurityException error) {
                throw new AssertionError(error);
            }
        });
        assertThat(string(body)).isEqualTo(entry.text("create_body_json"));
        assertSender(entry.object("sender_randomness"), sender.enc);
        Hpke.Schedule schedule = assertSchedule(Hpke.KeyPair.ofPrivate(hex(recipient.get("private_hex").getAsString())),
                sender.enc, header.encode(), entry.object("key_schedule"));
        for (Case request : requests) {
            assertThat(Bytes.hex(schedule.nonce(request.place()))).isEqualTo(request.text("nonce_hex"));
        }
    }

    /** The key pair that a sender makes of its randomness: the public half is the {@code enc}. */
    private static void assertSender(JsonObject randomness, byte[] enc) throws Exception {
        Hpke.KeyPair made = Hpke.KeyPair.fromSeed(hex(randomness.get("ikm_e_hex").getAsString()));
        assertThat(Bytes.hex(made.privateHalf)).isEqualTo(randomness.get("ephemeral_private_hex").getAsString());
        assertThat(Bytes.base64(made.publicHalf)).isEqualTo(randomness.get("ephemeral_public_b64").getAsString());
        assertThat(made.publicHalf).isEqualTo(enc);
    }

    /** The holder's side, with its randomness: an answer or a detail, sealed again byte for byte. */
    private static void assertSealed(JsonObject randomness, byte[] recipient, byte[] info, String plaintext,
                                     JsonObject message) throws Exception {
        assertSender(randomness, b64(message.get("enc").getAsString()));
        Hpke.Sender sender = Hpke.begin(recipient, info, Vectors.fixed(hex(randomness.get("ikm_e_hex").getAsString())));
        assertThat(Bytes.base64(sender.seal(new byte[0], utf8(plaintext)))).isEqualTo(message.get("ciphertext").getAsString());
    }

    /** What an answer or a detail has as {@code enc}, and what the result key makes of it: null for one of X-Wing. */
    private static void assertSchedule(Hpke.KeyPair resultKey, JsonObject message, byte[] info, JsonObject expected)
            throws Exception {
        byte[] enc = b64(message.get("enc").getAsString());
        assertThat(enc).isEqualTo(b64(expected.get("enc_b64").getAsString()));
        if (resultKey != null) { assertSchedule(resultKey, enc, info, expected); }
    }

    private static Hpke.Schedule assertSchedule(Hpke.KeyPair recipient, byte[] enc, byte[] info, JsonObject expected)
            throws Exception {
        byte[] shared = Hpke.decapsulate(recipient, enc);
        assertThat(Bytes.hex(shared)).isEqualTo(expected.get("shared_secret_hex").getAsString());
        return assertSchedule(new Hpke.Schedule(shared, info), expected);
    }

    private static Hpke.Schedule assertSchedule(Hpke.Schedule made, JsonObject expected) {
        assertThat(Bytes.hex(made.key)).isEqualTo(expected.get("key_hex").getAsString());
        assertThat(Bytes.hex(made.baseNonce)).isEqualTo(expected.get("base_nonce_hex").getAsString());
        assertThat(Bytes.hex(made.exporter)).isEqualTo(expected.get("exporter_secret_hex").getAsString());
        return made;
    }

    private static void refusedBody(Case entry) throws Exception {
        String expected = entry.object("expect").get("refused").getAsString();
        byte[] raw = utf8(entry.text("body_json"));
        if (!expected.equals("result_key_unusable")) {
            refused(expected, () -> Vectors.bodyOf(raw));
            return;
        }
        SealBlock seal = Vectors.bodyOf(raw).seal;
        if (seal.resultSuite == Suite.XWING) {
            refusedAsXwing(() -> Opener.requireUsable(seal.resultSuite, seal.resultPublic));
        } else {
            refused("public_key_unusable", () -> Opener.requireUsable(seal.resultSuite, seal.resultPublic));
        }
    }

    // --- receipts, refusals, validation details -----------------------------------------------------------

    private static JsonObject answersCase(String name) {
        return Vectors.cases("answers.json", "cases").stream().map(Case::value)
                .filter(value -> value.get("name").getAsString().equals(name)).findFirst().orElseThrow();
    }

    /** Opens what is sealed to the result key of a case, or null when it is for X-Wing. */
    private static Opener openerOf(String name) throws IOException {
        return Vectors.opener(answersCase(name).getAsJsonObject("result_key"));
    }

    private static JsonObject outcome(BatchView view, int status, byte[] body) throws IOException {
        JsonObject outcome = new JsonObject();
        try {
            Evidence.ofCreate(view, status, body);
            outcome.addProperty("accepted", true);
        } catch (SealedFormatException error) {
            outcome.addProperty("accepted", false);
            outcome.addProperty("reason", error.getReason());
        }
        return outcome;
    }

    /** A view that says of a batch what the entry says. */
    private static BatchView checkedBy(BatchView view, String signer) throws SealedFormatException {
        return new BatchView(view.header, view.enc, view.epoch, Vectors.signing(signer));
    }

    private static void receiptRefusalDetail(Case entry) throws Exception {
        BatchView view = Vectors.view(entry.object("this_batch"), "epoch");
        BatchView other = Vectors.view(entry.object("another_batch"), "epoch");
        for (Map.Entry<String, BatchView> batch : Map.of("this_batch", view, "another_batch", other).entrySet()) {
            JsonObject expected = entry.object(batch.getKey());
            assertThat(batch.getValue().batchId).isEqualTo(expected.get("batch_id").getAsString());
            assertThat(batch.getValue().headerHash).isEqualTo(expected.get("header_hash_hex").getAsString());
        }
        String receipt = entry.object("receipt").get("receipt_b64").getAsString();
        assertThat(Bytes.hex(Canonical.receipt(view.batchId, view.headerHash)))
                .isEqualTo(entry.object("receipt").get("message_hex").getAsString());
        assertThat(Evidence.storedReceipt(view, receipt)).isEqualTo(receipt);
        each(entry, "receipts_that_must_not_verify", bad -> {
            byte[] message = Canonical.receipt(bad.text("batch_id"), bad.text("header_hash_hex"));
            assertThat(CryptoSupport.isSigned(Vectors.signing(bad.text("signing_key")), message,
                    b64(bad.text("receipt_b64")))).as(bad.id()).isFalse();
            BatchView named = bad.text("batch_id").equals(other.batchId)
                    && bad.text("header_hash_hex").equals(other.headerHash) ? other : view;
            if (named.batchId.equals(bad.text("batch_id")) && named.headerHash.equals(bad.text("header_hash_hex"))) {
                BatchView checked = checkedBy(named, bad.text("signing_key"));
                refused("receipt_signature", () -> Evidence.storedReceipt(checked, bad.text("receipt_b64")));
            }
        });
        JsonObject answer = new JsonObject();
        answer.addProperty("id", view.batchId);
        answer.addProperty("sealed", true);
        answer.add("seal", parse(entry.text("api_seal_json")));
        assertThat(Evidence.batchObject(view, answer)).isEqualTo(receipt);
        JsonObject stored = entry.object("stored_receipt");
        for (String name : List.of("handed_on_json", "handed_on_out_of_order_json")) {
            Evidence accepted = Evidence.ofCreate(view, 200, utf8(stored.get(name).getAsString()));
            assertThat(accepted.kind).isEqualTo(Evidence.Kind.RECEIPT);
            assertThat(accepted.receipt).isEqualTo(receipt);
        }
        refusals(entry, view);
        each(entry, "handed_on_that_must_not_be_accepted", bad ->
                assertThat(outcome(view, 200, utf8(bad.text("handed_on_json")))).as(bad.id())
                        .isEqualTo(bad.value().get("expect")));
        each(entry, "answers_with_a_member_given_twice", twice ->
                assertThat(outcome(view, twice.text("answer").equals("409") ? 409 : 200, utf8(twice.text("json"))))
                        .as(twice.id()).isEqualTo(twice.value().get("expect")));
        validationDetail(entry, view, other);
    }

    private static void refusals(Case entry, BatchView view) throws Exception {
        each(entry, "refusals", refusal -> {
            String stored = refusal.text("job_file_refusal_b64");
            assertThat(Bytes.hex(Canonical.refusal(view.batchId, view.headerHash, refusal.text("reason"))))
                    .isEqualTo(refusal.text("message_hex"));
            assertThat(string(b64(stored))).isEqualTo(refusal.text("json"));
            assertThat(Evidence.storedRefusal(view, stored).refusalReason).isEqualTo(refusal.text("reason"));
            for (String name : List.of("answer_409_json", "answer_409_out_of_order_json")) {
                Evidence read = Evidence.ofCreate(view, 409, utf8(refusal.text(name)));
                assertThat(read.kind).isEqualTo(Evidence.Kind.REFUSAL);
                assertThat(read.refusalReason).isEqualTo(refusal.text("reason"));
                assertThat(read.refusal).isEqualTo(stored);
            }
        });
        each(entry, "refusal_signatures_that_must_not_verify", bad -> {
            byte[] message = Canonical.refusal(bad.text("batch_id"), bad.text("header_hash_hex"), bad.text("reason"));
            assertThat(CryptoSupport.isSigned(Vectors.signing(bad.text("signing_key")), message, b64(bad.text("sig_b64"))))
                    .as(bad.id()).isFalse();
        });
        each(entry, "refusals_that_must_not_be_accepted", bad -> {
            BatchView checked = checkedBy(view, bad.text("signing_key"));
            assertThat(bad.object("expect").get("accepted").getAsBoolean()).isFalse();
            refused(bad.object("expect").get("reason").getAsString(), bad.id(),
                    () -> Evidence.storedRefusal(checked, Bytes.base64(utf8(bad.text("json")))));
        });
    }

    private static void validationDetail(Case entry, BatchView view, BatchView other) throws Exception {
        JsonObject detail = entry.object("validation_detail");
        byte[] raw = utf8(detail.get("detail_json").getAsString());
        for (String name : List.of("answer_400_json", "answer_400_out_of_order_json")) {
            assertThat(Evidence.ofCreate(view, 400, utf8(detail.get(name).getAsString())).kind)
                    .isEqualTo(Evidence.Kind.DETAIL);
        }
        JsonObject parts = parse(string(raw));
        assertThat(Bytes.hex(Canonical.detailInfo(view.batchId, view.headerHash)))
                .isEqualTo(detail.get("info_hex").getAsString());
        assertThat(Bytes.hex(Canonical.detail(view.batchId, view.headerHash, b64(parts.get("enc").getAsString()),
                b64(parts.get("ciphertext").getAsString())))).isEqualTo(detail.get("signature_message_hex").getAsString());
        Hpke.KeyPair resultKey = Vectors.resultKey(answersCase(entry.text("name")).getAsJsonObject("result_key"));
        byte[] info = hex(detail.get("info_hex").getAsString());
        assertSchedule(resultKey, parts, info, detail.getAsJsonObject("hpke"));
        Opener opener = openerOf(entry.text("name"));
        Evidence verified = Evidence.detail(view, raw);
        if (opener != null) {
            byte[] plaintext = verified.openDetail(opener);
            assertThat(string(plaintext)).isEqualTo(detail.get("plaintext").getAsString());
            assertSealed(detail.getAsJsonObject("sender_randomness"), resultKey.publicHalf, info, string(plaintext), parts);
            ApiAnswers.Detail shown = verified.readDetail(plaintext);
            assertThat(shown.index()).isEqualTo(detail.get("index").getAsInt());
            assertThat(shown.rule()).isEqualTo(detail.get("rule").getAsString());
            assertThat(shown.message()).isEqualTo(detail.get("message").getAsString());
        } else {
            inPart();
        }
        each(entry, "validation_detail.details_that_must_not_be_shown", bad -> {
            BatchView checked = bad.text("checked_by").equals("this_batch") ? view : other;
            assertThat(bad.object("expect").get("shown").getAsBoolean()).isFalse();
            String reason = bad.object("expect").get("reason").getAsString();
            byte[] given = utf8(bad.text("detail_json"));
            if (bad.value().has("hpke")) {
                BatchView of = bad.id().endsWith("detail_of_another_batch") ? other : view;
                assertSchedule(resultKey, parse(string(given)), Canonical.detailInfo(of.batchId, of.headerHash),
                        bad.object("hpke"));
            }
            if (opener == null && reason.equals("detail_plaintext")) {
                // Its signature holds. What is wrong in it would need X-Wing to open.
                assertThat(Evidence.detail(checked, given).kind).as(bad.id()).isEqualTo(Evidence.Kind.DETAIL);
                return;
            }
            refused(reason, bad.id(), () -> {
                Evidence read = Evidence.detail(checked, given);
                read.readDetail(read.openDetail(opener));
            });
        });
    }

    private static void detailPlaintext(Case entry) throws Exception {
        JsonObject expect = entry.object("expect");
        byte[] raw = b64(entry.text("plaintext_b64"));
        if (!expect.get("shown").getAsBoolean()) {
            assertThatThrownBy(() -> ApiAnswers.detailPlaintext(raw, entry.number("count")))
                    .isInstanceOf(SealedFormatException.class);
            return;
        }
        ApiAnswers.Detail shown = ApiAnswers.detailPlaintext(raw, entry.number("count"));
        assertThat(shown.index()).isEqualTo(expect.get("index").getAsInt());
        assertThat(shown.rule()).isEqualTo(expect.get("rule").getAsString());
        assertThat(shown.message()).isEqualTo(expect.get("message").getAsString());
    }

    private static void answerAsReceived(Case entry) throws Exception {
        String name = entry.text("case");
        JsonObject batch = Vectors.cases("receipt-refusal-detail.json", "cases").stream()
                .filter(one -> one.text("name").equals(name)).findFirst().orElseThrow().object("this_batch");
        BatchView view = Vectors.view(batch, "epoch");
        int status = entry.value().has("status") ? entry.number("status")
                : Map.of("409", 409, "400", 400, "handed_on", 200).get(entry.text("answer"));
        JsonObject expect = entry.object("expect");
        byte[] body = b64(entry.text("body_b64"));
        if (!expect.get("accepted").getAsBoolean()) {
            refused(expect.get("reason").getAsString(), () -> Evidence.ofCreate(view, status, body));
            return;
        }
        Evidence read = Evidence.ofCreate(view, status, body);
        Opener opener = openerOf(name);
        if (read.kind == Evidence.Kind.DETAIL) {
            if (opener == null) { inPart(); } else { assertThat(read.readDetail(read.openDetail(opener)).rule()).isNotEmpty(); }
        }
        if (expect.has("code")) {
            assertThat(read.kind).isEqualTo(Evidence.Kind.UNSIGNED);
            assertThat(read.code).isEqualTo(expect.get("code").getAsString());
        }
    }

    // --- answers: the four checks -----------------------------------------------------------------------------

    private static JsonObject result(SealedFormatException error) {
        JsonObject result = new JsonObject();
        result.addProperty("accepted", false);
        if (error instanceof SealedCheckException checked) { result.addProperty("check", checked.getCheck()); }
        result.addProperty("reason", error.getReason());
        if (error.getIndex() != null) { result.addProperty("index", error.getIndex()); }
        return result;
    }

    private static ApiAnswers.FinishedRead finishedRead(String summary, List<String> answers) throws IOException {
        JsonObject read = new JsonObject();
        read.addProperty("sealed", true);
        read.add("final", StrictJson.read(utf8(summary)).value);
        JsonArray results = new JsonArray();
        for (String answer : answers) { results.add(StrictJson.read(utf8(answer)).value); }
        read.add("results", results);
        return ApiAnswers.finished(read);
    }

    private static ApiAnswers.FinishedRead finishedRead(byte[] body) throws IOException {
        return ApiAnswers.finished(ApiAnswers.read(body, Integer.MAX_VALUE, "read answer"));
    }

    private static void finishedJob(Case entry) throws Exception {
        BatchView view = Vectors.view(entry.value(), entry.text("signing_key"));
        JsonObject resultKey = entry.object("result_key");
        Opener opener = Vectors.opener(resultKey);
        assertThat(view.batchId).isEqualTo(entry.text("batch_id"));
        assertThat(view.headerHash).isEqualTo(entry.text("header_hash_hex"));
        assertThat(view.parsed.count).isEqualTo(entry.number("count"));
        assertThat(view.epoch).isEqualTo(entry.text("epoch"));
        Hpke.KeyPair pair = Vectors.resultKey(resultKey);
        if (pair != null) { assertPair(pair, resultKey); } else { inPart(); }
        String summary = entry.object("summary").get("json").getAsString();
        assertThat(Bytes.hex(Canonical.summary(view.batchId, utf8(summary))))
                .isEqualTo(entry.object("summary").get("signature_message_hex").getAsString());
        JsonObject unsigned = StrictJson.read(utf8(summary)).value.getAsJsonObject();
        assertThat(string(Schema.FINAL_SUMMARY.rebuild(unsigned))).isEqualTo(summary);
        unsigned.remove("sig");
        assertThat(string(JsonText.ascii(unsigned))).isEqualTo(entry.object("summary").get("unsigned_json").getAsString());
        Map<String, String> answers = new LinkedHashMap<>();
        List<String> plaintexts = new ArrayList<>();
        each(entry, "answers", answer -> {
            JsonObject parts = parse(answer.text("returned_json"));
            answers.put("answer-" + answer.number("index"), answer.text("returned_json"));
            plaintexts.add(answer.text("plaintext"));
            String run = answer.text("run");
            byte[] info = Canonical.answerInfo(view.batchId, view.headerHash, answer.number("index"), view.parsed.count, run);
            assertThat(Bytes.hex(info)).isEqualTo(answer.text("info_hex"));
            assertThat(Bytes.hex(Canonical.answer(view.batchId, view.headerHash, answer.number("index"), view.parsed.count,
                    run, b64(parts.get("enc").getAsString()), b64(parts.get("ciphertext").getAsString()))))
                    .isEqualTo(answer.text("signature_message_hex"));
            assertSchedule(pair, parts, info, answer.object("hpke"));
            if (pair != null) {
                assertSealed(answer.object("sender_randomness"), pair.publicHalf, info, answer.text("plaintext"), parts);
            }
        });
        List<String> own = List.copyOf(answers.values());
        answers.putAll(Vectors.textMap(entry.object("extra_answers")));
        Map<String, String> summaries = Vectors.textMap(entry.object("extra_summaries"));
        summaries.put("summary", summary);
        each(entry, "extra_answers_hpke", hpke -> {
            JsonObject extra = parse(answers.get(hpke.id()));
            // The header of the other batch is not here. What an answer binds of it stands in that batch's summary.
            boolean isOfAnother = hpke.id().equals("answer-1-of-another-batch");
            JsonObject batch = parse(summaries.get(isOfAnother ? "summary-of-another-batch" : "summary"));
            assertThat(batch.get("batch_id").getAsString().equals(view.batchId)).isNotEqualTo(isOfAnother);
            byte[] info = Canonical.answerInfo(batch.get("batch_id").getAsString(), batch.get("header_hash").getAsString(),
                    extra.get("index").getAsInt(), batch.get("count").getAsInt(), extra.get("run").getAsString());
            if (pair != null && hpke.id().equals("answer-1-sealed-to-another-key")) {
                // That key is not here. This batch's own gives another secret, so the schedule begins with the file's.
                byte[] enc = b64(extra.get("enc").getAsString());
                assertThat(enc).isEqualTo(b64(hpke.text("enc_b64")));
                byte[] shared = hex(hpke.text("shared_secret_hex"));
                assertThat(Hpke.decapsulate(pair, enc)).isNotEqualTo(shared);
                assertSchedule(new Hpke.Schedule(shared, info), hpke.value());
                return;
            }
            assertSchedule(pair, extra, info, hpke.value());
        });
        each(entry, "client_checks", check -> {
            List<String> given = check.list("answers").asList().stream().map(name -> answers.get(name.getAsString())).toList();
            clientCheck(check, view, finishedRead(summaries.get(check.text("summary")), given), opener, plaintexts);
        });
        ApiAnswers.FinishedRead expected = finishedRead(summary, own);
        assertThat(string(expected.summary)).isEqualTo(summary);
        for (String name : List.of("read_response_json", "read_response_out_of_order_json")) {
            ApiAnswers.FinishedRead read = finishedRead(utf8(entry.text(name)));
            assertThat(read).usingRecursiveComparison().isEqualTo(expected);
        }
        each(entry, "reads_with_a_member_given_twice", twice -> {
            ApiAnswers.FinishedRead read = finishedRead(utf8(twice.text("json")));
            JsonObject expect = twice.object("expect");
            if (expect.get("accepted").getAsBoolean()) {
                FinishedJob.check(read, view);
                return;
            }
            assertThatThrownBy(() -> FinishedJob.check(read, view)).as(twice.id()).isInstanceOfSatisfying(
                    SealedFormatException.class, error -> assertThat(result(error)).isEqualTo(expect));
        });
    }

    private static void clientCheck(Case check, BatchView view, ApiAnswers.FinishedRead read, Opener opener,
                                    List<String> plaintexts) throws IOException {
        JsonObject expect = check.object("expect");
        List<String> opened = new ArrayList<>();
        try {
            FinishedJob checked = FinishedJob.check(read, view);
            // Only check 4 needs the result key's suite.
            if (opener == null) {
                assertThat(!expect.has("check") || expect.get("check").getAsInt() == 4).as(check.id()).isTrue();
                return;
            }
            for (ReturnedAnswer answer : checked.answers) { opened.add(string(FinishedJob.open(answer, view, opener))); }
        } catch (SealedFormatException error) {
            assertThat(result(error)).as(check.id()).isEqualTo(expect);
            return;
        }
        assertThat(expect).as(check.id()).isEqualTo(parse("{\"accepted\":true}"));
        assertThat(opened).isEqualTo(plaintexts);
    }

    private static void readAsReceived(Case entry) throws Exception {
        JsonObject job = answersCase(entry.text("case"));
        BatchView view = Vectors.view(job, job.get("signing_key").getAsString());
        JsonObject expect = entry.object("expect");
        byte[] body = b64(entry.text("body_b64"));
        if (expect.get("accepted").getAsBoolean()) {
            assertThat(FinishedJob.check(finishedRead(body), view).answers).hasSize(job.get("count").getAsInt());
            return;
        }
        assertThatThrownBy(() -> FinishedJob.check(finishedRead(body), view)).isInstanceOfSatisfying(
                SealedFormatException.class, error -> assertThat(result(error)).isEqualTo(expect));
    }

    /** The answers of the partial read alone: this library makes no partial read. */
    private static List<ReturnedAnswer> partialAnswers() throws IOException {
        JsonObject entry = Vectors.at("answers.json", "partial_read").getAsJsonObject();
        JsonObject job = answersCase(entry.get("case").getAsString());
        List<ReturnedAnswer> answers = new ArrayList<>();
        for (JsonElement answer : parse(entry.get("read_json").getAsString()).getAsJsonArray("results")) {
            answers.add(ReturnedAnswer.of(StrictJson.read(utf8(answer.toString())).value));
        }
        assertThat(Vectors.view(job, "epoch").parsed.count).isEqualTo(3);
        return answers;
    }

    private static BatchView partialView() throws SealedFormatException {
        JsonObject job = answersCase(Vectors.at("answers.json", "partial_read.case").getAsString());
        return Vectors.view(job, job.get("signing_key").getAsString());
    }

    private static void partialOpened(Case entry) throws Exception {
        ReturnedAnswer answer = partialAnswers().get(0);
        FinishedJob.checkSingle(answer, partialView());
        assertThat(answer.index).isEqualTo(entry.number("index"));
        assertThat(answer.run).isEqualTo(entry.text("run"));
        Opener opener = openerOf(Vectors.at("answers.json", "partial_read.case").getAsString());
        assertThat(string(FinishedJob.open(answer, partialView(), opener))).isEqualTo(entry.text("plaintext"));
    }

    private static void partialReported(Case entry) throws Exception {
        ReturnedAnswer answer = partialAnswers().get(entry.number("position"));
        assertThatThrownBy(() -> FinishedJob.checkSingle(answer, partialView()))
                .isInstanceOfSatisfying(SealedCheckException.class, error -> {
                    assertThat(error.getCheck()).isEqualTo(entry.number("check"));
                    assertThat(error.getReason()).isEqualTo(entry.text("reason"));
                    assertThat(error.getIndex()).isEqualTo(entry.number("index"));
                });
    }

    private static void runName(Case entry) throws Exception {
        if (entry.object("expect").get("accepted").getAsBoolean()) {
            assertThat(Values.run(entry.text("run"), "run", false)).isEqualTo(entry.text("run"));
        } else {
            refused("invalid_value", () -> Values.run(entry.text("run"), "run", false));
        }
    }

    // --- the one spelling ----------------------------------------------------------------------------------------

    private static void oneSpelling(Case entry) throws Exception {
        Schema schema = SCHEMAS.get(entry.text("object"));
        if (schema == null) {
            assertThat(STORAGE_ONLY).contains(entry.text("object"));
            inPart();
            return;
        }
        byte[] valid = utf8(entry.text("valid_json"));
        assertThat(string(JsonText.ascii(schema.read(valid)))).isEqualTo(entry.text("valid_json"));
        assertThat(schema.rebuild(StrictJson.read(valid).value)).isEqualTo(valid);
        each(entry, "invalid", variant -> {
            assertThat(variant.text("expect")).isEqualTo("refused");
            assertThatThrownBy(() -> schema.read(b64(variant.text("json_b64")))).as(variant.id())
                    .isInstanceOf(SealedFormatException.class);
        });
        int limit = entry.number("limit");
        schema.requireSize(limit);
        refused("too_large", () -> schema.requireSize(limit + 1L));
        if (limit <= Schema.MAX_SUMMARY_BYTES) {
            byte[] tooLarge = new byte[limit + 1];
            Arrays.fill(tooLarge, (byte) ' ');
            refused("too_large", () -> schema.read(tooLarge));
            refused("not_json", () -> schema.read(Arrays.copyOf(tooLarge, limit)));
        }
    }

    // --- job files ------------------------------------------------------------------------------------------------------

    /** The reason that this library gives for each rule of the vectors. */
    private static final Map<String, String> JOB_FILE_REASONS = Map.ofEntries(
            Map.entry("json", "job_file_invalid"), Map.entry("members", "job_file_invalid"),
            Map.entry("forms", "job_file_invalid"), Map.entry("state", "job_file_invalid"),
            Map.entry("receipt", "job_file_invalid"), Map.entry("refusal", "job_file_invalid"),
            Map.entry("custom_ids", "job_file_invalid"), Map.entry("seed", "job_file_seed_mismatch"),
            Map.entry("version", "job_file_version"), Map.entry("batch_id", "job_file_mismatch"),
            Map.entry("header_fields", "job_file_mismatch"), Map.entry("result_key", "job_file_mismatch"),
            Map.entry("epoch", "job_file_mismatch"), Map.entry("replaces", "job_file_mismatch"));

    private static void jobFile(Case entry) throws Exception {
        String text = entry.text("job_file_json");
        JsonObject expect = entry.object("expect");
        if (text.contains("\"result_key\":{\"suite\":\"xwing") && text.contains("\"private_seed\"")) {
            // The seed's key pair needs ML-KEM-768, so even a wrong one is not noticed here.
            refusedAsXwing(() -> Vectors.jobOf(utf8(text)));
            return;
        }
        if (!expect.get("accepted").getAsBoolean()) {
            String reason = JOB_FILE_REASONS.get(expect.get("rule").getAsString());
            assertThat(reason).isNotNull();
            refused(reason, () -> Vectors.jobOf(utf8(text)));
            return;
        }
        JobFile job = Vectors.jobOf(utf8(text));
        assertThat(string(job.encode())).isEqualTo(
                expect.get("written_as_read").getAsBoolean() ? text : expect.get("writer_json").getAsString());
        assertThat(job.checkedBytes(JobFile.Limits.OPENED)).isEqualTo(job.encode());
        if (!entry.value().has("answer")) { return; }
        if (job.resultKey.suite != Suite.X25519) {
            inPart();
            return;
        }
        assertThat(job.resultKey.seed == null).isEqualTo(job.resultKey.external != null);
        if (job.resultKey.seed != null) {
            JsonObject key = entry.object("result_key");
            assertThat(Bytes.hex(job.resultKey.seed)).isEqualTo(key.get("seed_hex").getAsString());
            assertPair(Hpke.KeyPair.fromSeed(job.resultKey.seed), key);
            assertThat(Bytes.base64(job.resultKey.publicHalf)).isEqualTo(key.get("public_b64").getAsString());
        }
        Opener opener = job.resultKey.seed == null
                ? Vectors.openerWith(hex(entry.object("result_key").get("private_hex").getAsString()))
                : Opener.withSeed(job.resultKey.suite, job.resultKey.seed);
        ReturnedAnswer answer = ReturnedAnswer.of(parse(entry.object("answer").get("returned_json").getAsString()));
        assertThat(string(FinishedJob.open(answer, job.view, opener)))
                .isEqualTo(entry.object("answer").get("plaintext").getAsString());
    }

    // --- RFC 9180 ----------------------------------------------------------------------------------------------------

    private static void rfc9180(Case entry) throws Exception {
        assertThat(List.of(entry.number("mode"), entry.number("kem_id"), entry.number("kdf_id"), entry.number("aead_id")))
                .isEqualTo(List.of(0, 32, 1, 2));
        Hpke.KeyPair recipient = Hpke.KeyPair.fromSeed(hex(entry.text("ikmR")));
        assertThat(Bytes.hex(recipient.privateHalf)).isEqualTo(entry.text("skRm"));
        assertThat(Bytes.hex(recipient.publicHalf)).isEqualTo(entry.text("pkRm"));
        byte[] info = hex(entry.text("info"));
        Hpke.Sender sender = Hpke.begin(recipient.publicHalf, info, Vectors.fixed(hex(entry.text("ikmE"))));
        assertThat(Bytes.hex(sender.enc)).isEqualTo(entry.text("enc"));
        Hpke.Schedule schedule = new Hpke.Schedule(Hpke.decapsulate(recipient, sender.enc), info);
        assertThat(Accumulation.of(1000, (next, index) -> sender.seal(next.get(), next.get())))
                .isEqualTo(entry.text("encryptions_accumulated"));
        assertThat(Accumulation.of(1000, (next, index) -> Accumulation.exported(schedule.exporter, next.get(), index)))
                .isEqualTo(entry.text("exports_accumulated"));
    }

    @Test
    void aSummarySignedForAnotherHeaderIsRefusedByName() throws Exception {
        JsonObject job = answersCase("managed-x25519");
        JsonObject summary = StrictJson.read(utf8(job.getAsJsonObject("summary").get("json").getAsString())).value
                .getAsJsonObject();
        summary.addProperty("header_hash", "00".repeat(32));
        summary.addProperty("sig", Bytes.base64(new byte[64]));
        byte[] unsigned = Schema.FINAL_SUMMARY.rebuild(summary);
        String batchId = job.get("batch_id").getAsString();
        summary.addProperty("sig", Bytes.base64(Vectors.sign("epoch", Canonical.summary(batchId, unsigned))));
        byte[] signed = Schema.FINAL_SUMMARY.rebuild(summary);
        BatchView view = Vectors.view(job, "epoch");
        SealedBatchException error = refused("summary_header_hash", () -> FinishedJob.checkSummary(signed, view));
        assertThat(((SealedCheckException) error).getCheck()).isEqualTo(1);
    }
}
