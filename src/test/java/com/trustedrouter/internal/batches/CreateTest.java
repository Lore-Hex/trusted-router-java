package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.StandInGateway.CREATE;
import static com.trustedrouter.internal.batches.StandInGateway.KEY;
import static com.trustedrouter.internal.batches.StandInGateway.always;
import static com.trustedrouter.internal.batches.StandInGateway.lost;
import static com.trustedrouter.internal.batches.StandInGateway.refuse;
import static com.trustedrouter.internal.batches.StandInGateway.reply;
import static com.trustedrouter.internal.batches.StandInGateway.seal;
import static com.trustedrouter.internal.batches.Vectors.parse;
import static com.trustedrouter.internal.batches.Vectors.string;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.trustedrouter.batches.BatchPool;
import com.trustedrouter.batches.BatchRequest;
import com.trustedrouter.batches.NewSealedBatch;
import com.trustedrouter.batches.SealedBatchException;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import com.trustedrouter.batches.SealedBatchJob;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedCryptoUnavailableException;
import com.trustedrouter.batches.SealedFormatException;
import com.trustedrouter.batches.SealedJobFileException;
import com.trustedrouter.batches.StoredSealedBatch;
import com.trustedrouter.errors.InternalException;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Provider;
import java.security.SecureRandom;
import java.security.Security;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A create from the caller's batch to its receipt, and everything that ends it before something is sent. */
class CreateTest {
    @TempDir
    Path folder;
    private World world;
    private StandInGateway gateway;

    @BeforeEach
    void begin() throws IOException {
        world = new World(folder);
        gateway = world.gateway;
    }

    private static byte[] read(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException missing) {
            throw new UncheckedIOException(missing);
        }
    }

    // --- the whole way --------------------------------------------------------------------------------------------------

    @Test
    void aCreateWritesTheJobFileAndTheBodyBeforeItSendsThem() throws Exception {
        List<String> files = new ArrayList<>();
        gateway.onCreate = sent -> {
            files.addAll(world.names());
            assertThat(read(world.body())).isEqualTo(sent);
            assertThat(world.stored().get("state").getAsString()).isEqualTo("sealed");
            assertThat(world.stored().get("body").getAsString()).isEqualTo("orders.sealed.body");
            if (Disk.SYSTEM.isWindows()) { return; }
            for (Path file : List.of(world.body(), world.file())) {
                try {
                    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
                } catch (IOException missing) {
                    throw new UncheckedIOException(missing);
                }
            }
        };
        SealedBatchJob job = world.create();
        assertThat(files).containsExactly("orders.sealed.body", "orders.sealed.json");
        StandInGateway.Job held = world.held();
        assertThat(held.requests.stream().map(Vectors::string)).containsExactlyElementsOf(World.ORDERS);
        assertThat(job.getId()).isEqualTo(held.view.batchId).startsWith("batch_").doesNotStartWith("batch_pool_");
        assertThat(job.getJobFile()).isEqualTo(world.file());
        assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(job.getSuite()).isEqualTo(Vectors.X25519);
        assertThat(job.getResultSuite()).isEqualTo(Vectors.X25519);
        assertThat(gateway.asked).containsExactly(KEY, CREATE);
        // Accepted: the receipt is kept, and the body is gone.
        assertThat(world.names()).containsExactly("orders.sealed.json");
        JsonObject stored = world.stored();
        assertThat(stored.get("state").getAsString()).isEqualTo("accepted");
        assertThat(stored.get("receipt")).isEqualTo(seal(held).get("receipt"));
        assertThat(stored.has("body")).isFalse();
        assertThat(stored.get("custom_ids")).hasToString("[\"first\",\"second\",\"third\"]");
        assertThat(stored.getAsJsonObject("result_key").keySet()).containsExactly("suite", "public_key", "private_seed");
    }

    @Test
    void theAnswersComeBackThroughTheJobThatTheCreateGave() throws Exception {
        SealedBatchJob job = world.create();
        assertThat(job.refresh().getStatus()).isEqualTo("in_progress");
        world.held().ended = true;
        assertThat(job.await(Duration.ofHours(1)).getSummary().getCompleted()).isEqualTo(3);
        assertThat(VectorJobs.all(job.results()).stream().map(result -> result.getCustomId()))
                .containsExactly("first", "second", "third");
    }

    /**
     * A process with little memory needs it to save what becomes of the batch. This is the library's own list: the texts
     * are made here when they are asked for. A list of the caller's is held during the whole call, with what is in it.
     */
    @Test
    void theRequestsAreNotHeldAnyMoreWhenTheyAreSent() throws Exception {
        List<WeakReference<byte[]>> texts = new ArrayList<>();
        Iterable<RequestItem> requests = () -> Stream.of("a", "b").map(id -> {
            RequestItem item = new RequestItem(id, new JsonObject());
            texts.add(new WeakReference<>(item.text));
            return item;
        }).iterator();
        gateway.onCreate = body -> {
            System.gc();
            assertThat(texts).hasSize(2).allMatch(text -> text.get() == null);
        };
        BatchRuntime.withoutProductionTrust(world.time, gateway, world.checker).create(new NewBatch(world.file(),
                World.ENDPOINT, World.MODEL, requests, null, true, null, null, Duration.ZERO));
        assertThat(world.held().requests).hasSize(2);
    }

    @Test
    void theAnswersKeyIsInTheJobFileAndNowhereElse() throws Exception {
        gateway.createAnswers.add(lost());
        SealedBatchJob job = world.create();
        String seed = world.stored().getAsJsonObject("result_key").get("private_seed").getAsString();
        assertThat(Vectors.b64(seed)).hasSize(32);
        assertThat(gateway.bodies).hasSize(2);
        for (byte[] body : gateway.bodies) {
            assertThat(new String(body, StandardCharsets.ISO_8859_1)).doesNotContain(seed, Bytes.hex(Vectors.b64(seed)),
                    new String(Vectors.b64(seed), StandardCharsets.ISO_8859_1));
        }
        assertThat(String.valueOf(job)).doesNotContain(seed);
    }

    /** The same requests twice, each time on the caller's word, have nothing in common that was drawn. */
    @Test
    void everyBatchHasItsOwnRandomness() throws Exception {
        Set<String> seen = new HashSet<>();
        for (String name : List.of("a.json", "b.json", "c.json")) {
            SealedBatchJob job = world.create(world.orders().jobFile(world.file(name)));
            JsonObject stored = world.stored(name);
            CreateBody body = Vectors.bodyOf(world.sent(gateway.bodies.size() - 1));
            seen.add(job.getId());
            seen.add(stored.getAsJsonObject("result_key").get("private_seed").getAsString());
            seen.add(stored.getAsJsonObject("result_key").get("public_key").getAsString());
            seen.add(Bytes.hex(body.seal.sealId));
            seen.add(Bytes.hex(body.seal.enc));
        }
        assertThat(seen).hasSize(15);
        assertThat(gateway.jobs).hasSize(3);
    }

    @Test
    void theNamesOfTheRequestsStayOutOfTheJobFileWhenTheyAreNotToBeKept() throws Exception {
        world.create(world.orders().keepCustomIds(false));
        assertThat(world.stored().has("custom_ids")).isFalse();
    }

    @Test
    void aPoolOrdersTermsAreBoundToTheBatch() throws Exception {
        SealedBatchJob job = world.create(world.orders()
                .pool(BatchPool.builder().maxPrice("0.5").finishWithin("24h").build()));
        assertThat(job.getId()).startsWith("batch_pool_");
        assertThat(parse(string(world.sent(0))).get("pool")).hasToString("{\"max_price\":\"0.5\",\"finish_within\":\"24h\"}");
        PoolTerms pool = world.held().view.parsed.pool;
        assertThat(List.of(pool.maxPrice, pool.finishWithin, pool.onDeadline, pool.minPrivacy))
                .containsExactly("0.5", "24h", "spot", "confidential");
    }

    @Test
    void anAnswer200ThatHandsTheReceiptOnIsAnAcceptance() throws Exception {
        gateway.createAnswers.add((body, view) -> {
            StandInGateway.Job job = gateway.open(body);
            JsonObject answer = parse("{\"sealed\":true}");
            answer.addProperty("id", job.view.batchId);
            answer.add("seal", seal(job));
            return reply(200, answer);
        });
        assertThat(world.create().getState()).isEqualTo(SealedBatchState.ACCEPTED);
    }

    @Test
    void theBodyHoldsWhatTheFormatHasAndNothingElse() throws Exception {
        world.create();
        JsonObject sent = parse(string(world.sent(0)));
        assertThat(sent.keySet()).containsExactly("endpoint", "model", "seal", "requests");
        assertThat(sent.getAsJsonObject("seal").asMap().values()).doesNotContain(JsonNull.INSTANCE);
        assertThat(string(world.sent(0))).doesNotContain("first", "Hello", "messages");
    }

    // --- the sealing key ------------------------------------------------------------------------------------------------

    /** Nothing is left, and no batch was sent. */
    private <T extends SealedBatchException> T nothingMade(Class<T> kind, String reason, String text, NewSealedBatch.Builder batch) {
        SealedBatchException error = refused(reason, text, reason, () -> world.create(batch));
        assertThat(world.names()).isEmpty();
        assertThat(gateway.asked).doesNotContain(CREATE);
        return kind.cast(error);
    }

    @Test
    void withoutASealingKeyNothingIsSealedOrLeft() throws Exception {
        record Row(StandInGateway.Answer answer, String reason, String text) {}
        for (Row row : List.of(
                new Row(always(refuse(503, "unit")), "sealing_key_unavailable", "status 503; nothing was sealed"),
                new Row(always(reply(307, "")), "sealing_key_unavailable", "status 307; nothing was sealed"),
                new Row(lost(), "sealing_key_unavailable", "no answer (SocketException); nothing was sealed"),
                new Row(always(Reply.answer(200, null, new byte[1024 * 1024 + 1])), "invalid_envelope", "1048576"),
                new Row(always(reply(200, "{}")), "invalid_envelope", ""))) {
            gateway.asked.clear();
            gateway.keyAnswers.add(row.answer);
            assertThat(nothingMade(SealingKeyException.class, row.reason, row.text, world.orders()).getStep()).isEqualTo(1);
            assertThat(gateway.asked).containsExactly(KEY);
        }
    }

    /** What happens between the steps of the world's own checker. */
    private class Around implements RecipientChecker {
        final RecipientChecker own = world.checker;

        @Override
        public void ready() throws SealingKeyException { own.ready(); }

        @Override
        public CheckedRecipient check(byte[] answer, long now, List<Suite> suites) throws IOException {
            return own.check(answer, now, suites);
        }

        @Override
        public <T> T decide(CheckedRecipient to, Machine machine, CustodyHistory.Start<T> start)
                throws SealingKeyException, GeneralSecurityException {
            return own.decide(to, machine, start);
        }
    }

    @Test
    void aCheckThatCannotBeMadeHereRefusesBeforeAnythingIsAsked() {
        world.checker = new Around() {
            @Override
            public void ready() throws SealingKeyException { throw Check.refuse(4, "sigstore_missing", "none"); }
        };
        assertThat(nothingMade(SealingKeyException.class, "sigstore_missing", "", world.orders()).getStep()).isEqualTo(4);
        assertThat(gateway.asked).isEmpty();
    }

    /** What was verified goes into the job file, which is opened again before it is written. */
    @Test
    void aJobFileThatWouldNotOpenAgainIsNotWritten() {
        byte[] another = new Holder().document(Holder.AS_IT_IS, new Holder().list());
        world.checker = new Around() {
            @Override
            public CheckedRecipient check(byte[] answer, long now, List<Suite> suites) throws IOException {
                CheckedRecipient key = own.check(answer, now, suites);
                SealingEvidence checked = key.evidence();
                return new CheckedRecipient(key.choice(), key.imageDigest(), new SealingEvidence(another, checked.attestation,
                        checked.custodyList, checked.custodyBundle), key.freshness());
            }
        };
        nothingMade(SealedJobFileException.class, "job_file_mismatch", "the job file would not reopen", world.orders());
    }

    /** The sizes of what a create draws: the result key's seed, the batch's own id, and then the encapsulation. */
    private List<Integer> draws(long encapsulating) {
        List<Integer> sizes = new ArrayList<>();
        world.time.random = new SecureRandom() {
            private static final long serialVersionUID = 1L;

            @Override
            public void nextBytes(byte[] drawn) {
                super.nextBytes(drawn);
                sizes.add(drawn.length);
                if (sizes.size() > 2) { world.time.unix += encapsulating; }
            }
        };
        return sizes;
    }

    /** The token's hour goes by between the check and the decision, and then the key is there no more in time. */
    @Test
    void whenTheEvidenceHasGoneStaleAtTheDecisionTheKeyIsCheckedOnceMore() {
        List<Integer> draws = draws(0);
        world.checker = new Around() {
            @Override
            public CheckedRecipient check(byte[] answer, long now, List<Suite> suites) throws IOException {
                CheckedRecipient key = own.check(answer, now, suites);
                world.time.unix += 3601;
                return key;
            }
        };
        SealingKeyException refusal = nothingMade(SealingKeyException.class, "token_expired", "", world.orders());
        assertThat(refusal.getStep()).isEqualTo(2);
        assertThat(gateway.asked).containsExactly(KEY, KEY);
        assertThat(draws).as("nothing is encapsulated on stale evidence").containsExactly(32, 16);
    }

    @Test
    void evidenceThatGoesStaleWhileTheEncapsulationIsMadeRefusesToo() throws Exception {
        List<Integer> draws = draws(3601);
        SealingKeyException refusal = nothingMade(SealingKeyException.class, "token_expired", "", world.orders());
        assertThat(refusal.getStep()).isEqualTo(2);
        assertThat(gateway.asked).containsExactly(KEY, KEY);
        assertThat(draws).containsExactly(32, 16, 32);
        // In its time one encapsulation serves the whole batch.
        world.time.unix = Holder.NOW;
        List<Integer> whole = draws(0);
        world.create();
        assertThat(whole).containsExactly(32, 16, 32);
    }

    /** Says no to the first decisions, as when a newer list was seen since the check. */
    private AtomicInteger decidesAfter(int refusals, String reason) {
        AtomicInteger decisions = new AtomicInteger();
        world.checker = new Around() {
            @Override
            public <T> T decide(CheckedRecipient to, Machine machine, CustodyHistory.Start<T> start)
                    throws SealingKeyException, GeneralSecurityException {
                if (decisions.incrementAndGet() <= refusals) { throw Check.refuse(4, reason, "unit"); }
                return own.decide(to, machine, start);
            }
        };
        return decisions;
    }

    @Test
    void aBatchIsSealedOnTheEvidenceOfTheSecondCheckWhenTheFirstWentStale() throws Exception {
        AtomicInteger decisions = decidesAfter(1, "custody_list_superseded");
        Holder first = gateway.epoch;
        gateway.keyAnswers.add((body, view) -> Reply.answer(200, null, first.answer()));
        gateway.keyAnswers.add((body, view) -> {
            gateway.renew();
            return Reply.answer(200, null, gateway.epoch.answer());
        });
        world.create();
        assertThat(decisions).hasValue(2);
        assertThat(gateway.asked).containsExactly(KEY, KEY, CREATE);
        assertThat(gateway.epoch.id).isNotEqualTo(first.id);
        assertThat(world.stored().getAsJsonObject("epoch").get("id").getAsString()).isEqualTo(gateway.epoch.id);
        assertThat(world.held().view.epoch).isEqualTo(gateway.epoch.id);
    }

    @Test
    void theKeyIsCheckedTwiceAtMostAndAKnownDisagreementOfTwoListsIsNotAskedAboutAgain() {
        AtomicInteger decisions = decidesAfter(9, "custody_list_superseded");
        nothingMade(SealingKeyException.class, "custody_list_superseded", "", world.orders());
        assertThat(decisions).hasValue(2);
        assertThat(gateway.asked).containsExactly(KEY, KEY);
        gateway.asked.clear();
        decisions = decidesAfter(9, "custody_list_conflict");
        nothingMade(SealingKeyException.class, "custody_list_conflict", "", world.orders());
        assertThat(decisions).hasValue(1);
        assertThat(gateway.asked).containsExactly(KEY);
    }

    /** Without the curves every sealed call ends at once. It does not even look at the files. */
    @Test
    void aPlatformThatLacksAnAlgorithmIsNamedBeforeAnythingElseIsDone() throws Exception {
        Files.writeString(world.file(), "mine");
        Provider curves = KeyFactory.getInstance("Ed25519").getProvider();
        int place = Arrays.asList(Security.getProviders()).indexOf(curves) + 1;
        Security.removeProvider(curves.getName());
        try {
            for (ThrowingCallable call : List.<ThrowingCallable>of(world::create, world::again,
                    () -> world.batches().open(world.file()))) {
                SealedBatchException error = refused("crypto_unavailable", "this Java platform has no ", "", call);
                assertThat(error).isInstanceOf(SealedCryptoUnavailableException.class);
            }
        } finally {
            Security.insertProviderAt(curves, place);
        }
        assertThat(gateway.asked).isEmpty();
        assertThat(string(read(world.file()))).isEqualTo("mine");
    }

    // --- what cannot be sealed ------------------------------------------------------------------------------------------

    private static JsonObject body(String name, JsonElement value) {
        JsonObject body = new JsonObject();
        body.add(name, value);
        return body;
    }

    private void unsealable(List<BatchRequest> requests, Integer index, String text) {
        SealedFormatException error = nothingMade(SealedFormatException.class, "invalid_request", text,
                world.orders().requests(requests));
        assertThat(error.getIndex()).as(text).isEqualTo(index);
        assertThat(error.getCause()).isNull();
        assertThat(gateway.asked).isEmpty();
    }

    @Test
    void requestsThatCannotBeSealedAreNamedByTheirPlace() {
        unsealable(List.of(), null, "at least one request");
        unsealable(Collections.singletonList(null), 0, "a request must be an object");
        BatchRequest good = World.requests(World.ORDERS).get(0);
        unsealable(Arrays.asList(good, null), 1, "a request must be an object");
        JsonObject itself = body("private", new JsonPrimitive("unit words"));
        itself.add("body", itself);
        JsonElement deep = new JsonObject();
        for (int level = 0; level < 100_000; level++) { deep = body("a", deep); }
        for (JsonObject broken : List.of(body("n", new JsonPrimitive(Double.NaN)),
                body("n", new JsonPrimitive(Float.POSITIVE_INFINITY)), body("text", new JsonPrimitive("unit words \ud800")),
                body("\udc00", new JsonPrimitive(1)), itself, body("deep", deep))) {
            unsealable(List.of(BatchRequest.of("a", broken)), 0, "a request that is not JSON");
            unsealable(List.of(good, BatchRequest.of("a", broken), good), 1, "a request that is not JSON");
        }
        unsealable(List.of(BatchRequest.of("\ud800", new JsonObject())), 0, "a request that is not JSON");
    }

    /** The object around a body, with its custom id, is a level too, and so is an empty list or object. */
    @Test
    void aBodyWith999LevelsIsSealedAndOneWithMoreIsNot() throws Exception {
        List<BatchRequest> deepest = new ArrayList<>();
        for (JsonElement empty : List.of(new JsonObject(), new JsonArray())) {
            JsonObject body = body("a", empty);
            for (int level = 2; level < 999; level++) { body = body("a", body); }
            deepest.add(BatchRequest.of("a", body));
            unsealable(List.of(BatchRequest.of("a", body("a", body))), 0, "a request that is not JSON");
        }
        world.create(world.orders().requests(deepest));
        assertThat(string(world.held().requests.get(0))).endsWith("{}" + "}".repeat(999));
        assertThat(string(world.held().requests.get(1))).endsWith("[]" + "}".repeat(999));
    }

    @Test
    void aRequestIsWhatItWasWhenItWasMade() throws Exception {
        assertThatThrownBy(() -> BatchRequest.of(null, new JsonObject())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> BatchRequest.of("a", null)).isInstanceOf(NullPointerException.class);
        JsonObject body = body("say", new JsonPrimitive("before"));
        BatchRequest request = BatchRequest.of("", body);
        body.addProperty("say", "after");
        assertThat(request.getCustomId()).isEmpty();
        world.create(world.orders().requests(List.of(request)));
        assertThat(string(world.held().requests.get(0))).isEqualTo("{\"custom_id\":\"\",\"body\":{\"say\":\"before\"}}");
    }

    /** As many requests as are asked for, which are counted. */
    private static Iterable<BatchRequest> counted(AtomicInteger taken, int most, BatchRequest request) {
        return () -> new Iterator<BatchRequest>() {
            @Override
            public boolean hasNext() { return taken.get() < most; }

            @Override
            public BatchRequest next() {
                taken.incrementAndGet();
                return request;
            }
        };
    }

    @Test
    void moreThan50000RequestsAreRefusedAndNoMoreAreTaken() {
        AtomicInteger taken = new AtomicInteger();
        SealedFormatException error = nothingMade(SealedFormatException.class, "invalid_request", "more than 50000 requests",
                world.orders().requests(counted(taken, 60_000, BatchRequest.of("a", new JsonObject()))));
        assertThat(error.getIndex()).isNull();
        assertThat(taken).hasValue(50_001);
        assertThat(gateway.asked).isEmpty();
    }

    @Test
    void aBodyOver10MiBIsRefusedBeforeTheKeyIsAskedForWithTheNumberThatFits() {
        String text = "the sealed body would exceed the create's 10 MiB; the first ";
        BatchRequest large = BatchRequest.of("a", body("text", new JsonPrimitive("x".repeat(3 * 1024 * 1024))));
        BatchRequest larger = BatchRequest.of("a", body("text", new JsonPrimitive("x".repeat(11 * 1024 * 1024))));
        BatchRequest small = BatchRequest.of("a", new JsonObject());
        record Row(List<BatchRequest> requests, int fitting) {}
        for (Row row : List.of(new Row(List.of(large, large, large), 2), new Row(List.of(larger), 0),
                new Row(List.of(small, larger, small), 1))) {
            nothingMade(SealedFormatException.class, "create_too_large",
                    text + row.fitting + " of the " + row.requests.size() + " requests fit", world.orders().requests(row.requests));
        }
        assertThat(gateway.asked).isEmpty();
    }

    @Test
    void requestsThatTogetherAreTooLongAreOnlyCounted() throws Exception {
        JsonObject body = body("text", new JsonPrimitive("x".repeat(4 * 1024 * 1024)));
        RequestItem item = new RequestItem("a", body);
        RequestItem next = new RequestItem("b", body);
        JobCreator.Requests two = new JobCreator.Requests(List.of(item, next), true);
        assertThat(two.texts).containsExactly(item.text, next.text);
        assertThat(two.customIds).containsExactly("a", "b");
        JobCreator.Requests over = new JobCreator.Requests(Collections.nCopies(400, item), true);
        assertThat(over.texts).isEmpty();
        assertThat(over.customIds).isEmpty();
        assertThat(over.count()).isEqualTo(400);
        assertThat(over.sizes()).hasSize(400).containsOnly(item.text.length);
        assertThat(new JobCreator.Requests(List.of(item, next), false).customIds).isNull();
    }

    /** One byte less, and it goes. */
    @Test
    void theLargestCreateIsTaken() throws Exception {
        BatchRequest empty = BatchRequest.of("a", body("text", new JsonPrimitive("")));
        world.create(world.orders().requests(List.of(empty)));
        int room = (CreateBody.MAX_BYTES - world.sent(0).length) / 4 * 3;
        BatchRequest most = BatchRequest.of("a", body("text", new JsonPrimitive("x".repeat(room))));
        world.create(world.orders().requests(List.of(most)).jobFile(world.file("most.json")));
        assertThat(world.sent(1).length).isBetween(CreateBody.MAX_BYTES - 4, CreateBody.MAX_BYTES);
        BatchRequest over = BatchRequest.of("a", body("text", new JsonPrimitive("x".repeat(room + 4))));
        refused("create_too_large", "the first 0 of the 1 requests fit", "",
                () -> world.create(world.orders().requests(List.of(over)).jobFile(world.file("over.json"))));
        assertThat(gateway.bodies).hasSize(2);
    }

    @Test
    void aNewBatchHasTheFormOfOne() {
        BatchPool note = BatchPool.builder().maxPrice("1").finishWithin("1h").parameter("note", new JsonPrimitive("x")).build();
        nothingMade(SealedFormatException.class, "invalid_value", "", world.orders().endpoint("a\""));
        nothingMade(SealedFormatException.class, "invalid_value", "", world.orders().model(""));
        nothingMade(SealedFormatException.class, "invalid_fields", "", world.orders().pool(note));
        assertThat(gateway.asked).isEmpty();
    }

    @Test
    void theNamesOfANewBatchHaveTheirLimits() throws Exception {
        String endpoint = "/" + "e".repeat(255);
        String model = "m".repeat(1024);
        nothingMade(SealedFormatException.class, "invalid_value", "endpoint is longer than 256 bytes",
                world.orders().endpoint(endpoint + "e"));
        nothingMade(SealedFormatException.class, "invalid_value", "model is longer than 1024 bytes",
                world.orders().model(model + "m"));
        world.create(world.orders().endpoint(endpoint).model(model));
        assertThat(world.held().view.parsed.endpoint).isEqualTo(endpoint);
        assertThat(world.held().view.parsed.model).isEqualTo(model);
    }

    @Test
    void aBatchBelongsToTheKeyThatSendsIt() {
        for (String missing : new String[] {null, ""}) {
            gateway.apiKey = missing;
            nothingMade(SealedFormatException.class, "api_key_missing", "needs the API key it belongs to", world.orders());
        }
        for (String odd : List.of("unit caller", "unit-\u00e9", "unit-other\n")) {
            gateway.apiKey = odd;
            SealedFormatException error = nothingMade(SealedFormatException.class, "api_key_invalid", "", world.orders());
            assertThat(Refusals.shown(error)).doesNotContain(odd.strip());
        }
        assertThat(gateway.asked).isEmpty();
    }

    @Test
    void whatABatchNeedsIsAskedForWhenItIsBuilt() {
        for (Consumer<NewSealedBatch.Builder> without : List.<Consumer<NewSealedBatch.Builder>>of(
                batch -> batch.endpoint(null), batch -> batch.model(null), batch -> batch.requests(null),
                batch -> batch.jobFile(null))) {
            NewSealedBatch.Builder batch = world.orders();
            without.accept(batch);
            assertThatThrownBy(batch::build).isInstanceOf(IllegalStateException.class)
                    .hasMessage("endpoint, model, requests and jobFile are required");
        }
        assertThatThrownBy(() -> StoredSealedBatch.builder().build()).isInstanceOf(IllegalStateException.class)
                .hasMessage("jobFile is required");
        for (Duration odd : new Duration[] {null, Duration.ofMillis(-1)}) {
            assertThatThrownBy(() -> world.create(world.orders().timeout(odd))).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("timeout must be a length of time that is not negative");
            assertThatThrownBy(() -> world.batches().create(
                    StoredSealedBatch.builder().jobFile(world.file()).timeout(odd).build()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(world.names()).isEmpty();
        assertThat(gateway.asked).isEmpty();
    }

    // --- a result key of the caller's ------------------------------------------------------------------------------------

    /** A result key that the caller keeps, any part of which can be wrong. */
    private static final class Kept extends JobReadsTest.KeptElsewhere {
        String suite = Vectors.X25519;
        byte[] publicHalf = pair.publicHalf;
        String name = "unit hsm slot 1";

        @Override
        public String getSuite() { return suite; }

        @Override
        public byte[] getPublicKey() { return publicHalf; }

        @Override
        public String getName() { return name; }
    }

    @Test
    void theAnswersCanBeSealedToAKeyThatTheCallerKeeps() throws Exception {
        Kept kept = new Kept();
        SealedBatchJob job = world.create(world.orders().resultKey(kept));
        assertThat(world.stored().get("result_key")).hasToString("{\"suite\":\"" + Vectors.X25519 + "\",\"public_key\":\""
                + Bytes.base64(kept.publicHalf) + "\",\"external\":\"unit hsm slot 1\"}");
        assertThat(world.held().view.parsed.resultPublic).isEqualTo(kept.publicHalf);
        world.held().ended = true;
        assertThat(VectorJobs.all(job.results())).hasSize(3);
        // Without it the file alone opens nothing.
        refused("result_key_missing", () -> VectorJobs.all(world.batches().open(world.file()).results()));
        assertThat(VectorJobs.all(world.batches().open(world.file(), kept).results())).hasSize(3);
    }

    @Test
    void aResultKeyThatCannotBeUsedIsRefusedBeforeAnythingIsAsked() throws Exception {
        Kept hybrid = new Kept();
        hybrid.suite = Suite.XWING.wire;
        nothingMade(SealedBatchException.class, "xwing_unavailable", "", world.orders().resultKey(hybrid));
        Kept unnamed = new Kept();
        unnamed.suite = "unit words";
        nothingMade(SealedFormatException.class, "unknown_suite", "", world.orders().resultKey(unnamed));
        Kept low = new Kept();
        low.publicHalf = new byte[32];
        nothingMade(SealedFormatException.class, "public_key_unusable", "", world.orders().resultKey(low));
        Kept small = new Kept();
        small.publicHalf = Arrays.copyOf(small.publicHalf, 31);
        nothingMade(SealedFormatException.class, "public_key_unusable", "", world.orders().resultKey(small));
        for (Consumer<Kept> part : List.<Consumer<Kept>>of(key -> key.publicHalf = null, key -> key.name = null,
                key -> key.name = "")) {
            Kept incomplete = new Kept();
            part.accept(incomplete);
            assertThatThrownBy(() -> world.create(world.orders().resultKey(incomplete)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(world.names()).isEmpty();
        assertThat(gateway.asked).isEmpty();
    }

    // --- a call that is ended from outside ------------------------------------------------------------------------------

    /** The error of a call that was ended, which leaves the thread interrupted. */
    private static void ended(ThrowingCallable call) {
        Throwable thrown = catchThrowable(call);
        assertThat(Thread.interrupted()).isTrue();
        assertThat(thrown).isInstanceOf(InternalException.class).hasMessage("TrustedRouter request cancelled");
        assertThat(((InternalException) thrown).getStatusCode()).isEqualTo(499);
    }

    @Test
    void aCreateThatIsGivenUpKeepsItsFilesAndSendsNoMore() {
        for (Duration timeout : List.of(Duration.ofMinutes(5), Duration.ZERO)) {
            gateway.createAnswers.add((body, view) -> {
                Thread.currentThread().interrupt();
                return Reply.none("SocketException");
            });
            String name = timeout + ".json";
            ended(() -> world.create(world.orders().jobFile(world.file(name)).timeout(timeout)));
            assertThat(world.stored(name).get("state").getAsString()).isEqualTo("sealed");
            assertThat(world.body(name)).exists();
        }
        assertThat(gateway.asked).containsExactly(KEY, CREATE, KEY, CREATE);
        assertThat(world.time.pauses).isEmpty();
    }

    @Test
    void aCallThatWasEndedBeforeItBeganTakesNothingOfTheCallers() throws Exception {
        AtomicInteger taken = new AtomicInteger();
        BatchRequest request = World.requests(World.ORDERS).get(0);
        NewSealedBatch batch = world.orders().requests(counted(taken, 3, request)).build();
        Thread.currentThread().interrupt();
        ended(() -> world.batches().create(batch));
        assertThat(taken).hasValue(0);
        assertThat(world.names()).isEmpty();
        assertThat(gateway.asked).isEmpty();
        SealedBatchJob job = world.batches().create(batch); // which can still be sealed
        assertThat(taken).hasValue(3);
        // The name is taken now, by a job that is accepted.
        for (ThrowingCallable call : List.<ThrowingCallable>of(world::create, world::again, job::refresh, job::results,
                () -> job.await(Duration.ZERO))) {
            Thread.currentThread().interrupt();
            ended(call);
        }
        assertThat(gateway.asked).hasSize(2);
    }

    @Test
    void anInterruptWhileTheLibraryIsLookedForLeavesTheRequestsUntouched() {
        world.checker = new Around() {
            @Override
            public void ready() { Thread.currentThread().interrupt(); }
        };
        ended(() -> world.create(world.orders().requests(() -> { throw new AssertionError("they were asked for"); })));
        assertThat(world.names()).isEmpty();
        assertThat(gateway.asked).isEmpty();
    }

    /**
     * Requests without an end, of which the third one takes until the call has been ended by {@code ending}. Nobody is to
     * look at it any more then, not even when it is null.
     */
    static Iterable<BatchRequest> endedAtTheThird(AtomicInteger taken, Runnable ending, BatchRequest third) {
        BatchRequest request = World.requests(World.ORDERS).get(0);
        return () -> new Iterator<BatchRequest>() {
            @Override
            public boolean hasNext() { return taken.get() < 1000; }

            @Override
            public BatchRequest next() {
                if (taken.incrementAndGet() != 3) { return request; }
                ending.run();
                return third;
            }
        };
    }

    /** The requests of a queue, which waits before it says whether there is another one. */
    static Iterable<BatchRequest> queued(Queue<BatchRequest> queue, Runnable waiting) {
        return () -> new Iterator<BatchRequest>() {
            @Override
            public boolean hasNext() {
                waiting.run();
                return !queue.isEmpty();
            }

            @Override
            public BatchRequest next() { return queue.remove(); }
        };
    }

    /** The three orders in a queue. */
    static Queue<BatchRequest> queue() { return new ConcurrentLinkedQueue<>(World.requests(World.ORDERS)); }

    @Test
    void aCallThatIsEndedWhileItWaitsForARequestLeavesItInItsQueue() {
        Queue<BatchRequest> queue = queue();
        ended(() -> world.create(world.orders().requests(queued(queue, () -> Thread.currentThread().interrupt()))));
        // Already when the caller is asked for the iterator, it can wait.
        ended(() -> world.create(world.orders().requests(() -> {
            Thread.currentThread().interrupt();
            return queued(queue, () -> { throw new AssertionError("it was asked for more"); }).iterator();
        })));
        assertThat(queue).hasSize(3);
        assertThat(world.names()).isEmpty();
        assertThat(gateway.asked).isEmpty();
    }

    @Test
    void aCallThatIsEndedWhileItsRequestsAreReadTakesNoMoreOfThem() {
        AtomicInteger taken = new AtomicInteger();
        ended(() -> world.create(world.orders()
                .requests(endedAtTheThird(taken, () -> Thread.currentThread().interrupt(), null))));
        assertThat(taken).hasValue(3);
        assertThat(world.names()).isEmpty();
        assertThat(gateway.asked).isEmpty();
    }

    @Test
    void anInterruptBeforeTheKeyIsDecidedOnLeavesNoFile() {
        gateway.keyAnswers.add((body, view) -> {
            Thread.currentThread().interrupt();
            return Reply.answer(200, null, gateway.epoch.answer());
        });
        ended(world::create);
        assertThat(world.names()).isEmpty();
        assertThat(gateway.asked).containsExactly(KEY);
    }

    // --- a batch that replaces another ----------------------------------------------------------------------------------

    private static final String SECOND = "second.sealed.json";

    @Test
    void aBatchSealedAgainNamesTheOneItReplaces() throws Exception {
        World.Given first = world.sealed();
        SealedBatchJob job = world.create(world.orders().jobFile(world.file(SECOND)).replaces(world.file()));
        JsonObject replaces = world.stored(SECOND).getAsJsonObject("replaces");
        assertThat(replaces.keySet()).containsExactly("batch_id", "header", "enc", "epoch", "job_file");
        assertThat(replaces.get("batch_id").getAsString()).isEqualTo(first.job().getId()).isNotEqualTo(job.getId());
        assertThat(replaces.get("job_file").getAsString()).isEqualTo(world.file().toString());
        assertThat(string(read(world.file(SECOND))))
                .doesNotContain(world.stored().getAsJsonObject("result_key").get("private_seed").getAsString());
        assertThat(gateway.jobs).hasSize(2);
        // The first one's files stay as they are, and each read of the second looks for the first one too.
        assertThat(world.stored().get("state").getAsString()).isEqualTo("sealed");
        assertThat(world.body()).exists();
        assertThat(job.refresh().getReplaced().isAccepted()).isTrue();
    }

    @Test
    void onlyAJobThatIsNotKnownToBeAcceptedCanBeReplaced() throws Exception {
        world.accepted();
        SealedJobFileException error = (SealedJobFileException) refused("already_accepted", "both batches may then be charged", "",
                () -> world.create(world.orders().jobFile(world.file(SECOND)).replaces(world.file())));
        assertThat(error.getPath()).isEqualTo(world.file().toString());
        refused("job_file_missing",
                () -> world.create(world.orders().jobFile(world.file(SECOND)).replaces(world.file("none.json"))));
        assertThat(gateway.asked).isEmpty();
        assertThat(world.names()).containsExactly("orders.sealed.json");
    }

    @Test
    void aJobThatIsAcceptedWhileItsReplacementIsPreparedIsNotReplaced() throws Exception {
        World.Given first = world.sealed();
        gateway.keyAnswers.add((body, view) -> {
            first.job().refresh();
            return Reply.answer(200, null, gateway.epoch.answer());
        });
        refused("already_accepted",
                () -> world.create(world.orders().jobFile(world.file(SECOND)).replaces(world.file())));
        assertThat(world.names()).containsExactly("orders.sealed.json");
        assertThat(gateway.asked).doesNotContain(CREATE);
    }

    @Test
    void aJobWhoseFileHoldsAnotherBatchWhileItsReplacementIsPreparedIsNotReplaced() throws Exception {
        world.sealed();
        gateway.keyAnswers.add((body, view) -> {
            world.sealed();
            return Reply.answer(200, null, gateway.epoch.answer());
        });
        SealedJobFileException error = (SealedJobFileException) refused("job_file_changed", "never published or sent", "",
                () -> world.create(world.orders().jobFile(world.file(SECOND)).replaces(world.file())));
        assertThat(error.getPath()).isEqualTo(world.file().toString());
        assertThat(world.names()).containsExactly("orders.sealed.body", "orders.sealed.json");
        assertThat(gateway.asked).doesNotContain(CREATE);
    }
}
