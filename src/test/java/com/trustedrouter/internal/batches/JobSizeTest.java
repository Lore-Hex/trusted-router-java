package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.StandInGateway.always;
import static com.trustedrouter.internal.batches.StandInGateway.refuse;
import static com.trustedrouter.internal.batches.Vectors.b64;
import static com.trustedrouter.internal.batches.Vectors.string;
import static com.trustedrouter.internal.batches.Vectors.utf8;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.trustedrouter.batches.BatchRequest;
import com.trustedrouter.batches.NewSealedBatch;
import com.trustedrouter.batches.ReplacedBatch;
import com.trustedrouter.batches.SealedBatchJob;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedBatchStatus;
import com.trustedrouter.batches.SealedFormatException;
import com.trustedrouter.batches.SealedJobFileException;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.LongPredicate;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What a job file may take. A call holds it to two limits before it has sent anything: the file that it opens, and that
 * of a new batch, which leaves room for what becomes of the batch. Later nothing is refused for its size, because a batch
 * whose acceptance is not saved can be made a second time.
 */
class JobSizeTest {
    private static final String LONGER = "hard_end_beyond_epoch";
    private static final String KEEP = " bytes of memory, the limit for a job file in this process. That says nothing "
            + "against the file: keep it, and use it in a process with more memory (-Xmx)";
    @TempDir
    Path folder;
    private World world;

    @BeforeEach
    void begin() throws IOException {
        world = new World(folder);
    }

    /** The smallest number that will do. */
    private static long least(LongPredicate enough) {
        long under = 0;
        long over = 1L << 40;
        while (over - under > 1) {
            long half = (under + over) / 2;
            if (enough.test(half)) { over = half; } else { under = half; }
        }
        return over;
    }

    private static boolean isRead(ThrowingCallable read) {
        try {
            read.call();
            return true;
        } catch (SealedJobFileException | SealedFormatException refused) {
            assertThat(refused.getReason()).isEqualTo("too_large");
            return false;
        } catch (Throwable other) {
            throw new AssertionError(other);
        }
    }

    /** What the values of a job file take. */
    private static long memoryOf(byte[] raw) {
        return least(memory -> isRead(() -> JobFile.decode(raw, new JobFile.Limits(raw.length, memory))));
    }

    /** Limits of which one alone is near: this file has just so many bytes left to it, by its length or by its values. */
    private static JobFile.Limits limits(byte[] raw, boolean byLength, int left) {
        return byLength ? new JobFile.Limits(raw.length + left, Long.MAX_VALUE)
                : new JobFile.Limits(JobFile.MAX_BYTES, memoryOf(raw) + left);
    }

    private static String reason(boolean byLength) {
        return byLength ? "job_file_invalid" : "too_large";
    }

    private static byte[] bytes(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException missing) {
            throw new AssertionError(missing);
        }
    }

    private interface Refuses {
        Reply answer(byte[] body) throws Exception;
    }

    /** The create is refused under the epoch's signature, and the read after that finds nothing. */
    private void endsWithRefusal(String reason, Refuses gateway, ThrowingCallable create) {
        world.gateway.createAnswers.add((body, view) -> gateway.answer(body));
        world.gateway.readAnswers.add(always(refuse(404, "not_found")));
        refused("sealing_key_expired", "(" + reason + ")", "", create);
    }

    /** With the longer of the two reasons that there are. */
    private void refusedForLonger(ThrowingCallable create) {
        endsWithRefusal(LONGER, body -> {
            StandInGateway.Job job = world.gateway.open(body);
            String sig = Bytes.base64(job.by.sign(Canonical.refusal(job.view.batchId, job.view.headerHash, LONGER)));
            return world.gateway.refusal(body, refusal -> {
                refusal.addProperty("reason", LONGER);
                refusal.addProperty("sig", sig);
            });
        }, create);
    }

    // --- a new batch ----------------------------------------------------------------------------------------------------

    /** A batch whose job file is long by what is said here: by the names of its requests and by that of its result key. */
    private NewSealedBatch.Builder batch(String file, String text) {
        return world.orders().jobFile(world.file(file)).resultKey(new JobReadsTest.KeptElsewhere() {
            @Override
            public String getName() { return text; }
        }).requests(Stream.of("1", "2", "3").map(number -> BatchRequest.of(text + number, new JsonObject())).toList());
    }

    /** Files with names of one length, so that what is in them has one length too. */
    private void leavesRoom(boolean byLength) throws Exception {
        String text = "caf\u00e9\u007f\n\"".repeat(1000);
        byte[][] sealed = new byte[1][];
        world.gateway.onCreate = body -> sealed[0] = bytes(world.file("first.json"));
        world.create(batch("first.json", text));
        world.gateway.onCreate = body -> { };

        world.time.limits = limits(sealed[0], byLength, JobFile.ROOM);
        assertThat(world.create(batch("other.json", text)).getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(world.batches().open(world.file("other.json")).getState()).isEqualTo(SealedBatchState.ACCEPTED);
        refusedForLonger(() -> world.create(batch("third.json", text)));
        assertThat(world.batches().open(world.file("third.json")).getState()).isEqualTo(SealedBatchState.REFUSED);

        world.time.limits = limits(sealed[0], byLength, JobFile.ROOM - 1);
        Set<String> before = world.names();
        SealedJobFileException error = (SealedJobFileException) refused(reason(byLength),
                () -> world.create(batch("fifth.json", text)));
        assertThat(error).hasMessage(byLength
                ? "the job file would not reopen (the job file is too large); it is not written"
                : "the job file has values that would take more than " + (memoryOf(sealed[0]) - 1) + " bytes of memory, the "
                        + "limit for a new job file in this process. It was not written, and the batch was not sent. The "
                        + "process needs more memory (-Xmx), the batch fewer requests or shorter custom ids, or its job file "
                        + "none of them (keepCustomIds(false))");
        assertThat(error.getPath()).isEqualTo(world.file("fifth.json").toString());
        assertThat(world.names()).isEqualTo(before);
        assertThat(world.gateway.bodies).hasSize(3);
        // The names of the requests are in the sealed body all the same.
        if (!byLength) {
            assertThat(world.create(batch("fifth.json", text).keepCustomIds(false)).getState())
                    .isEqualTo(SealedBatchState.ACCEPTED);
        }
    }

    @Test
    void theValuesOfANewJobFileLeaveRoomForTheOutcome() throws Exception {
        leavesRoom(false);
    }

    @Test
    void theLengthOfANewJobFileLeavesRoomForTheOutcome() throws Exception {
        leavesRoom(true);
    }

    /** A refusal of 4 KiB would be read. Those that there are have a few hundred bytes, so no create can show this. */
    @Test
    void theRoomIsMoreThanAnyOutcomeTakes() {
        JsonObject outcome = new JsonObject();
        outcome.addProperty("refusal", Bytes.base64(new byte[ApiAnswers.MAX_REFUSAL_BYTES]));
        assertThat(StandInGateway.memoryOf(outcome)).isBetween(5_500L, JobFile.ROOM - 2_000L);
        assertThat(outcome.toString().length()).isBetween(5_400, JobFile.ROOM - 2_000);
    }

    // --- a file that is opened ------------------------------------------------------------------------------------------

    /** A job whose create had no answer. Its file is another program's: it names the requests, and has a spelling of its own. */
    private World.Given fromElsewhere(String id, UnaryOperator<String> spelling) throws Exception {
        World.Given given = world.sealed();
        JsonObject stored = world.stored();
        JsonArray ids = new JsonArray();
        World.ORDERS.forEach(order -> ids.add(id));
        stored.add("custom_ids", ids);
        Files.write(world.file(), utf8(spelling.apply(string(JsonText.ascii(stored)))));
        return given;
    }

    /** Runs for each of the two limits, in a folder of its own. */
    private void forEachLimit(Case one) throws Exception {
        for (boolean byLength : List.of(false, true)) {
            world = new World(Files.createDirectory(folder.resolve(reason(byLength))));
            one.run(byLength);
        }
    }

    private interface Case {
        void run(boolean byLength) throws Exception;
    }

    private NewSealedBatch.Builder replacement() {
        return world.orders().jobFile(world.file("new.json")).replaces(world.file());
    }

    @Test
    void aFileAtItsLimitTakesItsReceiptAndIsNotReplacedAfterThat() throws Exception {
        forEachLimit(byLength -> {
            fromElsewhere("unit".repeat(1000), UnaryOperator.identity());
            world.time.limits = limits(bytes(world.file()), byLength, 0);
            SealedBatchJob job = world.batches().open(world.file());
            assertThat(job.getState()).isEqualTo(SealedBatchState.SEALED);
            assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(world.stored().has("receipt")).isTrue();
            assertThat(world.names()).containsExactly("orders.sealed.json");
            assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
            // It takes more than before, so here nobody opens it again, and nobody replaces it.
            refused(reason(byLength), () -> world.batches().open(world.file()));
            refused(reason(byLength), () -> world.create(replacement()));
            world.time.limits = JobFile.Limits.OPENED;
            refused("already_accepted", () -> world.create(replacement()));
            assertThat(world.gateway.bodies).hasSize(1);
        });
    }

    @Test
    void aRefusedFileAtItsLimitTakesEveryLaterOutcome() throws Exception {
        forEachLimit(byLength -> {
            StandInGateway.Job batch = fromElsewhere("unit".repeat(1000), UnaryOperator.identity()).batch();
            endsWithRefusal("seal_window_closed", body -> world.gateway.refusal(body, Holder.AS_IT_IS), world::again);
            byte[] first = bytes(world.file());
            world.time.limits = limits(first, byLength, 0);
            SealedBatchJob job = world.batches().open(world.file());
            refusedForLonger(world::again);
            assertThat(string(b64(world.stored().get("refusal").getAsString()))).contains(LONGER);
            assertThat(bytes(world.file())).hasSizeGreaterThan(first.length);
            // The batch has run after all, as its signed summary says. No receipt comes with that.
            batch.ended = true;
            assertThat(job.refresh().getState()).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(world.stored().get("state").getAsString()).isEqualTo("accepted");
            assertThat(world.stored().has("receipt")).isFalse();
            refused("already_accepted", () -> world.create(replacement()));
        });
    }

    /** The library writes U+007F as an escape, which takes six bytes, and by the estimate no more memory than before. */
    @Test
    void aFileThatGetsLongerInTheLibrarysOwnSpellingIsSavedAllTheSame() throws Exception {
        fromElsewhere("\u007f".repeat(3000), text -> text.replace("\\u007f", "\u007f"));
        byte[] given = bytes(world.file());
        byte[] own = Vectors.jobOf(given).encode();
        assertThat(own).hasSize(given.length + 3 * 3000 * 5);
        assertThat(memoryOf(own)).isEqualTo(memoryOf(given));
        world.time.limits = new JobFile.Limits(given.length, memoryOf(given));
        assertThat(world.batches().open(world.file()).getState()).isEqualTo(SealedBatchState.SEALED);
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(bytes(world.file())).hasSizeGreaterThan(own.length);
    }

    private void leftAsItIs(String what, long memory, ThrowingCallable call) {
        byte[] file = bytes(world.file());
        SealedJobFileException error = (SealedJobFileException) refused("too_large", call);
        assertThat(error).hasMessage(what + " has values that would take more than " + memory + KEEP);
        assertThat(error.getPath()).isEqualTo(world.file().toString());
        assertThat(world.file()).hasBinaryContent(file);
        assertThat(world.gateway.asked).isEmpty();
    }

    @Test
    void aFileThatTakesTooMuchHereIsNotCalledBroken() throws Exception {
        fromElsewhere("unit".repeat(1000), UnaryOperator.identity());
        long memory = memoryOf(bytes(world.file())) - 1;
        world.time.limits = new JobFile.Limits(JobFile.MAX_BYTES, memory);
        leftAsItIs("the job file", memory, () -> world.batches().open(world.file()));
        leftAsItIs("the job file", memory, world::again);
        leftAsItIs("the job file", memory, () -> world.create(replacement()));
        // What the epochs' document holds counts by itself: the file has it as one text.
        JsonObject stored = world.stored();
        JsonObject evidence = stored.getAsJsonObject("key_evidence");
        JsonObject document = Vectors.parse(string(b64(evidence.get("document").getAsString())));
        JsonArray unknown = new JsonArray();
        for (int at = 0; at < 2000; at++) { unknown.add(0); }
        document.add("unknown", unknown);
        evidence.addProperty("document", Bytes.base64(Holder.json(document)));
        Files.write(world.file(), JsonText.ascii(stored));
        world.time.limits = new JobFile.Limits(JobFile.MAX_BYTES, 100_000);
        leftAsItIs("key_evidence.document", 100_000, () -> world.batches().open(world.file()));
        world.time.limits = JobFile.Limits.OPENED;
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
    }

    /** The length that a reading may find, asked of the disk each time: nobody has to write a file of 64 MiB for it. */
    @Test
    void onlyTheFirstReadingOfAFileIsHeldToALength() throws Exception {
        World.Given given = world.sealed();
        List<Integer> asked = new ArrayList<>();
        world.time.disk = new Disk() {
            @Override
            Read read(Path file, int limit) {
                if (file.equals(world.file())) { asked.add(limit); }
                return super.read(file, limit);
            }
        };
        SealedBatchJob job = world.batches().open(world.file());
        assertThat(asked).containsExactly(64 << 20);
        given.batch().ended = true;
        for (Callable<?> call : List.<Callable<?>>of(job::getState, job::refresh, job::results)) {
            asked.clear();
            call.call();
            assertThat(asked).isNotEmpty().allMatch(limit -> limit > Integer.MAX_VALUE - 100);
        }
    }

    /** No memory helps against these. */
    @Test
    void aFileThatNoProcessReadsIsBroken() throws Exception {
        world.sealed();
        Files.writeString(world.file(), "[".repeat(StrictJson.MAX_DEPTH + 1) + "]".repeat(StrictJson.MAX_DEPTH + 1));
        refused("job_file_invalid", "the job file is not JSON", "", () -> world.batches().open(world.file()));
        Files.writeString(world.file(), "[" + "0,".repeat(StrictJson.MAX_VALUES) + "0]");
        world.time.limits = JobFile.Limits.NONE;
        refused("job_file_invalid", "the job file is not JSON", "", () -> world.batches().open(world.file()));
    }

    /** This process has not opened that file, so it has its limits. Nobody is told to put back a file that is there. */
    @Test
    void theFileOfAReplacedJobThatTakesTooMuchHereIsInItsPlace() throws Exception {
        World.Given first = fromElsewhere("unit".repeat(1000), UnaryOperator.identity());
        SealedBatchJob job = world.sealed("second.json", World.ORDERS, null, null,
                new JobFile.Replaces(first.batch().view, "orders.sealed.json")).job();
        byte[] file = bytes(world.file());
        for (int less : new int[] {0, 1}) {
            world.time.limits = limits(file, false, -less);
            SealedBatchStatus status = world.batches().open(job.getJobFile()).refresh();
            assertThat(status.getState()).isEqualTo(SealedBatchState.ACCEPTED);
            ReplacedBatch replaced = status.getReplaced();
            assertThat(replaced.isJobFileFound()).isTrue();
            assertThat(replaced.getEvidence()).isEqualTo("receipt");
            world.gateway.readAnswers.add(always(refuse(404, "not_found")));
            refused("not_found", "; its job file is orders.sealed.json. This job's own state", "",
                    () -> world.batches().open(job.getJobFile()).refresh());
        }
        assertThat(world.file()).hasBinaryContent(file);
        // Nobody has looked at what is in it. Where it can be read, it is another batch's.
        SealedBatchJob other = world.sealed("third.json", World.ORDERS, null, null,
                new JobFile.Replaces(world.sealed("other.json", World.ORDERS, null, null, null).batch().view,
                        "orders.sealed.json")).job();
        for (int less : new int[] {0, 1}) {
            world.time.limits = limits(file, false, -less);
            assertThat(world.batches().open(other.getJobFile()).refresh().getReplaced().isJobFileFound()).isEqualTo(less > 0);
        }
        // One that is broken is no job file, whatever this process may use.
        Files.writeString(world.file(), "[]");
        assertThat(world.batches().open(job.getJobFile()).refresh().getReplaced().isJobFileFound()).isFalse();
    }

    // --- the stored body --------------------------------------------------------------------------------------------------

    @Test
    void aStoredBodyThatTakesTooMuchHereIsKeptAndNotSent() throws Exception {
        world.sealed();
        byte[] body = bytes(world.body());
        long memory = least(some -> isRead(() -> CreateBody.parse(body, some)));
        world.time.memory = memory - 1;
        byte[] file = bytes(world.file());
        SealedJobFileException error = (SealedJobFileException) refused("too_large", world::again);
        assertThat(error).hasMessage("the stored body has values that would take more than " + (memory - 1) + " bytes of "
                + "memory, the limit in this process. That says nothing against the file: keep both files, and send it again "
                + "from a process with more memory (-Xmx)");
        assertThat(error.getPath()).isEqualTo(world.body().toString());
        assertThat(world.gateway.asked).isEmpty();
        assertThat(world.file()).hasBinaryContent(file);
        assertThat(world.body()).hasBinaryContent(body);
        world.time.memory = memory;
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(world.names()).containsExactly("orders.sealed.json");
    }

    /** A new body needs no such look before it is sent. Afterwards it cannot be checked, so it stays, and nothing else does. */
    @Test
    void aBodyThatTheCleanupCannotCheckStaysAndTheJobIsAccepted() throws Exception {
        world.time.memory = 1000;
        SealedBatchJob job = world.create();
        assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(world.stored().has("receipt")).isTrue();
        assertThat(world.names()).containsExactlyInAnyOrder("orders.sealed.json", "orders.sealed.body");
        assertThat(world.body()).hasBinaryContent(world.sent(0));
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(world.gateway.bodies).hasSize(1);
    }
}
