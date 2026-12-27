package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.createEnded;
import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.Refusals.uncertain;
import static com.trustedrouter.internal.batches.StandInGateway.CREATE;
import static com.trustedrouter.internal.batches.StandInGateway.KEY;
import static com.trustedrouter.internal.batches.StandInGateway.always;
import static com.trustedrouter.internal.batches.StandInGateway.batch;
import static com.trustedrouter.internal.batches.StandInGateway.error;
import static com.trustedrouter.internal.batches.StandInGateway.lost;
import static com.trustedrouter.internal.batches.StandInGateway.refuse;
import static com.trustedrouter.internal.batches.StandInGateway.reply;
import static com.trustedrouter.internal.batches.StandInGateway.running;
import static com.trustedrouter.internal.batches.StandInGateway.seal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.BatchRequest;
import com.trustedrouter.batches.Batches.ExternalResultKey;
import com.trustedrouter.batches.NewSealedBatch;
import com.trustedrouter.batches.SealedBatchJob;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedBatchesNotTakenException;
import com.trustedrouter.batches.SealedCreateException;
import com.trustedrouter.batches.SealedCreateException.Outcome;
import com.trustedrouter.batches.SealedCreateRefusedException;
import com.trustedrouter.batches.SealedCreateUncertainException;
import com.trustedrouter.batches.SealedJobFileException;
import com.trustedrouter.batches.SealedRequestRejectedException;
import com.trustedrouter.batches.StoredSealedBatch;
import com.trustedrouter.errors.InternalException;
import com.trustedrouter.internal.SingleSender.Reply;
import com.trustedrouter.internal.batches.StandInGateway.Limit;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * What each answer to a create leads to: the same bytes once more, a signed end, or an error that says how things
 * stand. Never a second sealing.
 */
class CreateAnswersTest {
    private static final Holder.Signer OTHER = new Holder.Signer();
    @TempDir
    Path folder;
    private World world;
    private StandInGateway gateway;

    @BeforeEach
    void begin() throws IOException {
        world = new World(folder);
        gateway = world.gateway;
    }

    /** Both files are there, and the job file says that the outcome is not known. */
    private void stays(String state) throws IOException {
        assertThat(world.stored().get("state").getAsString()).isEqualTo(state);
        assertThat(Files.readAllBytes(world.body())).isEqualTo(world.sent(0));
        assertThat(world.names()).containsExactly("orders.sealed.body", "orders.sealed.json");
    }

    /** The gateway got the same bytes each time. */
    private void sameBytes(int times) {
        assertThat(gateway.bodies).hasSize(times).allSatisfy(sent -> assertThat(sent).isEqualTo(world.sent(0)));
    }

    private String read(StandInGateway.Job job) { return "GET /api/beta/batches/" + job.view.batchId; }

    // --- a create whose outcome is not known ----------------------------------------------------------------------------

    /** An answer that settles nothing, and what the error says when it was the last one. */
    private record Unsettled(String name, BiFunction<StandInGateway, byte[], Reply> answer, String reason, int status, String text) {}

    private static Unsettled unsettled(String name, Reply answer, String reason, int status, String text) {
        return new Unsettled(name, (gateway, body) -> answer, reason, status, text);
    }

    private static List<Unsettled> unsettled() {
        JsonObject long409 = error("batch_id_conflict");
        long409.getAsJsonObject("error").addProperty("note", "x".repeat(4096));
        return List.of(
                unsettled("no answer", Reply.none("SocketException"), "no_answer", 0, "no answer (SocketException), and"),
                unsettled("a 500", refuse(500, "unit words"), "unknown_code", 500,
                        "500 with a code that this library does not name"),
                unsettled("a 502 without a body", reply(502, ""), "502", 502, "last answer was 502, and"),
                unsettled("a 503 with a code", refuse(503, "sealing_key_unavailable"), "sealing_key_unavailable", 503,
                        "503 sealing_key_unavailable, and"),
                unsettled("a 429", refuse(429, "bad_request"), "bad_request", 429, "429 bad_request, and"),
                unsettled("a 409 of an instance without the key", refuse(409, "sealing_key_unknown"), "sealing_key_unknown", 409,
                        "409 sealing_key_unknown, and"),
                unsettled("a 409 without a code", reply(409, "{}"), "conflict", 409, "last answer was 409, and"),
                // Whatever it says, it says too much to be a conflict that the client may believe.
                unsettled("a 409 that is too long to be read", reply(409, long409), "conflict", 409, "409 batch_id_conflict, and"),
                new Unsettled("a receipt of another key", (gateway, body) -> {
                    StandInGateway.Job job = gateway.open(body);
                    JsonObject answer = batch(job, "validating");
                    answer.add("seal", seal(job, OTHER));
                    return reply(202, answer);
                }, "receipt_unverified", 202, "a 202 without a receipt that verifies (receipt_signature), and"),
                new Unsettled("a 200 without a receipt", (gateway, body) -> reply(200, batch(gateway.open(body), "in_progress")),
                        "receipt_unverified", 200, "a 200 without a receipt that verifies ("),
                new Unsettled("a refusal of another key",
                        (gateway, body) -> StandInGateway.refusal(gateway.open(body), OTHER, Holder.AS_IT_IS),
                        "refusal_unverified", 409, "without a refusal that verifies (refusal_signature), and"),
                unsettled("a refusal without a signature", refuse(409, "sealing_key_expired"), "refusal_unverified", 409,
                        "409 sealing_key_expired without a refusal that verifies ("));
    }

    private World anotherWorld(int number) throws IOException {
        world = new World(Files.createDirectory(folder.resolve("world" + number)));
        gateway = world.gateway;
        return world;
    }

    @Test
    void afterAnAnswerThatSettlesNothingTheSameBytesAreSentAgain() throws Exception {
        int number = 0;
        for (Unsettled row : unsettled()) {
            anotherWorld(number++);
            gateway.createAnswers.add((body, view) -> row.answer.apply(gateway, body));
            assertThat(world.create().getState()).as(row.name).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(gateway.asked).as(row.name).containsExactly(KEY, CREATE, CREATE);
            sameBytes(2);
            assertThat(world.time.pauses).as(row.name).containsExactly(1000L);
            assertThat(gateway.jobs).as(row.name).hasSize(1);
        }
        assertThat(number).isEqualTo(12);
    }

    @Test
    void aCreateThatEndsWithSuchAnAnswerMayExistAndBothFilesStay() throws Exception {
        int number = 0;
        for (Unsettled row : unsettled()) {
            anotherWorld(number++);
            gateway.createAnswers.add((body, view) -> row.answer.apply(gateway, body));
            SealedCreateException error = uncertain(world, row.reason, row.status, row.text,
                    () -> world.create(world.orders().timeout(Duration.ZERO)));
            assertThat(error.getMessage()).as(row.name)
                    .startsWith("the outcome of the create is not known: the last answer was ")
                    .endsWith(", and no further attempt fits in the time allowed. The batch may exist and may be running. The job "
                            + "file is kept as it is with the stored body: create it again from the job file (the same bytes), "
                            + "refresh it, or seal the requests again with `replaces` (then a second batch may run and be charged "
                            + "beside the first).");
            assertThat(error.getParam()).isNull();
            stays("sealed");
            assertThat(gateway.asked).as(row.name).containsExactly(KEY, CREATE);
            assertThat(world.time.pauses).isEmpty();
        }
    }

    @Test
    void anAnswerLostAfterTheBatchWasStoredIsSettledByTheSameBytes() throws Exception {
        gateway.createAnswers.add((body, view) -> {
            gateway.open(body);
            return Reply.none("SocketTimeoutException");
        });
        world.create();
        assertThat(gateway.jobs).hasSize(1);
        sameBytes(2);
    }

    // --- its time ---------------------------------------------------------------------------------------------------------

    private void lostTimes(int times) {
        for (int count = 0; count < times; count++) { gateway.createAnswers.add(lost()); }
    }

    @Test
    void aPauseDoublesUpTo30SecondsAndNoneIsMadeThatWouldEndAfterTheTimeAllowed() {
        lostTimes(20);
        uncertain(world, "no_answer", 0, "", () -> world.create(world.orders().timeout(Duration.ofSeconds(100))));
        assertThat(world.time.pauses).containsExactly(1000L, 2000L, 4000L, 8000L, 16_000L, 30_000L, 30_000L);
        assertThat(gateway.asked).hasSize(1 + 8);
        sameBytes(8);
    }

    @Test
    void aCreateGoesOnFor300SecondsUnlessATimeIsGiven() {
        lostTimes(40);
        long began = world.time.now;
        uncertain(world, "no_answer", 0, "", world::create);
        assertThat(world.time.now - began).isBetween(270_001L, 300_000L);
        began = world.time.now;
        uncertain(world, "no_answer", 0, "", world::again);
        assertThat(world.time.now - began).isBetween(270_001L, 300_000L);
    }

    @Test
    void aPauseThatEndsLateMakesNoFurtherAttempt() {
        world.time.late = 60_000;
        lostTimes(1);
        uncertain(world, "no_answer", 0, "", () -> world.create(world.orders().timeout(Duration.ofSeconds(30))));
        assertThat(gateway.asked).containsExactly(KEY, CREATE);
        assertThat(world.time.pauses).containsExactly(1000L);
    }

    private static Reply hinted(int status, String code, double retryAfter) {
        return reply(status, error(code), retryAfter);
    }

    @ParameterizedTest
    @CsvSource({"429, 7, 7000", "500, 7, 7000", "503, 7, 7000", "429, 0, 1000", "500, 0, 1000", "503, 0, 1000"})
    void theServersHintIsAFloorUnderThePause(int status, double hint, long pause) throws Exception {
        gateway.createAnswers.add(always(hinted(status, "unit", hint)));
        world.create();
        assertThat(world.time.pauses).containsExactly(pause);
    }

    /** Only a 429 and a 5xx say when to ask again. */
    @Test
    void aHintOnAnyOtherAnswerMovesNothing() throws Exception {
        gateway.createAnswers.add(always(hinted(409, "sealing_key_unknown", 5)));
        gateway.createAnswers.add((body, view) -> reply(202, batch(gateway.open(body), "validating"), 5));
        SealedBatchJob job = world.create(world.orders().timeout(Duration.ofSeconds(4)));
        assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(world.time.pauses).containsExactly(1000L, 2000L);
    }

    @Test
    void aHintThatGoesBeyondTheTimeAllowedEndsTheCallWithoutAPause() {
        gateway.createAnswers.add(always(hinted(503, "sealing_key_unavailable", 1e300)));
        world.time.now = -5_000_000;
        uncertain(world, "sealing_key_unavailable", 503, "", world::create);
        assertThat(world.time.pauses).isEmpty();
        assertThat(gateway.asked).containsExactly(KEY, CREATE);
    }

    @Test
    void theTimeOfACreateCountsFromItsFirstSend() throws Exception {
        gateway.keyAnswers.add((body, view) -> {
            world.time.now += 500_000;
            return Reply.answer(200, null, gateway.epoch.answer());
        });
        lostTimes(1);
        world.create(world.orders().timeout(Duration.ofSeconds(1)));
        assertThat(gateway.asked).containsExactly(KEY, CREATE, CREATE);
    }

    // --- a create that is refused -----------------------------------------------------------------------------------------

    private void refusesOnce() {
        gateway.createAnswers.add((body, view) -> gateway.refusal(body, Holder.AS_IT_IS));
    }

    /** Its file is read again as well when the body has as many bytes as a create can have. */
    @Test
    void theLargestBodyCanBeSentAgain() throws Exception {
        BatchRequest none = BatchRequest.of("a", Vectors.parse("{\"text\":\"\"}"));
        world.create(world.orders().requests(List.of(none)));
        // The base64 of a request grows by four bytes at a time, and the name of the model by one.
        int left = CreateBody.MAX_BYTES - world.sent(0).length;
        BatchRequest most = BatchRequest.of("a", Vectors.parse("{\"text\":\"" + "x".repeat(left / 4 * 3) + "\"}"));
        anotherWorld(1);
        refusesOnce();
        gateway.readAnswers.add(always(refuse(404, "not_found")));
        createEnded(world, Outcome.REFUSED, "sealing_key_expired", 409, "",
                () -> world.create(world.orders().model(World.MODEL + "x".repeat(left % 4)).requests(List.of(most))));
        assertThat(world.sent(0)).hasSize(CreateBody.MAX_BYTES);
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        sameBytes(2);
    }

    @Test
    void aSignedRefusalEndsTheCreateWhenNothingSignedIsFoundByTheId() throws Exception {
        refusesOnce();
        gateway.readAnswers.add(always(refuse(404, "not_found")));
        SealedCreateException error = createEnded(world, Outcome.REFUSED, "sealing_key_expired", 409,
                "refused the batch, under its signature (seal_window_closed)", world::create);
        assertThat(error).isInstanceOf(SealedCreateRefusedException.class).hasMessageContaining("may exist all the same");
        assertThat(((SealedCreateRefusedException) error).getRefusalReason()).isEqualTo("seal_window_closed");
        assertThat(gateway.asked).containsExactly(KEY, CREATE, read(world.held()));
        stays("refused");
        JsonObject stored = world.stored();
        assertThat(stored.has("refusal")).isTrue();
        assertThat(stored.has("receipt")).isFalse();
        assertThat(world.batches().open(world.file()).getState()).isEqualTo(SealedBatchState.REFUSED);
        // The same bytes can still go, on the caller's word.
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        sameBytes(2);
        assertThat(world.stored().has("refusal")).isFalse();
    }

    private JsonObject oneSignedAnswer(StandInGateway.Job job) {
        JsonObject answer = batch(job, "in_progress");
        JsonArray results = new JsonArray();
        results.add(new JsonObject());
        results.add(gateway.answerOf(job, 1));
        answer.add("results", results);
        return answer;
    }

    private JsonObject summaryAlone(StandInGateway.Job job) {
        JsonObject answer = batch(job, "completed");
        answer.add("final", gateway.summaryOf(job));
        return answer;
    }

    @Test
    void whatTheEpochSignedAndAReadFindsIsAnAcceptanceAfterARefusal() throws Exception {
        List<BiFunction<CreateAnswersTest, StandInGateway.Job, JsonObject>> found = List.of(
                (test, job) -> running(job), CreateAnswersTest::summaryAlone, CreateAnswersTest::oneSignedAnswer);
        for (int row = 0; row < found.size(); row++) {
            anotherWorld(row);
            var answer = found.get(row);
            refusesOnce();
            gateway.readAnswers.add((body, view) -> reply(200, answer.apply(this, world.held())));
            assertThat(world.create().getState()).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(world.stored().has("refusal")).isFalse();
            assertThat(world.stored().has("receipt")).isEqualTo(row == 0);
            assertThat(world.names()).containsExactly("orders.sealed.json");
        }
    }

    private JsonObject byAnother(StandInGateway.Job job) {
        JsonObject answer = StandInGateway.finished(job, gateway.summaryOf(job, OTHER, Holder.AS_IT_IS), new JsonArray());
        answer.add("seal", seal(job, OTHER));
        answer.getAsJsonArray("results").add(StandInGateway.answerOf(job, 0, OTHER, "", StandInGateway.plaintext(job, 0),
                job.view.parsed.resultPublic));
        return answer;
    }

    private JsonObject notSealed(StandInGateway.Job job) {
        JsonObject answer = gateway.finished(job);
        answer.add("seal", seal(job));
        answer.addProperty("sealed", false);
        return answer;
    }

    private static JsonObject ofAnotherBatch(StandInGateway.Job job) {
        JsonObject answer = running(job);
        answer.addProperty("id", "batch_" + "0".repeat(32));
        return answer;
    }

    @Test
    void whatNothingSignsProvesNothingAfterARefusal() throws Exception {
        List<BiFunction<CreateAnswersTest, StandInGateway.Job, Reply>> found = List.of(
                (test, job) -> reply(200, test.byAnother(job)), (test, job) -> reply(200, test.notSealed(job)),
                (test, job) -> reply(200, ofAnotherBatch(job)), (test, job) -> reply(200, "[]"),
                (test, job) -> reply(500, running(job)), (test, job) -> Reply.none("SocketException"));
        for (int row = 0; row < found.size(); row++) {
            anotherWorld(row);
            var answer = found.get(row);
            refusesOnce();
            gateway.readAnswers.add((body, view) -> answer.apply(this, world.held()));
            createEnded(world, Outcome.REFUSED, "sealing_key_expired", 409, "", world::create);
            stays("refused");
        }
    }

    /** Over a limit nobody looks at it, so it is not known that nothing signed was found. Nothing is written then. */
    @Test
    void aReadAfterARefusalThatIsTooLargeLeavesTheOutcomeOpen() throws Exception {
        int number = 0;
        for (Limit limit : Limit.values()) {
            for (boolean over : new boolean[] {false, true}) {
                anotherWorld(number++);
                refusesOnce();
                gateway.readAnswers.add((body, view) -> gateway.atLimit(limit, over, gateway.finished(world.held())));
                if (!over) {
                    assertThat(world.create().getState()).as(limit.name()).isEqualTo(SealedBatchState.ACCEPTED);
                    continue;
                }
                uncertain(world, "too_large", 200, "an instance that holds the sealing key refused the batch, under its "
                        + "signature (seal_window_closed). The batch may exist and may have run: " + CreateErrors.TOO_LARGE
                        + " When its requests are sealed again with `replaces`, a second batch may run and be charged beside "
                        + "it.", world::create);
                stays("sealed");
                assertThat(world.stored().has("refusal")).isFalse();
                assertThat(gateway.asked).containsExactly(KEY, CREATE, read(world.held()));
            }
        }
    }

    /** What the limits are, and that more memory is not always the way out. */
    @Test
    void anAnswerThatIsTooLargeIsToldWithTheLimitsAndWhatHelps() {
        assertThat(CreateErrors.TOO_LARGE).isEqualTo("the gateway's answer to a read of it by its id is over a limit of this "
                + "library, so nothing in it was looked at. It may be as large as an eighth of the memory that this Java "
                + "process may use, up to 2 GiB, and have 1,000,000 values in 1,000 nested levels that take a quarter of that "
                + "memory at most. More memory (-Xmx) raises the size, up to 2 GiB with 16 GiB of memory, and what the values "
                + "may take: refresh() the job then. Where large answers are expected, make smaller batches.");
        assertThat(List.of(StrictJson.MAX_VALUES, StrictJson.MAX_DEPTH)).containsExactly(1_000_000, 1_000);
    }

    // --- a request that is not valid -------------------------------------------------------------------------------------

    private static final String DETAIL = "{\"index\":1,\"rule\":\"unit_rule\",\"message\":\"messages must not be empty\"}";

    @Test
    void aRequestThatIsNotValidIsNamedByTheDetailThatTheGatewaySealed() throws Exception {
        gateway.createAnswers.add((body, view) -> {
            StandInGateway.Job job = gateway.open(body);
            return StandInGateway.detail(job, DETAIL, job.by, Holder.AS_IT_IS);
        });
        SealedCreateException error = createEnded(world, Outcome.REJECTED, "sealed_request_rejected", 400, "", world::create);
        assertThat(error).hasMessage("request 1 is not valid (unit_rule): messages must not be empty")
                .isInstanceOfSatisfying(SealedRequestRejectedException.class, rejected -> {
                    assertThat(rejected.getIndex()).isEqualTo(1);
                    assertThat(rejected.getRule()).isEqualTo("unit_rule");
                    assertThat(rejected.getDetailMessage()).isEqualTo("messages must not be empty");
                });
        stays("sealed");
        assertThat(gateway.asked).containsExactly(KEY, CREATE);
    }

    @Test
    void aDetailThatCannotBeCheckedIsNotShown() throws Exception {
        record Row(String why, BiFunction<StandInGateway, byte[], Reply> answer) {}
        int number = 0;
        for (Row row : List.of(
                new Row("(detail_signature)", (gateway, body) ->
                        StandInGateway.detail(gateway.open(body), DETAIL, OTHER, Holder.AS_IT_IS)),
                new Row("(", (gateway, body) -> {
                    StandInGateway.Job job = gateway.open(body);
                    return StandInGateway.detail(job, "{}", job.by, Holder.AS_IT_IS);
                }),
                new Row("(", (gateway, body) -> refuse(400, "sealed_request_rejected")))) {
            anotherWorld(number++);
            gateway.createAnswers.add((body, view) -> row.answer.apply(gateway, body));
            SealedCreateException error = createEnded(world, Outcome.UNCHECKED, "detail_unverified", 400,
                    "its answer could not be checked " + row.why, world::create);
            assertThat(error.getMessage()).doesNotContain("messages must not be empty", "unit_rule");
            stays("sealed");
        }
    }

    /** For one that is not signed as the batch's own would be, a key store elsewhere sees no request at all. */
    @Test
    void aResultKeyThatIsKeptElsewhereIsAskedOnceForADetailThatIsGenuine() throws Exception {
        for (boolean genuine : new boolean[] {true, false}) {
            anotherWorld(genuine ? 1 : 0);
            JobReadsTest.KeptElsewhere key = new JobReadsTest.KeptElsewhere();
            gateway.createAnswers.add((body, view) -> {
                StandInGateway.Job job = gateway.open(body);
                return StandInGateway.detail(job, DETAIL, genuine ? job.by : OTHER, Holder.AS_IT_IS);
            });
            createEnded(world, genuine ? Outcome.REJECTED : Outcome.UNCHECKED,
                    genuine ? "sealed_request_rejected" : "detail_unverified", 400, "",
                    () -> world.create(world.orders().resultKey(key)));
            assertThat(key.asked).isEqualTo(genuine ? 1 : 0);
        }
    }

    /** The call ends while the caller's own key is asked, whatever that key does about it. */
    @Test
    void anInterruptEndsTheWaitForAResultKeyThatIsKeptElsewhere() throws Exception {
        int number = 0;
        for (String gives : List.of("a failure", "another secret", "the secret")) {
            anotherWorld(number++);
            ExternalResultKey key = new JobReadsTest.KeptElsewhere() {
                @Override
                public byte[] decapsulate(byte[] enc) throws IOException {
                    Thread.currentThread().interrupt();
                    if (gives.equals("a failure")) { throw new IOException("unit: the key store gave up"); }
                    return gives.equals("another secret") ? new byte[32] : super.decapsulate(enc);
                }
            };
            gateway.createAnswers.add((body, view) -> {
                StandInGateway.Job job = gateway.open(body);
                return StandInGateway.detail(job, DETAIL, job.by, Holder.AS_IT_IS);
            });
            Throwable thrown = catchThrowable(() -> world.create(world.orders().resultKey(key)));
            assertThat(Thread.interrupted()).isTrue();
            assertThat(thrown).as(gives).isInstanceOf(InternalException.class).hasMessage("TrustedRouter request cancelled");
            stays("sealed");
        }
    }

    @Test
    void whatTheCallersOwnKeyThrowsAtADetailGoesOutAsItIs() throws Exception {
        int number = 0;
        for (Exception own : JobReadsTest.FailsOnce.OWN) {
            anotherWorld(number++);
            gateway.createAnswers.add((body, view) -> {
                StandInGateway.Job job = gateway.open(body);
                return StandInGateway.detail(job, DETAIL, job.by, Holder.AS_IT_IS);
            });
            ExternalResultKey key = new JobReadsTest.FailsOnce(own);
            assertThat(catchThrowable(() -> world.create(world.orders().resultKey(key)))).isSameAs(own);
            stays("sealed");
        }
    }

    @Test
    void aDetailThatTheCallersOwnKeyDoesNotOpenShowsNothingOfWhatThatKeyGave() throws Exception {
        byte[] shared = Vectors.utf8("unit: a secret of the key's own!");
        gateway.createAnswers.add((body, view) -> {
            StandInGateway.Job job = gateway.open(body);
            return StandInGateway.detail(job, DETAIL, job.by, Holder.AS_IT_IS);
        });
        SealedCreateException error = createEnded(world, Outcome.UNCHECKED, "detail_unverified", 400, "(detail_open)",
                () -> world.create(world.orders().resultKey(new JobReadsTest.KeptElsewhere() {
                    @Override
                    public byte[] decapsulate(byte[] enc) { return shared.clone(); }
                })));
        JobReadsTest.showsNothingOf(shared, error);
        stays("sealed");
    }

    // --- the gateway says no ---------------------------------------------------------------------------------------------

    private static final String NO_USE = "sending the same body again would not help, and the library does not seal again by "
            + "itself.";
    private static final String LATER = "sending the same body again now would not help, and the library does not seal again by "
            + "itself. The job file and the stored body are kept: once that is put right, create(jobFile) sends the same bytes "
            + "again. The answer is not signed, so it proves nothing about the batch.";

    @Test
    void aBatchThatIsGoneIsSaidToBeAndWhatIsLostIsNotForLater() throws Exception {
        gateway.createAnswers.add(always(refuse(410, "batch_deleted")));
        createEnded(world, Outcome.GONE, "batch_deleted", 410, NO_USE, world::create);
        anotherWorld(1);
        gateway.createAnswers.add(always(refuse(404, "batch_deleted")));
        createEnded(world, Outcome.STOPPED, "batch_deleted", 404, NO_USE, world::create);
        anotherWorld(2);
        gateway.createAnswers.add(always(refuse(404, "not_found")));
        createEnded(world, Outcome.STOPPED, "not_found", 404, LATER, world::create);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
        "400, sealed_request_invalid,  STOPPED, NO_USE, sealed_request_invalid",
        "400, sealed_pool_unavailable, STOPPED, NO_USE, sealed_pool_unavailable",
        "400, bad_request,             STOPPED, NO_USE, bad_request",
        "400, -,                       STOPPED, NO_USE, bad_request",
        "401, invalid_api_key,         STOPPED, LATER,  invalid_api_key",
        "403, sealed_model_unavailable, STOPPED, LATER, sealed_model_unavailable",
        "404, not_found,               STOPPED, LATER,  not_found",
        "413, batch_too_large,         STOPPED, LATER,  batch_too_large",
        "404, batch_deleted,           STOPPED, NO_USE, batch_deleted",
        "402, -,                       STOPPED, NO_USE, 402",
        "409, batch_id_conflict,       STOPPED, NO_USE, batch_id_conflict",
        "307, -,                       STOPPED, NO_USE, 307",
        "410, batch_deleted,           GONE,    NO_USE, batch_deleted",
        "410, sealing_key_lost,        GONE,    contact support with the batch ID, sealing_key_lost",
        "410, batch_expired,           GONE,    The 28-day read window from endedAt has closed, batch_expired",
        "410, -,                       GONE,    NO_USE, gone",
        "418, unit words,              STOPPED, 418 with a code that this library does not name, unknown_code",
    })
    void aCreateStopsAt(int status, String code, Outcome outcome, String text, String reason) throws Exception {
        gateway.createAnswers.add(always(code == null ? reply(status, "") : refuse(status, code)));
        String said = text.equals("NO_USE") ? NO_USE : text.equals("LATER") ? LATER : text;
        SealedCreateException error = createEnded(world, outcome, reason, status, said, world::create);
        assertThat(error.getMessage()).startsWith("the gateway said no (" + status)
                .endsWith("The answer is not signed, so it proves nothing about the batch.");
        assertThat(error.getParam()).isNull();
        assertThat(gateway.asked).containsExactly(KEY, CREATE);
        stays("sealed");
    }

    @ParameterizedTest
    @CsvSource({"400, sealed_request_invalid, 16438, too_large", "409, batch_id_conflict, 4096, conflict",
            "401, invalid_api_key, 65536, 401"})
    void aRefusalIsReadForItsCodeUpToItsLimit(int status, String code, int most, String withoutIt) throws Exception {
        byte[] answer = Holder.json(error(code));
        assertThat(CreateAnswer.of(Reply.answer(status, null, Vectors.filled(answer, most)), null).reason()).isEqualTo(code);
        assertThat(CreateAnswer.of(Reply.answer(status, null, Vectors.filled(answer, most + 1)), null).reason())
                .isEqualTo(withoutIt);
    }

    @Test
    void a400OverItsLimitIsNotReadForACode() throws Exception {
        JsonObject answer = error("sealed_request_invalid");
        answer.getAsJsonObject("error").addProperty("note", "x".repeat(16_438));
        gateway.createAnswers.add(always(reply(400, answer)));
        createEnded(world, Outcome.STOPPED, "too_large", 400, "400 with an answer over 16438 bytes", world::create);
        stays("sealed");
    }

    /** What an instance answers that has no sealed batches: the seal block is an unknown field to it. */
    private static StandInGateway.Answer unknownSeal() {
        return always(reply(400, "{\"error\":{\"code\":\"bad_request\",\"message\":\"unknown field \\\"seal\\\"\",\"param\":"
                + "\"seal\",\"source\":\"router\",\"type\":\"invalid_request_error\"}}"));
    }

    @Test
    void aGatewayThatDoesNotKnowTheSealBlockDoesNotTakeSealedBatches() throws Exception {
        gateway.createAnswers.add(unknownSeal());
        SealedCreateException error = createEnded(world, Outcome.NOT_TAKEN, "sealed_batches_not_taken", 400,
                "This sending of the body created nothing.", world::create);
        assertThat(error).isInstanceOf(SealedBatchesNotTakenException.class);
        assertThat(error.getMessage()).doesNotContain("unknown field \"seal\"");
        stays("sealed");
        assertThat(gateway.asked).containsExactly(KEY, CREATE);
    }

    @Test
    void afterALostAnswerAGatewayThatDoesNotKnowTheSealBlockSettlesNothing() throws Exception {
        gateway.createAnswers.add(lost());
        gateway.createAnswers.add(unknownSeal());
        gateway.createAnswers.add(unknownSeal());
        uncertain(world, "sealed_batches_not_taken", 400, "another instance may have taken it", world::create);
        // A stored body may have been sent before, by a call that nobody remembers.
        uncertain(world, "sealed_batches_not_taken", 400, "another instance may have taken it", world::again);
        sameBytes(3);
        stays("sealed");
    }

    @Test
    void a400AboutSomethingElseDoesNotSayThatSealedBatchesAreNotTaken() throws Exception {
        List<JsonObject> answers = List.of(error("bad_request", "model"), error("sealed_request_invalid", "seal"),
                error("bad_request", "seal.enc"));
        for (int row = 0; row < answers.size(); row++) {
            anotherWorld(row);
            gateway.createAnswers.add(always(reply(400, answers.get(row))));
            SealedCreateException error = (SealedCreateException) catchThrowable(world::create);
            assertThat(error.getOutcome()).isEqualTo(Outcome.STOPPED);
            // The model is the caller's own word. Nothing else that an answer names is repeated.
            assertThat(error.getParam()).isEqualTo(row == 0 ? "model" : null);
        }
    }

    // --- the same bytes from the job file ----------------------------------------------------------------------------------

    /** A create whose batch the gateway stored, and whose answer was lost. */
    private void lostAfterItWasStored(NewSealedBatch.Builder batch) {
        gateway.createAnswers.add((body, view) -> {
            gateway.open(body);
            return Reply.none("SocketException");
        });
        uncertain(world, "no_answer", 0, "", () -> world.create(batch.timeout(Duration.ZERO)));
    }

    @Test
    void theStoredBodyIsSentWithNoNewLookAtTheKey() throws Exception {
        gateway.createAnswers.add(lost());
        uncertain(world, "no_answer", 0, "", () -> world.create(world.orders().timeout(Duration.ZERO)));
        world.checker = null;
        SealedBatchJob job = world.again();
        assertThat(gateway.asked).containsExactly(KEY, CREATE, CREATE);
        sameBytes(2);
        assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(world.names()).containsExactly("orders.sealed.json");
        // A job that is accepted is not sent again.
        assertThat(world.again().getId()).isEqualTo(job.getId());
        assertThat(gateway.asked).hasSize(3);
    }

    @Test
    void aStoredBodyGoesOnlyWithItsOwnersKey() throws Exception {
        lostAfterItWasStored(world.orders());
        gateway.apiKey = "unit-other";
        createEnded(world, Outcome.STOPPED, "owner_mismatch", 0, "sealed for another API key", world::again);
        assertThat(gateway.asked).hasSize(2);
        gateway.apiKey = null;
        refused("api_key_missing", world::again);
        assertThat(gateway.asked).hasSize(2);
        stays("sealed");
    }

    @Test
    void withTheBodyGoneTheBatchIsReadByItsIdAndNothingIsSealed() throws Exception {
        lostAfterItWasStored(world.orders());
        Files.delete(world.body());
        gateway.readAnswers.add(always(refuse(404, "not_found")));
        uncertain(world, "body_missing", 0, "found nothing that the epoch signed", world::again);
        assertThat(world.stored().get("state").getAsString()).isEqualTo("sealed");
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        String read = read(world.held());
        assertThat(gateway.asked).containsExactly(KEY, CREATE, read, read);
        assertThat(world.stored().get("receipt")).isEqualTo(seal(world.held()).get("receipt"));
    }

    @Test
    void withTheBodyGoneAReadThatIsTooLargeLeavesTheOutcomeOpen() throws Exception {
        for (Limit limit : Limit.values()) {
            anotherWorld(limit.ordinal());
            lostAfterItWasStored(world.orders());
            Files.delete(world.body());
            byte[] file = Files.readAllBytes(world.file());
            for (boolean over : new boolean[] {true, false}) {
                gateway.readAnswers.add((body, view) -> gateway.atLimit(limit, over, gateway.finished(world.held())));
            }
            SealedCreateException error = uncertain(world, "too_large", 200, "the stored body is gone, so the create cannot be "
                    + "sent again. The batch may exist and may have run: " + CreateErrors.TOO_LARGE, world::again);
            assertThat(error).hasMessageEndingWith("The library removes neither the job file nor the stored body");
            assertThat(world.file()).hasBinaryContent(file);
            assertThat(world.names()).containsExactly("orders.sealed.json");
            assertThat(world.again().getState()).as(limit.name()).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(gateway.bodies).hasSize(1);
        }
    }

    private void notSent(byte[] data, String reason, String text) throws IOException {
        Files.write(world.body(), data);
        int before = gateway.asked.size();
        var error = refused(reason, text, "", world::again);
        assertThat(((com.trustedrouter.batches.SealedJobFileException) error).getPath()).isEqualTo(world.body().toString());
        assertThat(gateway.asked).hasSize(before);
        assertThat(Files.readAllBytes(world.body())).isEqualTo(data);
    }

    @Test
    void aStoredBodyThatIsNotTheJobsOwnIsNotSent() throws Exception {
        lostAfterItWasStored(world.orders());
        gateway.createAnswers.add(lost());
        assertThat(catchThrowable(() -> world.create(world.orders().jobFile(world.file("other.json")).timeout(Duration.ZERO))))
                .isInstanceOf(SealedCreateUncertainException.class);
        notSent(Files.readAllBytes(world.body("other.json")), "body_mismatch", "another batch's create; it is not sent");
        notSent(Vectors.utf8("{}"), "body_invalid", "not a sealed create");
        notSent(new byte[0], "body_invalid", "not a sealed create");
        notSent(new byte[CreateBody.MAX_BYTES + 1], "body_invalid", "the stored body cannot be read");
        JsonObject changed = Vectors.parse(Vectors.string(world.sent(0)));
        changed.getAsJsonObject("seal").addProperty("enc", Bytes.base64(new byte[32]));
        notSent(Holder.json(changed), "body_mismatch", "another batch's create; it is not sent");
        // The same create with one sealed request changed: its id does not show that, and the gateway tells.
        Files.write(world.body(), world.sent(0));
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
    }

    @Test
    void aStoredCreateHasATimeOfItsOwn() throws Exception {
        lostAfterItWasStored(world.orders());
        lostTimes(5);
        StoredSealedBatch batch = StoredSealedBatch.builder().jobFile(world.file()).timeout(Duration.ofSeconds(3)).build();
        uncertain(world, "no_answer", 0, "", () -> world.batches().create(batch));
        assertThat(world.time.pauses).containsExactly(1000L, 2000L);
        sameBytes(4);
    }

    // --- files that change under the call ---------------------------------------------------------------------------------

    @Test
    void aJobThatAnotherProcessSawAcceptedIsNotMovedBack() throws Exception {
        List<StandInGateway.Answer> answers = new ArrayList<>(List.of(unknownSeal()));
        answers.add((body, view) -> gateway.refusal(body, Holder.AS_IT_IS));
        for (int row = 0; row < answers.size(); row++) {
            anotherWorld(row);
            StandInGateway.Answer late = answers.get(row);
            gateway.createAnswers.add((body, view) -> {
                world.again();
                return late.to(body, view);
            });
            gateway.readAnswers.add(always(refuse(404, "not_found")));
            assertThat(world.create().getState()).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(world.stored().get("receipt")).isEqualTo(seal(world.held()).get("receipt"));
            assertThat(world.names()).containsExactly("orders.sealed.json");
        }
    }

    /** While this process writes its next file, {@code save} runs, as another program's would. */
    private void meanwhile(ThrowingCallable save) {
        world.time.disk = new Disk() {
            private boolean saved;

            @Override
            void sync(java.nio.channels.FileChannel channel) throws IOException {
                if (!saved) {
                    saved = true;
                    assertThat(catchThrowable(save)).isNull();
                }
                super.sync(channel);
            }
        };
    }

    @Test
    void anAcceptanceThatAnotherProgramSavesWhileARefusalIsWrittenStays() throws Exception {
        lostAfterItWasStored(world.orders());
        JsonObject accepted = world.stored();
        accepted.remove("body");
        accepted.addProperty("state", "accepted");
        accepted.add("receipt", seal(world.held()).get("receipt"));
        refusesOnce();
        gateway.readAnswers.add(always(refuse(404, "not_found")));
        meanwhile(() -> {
            Files.write(world.file(), Holder.json(accepted));
            Files.delete(world.body());
        });
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(Files.readAllBytes(world.file())).isEqualTo(Holder.json(accepted));
        assertThat(world.names()).containsExactly("orders.sealed.json");
    }

    @Test
    void aRefusalThatAnotherProgramSavesWhileAnAcceptanceIsWrittenGivesWay() throws Exception {
        lostAfterItWasStored(world.orders());
        byte[] sealed = Files.readAllBytes(world.file());
        refusesOnce();
        gateway.readAnswers.add(always(refuse(404, "not_found")));
        createEnded(world, Outcome.REFUSED, "sealing_key_expired", 409, "", world::again);
        byte[] refused = Files.readAllBytes(world.file());
        Files.write(world.file(), sealed);
        meanwhile(() -> Files.write(world.file(), refused));
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        JsonObject stored = world.stored();
        assertThat(stored.has("receipt")).isTrue();
        assertThat(stored.has("refusal")).isFalse();
        assertThat(world.names()).containsExactly("orders.sealed.json");
    }

    @Test
    void aJobFileThatNowHoldsAnotherBatchIsNotWritten() throws Exception {
        world.create(world.orders().jobFile(world.file("other.json")));
        byte[] other = Files.readAllBytes(world.file("other.json"));
        gateway.createAnswers.add((body, view) -> {
            Files.write(world.file(), other);
            return gateway.accept(body);
        });
        refused("job_file_changed", world::create);
        assertThat(Files.readAllBytes(world.file())).isEqualTo(other);
        assertThat(world.body()).exists();
    }

    /** The first time that a file takes the job file's name, {@code then} comes right after it. */
    private void afterTheJobFileIsReplaced(boolean numbered, ThrowingCallable then) {
        world.time.disk = new NumberedDisk(numbered) {
            private boolean done;

            @Override
            void move(Path from, Path to) throws IOException {
                super.move(from, to);
                if (!done && to.equals(world.file())) {
                    done = true;
                    assertThat(catchThrowable(then)).isNull();
                }
            }
        };
    }

    @Test
    void theBodyStaysWhenTheJobFileDoesNotSayAcceptedRightBeforeTheBodyWouldGo() throws Exception {
        lostAfterItWasStored(world.orders());
        byte[] sealed = Files.readAllBytes(world.file());
        // Another program puts back what it had read before.
        afterTheJobFileIsReplaced(!Disk.SYSTEM.isWindows(), () -> Files.write(world.file(), sealed));
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.SEALED);
        stays("sealed");
        // So the two are still a job, whose bytes can go again.
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        sameBytes(3);
    }

    @Test
    void aBodyThatIsReplacedWhileItsJobIsAcceptedStays() throws Exception {
        gateway.createAnswers.add((body, view) -> {
            Files.writeString(world.body(), "mine");
            return gateway.accept(body);
        });
        world.create();
        assertThat(Files.readString(world.body())).isEqualTo("mine");
    }

    /** {@code then} comes when the stored body has left its name, and before the create gives its job. */
    private void whenTheBodyGoes(ThrowingCallable then) {
        world.time.disk = new Disk() {
            @Override
            void move(Path from, Path to) throws IOException {
                super.move(from, to);
                if (from.equals(world.body())) { assertThat(catchThrowable(then)).isNull(); }
            }
        };
    }

    @Test
    void theJobThatACreateGivesIsTheOneOfItsFileAtTheEnd() throws Exception {
        for (int row = 0; row < 4; row++) {
            anotherWorld(row);
            Path first = world.sealed("first.json", World.ORDERS, null, null, null).job().getJobFile();
            byte[] another = Files.readAllBytes(first);
            NewSealedBatch.Builder batch = world.orders().replaces(first);
            boolean isNew = row % 2 == 0;
            if (!isNew) { lostAfterItWasStored(batch); }
            if (row < 2) {
                whenTheBodyGoes(() -> {
                    JsonObject changed = world.stored();
                    assertThat(changed.remove("replaces")).isNotNull();
                    Files.write(world.file(), Holder.json(changed));
                });
                SealedBatchJob job = isNew ? world.create(batch) : world.again();
                gateway.asked.clear();
                assertThat(job.refresh().getReplaced()).isNull();
                assertThat(gateway.asked).containsExactly("GET /api/beta/batches/" + job.getId());
            } else {
                whenTheBodyGoes(() -> Files.write(world.file(), another));
                refused("job_file_changed", () -> {
                    if (isNew) { world.create(batch); } else { world.again(); }
                });
            }
        }
    }

    /** It is not the stored body any more, and its name is taken again before it can have it back: both files stay. */
    @Test
    void aFileThatCannotHaveItsNameBackKeepsItsPrivateOneWhichTheErrorSays() throws Exception {
        world.time.disk = new Disk() {
            @Override
            void move(Path from, Path to) throws IOException {
                boolean isTheBody = from.equals(world.body());
                if (isTheBody) { Files.write(from, Vectors.utf8("mine")); }
                super.move(from, to);
                if (isTheBody) { Files.write(from, Vectors.utf8("mine too")); }
            }
        };
        SealedJobFileException error = (SealedJobFileException) refused("body_changed",
                "The moved file is .orders.sealed.body.", "", world::create);
        assertThat(Files.readString(Path.of(error.getPath()))).isEqualTo("mine");
        assertThat(Files.readString(world.body())).isEqualTo("mine too");
        assertThat(world.stored().get("state").getAsString()).isEqualTo("accepted");
    }

    /** Only a number of its own tells that it is another file, and Windows gives none. There it goes with the body. */
    @Test
    void aFileWithTheBodysBytesThatTakesItsNameWhileTheJobIsAcceptedStays() throws Exception {
        for (boolean numbered : NumberedDisk.KINDS) {
            anotherWorld(numbered ? 1 : 0);
            lostAfterItWasStored(world.orders());
            Object[] arrived = new Object[1];
            afterTheJobFileIsReplaced(numbered, () -> {
                Files.copy(world.body(), world.file("copy"));
                arrived[0] = Disk.SYSTEM.look(world.file("copy"));
                Files.move(world.file("copy"), world.body(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            });
            assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
            if (numbered) {
                assertThat(world.names()).containsExactly("orders.sealed.body", "orders.sealed.json");
                assertThat(Disk.SYSTEM.look(world.body()).isSameFile((Disk.Info) arrived[0])).isTrue();
            } else {
                assertThat(world.names()).containsExactly("orders.sealed.json");
            }
        }
    }
}
