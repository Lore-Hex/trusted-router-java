package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.createEnded;
import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.Refusals.uncertain;
import static com.trustedrouter.internal.batches.StandInGateway.CREATE;
import static com.trustedrouter.internal.batches.StandInGateway.KEY;
import static com.trustedrouter.internal.batches.StandInGateway.always;
import static com.trustedrouter.internal.batches.StandInGateway.error;
import static com.trustedrouter.internal.batches.StandInGateway.refuse;
import static com.trustedrouter.internal.batches.StandInGateway.reply;
import static com.trustedrouter.internal.batches.StandInGateway.running;
import static com.trustedrouter.internal.batches.Vectors.parse;
import static com.trustedrouter.internal.batches.Vectors.string;
import static com.trustedrouter.internal.batches.Vectors.utf8;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.trustedrouter.batches.BatchPool;
import com.trustedrouter.batches.BatchRequest;
import com.trustedrouter.batches.NewSealedBatch;
import com.trustedrouter.batches.SealedBatchException;
import com.trustedrouter.batches.SealedBatchJob;
import com.trustedrouter.batches.SealedBatchReadException;
import com.trustedrouter.batches.SealedBatchResult;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedBatchStatus;
import com.trustedrouter.batches.SealedBatchSummary;
import com.trustedrouter.batches.SealedCheckException;
import com.trustedrouter.batches.SealedCreateException;
import com.trustedrouter.batches.SealedCreateException.Outcome;
import com.trustedrouter.batches.SealedFormatException;
import com.trustedrouter.batches.SealedRequestRejectedException;
import com.trustedrouter.batches.StoredSealedBatch;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Sealed Pool orders: their terms, what an error says of an order that is not taken, and an order until its end. */
class PoolCreateTest {
    private static final Duration HOUR = Duration.ofHours(1);
    private static final String TERMS = "{\"max_price\":\"85%\",\"finish_within\":\"4h\",\"on_deadline\":\"cancel\"}";
    @TempDir
    Path folder;
    private World world;
    private StandInGateway gateway;

    @BeforeEach
    void begin() throws IOException {
        world = new World(folder);
        gateway = world.gateway;
    }

    private void anotherWorld(int number) throws IOException {
        world = new World(Files.createDirectory(folder.resolve("world" + number)));
        gateway = world.gateway;
    }

    /** The terms of this JSON text, given one by one. */
    private static BatchPool terms(String json) {
        BatchPool.Builder terms = BatchPool.builder();
        parse(json).entrySet().forEach(term -> terms.parameter(term.getKey(), term.getValue()));
        return terms.build();
    }

    private NewSealedBatch.Builder order(String terms) {
        return world.orders().model("professional").pool(terms(terms));
    }

    private NewSealedBatch.Builder order() { return order(TERMS); }

    private void sameBytes(int times) {
        assertThat(gateway.bodies).hasSize(times).allSatisfy(sent -> assertThat(sent).isEqualTo(world.sent(0)));
    }

    private void stays(String state) throws IOException {
        assertThat(world.stored().get("state").getAsString()).isEqualTo(state);
        assertThat(Files.readAllBytes(world.body())).isEqualTo(world.sent(0));
    }

    // --- the time for reading --------------------------------------------------------------------------------------------

    @Test
    void anAnswerThatTheTimeForReadingIsOverIsToldAsTheEndOfTheKindsOwnDays() throws Exception {
        for (int days : new int[] {28, 25}) {
            anotherWorld(days);
            NewSealedBatch.Builder batch = days == 28 ? world.orders() : order();
            SealedBatchJob job = world.create(batch);
            Pattern said = Pattern.compile("[^0-9]*The " + days + "-day read window from endedAt has closed\\.[^0-9]*");
            for (ThrowingCallable read : List.<ThrowingCallable>of(job::refresh, () -> job.await(HOUR), job::results)) {
                gateway.readAnswers.add(always(refuse(410, "batch_expired")));
                SealedBatchException error = refused("batch_expired", read);
                assertThat(((SealedBatchReadException) error).getOutcome()).isEqualTo(SealedBatchReadException.Outcome.EXPIRED);
                assertThat(error.getMessage().replace("410", "")).matches(said);
            }
            gateway.createAnswers.add(always(refuse(410, "batch_expired")));
            SealedBatchException error = refused("batch_expired", " The " + days + "-day read window from endedAt has closed.",
                    "", () -> world.create(batch.jobFile(world.file("second.json"))));
            assertThat(((SealedCreateException) error).getOutcome()).isEqualTo(Outcome.GONE);
        }
    }

    // --- an order that the gateway does not take --------------------------------------------------------------------------

    /** What an order may have as its model and as each of its terms, by the name that an error gives. */
    private static final Map<String, String> RULES = Map.of(
            "model", "A Pool order takes a grade as its model: \"advanced\", \"professional\" or \"efficient\", with or without "
                    + "\"trustedrouter/\" in front.",
            "pool.max_price", "A Pool order takes as max_price a percentage in quotes from \"0.01%\" to \"10000%\", with at most "
                    + "two decimal places (\"85%\", say).",
            "pool.finish_within", "A sealed Pool order takes a finish_within from 60 seconds to three days, as a whole number "
                    + "with s, m, h or d (\"4h\", say), and not \"instant\".",
            "pool.on_deadline", "A sealed Pool order needs on_deadline: \"cancel\". Left out, it means \"spot\", which a sealed "
                    + "order cannot have.",
            "pool.min_privacy", "A sealed Pool order takes \"confidential\" as min_privacy, or none.");

    private static String saysNo(String code, String param) {
        return "the gateway said no (400 " + code + ", param " + param + "); sending the same body again would not help, and the "
                + "library does not seal again by itself. " + RULES.get(param) + " The model and the terms are part of what was "
                + "sealed: to change one, create a new batch with a new job file. The answer is not signed, so it proves nothing "
                + "about the batch.";
    }

    @Test
    void thereIsARuleHereForTheModelAndForEachTerm() {
        List<String> terms = new ArrayList<>(List.of("model"));
        PoolTerms.FIELDS.forEach(term -> terms.add("pool." + term));
        assertThat(RULES.keySet()).containsExactlyInAnyOrderElementsOf(terms).allMatch(CreateErrors::isTerm);
        assertThat(CreateErrors.isTerm("pool")).isFalse();
    }

    @Test
    void theErrorForAnOrderWithATermThatIsNotTakenNamesItAndSaysWhatMayBeThere() throws Exception {
        record Row(String terms, String code, String param) {}
        int number = 0;
        for (Row row : List.of(
                new Row("{\"max_price\":\"85%\",\"finish_within\":\"4d\",\"on_deadline\":\"cancel\"}", "sealed_pool_unavailable",
                        "pool.finish_within"),
                new Row("{\"max_price\":\"85%\",\"finish_within\":\"30s\",\"on_deadline\":\"cancel\"}", "bad_request",
                        "pool.finish_within"),
                new Row("{\"max_price\":\"85%\",\"finish_within\":\"4h\"}", "sealed_pool_unavailable", "pool.on_deadline"),
                new Row("{\"max_price\":\"85%\",\"finish_within\":\"4h\",\"on_deadline\":\"cancel\",\"min_privacy\":\"open\"}",
                        "sealed_pool_unavailable", "pool.min_privacy"),
                new Row("{\"max_price\":\"85\",\"finish_within\":\"4h\",\"on_deadline\":\"cancel\"}", "bad_request",
                        "pool.max_price"))) {
            anotherWorld(number++);
            gateway.createAnswers.add(always(reply(400, error(row.code, row.param))));
            SealedCreateException error = createEnded(world, Outcome.STOPPED, row.code, 400, "", () -> world.create(order(row.terms)));
            // The whole message is the library's own: the gateway's words are not signed, and not in it.
            assertThat(error).hasMessage(saysNo(row.code, row.param));
            assertThat(error.getParam()).isEqualTo(row.param);
            // The terms went once, as they were given, and both files stay.
            assertThat(parse(string(world.sent(0))).get("pool")).hasToString(row.terms);
            sameBytes(1);
            assertThat(world.time.pauses).isEmpty();
            stays("sealed");
            // A new batch with a new job file, as the message says, is taken.
            assertThat(world.create(order().jobFile(world.file("again.json"))).getState()).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(gateway.bodies).hasSize(2);
        }
    }

    @Test
    void termsWithoutAValidFormAreRefusedBeforeAnythingIsSealedOrSent() {
        record Row(String terms, String reason) {}
        for (Row row : List.of(
                new Row("{\"max_price\":\"\",\"finish_within\":\"4h\",\"on_deadline\":\"cancel\"}", "invalid_value"),
                new Row("{\"max_price\":85,\"finish_within\":\"4h\",\"on_deadline\":\"cancel\"}", "invalid_value"),
                new Row("{\"max_price\":null,\"finish_within\":\"4h\",\"on_deadline\":\"cancel\"}", "invalid_value"),
                new Row("{\"finish_within\":\"4h\",\"on_deadline\":\"cancel\"}", "invalid_fields"),
                new Row("{\"max_price\":\"85%\",\"finish_within\":\"4h\",\"price\":\"85%\"}", "invalid_fields"),
                new Row("{}", "invalid_fields"))) {
            SealedBatchException error = refused(row.reason, "pool", row.terms, () -> world.create(order(row.terms)));
            assertThat(error).isInstanceOf(SealedFormatException.class);
        }
        assertThat(world.names()).isEmpty();
        assertThat(gateway.asked).isEmpty();
    }

    /** Values that have no end, or a very late one. Nothing here may go through them, a message of an assertion neither. */
    static List<JsonElement> endless() {
        JsonObject itself = new JsonObject();
        itself.add("a", itself);
        JsonArray deep = new JsonArray();
        for (int level = 0; level < 100_000; level++) {
            JsonArray around = new JsonArray();
            around.add(deep);
            deep = around;
        }
        return List.of(itself, deep);
    }

    @Test
    void aTermThatHasNoEndIsRefusedLikeAnyOther() {
        for (JsonElement value : endless()) {
            for (String name : List.of("unit", "min_privacy")) {
                BatchPool pool = BatchPool.builder().maxPrice("85%").finishWithin("4h").onDeadline("cancel")
                        .parameter(name, value).build();
                assertThat(pool.toJson().get(name) == value).isTrue();
                refused(name.equals("unit") ? "invalid_fields" : "invalid_value",
                        () -> world.create(world.orders().model("professional").pool(pool)));
            }
        }
        assertThat(gateway.asked).isEmpty();
        assertThat(world.names()).isEmpty();
    }

    @Test
    void theTermsAreThoseThatWereBuilt() throws Exception {
        BatchPool.Builder terms = BatchPool.builder().maxPrice("85%").finishWithin("4h").onDeadline("cancel");
        BatchPool pool = terms.build();
        assertThat(pool.toJson()).hasToString(TERMS);
        pool.toJson().addProperty("max_price", "99%");
        terms.maxPrice("99%").minPrivacy("confidential");
        assertThat(terms.build().toJson().get("min_privacy").getAsString()).isEqualTo("confidential");
        world.create(world.orders().model("professional").pool(pool));
        assertThat(parse(string(world.sent(0))).get("pool")).hasToString(TERMS);
        world.create(world.orders().pool(null).jobFile(world.file("none.json")));
        assertThat(parse(string(world.sent(1))).has("pool")).isFalse();
    }

    private SealedCreateException told(String code, JsonElement param, NewSealedBatch.Builder batch) throws IOException {
        JsonObject answer = error(code);
        answer.getAsJsonObject("error").add("param", param);
        anotherWorld(told++);
        gateway.createAnswers.add(always(reply(400, answer)));
        return createEnded(world, Outcome.STOPPED, code, 400, "", () -> world.create(batch.jobFile(world.file())));
    }

    private int told;

    @Test
    void anErrorNamesOnlyWhatTheCallerGaveAndHasRulesForPoolOrdersAlone() throws Exception {
        // A model that is no grade, as a managed batch has one.
        SealedCreateException model = told("bad_request", new JsonPrimitive("model"), order().model("unit/model"));
        assertThat(model).hasMessage(saysNo("bad_request", "model"));
        assertThat(model.getParam()).isEqualTo("model");
        // The same answer about a managed batch says nothing of grades and terms.
        SealedCreateException managed = told("bad_request", new JsonPrimitive("model"), world.orders());
        assertThat(managed.getParam()).isEqualTo("model");
        assertThat(managed.getMessage()).startsWith("the gateway said no (400 bad_request, param model); ")
                .doesNotContain("grade", "terms");
        // The form of the block. Whether such orders are taken at all is another matter.
        SealedCreateException form = told("bad_request", new JsonPrimitive("pool"), order());
        assertThat(form.getParam()).isEqualTo("pool");
        assertThat(form.getMessage()).startsWith("the gateway said no (400 bad_request, param pool); ")
                .doesNotContain("Pool orders", "terms");
        // No other name in an answer is repeated.
        JsonArray list = new JsonArray();
        list.add("pool");
        for (JsonElement param : List.of(new JsonPrimitive("unit words"), new JsonPrimitive("pool.unit words"),
                new JsonPrimitive("pool."), new JsonPrimitive("seal.suite"), new JsonPrimitive(""), JsonNull.INSTANCE,
                new JsonPrimitive(7), list, parse("{\"pool\":\"pool\"}"))) {
            SealedCreateException other = told("sealed_pool_unavailable", param, order());
            assertThat(other.getParam()).as("%s", param).isNull();
            assertThat(other.getMessage()).startsWith("the gateway said no (400 sealed_pool_unavailable); ")
                    .doesNotContain("param", "terms");
        }
    }

    // --- an instance that takes no sealed Pool orders now -------------------------------------------------------------------

    private static final String NOT_THIS_SENDING = "the gateway takes no sealed Pool orders from this account now (400 "
            + "sealed_pool_unavailable, param pool). It did not take this sending of the body, and the library does not seal again "
            + "by itself. If anything else may have sent the same body (another call with this job file, or an interceptor of "
            + "yours that sends a request again), an order may exist: refresh() the job first, once no other call is working on "
            + "its job file. The job file and the stored body are kept. As long as no acceptance is known, create(jobFile) can "
            + "send the same bytes again once the gateway takes sealed Pool orders. The answer is not signed, so it proves "
            + "nothing about the batch.";
    private static final String MAYBE_AN_EARLIER_ONE = "an instance of the gateway takes no sealed Pool orders from this account "
            + "now (400 sealed_pool_unavailable, param pool). This body may have been sent before, and an earlier sending may have "
            + "been accepted: refresh() the job first, once no other call is working on its job file. The batch may exist and may "
            + "be running. The job file is kept as it is with the stored body: create it again from the job file (the same bytes), "
            + "refresh it, or seal the requests again with `replaces` (then a second batch may run and be charged beside the "
            + "first).";

    /** The answer of an instance that takes no sealed Pool orders from the account now. */
    private static StandInGateway.Answer notNow() {
        return always(reply(400, error("sealed_pool_unavailable", "pool")));
    }

    /** The create arrives, the order is taken, and the answer is lost. */
    private void takenThenLost() {
        gateway.createAnswers.add((body, view) -> {
            gateway.open(body);
            return Reply.none("SocketException");
        });
    }

    private void notNow(Outcome outcome, ThrowingCallable call) {
        SealedCreateException error = createEnded(world, outcome, "sealed_pool_unavailable", 400, "", call);
        assertThat(error).hasMessage(outcome == Outcome.STOPPED ? NOT_THIS_SENDING : MAYBE_AN_EARLIER_ONE);
        assertThat(error.getParam()).isEqualTo("pool");
    }

    @Test
    void anOrderThatIsNotTakenNowCanGoLaterAsTheSameBytes() throws Exception {
        gateway.createAnswers.add(notNow());
        notNow(Outcome.STOPPED, () -> world.create(order()));
        stays("sealed");
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        sameBytes(2);
        assertThat(world.body()).doesNotExist();
    }

    /**
     * A gateway that stops taking sealed Pool orders goes on with those that it has, and it refuses a repeated create
     * of one of them like a new one.
     */
    @Test
    void anOrderThatMayHaveBeenSentBeforeIsNotDeniedAndAReadSaysHowItStands() throws Exception {
        int number = 0;
        for (boolean another : new boolean[] {false, true}) {
            for (boolean expired : new boolean[] {false, true}) {
                anotherWorld(number++);
                takenThenLost();
                if (another) {
                    uncertain(world, "no_answer", 0, "", () -> world.create(order().timeout(Duration.ZERO)));
                }
                gateway.createAnswers.add(notNow());
                notNow(Outcome.UNCERTAIN, another ? world::again : () -> world.create(order()));
                sameBytes(2);
                stays("sealed");
                // What became of the earlier sending is for a read, which such an instance answers all the same.
                SealedBatchJob job = world.batches().open(world.file());
                if (expired) {
                    gateway.readAnswers.add(always(refuse(410, "batch_expired")));
                    refused("batch_expired", "25-day", "", job::refresh);
                    stays("sealed");
                } else {
                    SealedBatchStatus status = job.refresh();
                    assertThat(status.getStatus()).isEqualTo("in_progress");
                    assertThat(status.getState()).isEqualTo(SealedBatchState.ACCEPTED);
                    assertThat(status.isReceiptVerified()).isTrue();
                    assertThat(world.names()).containsExactly("orders.sealed.json");
                }
            }
        }
    }

    /** What another call with the job file does while this one's request is under way. */
    private interface Meanwhile {
        void run() throws Exception;
    }

    private void meanwhileThenNotNow(Meanwhile meanwhile) {
        gateway.createAnswers.add((body, view) -> {
            meanwhile.run();
            return notNow().to(body, view);
        });
    }

    /** One batch, of which the other call's sending was the first that arrived. */
    private void isThere(int sendings) throws IOException {
        sameBytes(sendings);
        assertThat(gateway.jobs).hasSize(1);
        SealedBatchStatus status = world.batches().open(world.file()).refresh();
        assertThat(status.getStatus()).isEqualTo("in_progress");
        assertThat(status.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(status.isReceiptVerified()).isTrue();
    }

    @Test
    void anOrderThatAnotherCallMadeMeanwhileIsNotDenied() throws Exception {
        anotherWorld(1); // it recorded its acceptance
        meanwhileThenNotNow(world::again);
        assertThat(world.create(order()).getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(world.body()).doesNotExist();
        isThere(2);

        anotherWorld(2); // it recorded a refusal
        meanwhileThenNotNow(() -> {
            takenThenLost();
            gateway.createAnswers.add((body, view) -> gateway.refusal(body, Holder.AS_IT_IS));
            gateway.readAnswers.add(always(refuse(503, "sealing_key_unavailable")));
            createEnded(world, Outcome.REFUSED, "sealing_key_expired", 409, "", world::again);
        });
        notNow(Outcome.UNCERTAIN, () -> world.create(order()));
        stays("refused");
        isThere(3);

        anotherWorld(3); // it recorded nothing, and this call cannot know of it
        meanwhileThenNotNow(() -> {
            takenThenLost();
            uncertain(world, "no_answer", 0, "", () -> world.batches().create(
                    StoredSealedBatch.builder().jobFile(world.file()).timeout(Duration.ZERO).build()));
        });
        notNow(Outcome.STOPPED, () -> world.create(order()));
        stays("sealed");
        isThere(2);
    }

    // --- what else a create of an order can end with -------------------------------------------------------------------------

    @Test
    void theRequestThatAnOrderMayNotContainIsNamedToACallerThatPassesItsResultKeyAgain() throws Exception {
        JobReadsTest.KeptElsewhere key = new JobReadsTest.KeptElsewhere();
        gateway.createAnswers.add(always(refuse(503, "sealing_key_unavailable")));
        uncertain(world, "sealing_key_unavailable", 503, "",
                () -> world.create(order().resultKey(key).timeout(Duration.ZERO)));
        for (int count = 0; count < 2; count++) {
            gateway.createAnswers.add((body, view) -> {
                StandInGateway.Job job = gateway.open(body);
                return StandInGateway.detail(job, "{\"index\":1,\"rule\":\"pool_request\",\"message\":\"unit why\"}", job.by,
                        Holder.AS_IT_IS);
            });
        }
        SealedCreateException unchecked = createEnded(world, Outcome.UNCHECKED, "detail_unverified", 400,
                "(result_key_missing)", world::again);
        assertThat(unchecked.getMessage()).doesNotContain("unit why");
        SealedCreateException rejected = createEnded(world, Outcome.REJECTED, "sealed_request_rejected", 400,
                "request 1 is not valid (pool_request): unit why", () -> world.batches().create(
                        StoredSealedBatch.builder().jobFile(world.file()).resultKey(key).build()));
        assertThat(((SealedRequestRejectedException) rejected).getIndex()).isEqualTo(1);
        assertThat(rejected.getParam()).isNull();
    }

    /**
     * Without the body a create reads the batch, and takes only what the epoch signed. That the time for reading is
     * over is no such thing.
     */
    @Test
    void withTheStoredBodyGoneARefreshSaysWhatTheGatewayAnswers() throws Exception {
        takenThenLost();
        uncertain(world, "no_answer", 0, "", () -> world.create(order().timeout(Duration.ZERO)));
        Files.delete(world.body());
        for (int count = 0; count < 2; count++) { gateway.readAnswers.add(always(refuse(410, "batch_expired"))); }
        assertThat(uncertain(world, "body_missing", 0, "", world::again).getMessage())
                .endsWith("The batch may exist all the same: refresh() the job to see what the gateway says of it");
        refused("batch_expired", "25-day", "", () -> world.batches().open(world.file()).refresh());
        assertThat(gateway.bodies).hasSize(1);
        assertThat(world.stored().get("state").getAsString()).isEqualTo("sealed");
        assertThat(gateway.readAnswers).isEmpty();
    }

    // --- an order that is taken ----------------------------------------------------------------------------------------------

    /** A new order is answered 202, and one that is there 200, however far it is. */
    @Test
    void aRepeatedCreateOfAnOrderGivesTheJobHoweverFarItIs() throws Exception {
        int number = 0;
        for (String status : List.of("validating", "in_progress", "failed")) {
            anotherWorld(number++);
            takenThenLost();
            gateway.createAnswers.add((body, view) -> {
                JsonObject answer = running(gateway.open(body));
                answer.addProperty("status", status);
                return reply(200, answer);
            });
            SealedBatchJob job = world.create(order());
            assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(job.getId()).startsWith("batch_pool_");
            sameBytes(2);
            assertThat(gateway.jobs.keySet()).containsExactly(job.getId());
            assertThat(world.stored().has("receipt")).isTrue();
            assertThat(world.body()).doesNotExist();
        }
    }

    /**
     * How an order ended: the runs that the summary keeps with their items, the run of each answer, what each request
     * ended with, and the cost.
     */
    private record End(String status, List<List<String>> kept, List<String> runs, List<String> errors, int cost) {}

    @Test
    void anOrderIsFollowedToItsEndAndEachAnswerSaysWhatBecameOfItsRequest() throws Exception {
        int number = 0;
        for (End end : List.of(
                new End("completed", List.of(List.of("8-1", "0,2"), List.of("9-1", "1")), List.of("8-1", "9-1", "8-1"),
                        List.of("", "", ""), 120),
                // One portion more, and a request that none of them had.
                new End("expired", List.of(List.of("8-1", "0"), List.of("9-1", "1"), List.of("11-2", "2")),
                        List.of("8-1", "9-1", "11-2"), List.of("", "", "batch_item_not_run"), 80),
                // An order that was refused: nothing ran.
                new End("failed", List.of(List.of("8-1", "0-2")), List.of("8-1", "8-1", "8-1"),
                        List.of("pool_insufficient_balance", "pool_insufficient_balance", "pool_insufficient_balance"), 0))) {
            anotherWorld(number++);
            followed(end);
        }
    }

    private void followed(End end) throws Exception {
        SealedBatchJob job = world.create(order());
        StandInGateway.Job batch = world.held();
        int failed = (int) end.errors.stream().filter(code -> !code.isEmpty()).count();
        JsonObject summary = gateway.summaryOf(batch, batch.by, value -> {
            value.addProperty("status", end.status);
            value.addProperty("completed", 3 - failed);
            value.addProperty("failed", failed);
            JsonArray kept = new JsonArray();
            end.kept.forEach(run -> kept.add(parse("{\"run\":\"" + run.get(0) + "\",\"items\":\"" + run.get(1) + "\"}")));
            value.add("kept", kept);
            value.add("usage", parse("{\"prompt_tokens\":" + end.cost / 4 + ",\"completion_tokens\":" + end.cost / 8
                    + ",\"cost_microdollars\":" + end.cost + ",\"is_byok\":false}"));
        });
        JsonArray answers = new JsonArray();
        for (int index = 0; index < 3; index++) {
            String code = end.errors.get(index);
            JsonObject plaintext = parse(StandInGateway.plaintext(batch, index));
            if (!code.isEmpty()) {
                plaintext.add("response", JsonNull.INSTANCE);
                plaintext.add("error", parse("{\"code\":\"" + code + "\",\"message\":\"unit why\"}"));
            }
            answers.add(StandInGateway.answerOf(batch, index, batch.by, end.runs.get(index), plaintext.toString(),
                    batch.view.parsed.resultPublic));
        }
        Reply finished = reply(200, StandInGateway.finished(batch, summary, answers));
        // Its order is placed, it runs, and it is brought to its end: a job in each of these goes on.
        List<Reply> says = new ArrayList<>();
        for (String status : List.of("validating", "in_progress", "finalizing")) {
            JsonObject answer = running(batch);
            answer.addProperty("status", status);
            says.add(reply(200, answer));
            for (int count = 0; count < 2; count++) { gateway.readAnswers.add(always(says.get(says.size() - 1))); }
            SealedBatchStatus now = job.refresh();
            assertThat(now.getStatus()).isEqualTo(status);
            assertThat(now.isEnded()).isFalse();
            assertThat(now.getSummary()).isNull();
            assertThat(now.isReceiptVerified()).isTrue();
            refused("not_finished", "its status is " + status + ",", "", job::results);
        }
        // `await` goes on past all three, and gives whichever end the summary says.
        says.forEach(answer -> gateway.readAnswers.add(always(answer)));
        for (int count = 0; count < 2; count++) { gateway.readAnswers.add(always(finished)); }
        SealedBatchStatus done = job.await(Duration.ofHours(30));
        assertThat(done.getStatus()).isEqualTo(end.status);
        assertThat(done.isEnded()).isTrue();
        assertThat(world.time.pauses).hasSize(3);
        SealedBatchSummary last = done.getSummary();
        assertThat(last.getStatus()).hasToString(end.status);
        assertThat(last.getCount()).isEqualTo(3);
        assertThat(last.getCompleted()).isEqualTo(3 - failed);
        assertThat(last.getFailed()).isEqualTo(failed);
        assertThat(last.getUsage().getCostMicrodollars()).isEqualTo(end.cost);
        List<SealedBatchResult> results = VectorJobs.all(job.results());
        assertThat(results).hasSize(3);
        for (SealedBatchResult result : results) {
            int index = result.getIndex();
            String code = end.errors.get(index);
            assertThat(result.getCustomId()).isEqualTo(List.of("first", "second", "third").get(index));
            assertThat(result.getRun()).isEqualTo(end.runs.get(index));
            assertThat(result.getError() == null ? "" : result.getError().get("code").getAsString()).isEqualTo(code);
            assertThat(result.getResponse() == null).isEqualTo(!code.isEmpty());
        }
        assertThat(gateway.asked).contains(KEY, CREATE);
        assertThat(gateway.readAnswers).isEmpty();
    }

    /**
     * The largest read that there is: 50,000 answers, each of a run of its own, so that the summary names as many runs.
     * Only the first answer is genuine, since it takes long to sign them all.
     */
    private byte[] finishedWithARunForEach(StandInGateway.Job batch) {
        JsonArray kept = new JsonArray();
        StringBuilder answers = new StringBuilder();
        JsonObject answer = StandInGateway.answerOf(batch, 0, batch.by, "1801101300000000-1",
                StandInGateway.plaintext(batch, 0), batch.view.parsed.resultPublic);
        for (int index = 0; index < batch.view.parsed.count; index++) {
            JsonObject run = new JsonObject();
            run.addProperty("run", 1_801_101_300_000_000L + index + "-1");
            run.addProperty("items", String.valueOf(index));
            kept.add(run);
            answer.addProperty("index", index);
            answer.add("run", run.get("run"));
            answers.append(index == 0 ? "" : ",").append(answer);
        }
        // Written out piece by piece: a tree of it all would leave the library little of a test's memory.
        String read = StandInGateway.finished(batch, gateway.summaryOf(batch, batch.by, value -> value.add("kept", kept)),
                new JsonArray()).toString();
        assertThat(read).endsWith("[]}");
        return utf8(read.substring(0, read.length() - 2) + answers + "]}");
    }

    /** The length of a ciphertext in a read. */
    private static long sealedLength(int bytes) { return Bytes.base64(new byte[bytes + 16]).length(); }

    @Test
    void anOrderWithARunForEachOfItsManyRequestsIsWithinEveryLimitOfARead() throws Exception {
        int count = Header.MAX_REQUESTS;
        SealedBatchJob job = world.create(order().requests(IntStream.range(0, count)
                .mapToObj(index -> BatchRequest.of(String.valueOf(index), new JsonObject())).toList()));
        byte[] read = finishedWithARunForEach(world.held());
        for (int reads = 0; reads < 2; reads++) { gateway.readAnswers.add(always(Reply.answer(200, null, read))); }
        assertThat(job.refresh().getSummary().getCount()).isEqualTo(count);
        // The second answer is the first with another place, so the summary and the whole set have passed by then.
        SealedCheckException error = (SealedCheckException) refused("answer_signature", job::results);
        assertThat(error.getCheck()).isEqualTo(3);
        assertThat(error.getIndex()).isEqualTo(1);
        // Six values for each answer and three for each run, and some around them.
        int values = 9 * count + 30;
        assertThat(values).isLessThan(StrictJson.MAX_VALUES);
        assertThat(StrictJson.read(read, 9 * count, StrictJson.MAX_MEMORY)).isNull();
        // The README says that 512 MiB are enough when each answer has 1 KB. The parallel collector counts 455 of them.
        long heap = 455L << 20;
        long longer = count * (sealedLength(1024) - sealedLength(utf8(StandInGateway.plaintext(world.held(), 0)).length));
        assertThat(read.length + longer).isLessThan(heap / 4);
        assertThat(StrictJson.read(read, values, heap / 2 - longer)).isNotNull();
    }
}
