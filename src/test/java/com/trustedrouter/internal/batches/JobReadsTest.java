package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.StandInGateway.always;
import static com.trustedrouter.internal.batches.StandInGateway.error;
import static com.trustedrouter.internal.batches.StandInGateway.finished;
import static com.trustedrouter.internal.batches.StandInGateway.lost;
import static com.trustedrouter.internal.batches.StandInGateway.refuse;
import static com.trustedrouter.internal.batches.StandInGateway.reply;
import static com.trustedrouter.internal.batches.StandInGateway.running;
import static com.trustedrouter.internal.batches.Vectors.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.trustedrouter.batches.Batches.ExternalResultKey;
import com.trustedrouter.batches.ReplacedBatch;
import com.trustedrouter.batches.SealedBatchException;
import com.trustedrouter.batches.SealedBatchJob;
import com.trustedrouter.batches.SealedBatchReadException;
import com.trustedrouter.batches.SealedBatchReadException.Outcome;
import com.trustedrouter.batches.SealedBatchResult;
import com.trustedrouter.batches.SealedBatchResults;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedBatchStatus;
import com.trustedrouter.batches.SealedBatchSummary;
import com.trustedrouter.batches.SealedCheckException;
import com.trustedrouter.batches.SealedCryptoUnavailableException;
import com.trustedrouter.batches.SealedFormatException;
import com.trustedrouter.batches.SealedJobFileException;
import com.trustedrouter.errors.InternalException;
import com.trustedrouter.internal.SingleSender.Reply;
import com.trustedrouter.internal.batches.StandInGateway.Limit;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What a client reads of a sealed batch: its state, its signed summary, its answers, and the batch that it
 * replaces, against a stand-in gateway.
 */
class JobReadsTest {
    @TempDir
    Path folder;
    private World world;
    private StandInGateway gateway;
    private final Holder.Signer other = new Holder.Signer();

    @BeforeEach
    void begin() throws IOException {
        world = new World(folder);
        gateway = world.gateway;
    }

    private static SealedBatchReadException readError(String reason, Outcome outcome, String text, ThrowingCallable call) {
        SealedBatchReadException error = (SealedBatchReadException) refused(reason, text, "", call);
        assertThat(error.getOutcome()).isEqualTo(outcome);
        return error;
    }

    private static SealedCheckException check(int number, String reason, ThrowingCallable call) {
        SealedBatchException error = refused(reason, call);
        assertThat(error).isInstanceOf(SealedCheckException.class);
        assertThat(((SealedCheckException) error).getCheck()).isEqualTo(number);
        return (SealedCheckException) error;
    }

    private static List<SealedBatchResult> all(SealedBatchResults results) throws IOException {
        List<SealedBatchResult> taken = new ArrayList<>();
        for (SealedBatchResult one = results.read(); one != null; one = results.read()) { taken.add(one); }
        return taken;
    }

    private void answersWith(JsonObject document) {
        gateway.readAnswers.add(always(reply(200, document)));
    }

    // --- refresh ------------------------------------------------------------------------------------------------------

    @Test
    void whileAJobRunsItsReceiptIsCheckedAndTheRestIsTheGatewaysWord() throws Exception {
        World.Given given = world.accepted();
        SealedBatchStatus status = given.job().refresh();
        assertThat(status.getId()).isEqualTo(given.batch().view.batchId);
        assertThat(status.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(status.getStatus()).isEqualTo("in_progress");
        assertThat(status.isEnded()).isFalse();
        assertThat(status.getRequestCounts()).hasToString("{\"total\":3,\"completed\":0,\"failed\":0}");
        assertThat(status.getSummary()).isNull();
        assertThat(status.isReceiptVerified()).isTrue();
        assertThat(status.getReplaced()).isNull();
        assertThat(status.getRetryAfterSeconds()).isNull();
        assertThat(gateway.asked).containsExactly("GET /api/beta/batches/" + given.batch().view.batchId);
    }

    @Test
    void theServersHintForTheNextReadIsHandedOn() throws Exception {
        World.Given given = world.accepted();
        gateway.readAnswers.add(always(reply(200, running(given.batch()), 9)));
        assertThat(given.job().refresh().getRetryAfterSeconds()).isEqualTo(9.0);
    }

    @Test
    void aFinishedJobsStatusIsTheOneOfItsSignedSummary() throws Exception {
        World.Given given = world.accepted();
        JsonObject read = finished(given.batch(), gateway.summaryOf(given.batch(), given.batch().by,
                summary -> summary.addProperty("status", "expired")), new JsonArray());
        read.addProperty("status", "x");
        answersWith(read);
        SealedBatchStatus status = given.job().refresh();
        assertThat(status.getStatus()).isEqualTo("expired");
        assertThat(status.isEnded()).isTrue();
        assertThat(status.isReceiptVerified()).isFalse();
        SealedBatchSummary summary = status.getSummary();
        assertThat(summary).hasToString("SealedBatchSummary{status=expired, count=3, completed=3, failed=0, "
                + "createdAt=1801100000, finalizedAt=1801100600, endedAt=1801100600, usage=" + summary.getUsage() + "}");
        assertThat(List.of(summary.getUsage().getPromptTokens(), summary.getUsage().getCompletionTokens(),
                summary.getUsage().getCostMicrodollars())).containsExactly(10L, 20L, 30L);
        assertThat(summary.getUsage().isByok()).isFalse();
    }

    @Test
    void aReadSettlesACreateWhoseOutcomeWasNotKnown() throws Exception {
        for (boolean ended : new boolean[] {false, true}) {
            World.Given given = world.sealed(ended + ".json", World.ORDERS, null, null, null);
            given.batch().ended = ended;
            assertThat(given.job().getState()).isEqualTo(SealedBatchState.SEALED);
            assertThat(world.body(ended + ".json")).exists();
            assertThat(given.job().refresh().getState()).isEqualTo(SealedBatchState.ACCEPTED);
            JsonObject stored = world.stored(ended + ".json");
            assertThat(stored.get("state").getAsString()).isEqualTo("accepted");
            assertThat(stored.has("receipt")).isEqualTo(!ended);
            assertThat(world.body(ended + ".json")).doesNotExist();
        }
    }

    @Test
    void aReceiptThatIsVerifiedLaterIsAddedAndThenStays() throws Exception {
        World.Given given = world.accepted(world.sealed(), false);
        assertThat(world.stored().has("receipt")).isFalse();
        assertThat(given.job().refresh().isReceiptVerified()).isTrue();
        String receipt = world.stored().get("receipt").getAsString();
        assertThat(receipt).isEqualTo(StandInGateway.seal(given.batch()).get("receipt").getAsString());
        Disk.Info file = Disk.SYSTEM.look(world.file());
        given.job().refresh();
        assertThat(file.isUnchanged(Disk.SYSTEM.look(world.file()))).isTrue(); // the same file, not one like it
    }

    /** Another program saves this over the job file while the client writes its own. */
    private void meanwhile(byte[] saved, boolean withoutBody) {
        world.time.disk = new Disk() {
            private boolean done;

            @Override
            void write(FileChannel file, byte[] data) throws IOException {
                super.write(file, data);
                if (done) { return; }
                done = true;
                Files.write(world.file(), saved);
                if (withoutBody) { Files.delete(world.body()); }
            }
        };
    }

    @Test
    void aReceiptThatAnotherProgramSavesMeanwhileStays() throws Exception {
        World.Given given = world.sealed();
        given.batch().ended = true; // so this read gives no receipt
        JobFile job = Vectors.jobOf(Files.readAllBytes(world.file()));
        byte[] saved = job.accepted(StandInGateway.seal(given.batch()).get("receipt").getAsString()).encode();
        meanwhile(saved, true);
        SealedBatchJob opened = world.batches().open(world.file());
        assertThat(opened.refresh().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(Files.readAllBytes(world.file())).isEqualTo(saved);
    }

    @Test
    void aReceiptIsAddedToAnAcceptanceWithoutOneThatAnotherProgramSavesMeanwhile() throws Exception {
        World.Given given = world.sealed();
        meanwhile(Vectors.jobOf(Files.readAllBytes(world.file())).accepted(null).encode(), false);
        assertThat(world.batches().open(world.file()).refresh().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(world.stored().get("receipt")).isEqualTo(StandInGateway.seal(given.batch()).get("receipt"));
    }

    @Test
    void aReceiptThatDoesNotVerifyLeavesTheJobAsItWas() throws Exception {
        World.Given given = world.sealed();
        JsonObject read = running(given.batch());
        read.add("seal", StandInGateway.seal(given.batch(), other));
        answersWith(read);
        SealedBatchStatus status = given.job().refresh();
        assertThat(status.getState()).isEqualTo(SealedBatchState.SEALED);
        assertThat(status.isReceiptVerified()).isFalse();
        assertThat(status.getStatus()).isEqualTo("in_progress");
        assertThat(world.stored().get("state").getAsString()).isEqualTo("sealed");
        assertThat(world.body()).exists();
    }

    @Test
    void aSummaryThatFailsItsCheckIsRefusedAndAnAnswerBesideItIsStillEvidence() throws Exception {
        World.Given given = world.sealed();
        JsonObject summary = gateway.summaryOf(given.batch(), other, Holder.AS_IT_IS);
        answersWith(finished(given.batch(), summary, new JsonArray()));
        check(1, "summary_signature", () -> given.job().refresh());
        assertThat(given.job().getState()).isEqualTo(SealedBatchState.SEALED);
        JsonArray one = new JsonArray();
        one.add(gateway.answerOf(given.batch(), 2));
        answersWith(finished(given.batch(), summary, one));
        check(1, "summary_signature", () -> given.job().refresh());
        assertThat(given.job().getState()).isEqualTo(SealedBatchState.ACCEPTED);
    }

    @Test
    void aSummaryOverItsLimitFailsItsFirstCheck() throws Exception {
        World.Given given = world.accepted();
        JsonObject summary = gateway.summaryOf(given.batch());
        JsonObject kept = Vectors.parse("{\"run\":\"9-1\"}");
        kept.addProperty("items", FormatRulesTest.items(Schema.MAX_SUMMARY_BYTES));
        JsonArray all = new JsonArray();
        all.add(kept);
        summary.add("kept", all);
        answersWith(finished(given.batch(), summary, gateway.answersOf(given.batch())));
        assertThat(check(1, "summary_spelling", given.job()::refresh).getDetail()).isEqualTo("too_large");
    }

    @Test
    void nothingIsEvidenceInAnAnswerThatDoesNotSayThatItIsSealed() throws Exception {
        World.Given given = world.sealed();
        JsonObject read = running(given.batch());
        read.addProperty("sealed", false);
        answersWith(read);
        assertThat(given.job().refresh().getState()).isEqualTo(SealedBatchState.SEALED);
        JsonArray one = new JsonArray();
        one.add(gateway.answerOf(given.batch(), 2)); // signed for this batch
        read.add("results", one);
        answersWith(read);
        assertThat(given.job().refresh().getState()).isEqualTo(SealedBatchState.SEALED);
        read.addProperty("sealed", true);
        answersWith(read);
        assertThat(given.job().refresh().getState()).isEqualTo(SealedBatchState.ACCEPTED);
    }

    @Test
    void answersThatCannotBeReadAreRefused() throws Exception {
        World.Given given = world.accepted();
        gateway.readAnswers.add(always(reply(200, "no")));
        refused("not_json", () -> given.job().refresh());
        gateway.readAnswers.add(always(reply(200, "\ufeff{}")));
        refused("byte_order_mark", () -> given.job().refresh());
        gateway.readAnswers.add(always(Reply.answer(200, null, new byte[] {0x22, (byte) 0xff, 0x22})));
        refused("not_utf8", () -> given.job().refresh());
        gateway.readLimit = 100;
        gateway.readAnswers.add(always(Reply.answer(200, null, new byte[101])));
        refused("too_large", "read answer exceeds 100 bytes", "", () -> given.job().refresh());
        gateway.readAnswers.add(always(Reply.answer(200, null, new byte[101])));
        refused("too_large", "read answer exceeds 100 bytes", "", () -> given.job().results());
        for (Limit limit : Limit.values()) {
            for (boolean over : new boolean[] {false, true, true}) {
                gateway.readAnswers.add((body, view) -> gateway.atLimit(limit, over, running(given.batch())));
            }
            assertThat(given.job().refresh().isReceiptVerified()).as(limit.name()).isTrue();
            for (ThrowingCallable call : List.<ThrowingCallable>of(given.job()::refresh, given.job()::results)) {
                String message = refused("too_large", call).getMessage();
                assertThat(message).endsWith("read" + gateway.told(limit));
            }
            byte[] most = gateway.atLimit(limit, false, gateway.finished(given.batch())).body();
            assertThat(given.job().verify(most).getCount()).isEqualTo(3);
            byte[] saved = gateway.atLimit(limit, true, gateway.finished(given.batch())).body();
            assertThat(refused("too_large", () -> given.job().verify(saved))).hasMessageEndingWith("saved" + gateway.told(limit));
        }
    }

    // --- the gateway says no --------------------------------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
        "410 | batch_deleted | DELETED | batch_deleted | was deleted",
        "410 | batch_expired | EXPIRED | batch_expired | 28-day read window",
        "410 | sealing_key_lost | KEY_LOST | sealing_key_lost | contact support with the batch ID",
        "410 | not_found | STOPPED | not_found | the read was answered 410 not_found",
        "403 | batch_deleted | STOPPED | batch_deleted | the read was answered 403 batch_deleted",
        "401 | invalid_api_key | STOPPED | invalid_api_key | 401 invalid_api_key",
        "500 | - | STOPPED | 500 | answered 500",
        "400 | a code of its own | STOPPED | unknown_code | 400 with a code that this library does not name",
        "307 | - | STOPPED | 307 | answered 307",
        "202 | - | STOPPED | 202 | answered 202",
    })
    void aReadThatIsAnswered(int status, String code, Outcome outcome, String reason, String text) throws Exception {
        World.Given given = world.accepted();
        StandInGateway.Answer answer = always(code == null ? reply(status, "") : refuse(status, code));
        gateway.readAnswers.add(answer);
        gateway.readAnswers.add(answer);
        for (ThrowingCallable call : List.<ThrowingCallable>of(() -> given.job().refresh(), () -> given.job().results())) {
            SealedBatchReadException error = readError(reason, outcome, text, call);
            assertThat(error.getStatusCode()).isEqualTo(status);
            assertThat(error.isProofOfAcceptance()).isFalse();
            assertThat(error.getPayload()).isNull();
            assertThat(error.getMessage()).doesNotContain("words of the gateway").doesNotContain("a code of its own");
        }
        assertThat(gateway.asked).hasSize(2);
        assertThat(given.job().getState()).isEqualTo(SealedBatchState.ACCEPTED);
    }

    @Test
    void aPoolOrdersReadWindowIsShorter() throws Exception {
        World.Given given = world.sealed("pool.json", World.ORDERS, new PoolTerms("85%", "4h", "cancel", null), null, null);
        gateway.readAnswers.add(always(refuse(410, "batch_expired")));
        readError("batch_expired", Outcome.EXPIRED, "The 25-day read window from endedAt has closed", () -> given.job().refresh());
    }

    @Test
    void a404ProvesNothingUnlessTheJobFileHoldsTheEpochsReceipt() throws Exception {
        StandInGateway.Answer absent = always(refuse(404, "not_found"));
        World.Given sealed = world.sealed("a.json", World.ORDERS, null, null, null);
        gateway.readAnswers.add(absent);
        assertThat(readError("not_found", Outcome.NOT_FOUND, "A 404 is not signed and proves nothing",
                () -> sealed.job().refresh()).isProofOfAcceptance()).isFalse();
        World.Given accepted = world.accepted(world.sealed("b.json", World.ORDERS, null, null, null), true);
        gateway.readAnswers.add(absent);
        assertThat(readError("not_found", Outcome.NOT_FOUND, "holds proof, signed by the epoch",
                () -> accepted.job().refresh()).isProofOfAcceptance()).isTrue();
        World.Given without = world.accepted(world.sealed("c.json", World.ORDERS, null, null, null), false);
        gateway.readAnswers.add(absent);
        assertThat(readError("not_found", Outcome.NOT_FOUND, "accepted batch without a saved receipt",
                () -> without.job().refresh()).isProofOfAcceptance()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 429, 502, 503, 504})
    void aReadIsMadeAgainAfter(int status) throws Exception {
        World.Given given = world.accepted();
        StandInGateway.Answer answer = status == 0 ? lost() : always(refuse(status, "unit"));
        gateway.readAnswers.add(answer);
        gateway.readAnswers.add(answer);
        assertThat(given.job().refresh().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(gateway.asked).hasSize(3);
        assertThat(world.time.pauses).containsExactly(1000L, 2000L);
    }

    @Test
    void thePausesBetweenTwoReadsGrowTo30Seconds() throws Exception {
        World.Given given = world.accepted();
        for (int count = 0; count < 8; count++) { gateway.readAnswers.add(lost()); }
        assertThat(given.job().refresh(Duration.ofHours(1)).getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(world.time.pauses).containsExactly(1000L, 2000L, 4000L, 8000L, 16_000L, 30_000L, 30_000L, 30_000L);
    }

    @Test
    void aReadGoesOnFor60SecondsUnlessATimeIsGiven() throws Exception {
        World.Given given = world.accepted();
        for (int count = 0; count < 20; count++) {
            gateway.readAnswers.add(always(reply(503, error("unit"), 5)));
        }
        SealedBatchReadException error = readError("unavailable", Outcome.UNAVAILABLE, "503 with a code",
                () -> given.job().refresh());
        assertThat(error.getStatusCode()).isEqualTo(503);
        assertThat(world.time.pauses).containsExactly(5000L, 5000L, 5000L, 8000L, 16_000L);
        gateway.asked.clear();
        readError("unavailable", Outcome.UNAVAILABLE, "", () -> given.job().refresh(Duration.ZERO));
        assertThat(gateway.asked).hasSize(1);
        gateway.readAnswers.clear();
        gateway.readAnswers.add(lost());
        assertThat(readError("unavailable", Outcome.UNAVAILABLE, "no answer (SocketException)",
                () -> given.job().results(Duration.ZERO)).getStatusCode()).isZero();
    }

    /** The clock of a call's time begins anywhere, below zero too. */
    @ParameterizedTest
    @ValueSource(doubles = {61, 1e300, Double.POSITIVE_INFINITY})
    void aHintBeyondTheCallsTimeEndsItWithoutAPause(double hint) throws Exception {
        World.Given given = world.accepted();
        for (long begin : new long[] {-5_000_000, 0, 5_000_000}) {
            world.time.now = begin;
            gateway.asked.clear();
            gateway.readAnswers.add(always(reply(503, error("unit"), hint)));
            readError("unavailable", Outcome.UNAVAILABLE, "503 with a code", () -> given.job().refresh());
            gateway.readAnswers.add(always(reply(200, running(given.batch()), hint)));
            readError("timeout", Outcome.TIMEOUT, "had not ended", () -> given.job().await(Duration.ofSeconds(60)));
            assertThat(world.time.pauses).isEmpty();
            assertThat(gateway.asked).hasSize(2);
        }
    }

    @Test
    void aHintIsAFloorUnderTheClientsOwnPauseAndADayAtMost() {
        assertThat(CallTime.pause(null, 1000)).isEqualTo(1000);
        for (double less : new double[] {0, 0.5, -7, -1e300, Double.NaN}) {
            assertThat(CallTime.pause(less, 1000)).as("%s", less).isEqualTo(1000);
        }
        assertThat(CallTime.pause(1.0001, 1000)).isEqualTo(1001);
        assertThat(CallTime.pause(86_400.0, 1000)).isEqualTo(86_400_000);
        assertThat(CallTime.pause(86_401.0, 1000)).isEqualTo(86_400_000);
    }

    @Test
    void aPauseThatEndsLateLeavesNoTimeForAnotherRead() throws Exception {
        World.Given given = world.accepted();
        world.time.late = 10_000;
        gateway.readAnswers.add(lost());
        readError("unavailable", Outcome.UNAVAILABLE, "", () -> given.job().refresh(Duration.ofSeconds(5)));
        assertThat(gateway.asked).hasSize(1);
    }

    @Test
    void aTimeThatMeansNothingIsRefusedAndTheLongestOneIsTaken() throws Exception {
        World.Given given = world.accepted();
        for (Duration odd : Arrays.asList(null, Duration.ofMillis(-1))) {
            assertThatThrownBy(() -> given.job().refresh(odd)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> given.job().await(odd)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> given.job().results(odd)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(gateway.asked).isEmpty();
        gateway.readAnswers.add(lost());
        given.job().refresh(Duration.ofSeconds(Long.MAX_VALUE));
        assertThat(gateway.asked).hasSize(2);
    }

    // --- ending a call ----------------------------------------------------------------------------------------------------

    /** The call ends as cancelled, and the thread keeps its interrupt. */
    private static void cancelled(ThrowingCallable call) {
        Throwable thrown = catchThrowable(call);
        assertThat(Thread.interrupted()).isTrue();
        assertThat(thrown).isInstanceOf(InternalException.class).hasMessage("TrustedRouter request cancelled");
        assertThat(((InternalException) thrown).getStatusCode()).isEqualTo(499);
    }

    @Test
    void anInterruptEndsAReadAndTheNextOneToo() throws Exception {
        World.Given given = world.accepted();
        gateway.readAnswers.add((body, view) -> {
            Thread.currentThread().interrupt();
            return refuse(503, "unit");
        });
        cancelled(() -> given.job().refresh());
        Thread.currentThread().interrupt();
        cancelled(() -> given.job().refresh());
        Thread.currentThread().interrupt();
        cancelled(() -> given.job().await(Duration.ofMinutes(1)));
        Thread.currentThread().interrupt();
        cancelled(() -> given.job().results());
        assertThat(gateway.asked).hasSize(1);
    }

    /** It comes once the answer to the read is here, so only the check of the signatures can see it. */
    @Test
    void anInterruptEndsTheCheckOfTheSignatures() throws Exception {
        World.Given given = world.accepted();
        StandInGateway.Job batch = given.batch();
        gateway.onAnswerHere = () -> Thread.currentThread().interrupt();
        // The first answer is not genuine, and nobody finds that out any more.
        JsonArray answers = gateway.answersOf(batch);
        answers.set(0, StandInGateway.answerOf(batch, 0, other, "", "{}", batch.view.parsed.resultPublic));
        answersWith(finished(batch, gateway.summaryOf(batch), answers));
        cancelled(given.job()::results);
        // The summary is not genuine, so each answer is looked at for what it proves.
        answersWith(finished(batch, gateway.summaryOf(batch, other, Holder.AS_IT_IS), gateway.answersOf(batch)));
        cancelled(given.job()::refresh);
        assertThat(gateway.asked).hasSize(2);
    }

    /** The first of these answers is not genuine, and while it is checked its number is asked for. */
    @Test
    void anInterruptEndsTheSearchForAProofBetweenOneAnswerAndTheNext() throws Exception {
        StandInGateway.Job batch = world.accepted().batch();
        JsonArray answers = gateway.answersOf(batch);
        JsonObject first = StandInGateway.answerOf(batch, 0, other, "", "{}", batch.view.parsed.resultPublic);
        answers.set(0, first);
        JsonObject read = finished(batch, gateway.summaryOf(batch, other, Holder.AS_IT_IS), answers);
        assertThat(JobReader.proofIn(read, batch.view)).isEqualTo(new JobReader.Proof("answer", null));
        first.add("index", new JsonPrimitive(new Number() {
            private static final long serialVersionUID = 1L;
            @Override public int intValue() { return 0; }
            @Override public long longValue() { return 0; }
            @Override public float floatValue() { return 0; }
            @Override public double doubleValue() { return 0; }
            @Override public String toString() {
                Thread.currentThread().interrupt();
                return "0";
            }
        }));
        cancelled(() -> JobReader.proofIn(read, batch.view));
    }

    /** With many answers that check takes a minute or more, so a call can be ended before each of them. */
    @Test
    void theCheckOfTheSignaturesGoesOnFromOneAnswerToTheNext() throws Exception {
        StandInGateway.Job batch = world.accepted().batch();
        JsonArray answers = gateway.answersOf(batch);
        answers.set(1, StandInGateway.answerOf(batch, 1, other, "", "{}", batch.view.parsed.resultPublic));
        ApiAnswers.FinishedRead read = ApiAnswers.finished(finished(batch, gateway.summaryOf(batch), answers));
        AtomicInteger begun = new AtomicInteger();
        IOException ended = new IOException("unit");
        assertThatThrownBy(() -> FinishedJob.check(read, batch.view, () -> {
            if (begun.incrementAndGet() == 2) { throw ended; }
        })).isSameAs(ended);
        begun.set(0);
        SealedCheckException error = check(3, "answer_signature",
                () -> FinishedJob.check(read, batch.view, begun::incrementAndGet));
        assertThat(error.getIndex()).isEqualTo(1);
        assertThat(begun).hasValue(2);
    }

    @Test
    void aCallThatWasEndedBeforeLooksAtNoFile() throws Exception {
        SealedBatchJob job = world.accepted().job();
        Files.delete(world.file());
        for (ThrowingCallable call : List.<ThrowingCallable>of(job::refresh, () -> job.await(Duration.ofMinutes(1)), job::results)) {
            refused("job_file_missing", call);
            Thread.currentThread().interrupt();
            cancelled(call);
        }
        assertThat(gateway.asked).isEmpty();
    }

    @Test
    void whatIsReadFromTheFileAloneIsNotCutShortByAnInterrupt() throws Exception {
        World.Given given = world.accepted();
        byte[] saved = Holder.json(gateway.finished(given.batch()));
        Thread.currentThread().interrupt();
        SealedBatchState state = given.job().getState();
        SealedBatchSummary summary = given.job().verify(saved);
        SealedBatchJob opened = world.batches().open(world.file());
        assertThat(Thread.interrupted()).isTrue();
        assertThat(state).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(summary.getCount()).isEqualTo(3);
        assertThat(opened.getId()).isEqualTo(given.job().getId());
    }

    // --- await --------------------------------------------------------------------------------------------------------------

    @Test
    void awaitReadsUntilTheJobHasEndedAtLongerAndLongerPauses() throws Exception {
        World.Given given = world.accepted();
        for (int count = 0; count < 12; count++) { answersWith(running(given.batch())); }
        given.batch().ended = true;
        SealedBatchStatus status = given.job().await(Duration.ofHours(1));
        assertThat(status.isEnded()).isTrue();
        assertThat(status.getStatus()).isEqualTo("completed");
        assertThat(gateway.asked).hasSize(13);
        assertThat(world.time.pauses.subList(0, 4)).containsExactly(2000L, 3000L, 4500L, 6750L);
        assertThat(world.time.pauses).hasSize(12).allMatch(pause -> pause <= 60_000).endsWith(60_000L);
    }

    @Test
    void awaitGivesUpWhenNoFurtherReadFitsInItsTime() throws Exception {
        World.Given given = world.accepted();
        readError("timeout", Outcome.TIMEOUT, "its status was in_progress, as the gateway said it; not signed",
                () -> given.job().await(Duration.ofSeconds(6)));
        assertThat(gateway.asked).hasSize(3);
        assertThat(world.time.pauses).containsExactly(2000L, 3000L);
    }

    @Test
    void awaitPausesForAsLongAsTheGatewaySaysAndNoLongerThanItsOwnTime() throws Exception {
        World.Given given = world.accepted();
        gateway.readAnswers.add(always(reply(200, running(given.batch()), 7)));
        given.batch().ended = true;
        assertThat(given.job().await(Duration.ofMinutes(1)).isEnded()).isTrue();
        assertThat(world.time.pauses).containsExactly(7000L);
        assertThat(gateway.asked).hasSize(2);
        gateway.readAnswers.add(always(reply(200, running(given.batch()), 7)));
        readError("timeout", Outcome.TIMEOUT, "", () -> given.job().await(Duration.ofSeconds(6)));
        assertThat(world.time.pauses).containsExactly(7000L); // no pause, and no further read
        assertThat(gateway.asked).hasSize(3);
    }

    @Test
    void readingTheJobFileAgainBeforeAReadTakesOfTheTimeToo() throws Exception {
        world.accepted();
        world.time.disk = new Disk() {
            @Override
            byte[] content(Path file, int size) throws IOException {
                if (file.equals(world.file()) && world.time.pauses.size() == 1) { world.time.now += 60_000; }
                return super.content(file, size);
            }
        };
        SealedBatchJob job = world.batches().open(world.file());
        readError("timeout", Outcome.TIMEOUT, "", () -> job.await(Duration.ofSeconds(6)));
        assertThat(gateway.asked).hasSize(1);
        assertThat(world.time.pauses).containsExactly(2000L);
    }

    @Test
    void aStatusThatTheLibraryDoesNotNameReachesNoError() throws Exception {
        World.Given given = world.accepted();
        JsonObject odd = running(given.batch());
        odd.addProperty("status", "unit words");
        answersWith(odd);
        readError("timeout", Outcome.TIMEOUT, "its status was unknown,", () -> given.job().await(Duration.ZERO));
        answersWith(odd);
        readError("not_finished", Outcome.NOT_FINISHED, "its status is unknown,", () -> given.job().results());
        answersWith(odd);
        SealedBatchStatus status = given.job().refresh();
        assertThat(status.getStatus()).isEqualTo("unit words");
        assertThat(status.toString()).doesNotContain("unit words");
    }

    // --- the results ------------------------------------------------------------------------------------------------------------

    @Test
    void resultsComeInRequestOrderEachVerifiedAndOpened() throws Exception {
        World.Given given = world.accepted();
        JsonArray answers = new JsonArray();
        for (int index : new int[] {2, 0, 1}) { answers.add(gateway.answerOf(given.batch(), index)); }
        answersWith(finished(given.batch(), gateway.summaryOf(given.batch()), answers));
        List<SealedBatchResult> results = all(given.job().results());
        assertThat(results).extracting(SealedBatchResult::getIndex).containsExactly(0, 1, 2);
        assertThat(results).extracting(SealedBatchResult::getCustomId).containsExactly("first", "second", "third");
        for (SealedBatchResult result : results) {
            JsonObject request = Vectors.parse(World.ORDERS.get(result.getIndex()));
            assertThat(result.getResponse().get("status_code").getAsInt()).isEqualTo(200);
            assertThat(result.getResponse().getAsJsonObject("body").get("echo")).isEqualTo(request.get("body"));
            assertThat(result.getError()).isNull();
            assertThat(result.getRun()).isEmpty();
            assertThat(result).hasToString("SealedBatchResult{index=" + result.getIndex() + ", run=}");
        }
        byte[] plaintext = results.get(1).getPlaintext();
        assertThat(Vectors.string(plaintext)).isEqualTo(StandInGateway.plaintext(given.batch(), 1));
        plaintext[0] = 0;
        assertThat(results.get(1).getPlaintext()[0]).isEqualTo((byte) '{');
    }

    @Test
    void theResultsSettleACreateWhoseOutcomeWasNotKnownToo() throws Exception {
        World.Given given = world.sealed();
        given.batch().ended = true;
        assertThat(all(given.job().results())).hasSize(3);
        assertThat(world.stored().get("state").getAsString()).isEqualTo("accepted");
        assertThat(world.stored().has("receipt")).isFalse();
        assertThat(world.body()).doesNotExist();
    }

    @Test
    void aLoopTakesTheResultsOnce() throws Exception {
        World.Given given = world.accepted();
        given.batch().ended = true;
        SealedBatchResults results = given.job().results();
        List<Integer> seen = new ArrayList<>();
        for (SealedBatchResult result : results) { seen.add(result.getIndex()); }
        assertThat(seen).containsExactly(0, 1, 2);
        assertThat(results.read()).isNull();
        assertThatThrownBy(results::iterator).isInstanceOf(IllegalStateException.class);
        SealedBatchResults mixed = given.job().results();
        assertThat(mixed.read().getIndex()).isZero();
        Iterator<SealedBatchResult> rest = mixed.iterator();
        assertThat(rest.next().getIndex()).isEqualTo(1);
        assertThat(rest.next().getIndex()).isEqualTo(2);
        assertThat(rest.hasNext()).isFalse();
        assertThatThrownBy(rest::next).isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void anAnswerThatIsNoResultObjectIsGivenAsItOpened() throws Exception {
        List<String> texts = List.of("[]", "{\"custom_id\":7,\"response\":[1],\"error\":\"no\"}", "{\"error\":{\"code\":\"unit\"}}",
                "not JSON", "\ufeff{}");
        World.Given given = world.accepted(world.sealed("odd.json", List.of("{}", "{}", "{}", "{}", "{}"), null, null, null), true);
        JsonArray answers = new JsonArray();
        for (int index = 0; index < texts.size(); index++) {
            answers.add(StandInGateway.answerOf(given.batch(), index, given.batch().by, "", texts.get(index),
                    given.batch().view.parsed.resultPublic));
        }
        answersWith(finished(given.batch(), gateway.summaryOf(given.batch()), answers));
        List<SealedBatchResult> results = all(given.job().results());
        assertThat(results).extracting(SealedBatchResult::getCustomId).containsOnlyNulls();
        assertThat(results).extracting(SealedBatchResult::getResponse).containsOnlyNulls();
        assertThat(results.get(2).getError()).hasToString("{\"code\":\"unit\"}");
        assertThat(results).extracting(result -> Vectors.string(result.getPlaintext())).isEqualTo(texts);
    }

    /** An answer whose response is a list in a list, and so on, with this in the innermost one. */
    private static String nested(int lists, String innermost) {
        return "{\"custom_id\":\"deep\",\"response\":{\"a\":" + "[".repeat(lists) + innermost + "]".repeat(lists) + "}}";
    }

    /** The limits on what the gateway says do not hold for an answer that a provider gave, once it has opened. */
    @Test
    void anAnswerIsGivenHoweverManyValuesItHasAndHoweverDeepTheyAre() throws Exception {
        // An empty list or object is a level too: the second and the third have 1000, and the others have one more.
        List<String> texts = List.of("{\"custom_id\":\"many\",\"response\":{\"all\":[" + "0,".repeat(1_000_001) + "0]}}",
                nested(997, "[]"), nested(997, "{}"), nested(998, "[]"), nested(998, "{}"));
        World.Given given = world.accepted(world.sealed("large.json", List.of("{}", "{}", "{}", "{}", "{}"), null, null, null),
                true);
        JsonArray answers = new JsonArray();
        for (int index = 0; index < texts.size(); index++) {
            answers.add(StandInGateway.answerOf(given.batch(), index, given.batch().by, "", texts.get(index),
                    given.batch().view.parsed.resultPublic));
        }
        answersWith(finished(given.batch(), gateway.summaryOf(given.batch()), answers));
        List<SealedBatchResult> results = all(given.job().results());
        // Below 1000 levels the reader does not go, so of the last two there is the text alone.
        assertThat(results).extracting(SealedBatchResult::getCustomId).containsExactly("many", "deep", "deep", null, null);
        assertThat(results.get(0).getResponse().getAsJsonArray("all").size()).isEqualTo(1_000_002);
        for (int index = 0; index < texts.size(); index++) {
            assertThat(Vectors.string(results.get(index).getPlaintext()).equals(texts.get(index))).isTrue();
        }
    }

    /** Three numbers have less. Of anything longer nothing is held while the answer to another read comes. */
    @Test
    void theCountsAreGivenUpTo4KiB() throws Exception {
        World.Given given = world.accepted();
        // As the library writes them, in ASCII: six bytes for each letter with an accent, and two for the quotation marks.
        for (int accents : new int[] {0, 682}) {
            for (int length : new int[] {4096, 4097}) {
                JsonObject read = running(given.batch());
                read.addProperty("request_counts", "\u00e9".repeat(accents) + "x".repeat(length - 6 * accents - 2));
                answersWith(read);
                assertThat(given.job().refresh().getRequestCounts())
                        .isEqualTo(length > 4096 ? null : read.get("request_counts"));
            }
        }
        JsonObject read = running(given.batch());
        read.remove("request_counts");
        answersWith(read);
        assertThat(given.job().refresh().getRequestCounts()).isNull();
    }

    /** The memory is for the text of an answer and for its values together. */
    @Test
    void anAnswerWhoseValuesWouldTakeTooMuchMemoryIsGivenAsItsTextAlone() throws Exception {
        List<String> texts = new ArrayList<>();
        for (int zeros : new int[] {1_000, 100_000}) {
            texts.add("{\"custom_id\":\"many\",\"response\":{\"all\":[" + "0,".repeat(zeros) + "0]}}");
        }
        texts.add("{\"custom_id\":\"few\"}");
        World.Given given = world.accepted(world.sealed("many.json", List.of("{}", "{}", "{}"), null, null, null), true);
        JsonArray answers = new JsonArray();
        for (String text : texts) {
            answers.add(StandInGateway.answerOf(given.batch(), answers.size(), given.batch().by, "", text,
                    given.batch().view.parsed.resultPublic));
        }
        long most = StandInGateway.memoryOf(Vectors.parse(texts.get(0))) + texts.get(0).length();
        for (long memory : new long[] {most, most - 1}) {
            gateway.usualLimits();
            answersWith(finished(given.batch(), gateway.summaryOf(given.batch()), answers));
            SealedBatchResults results = given.job().results();
            gateway.readMemory = memory;
            for (String text : texts) {
                SealedBatchResult result = results.read();
                assertThat(Arrays.equals(result.getPlaintext(), utf8(text))).isTrue();
                boolean fits = text.equals(texts.get(2)) || (text.equals(texts.get(0)) && memory == most);
                assertThat(result.getCustomId() != null).as(result + " in " + memory).isEqualTo(fits);
                assertThat(result.getResponse() != null).isEqualTo(fits && text.contains("response"));
            }
            assertThat(results.read()).isNull();
        }
    }

    @Test
    void theAnswersOfAPoolOrderComeFromTheRunsThatItsSummaryKeeps() throws Exception {
        World.Given given = world.accepted(world.sealed("pool.json", World.ORDERS, new PoolTerms("85%", "24h", "cancel", null),
                null, null), true);
        given.batch().ended = true;
        assertThat(all(given.job().results())).extracting(SealedBatchResult::getRun).containsExactly("9-1", "9-1", "9-1");
        gateway.run = "9-2";
        JsonArray answers = gateway.answersOf(given.batch());
        gateway.run = "9-1";
        answersWith(finished(given.batch(), gateway.summaryOf(given.batch()), answers));
        check(3, "answer_run", () -> given.job().results());
    }

    @Test
    void nothingIsGivenOfASetWithOneThatFails() throws Exception {
        World.Given given = world.sealed();
        StandInGateway.Job batch = given.batch();
        answersWith(finished(batch, gateway.summaryOf(batch, other, Holder.AS_IT_IS), gateway.answersOf(batch)));
        check(1, "summary_signature", () -> given.job().results());
        // What did verify in the read is still evidence that the batch exists.
        assertThat(given.job().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        JsonArray two = gateway.answersOf(batch);
        two.remove(1);
        answersWith(finished(batch, gateway.summaryOf(batch), two));
        check(2, "answer_set", () -> given.job().results());
        JsonArray three = gateway.answersOf(batch);
        three.set(2, StandInGateway.answerOf(batch, 2, other, "", "{}", batch.view.parsed.resultPublic));
        answersWith(finished(batch, gateway.summaryOf(batch), three));
        check(3, "answer_signature", () -> given.job().results());
    }

    /** Each is signed by the epoch's own key. */
    @Test
    void aSummaryOfAnythingButThisJobIsRefused() throws Exception {
        World.Given given = world.sealed();
        Map<String, Consumer<JsonObject>> changes = Map.of(
                "summary_batch_id", summary -> summary.addProperty("batch_id", "batch_" + "0".repeat(32)),
                "summary_header_hash", summary -> summary.addProperty("header_hash", "0".repeat(64)),
                "summary_epoch", summary -> summary.addProperty("epoch", "0".repeat(32)),
                "summary_count", summary -> {
                    summary.addProperty("count", 4);
                    summary.addProperty("completed", 4);
                });
        for (Map.Entry<String, Consumer<JsonObject>> change : changes.entrySet()) {
            JsonObject summary = gateway.summaryOf(given.batch(), given.batch().by, change.getValue());
            answersWith(finished(given.batch(), summary, new JsonArray()));
            check(1, change.getKey(), () -> given.job().refresh());
            assertThat(given.job().getState()).as(change.getKey()).isEqualTo(SealedBatchState.SEALED);
        }
    }

    @Test
    void aFinishedReadHasOneAnswerForEachRequestAndNoOther() throws Exception {
        World.Given given = world.accepted();
        StandInGateway.Job batch = given.batch();
        BatchView view = batch.view;
        JsonArray twice = gateway.answersOf(batch);
        twice.add(gateway.answerOf(batch, 1)); // as good as the first one
        JsonArray beyond = gateway.answersOf(batch);
        JsonObject fourth = gateway.answerOf(batch, 1);
        fourth.addProperty("index", 3);
        beyond.add(fourth);
        for (JsonArray answers : List.of(twice, beyond)) {
            answersWith(finished(batch, gateway.summaryOf(batch), answers));
            check(2, "answer_set", () -> given.job().results());
        }
        // An encapsulation of another suite's length. The signature covers it.
        JsonArray longer = gateway.answersOf(batch);
        byte[] enc = new byte[Suite.XWING.encLength];
        JsonObject first = longer.get(0).getAsJsonObject();
        first.addProperty("enc", Bytes.base64(enc));
        first.addProperty("sig", Bytes.base64(batch.by.sign(Canonical.answer(view.batchId, view.headerHash, 0, 3, "", enc,
                Vectors.b64(first.get("ciphertext").getAsString())))));
        answersWith(finished(batch, gateway.summaryOf(batch), longer));
        check(3, "answer_enc_length", () -> given.job().results());
    }

    /** A finished job of three, of which the second answer is sealed to another key. */
    private World.Given withOneThatDoesNotOpen() throws Exception {
        World.Given given = world.accepted();
        JsonArray answers = gateway.answersOf(given.batch());
        byte[] another = Hpke.KeyPair.fromSeed(new byte[32]).publicHalf;
        answers.set(1, StandInGateway.answerOf(given.batch(), 1, given.batch().by, "", "{}", another));
        JsonObject read = finished(given.batch(), gateway.summaryOf(given.batch()), answers);
        answersWith(read);
        answersWith(read);
        return given;
    }

    /** It is not left out, nothing after it is given, and the end that it makes does not look like the end of all. */
    @Test
    void anAnswerThatDoesNotOpenEndsTheReadingAtThatAnswer() throws Exception {
        World.Given given = withOneThatDoesNotOpen();
        SealedBatchResults results = given.job().results();
        assertThat(results.read().getIndex()).isZero();
        SealedCheckException error = (SealedCheckException) refused("answer_open", results::read);
        assertThat(error.getCheck()).isEqualTo(4);
        assertThat(error.getIndex()).isEqualTo(1);
        assertThat(catchThrowable(results::read)).isSameAs(error);
        Iterator<SealedBatchResult> rest = results.iterator();
        assertThat(rest.hasNext()).isFalse();
        assertThat(catchThrowable(rest::next)).isInstanceOf(UncheckedIOException.class).hasCause(error);
        List<Integer> seen = new ArrayList<>();
        assertThatThrownBy(() -> {
            for (SealedBatchResult result : given.job().results()) { seen.add(result.getIndex()); }
        }).isInstanceOf(UncheckedIOException.class).hasCauseInstanceOf(SealedCheckException.class);
        assertThat(seen).containsExactly(0);
    }

    @Test
    void aLoopThatGoesOnAfterAnErrorComesToItsEnd() throws Exception {
        Iterator<SealedBatchResult> results = withOneThatDoesNotOpen().job().results().iterator();
        List<String> seen = new ArrayList<>();
        for (int turn = 0; turn < 100 && results.hasNext(); turn++) {
            try {
                seen.add("answer " + results.next().getIndex());
            } catch (UncheckedIOException failed) {
                seen.add("an error");
            }
        }
        assertThat(seen).containsExactly("answer 0", "an error");
    }

    @Test
    void aJobThatHasNotEndedHasNoResultsYet() throws Exception {
        World.Given given = world.accepted();
        readError("not_finished", Outcome.NOT_FINISHED, "its status is in_progress", () -> given.job().results());
    }

    @Test
    void aSavedAnswerIsVerifiedWithoutTheNetwork() throws Exception {
        World.Given given = world.accepted();
        byte[] saved = Holder.json(gateway.finished(given.batch()));
        assertThat(given.job().verify(saved).getStatus()).isEqualTo(SealedBatchSummary.Status.COMPLETED);
        refused("read_answer", () -> given.job().verify(Holder.json(running(given.batch()))));
        refused("not_json", () -> given.job().verify(utf8("no")));
        assertThat(gateway.asked).isEmpty();
    }

    // --- a result key that is kept elsewhere ------------------------------------------------------------------------------------

    /** A result key that is kept elsewhere, and counts how often it is asked. */
    static class KeptElsewhere implements ExternalResultKey {
        final Hpke.KeyPair pair;
        int asked;

        KeptElsewhere() {
            try {
                pair = Hpke.KeyPair.fromSeed(Hpke.randomBytes(new java.security.SecureRandom(), 32));
            } catch (GeneralSecurityException impossible) {
                throw new AssertionError(impossible);
            }
        }

        @Override
        public String getSuite() { return Vectors.X25519; }

        @Override
        public byte[] getPublicKey() { return pair.publicHalf.clone(); }

        @Override
        public String getName() { return "unit hsm slot 1"; }

        @Override
        public byte[] decapsulate(byte[] enc) throws IOException {
            asked++;
            try {
                return Hpke.decapsulate(pair, enc);
            } catch (GeneralSecurityException refused) {
                throw new IOException(refused);
            }
        }
    }

    private World.Given keptElsewhere(ExternalResultKey key) throws Exception {
        World.Given given = world.accepted(world.sealed("orders.sealed.json", World.ORDERS, null, key, null), true);
        given.batch().ended = true;
        return given;
    }

    @Test
    void aResultKeyKeptElsewhereOpensTheAnswers() throws Exception {
        KeptElsewhere key = new KeptElsewhere();
        World.Given given = keptElsewhere(key);
        assertThat(world.stored().getAsJsonObject("result_key")).isEqualTo(Vectors.parse("{\"suite\":\"" + Vectors.X25519
                + "\",\"public_key\":\"" + Bytes.base64(key.pair.publicHalf) + "\",\"external\":\"unit hsm slot 1\"}"));
        assertThat(all(given.job().results())).hasSize(3);
        assertThat(key.asked).isEqualTo(3);
        SealedBatchJob without = world.batches().open(world.file());
        SealedBatchException error = refused("result_key_missing", "kept elsewhere (unit hsm slot 1); pass it as the result key",
                "", without::results);
        assertThat(error).isInstanceOf(SealedJobFileException.class);
        assertThat(all(world.batches().open(world.file(), key).results())).hasSize(3);
    }

    /** What nobody signed never comes to it, and a check of a read that was saved needs no key. */
    @Test
    void aResultKeyKeptElsewhereIsAskedOnlyForAnAnswerThatIsOpened() throws Exception {
        KeptElsewhere key = new KeptElsewhere();
        World.Given given = keptElsewhere(key);
        StandInGateway.Job batch = given.batch();
        JsonArray one = gateway.answersOf(batch);
        one.set(2, StandInGateway.answerOf(batch, 2, other, "", "{}", batch.view.parsed.resultPublic));
        answersWith(finished(batch, gateway.summaryOf(batch), one));
        check(3, "answer_signature", () -> given.job().results());
        answersWith(finished(batch, gateway.summaryOf(batch, other, Holder.AS_IT_IS), gateway.answersOf(batch)));
        check(1, "summary_signature", () -> given.job().results());
        given.job().refresh();
        assertThat(given.job().verify(Holder.json(gateway.finished(batch))).getCount()).isEqualTo(3);
        SealedBatchResults results = given.job().results();
        assertThat(key.asked).isZero();
        for (int opened = 1; opened <= 3; opened++) {
            assertThat(results.read().getIndex()).isEqualTo(opened - 1);
            assertThat(key.asked).isEqualTo(opened);
        }
        assertThat(results.read()).isNull();
        assertThat(key.asked).isEqualTo(3);
    }

    @Test
    void anInterruptBetweenTwoResultsEndsTheReadingBeforeTheNextAnswerIsOpened() throws Exception {
        KeptElsewhere key = new KeptElsewhere();
        SealedBatchResults results = keptElsewhere(key).job().results();
        assertThat(results.read().getIndex()).isZero();
        Thread.currentThread().interrupt();
        cancelled(results::read);
        // The interrupt is over, and the reading stays ended. Asked for again, the results begin at the first one.
        InternalException error = (InternalException) catchThrowable(results::read);
        assertThat(error.getStatusCode()).isEqualTo(499);
        assertThat(results.iterator().hasNext()).isFalse();
        assertThat(key.asked).isEqualTo(1);
        assertThat(all(world.batches().open(world.file(), key).results())).hasSize(3);
    }

    @Test
    void anInterruptWhileAnAnswerIsOpenedGivesNothingOfIt() throws Exception {
        for (boolean fails : new boolean[] {false, true}) {
            KeptElsewhere key = new KeptElsewhere() {
                @Override
                public byte[] decapsulate(byte[] enc) throws IOException {
                    Thread.currentThread().interrupt();
                    if (fails) { throw new IllegalStateException("the key's own"); }
                    return super.decapsulate(enc);
                }
            };
            world = new World(Files.createDirectory(folder.resolve("fails-" + fails)));
            gateway = world.gateway;
            cancelled(keptElsewhere(key).job().results()::read);
        }
    }

    /** A result key that fails the first time that it is asked. */
    static final class FailsOnce extends KeptElsewhere {
        /** What a key can throw: also an error of this library's own, which it got somewhere else. */
        static final List<Exception> OWN = List.of(new IOException("the key's own"), new IllegalStateException("the key's own"),
                new SealedFormatException("hpke_open", "the key's own", null),
                new SealedCheckException(4, "answer_open", "the key's own", 7),
                new SealedJobFileException("the key's own", "result_key_missing", null));
        private final Exception own;

        FailsOnce(Exception own) { this.own = own; }

        @Override
        public byte[] decapsulate(byte[] enc) throws IOException {
            if (asked > 0) { return super.decapsulate(enc); }
            asked++;
            if (own instanceof IOException failed) { throw failed; }
            throw (RuntimeException) own;
        }
    }

    @Test
    void whatTheCallersOwnKeyThrowsGoesOnAsItIsAndEndsTheReading() throws Exception {
        for (int at = 0; at < FailsOnce.OWN.size(); at++) {
            world = new World(Files.createDirectory(folder.resolve("own-" + at)));
            gateway = world.gateway;
            FailsOnce key = new FailsOnce(FailsOnce.OWN.get(at));
            SealedBatchResults results = keptElsewhere(key).job().results();
            for (int time = 0; time < 2; time++) { assertThat(catchThrowable(results::read)).isSameAs(key.own); }
            assertThat(results.iterator().hasNext()).isFalse();
            assertThat(key.asked).isEqualTo(1);
            assertThat(all(world.batches().open(world.file(), key).results())).hasSize(3);
        }
        for (byte[] shared : Arrays.asList(null, new byte[31], new byte[33])) {
            world = new World(Files.createDirectory(folder.resolve("shared-" + (shared == null ? 0 : shared.length))));
            gateway = world.gateway;
            SealedBatchResults odd = keptElsewhere(new KeptElsewhere() {
                @Override
                public byte[] decapsulate(byte[] enc) { return shared; }
            }).job().results();
            assertThatThrownBy(odd::read).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("32 bytes");
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> T undeclared(Throwable thrown) throws T { throw (T) thrown; }

    /** Kotlin's compiler lets a key throw what its interface does not declare. */
    @Test
    void aCheckedExceptionThatAKeyDoesNotDeclareIsTheCauseOfEachLaterError() throws Exception {
        Exception own = new java.util.concurrent.TimeoutException("the key's own");
        SealedBatchResults results = keptElsewhere(new KeptElsewhere() {
            @Override
            public byte[] decapsulate(byte[] enc) { throw JobReadsTest.<RuntimeException>undeclared(own); }
        }).job().results();
        assertThat(catchThrowable(results::read)).isSameAs(own);
        for (int time = 0; time < 2; time++) {
            assertThat(catchThrowable(results::read)).isExactlyInstanceOf(IllegalStateException.class).cause().isSameAs(own);
        }
        assertThat(results.iterator().hasNext()).isFalse();
    }

    /** What a caller's key gave is in no error, in no spelling. */
    static void showsNothingOf(byte[] shared, Throwable thrown) {
        assertThat(Refusals.shown(thrown)).doesNotContain(new String(shared, StandardCharsets.ISO_8859_1),
                Bytes.hex(shared), Bytes.base64(shared), Arrays.toString(shared));
    }

    @Test
    void theSecretThatTheCallersOwnKeyGivesIsInNoError() throws Exception {
        for (int length : new int[] {32, 31, 64}) {
            byte[] shared = Vectors.utf8("unit: a secret of the key's own, which nobody else is to see now");
            byte[] given = Arrays.copyOf(shared, length);
            world = new World(Files.createDirectory(folder.resolve("length-" + length)));
            gateway = world.gateway;
            SealedBatchResults results = keptElsewhere(new KeptElsewhere() {
                @Override
                public byte[] decapsulate(byte[] enc) { return given.clone(); }
            }).job().results();
            Throwable thrown = catchThrowable(results::read);
            assertThat(thrown).isInstanceOf(length == 32 ? SealedCheckException.class : IllegalArgumentException.class);
            showsNothingOf(given, thrown);
        }
    }

    @Test
    void aJobWhoseXWingKeyIsKeptElsewhereIsFollowedAndVerifiedAndItsAnswersDoNotOpen() throws Exception {
        String read = Vectors.cases("answers.json", "cases").stream().filter(one -> one.text("name").equals("managed-xwing"))
                .findFirst().orElseThrow().text("read_response_json");
        for (int count = 0; count < 3; count++) { gateway.readAnswers.add(always(reply(200, read))); }
        Files.writeString(world.file(), JobFileTest.textOf("xwing_external"));
        SealedBatchJob job = world.batches().open(world.file());
        assertThat(job.getResultSuite()).isEqualTo(Suite.XWING.wire);
        assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        SealedBatchStatus status = job.refresh();
        assertThat(status.isEnded()).isTrue();
        assertThat(status.getSummary()).hasToString(job.verify(utf8(read)).toString());
        refused("result_key_missing", job::results);
        ExternalResultKey xwing = new KeptElsewhere() {
            @Override
            public String getSuite() { return Suite.XWING.wire; }
        };
        SealedBatchException error = refused("xwing_unavailable", world.batches().open(world.file(), xwing)::results);
        assertThat(error).isInstanceOf(SealedCryptoUnavailableException.class);
        assertThat(gateway.asked).hasSize(3);
        // With the seed in the file, its key pair cannot be checked, so the same job does not open at all.
        Files.writeString(world.file(), JobFileTest.textOf("xwing_accepted"));
        refused("xwing_unavailable", () -> world.batches().open(world.file()));
    }

    // --- a batch that replaces another --------------------------------------------------------------------------------------------

    private static final String SECOND = "second.sealed.json";
    private World.Given first;

    /** A job that replaces another one whose outcome is not known. */
    private World.Given replacing(String named, boolean renewed) throws Exception {
        first = world.sealed();
        if (renewed) { gateway.renew(); }
        return world.sealed(SECOND, World.ORDERS, null, null,
                new JobFile.Replaces(first.batch().view, named == null ? world.file().toString() : named));
    }

    private static String told(ReplacedBatch report) {
        return report.isAccepted() + " " + report.isJobFileFound() + " " + report.getEvidence();
    }

    @Test
    void eachReadLooksForTheBatchThatIsReplacedToo() throws Exception {
        World.Given given = replacing(null, false);
        gateway.readAnswers.add(always(reply(200, running(given.batch()))));
        gateway.readAnswers.add(always(refuse(404, "not_found")));
        ReplacedBatch report = given.job().refresh().getReplaced();
        assertThat(report.getBatchId()).isEqualTo(first.batch().view.batchId);
        assertThat(report.getJobFile()).isEqualTo(world.file().toString());
        assertThat(told(report)).isEqualTo("false true null");
        assertThat(told(given.job().refresh().getReplaced())).isEqualTo("true true receipt");
        // Once verified it stays known, and only the file is looked for again.
        Files.delete(world.file());
        gateway.readAnswers.add(always(reply(200, running(given.batch()))));
        gateway.readAnswers.add(always(refuse(404, "not_found")));
        assertThat(told(given.job().refresh().getReplaced())).isEqualTo("true false receipt");
        assertThat(gateway.asked).hasSize(6);
        assertThat(world.stored(SECOND).get("state").getAsString()).isEqualTo("accepted");
    }

    @Test
    void aSummaryOrAnAnswerOfTheReplacedBatchIsEvidenceToo() throws Exception {
        World.Given given = replacing(null, false);
        first.batch().ended = true;
        assertThat(told(given.job().refresh().getReplaced())).isEqualTo("true true summary");
        // What was found first stays, and another job object begins anew.
        first.batch().ended = false;
        assertThat(told(given.job().refresh().getReplaced())).isEqualTo("true true summary");
        JsonObject read = finished(first.batch(), gateway.summaryOf(first.batch(), other, Holder.AS_IT_IS),
                gateway.answersOf(first.batch()));
        gateway.readAnswers.add(always(reply(200, running(given.batch()))));
        gateway.readAnswers.add(always(reply(200, read)));
        assertThat(told(world.batches().open(world.file(SECOND)).refresh().getReplaced())).isEqualTo("true true answer");
    }

    @Test
    void theReplacedBatchIsCheckedWithItsOwnEpochsKey() throws Exception {
        World.Given given = replacing(null, true);
        assertThat(first.batch().view.epoch).isNotEqualTo(given.batch().view.epoch);
        for (Holder.Signer by : List.of(other, given.batch().by, first.batch().by)) {
            JsonObject read = running(first.batch());
            read.add("seal", StandInGateway.seal(first.batch(), by));
            gateway.readAnswers.add(always(reply(200, running(given.batch()))));
            gateway.readAnswers.add(always(reply(200, read)));
            assertThat(given.job().refresh().getReplaced().isAccepted()).isEqualTo(by == first.batch().by);
        }
    }

    @Test
    void anErrorOfTheJobsOwnReadTellsWhatWasFoundOfTheBatchThatItReplaces() throws Exception {
        World.Given given = replacing(null, false);
        StandInGateway.Answer absent = always(refuse(404, "not_found"));
        gateway.readAnswers.add(absent);
        gateway.readAnswers.add(absent);
        SealedBatchException error = readError("not_found", Outcome.NOT_FOUND,
                "Nothing that its epoch signed was found for the batch this job replaces", () -> given.job().refresh());
        assertThat(error.getReplaced().isAccepted()).isFalse();
        gateway.readAnswers.add(absent);
        error = readError("not_found", Outcome.NOT_FOUND, "was accepted after all, by something its epoch signed; its job file is "
                + world.file() + ". This job's own state is still sealed.", () -> given.job().refresh());
        assertThat(error.getReplaced().isAccepted()).isTrue();
        assertThat(error.getReplaced().getBatchId()).isEqualTo(first.batch().view.batchId);
        assertThat(error.getStackTrace()[0].getClassName()).isEqualTo(JobReader.class.getName());
        Files.delete(world.file());
        gateway.readAnswers.add(absent);
        readError("not_found", Outcome.NOT_FOUND, "its job file (" + world.file() + ") cannot be found: to open that batch's "
                + "answers put the original job file back, and supply its result key if that was kept elsewhere. This job's own "
                + "state is still sealed.", () -> given.job().refresh());
        readError("timeout", Outcome.TIMEOUT, "was accepted after all", () -> given.job().await(Duration.ZERO));
        gateway.readAnswers.add(always(reply(200, "no")));
        SealedFormatException format = (SealedFormatException) refused("not_json", "was accepted after all", "",
                () -> given.job().refresh());
        assertThat(format.getReplaced().getEvidence()).isEqualTo("receipt");
        JsonObject summary = gateway.summaryOf(given.batch(), other, Holder.AS_IT_IS);
        answersWith(finished(given.batch(), summary, new JsonArray()));
        SealedCheckException check = (SealedCheckException) refused("summary_signature", "was accepted after all", "",
                () -> given.job().refresh());
        assertThat(check.getCheck()).isEqualTo(1);
        assertThat(check.getReplaced().getEvidence()).isEqualTo("receipt");
    }

    /** The state in the error is the one that the read left, by the one answer in it that is genuine. */
    @Test
    void anErrorOfTheJobsOwnReadTellsWhatThatReadProved() throws Exception {
        World.Given given = replacing(null, false);
        JsonArray genuine = new JsonArray();
        genuine.add(gateway.answersOf(given.batch()).get(1));
        answersWith(finished(given.batch(), gateway.summaryOf(given.batch(), other, Holder.AS_IT_IS), genuine));
        SealedCheckException check = (SealedCheckException) refused("summary_signature", "was accepted after all, by something "
                + "its epoch signed; its job file is " + world.file() + ". This job's own state is still accepted.", "",
                () -> given.job().refresh());
        assertThat(check.getCheck()).isEqualTo(1);
        assertThat(told(check.getReplaced())).isEqualTo("true true receipt");
        assertThat(world.stored(SECOND).get("state").getAsString()).isEqualTo("accepted");
        assertThat(world.stored(SECOND).has("receipt")).isFalse();
    }

    /** Nobody has looked at it. That is told, and it is not said that nothing was found. */
    @Test
    void anAnswerAboutTheReplacedBatchThatIsTooLargeIsToldAsThat() throws Exception {
        for (Limit limit : Limit.values()) {
            world = new World(Files.createDirectory(folder.resolve(limit.name())));
            gateway = world.gateway;
            World.Given given = replacing(null, false);
            String id = first.batch().view.batchId;
            StandInGateway.Answer own = always(reply(200, running(given.batch())));
            StandInGateway.Answer large = (body, view) -> gateway.atLimit(limit, true, running(first.batch()));
            gateway.readAnswers.addAll(List.of(own, large));
            SealedBatchStatus status = given.job().refresh();
            assertThat(status.getState()).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(told(status.getReplaced())).as(limit.name()).isEqualTo("false true null");
            assertThat(status.getReplaced().isAnswerTooLarge()).as(limit.name()).isTrue();
            gateway.readAnswers.addAll(List.of(always(refuse(404, "not_found")), large));
            SealedBatchException error = readError("not_found", Outcome.NOT_FOUND, " Whether the batch this job replaces (" + id
                    + ") was accepted is not known: " + CreateErrors.TOO_LARGE, () -> given.job().refresh());
            assertThat(error.getReplaced().isAnswerTooLarge()).isTrue();
            assertThat(error).hasMessageEndingWith("make smaller batches.");
            assertThat(error.getMessage()).doesNotContain("Nothing that its epoch signed");
            gateway.usualLimits();
            gateway.readAnswers.addAll(List.of(own,
                    (body, view) -> gateway.atLimit(limit, false, running(first.batch()))));
            ReplacedBatch read = given.job().refresh().getReplaced();
            assertThat(told(read)).as(limit.name()).isEqualTo("true true receipt");
            assertThat(read.isAnswerTooLarge()).isFalse();
            assertThat(read.toString()).endsWith(", evidence=receipt, answerTooLarge=false}");
        }
    }

    @Test
    void theReplacedBatchsJobFileIsLookedForBesideTheJobFileAndFromHere() throws Exception {
        // A folder under the working directory: from there and not from the job's own folder leads "build/…" to it.
        Path under = Files.createTempDirectory(Files.createDirectories(Path.of("build")), "unit");
        try {
            world = new World(under);
            gateway = world.gateway;
            String fromHere = under.resolve("orders.sealed.json").toString();
            assertThat(replacing(fromHere, false).job().refresh().getReplaced().isJobFileFound()).isTrue();
            // Beside the job, a file that takes too much memory to be looked at does not hide it.
            Files.write(Files.createDirectories(under.resolve(under)).resolve("orders.sealed.json"), new byte[(1 << 20) + 1]);
            world.time.limits = new JobFile.Limits(1 << 28, 1 << 20);
            gateway.readAnswers.add(always(refuse(404, "not_found")));
            readError("not_found", Outcome.NOT_FOUND, "its job file is " + fromHere + ". This job's own state",
                    () -> world.batches().open(world.file(SECOND)).refresh());
        } finally {
            try (Stream<Path> all = Files.walk(under)) {
                for (Path one : all.sorted(Comparator.reverseOrder()).toList()) { Files.delete(one); }
            }
        }
        begin();
        World.Given beside = replacing("orders.sealed.json", false);
        assertThat(beside.job().refresh().getReplaced().isJobFileFound()).isTrue();
        // What has the name must be that very batch's file, and name its epoch.
        JobFile.Replaces original = Vectors.jobOf(Files.readAllBytes(world.file(SECOND))).replaces;
        BatchView view = original.view();
        for (BatchView another : List.of(new BatchView(view.header, view.enc, "0".repeat(32), view.signingKey),
                new BatchView(view.header, view.enc, view.epoch, new byte[32]), beside.batch().view)) {
            Files.delete(world.file(SECOND));
            World.Given changed = world.sealed(SECOND, World.ORDERS, null, null, new JobFile.Replaces(another, "orders.sealed.json"));
            assertThat(changed.job().refresh().getReplaced().isJobFileFound()).isFalse();
        }
        // A name that is none on this system is no file either.
        Files.delete(world.file(SECOND));
        World.Given odd = world.sealed(SECOND, World.ORDERS, null, null, new JobFile.Replaces(view, "a\0b"));
        assertThat(odd.job().refresh().getReplaced().isJobFileFound()).isFalse();
    }

    // --- a job object keeps to its own batch ------------------------------------------------------------------------------------------

    @Test
    void aJobObjectNeverFollowsAFileThatNowHoldsAnotherBatch() throws Exception {
        World.Given given = world.accepted();
        world.accepted(world.sealed(SECOND, World.ORDERS, null, null, null), true);
        Files.write(world.file(), Files.readAllBytes(world.file(SECOND)));
        byte[] saved = Holder.json(gateway.finished(given.batch()));
        for (ThrowingCallable call : List.<ThrowingCallable>of(() -> given.job().getState(), () -> given.job().refresh(),
                () -> given.job().await(Duration.ZERO), () -> given.job().results(), () -> given.job().verify(saved))) {
            refused("job_file_changed", "now holds another batch", "", call);
        }
        assertThat(gateway.asked).isEmpty();
    }

    @Test
    void openingAJobFileNeedsNoNetworkAndNoKeyOfTheClient() throws Exception {
        World.Given given = world.accepted();
        gateway.apiKey = null;
        SealedBatchJob job = world.batches().open(world.file());
        assertThat(job.getId()).isEqualTo(given.batch().view.batchId);
        assertThat(job.getJobFile()).isEqualTo(world.file());
        assertThat(job.getSuite()).isEqualTo(Vectors.X25519);
        assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(job).hasToString("SealedBatchJob{id=" + job.getId() + ", jobFile=" + world.file() + "}");
        assertThat(gateway.asked).isEmpty();
        refused("job_file_missing", () -> world.batches().open(world.file("none.json")));
    }
}
