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
import com.sun.management.ThreadMXBean;
import com.trustedrouter.batches.BatchRequest;
import com.trustedrouter.batches.NewSealedBatch;
import com.trustedrouter.batches.ReplacedBatch;
import com.trustedrouter.batches.SealedBatchException;
import com.trustedrouter.batches.SealedBatchJob;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedBatchStatus;
import com.trustedrouter.batches.SealedJobFileException;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.LongPredicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What a job file may take. Before anything is sent a file has to fit with room for its outcome: the file that a call
 * opens, and that of a new batch. Afterwards the bound is one that no job can reach that was let in, because a batch
 * whose acceptance is not saved can be made a second time.
 */
class JobSizeTest {
    private static final String LONGER = "hard_end_beyond_epoch";
    private static final String KEEP = ", the limit for a job file in this process. That says nothing against the file: keep "
            + "it, and use it in a process with more memory (-Xmx)";
    private static final String NO_ROOM = "the job file is too large: it leaves no room for what becomes of the batch";
    private static final String LARGER = "orders.sealed.json is larger now than this batch's job file can be";
    /** The room for an outcome, in bytes and in memory. The tests have its number, and not the library's name for it. */
    private static final int ROOM = 8192;
    /** A limit that is not near. */
    private static final int FAR = 1 << 28;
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
        } catch (StrictJson.TooMuch over) {
            return false;
        } catch (SealedJobFileException refused) {
            assertThat(refused.getReason()).isEqualTo("too_large");
            return false;
        } catch (Throwable other) {
            throw new AssertionError(other);
        }
    }

    /** What the values of a job file take. */
    private static long memoryOf(byte[] raw) {
        return least(memory -> isRead(() -> JobFile.decode(raw, memory)));
    }

    /** How long a job file is in the library's own spelling, without its state and without a refusal that is in it. */
    private static int lasting(byte[] raw) throws IOException {
        return string(Vectors.jobOf(raw).encode()).replaceFirst(",\"state\":\"[a-z]+\"", "")
                .replaceFirst(",\"refusal\":\"[^\"]+\"", "").length();
    }

    /** Limits of which the length alone is near: it leaves this file just so much room for its outcome. */
    private static JobFile.Limits length(byte[] raw, int room) throws IOException {
        return new JobFile.Limits(lasting(raw) + room, FAR);
    }

    /** Limits of which one alone is near, and at which this file is just opened. */
    private static JobFile.Limits atLimit(byte[] raw, boolean byLength) throws IOException {
        return byLength ? length(raw, ROOM) : new JobFile.Limits(FAR, memoryOf(raw));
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

    // --- what the limits rest on ----------------------------------------------------------------------------------------

    private static long takes(byte[] raw) {
        return least(memory -> StrictJson.read(raw, StrictJson.MAX_VALUES, memory) != null);
    }

    /**
     * Its values take no more than before either, however it was spelled then. A character many times shows what each of
     * them takes, and a small value many times what is around it.
     */
    @Test
    void inTheLibrarysSpellingNoJobFileIsLongerThanWhatItsValuesTake() throws Exception {
        List<String> given = new ArrayList<>();
        for (Vectors.Case entry : Vectors.cases("job-file.json", "cases")) {
            if (!entry.text("variant").equals("that_is_not_json")) { given.add(entry.text("job_file_json")); }
        }
        for (String character : List.of("a", "/", "\\/", "\\\"", "\\\\", "\\b", "\\f", "\\n", "\\r", "\\t", "\\u0001",
                "\\u0041", "\u007f", "\\u007F", "\u0080", "\u00e9", "\\u00e9", "\u20ac", "\\uffff", "\ud83d\ude00",
                "\\ud83d\\ude00", "\\ud800")) {
            String text = '"' + character.repeat(2000) + '"';
            given.addAll(List.of(text, "{" + text + ":0}"));
        }
        for (String value : List.of("\"\"", "\"\\n\"", "0", "9007199254740992", "{}", "[]")) {
            given.add("[" + (value + ",").repeat(2000) + value + "]");
            given.add(IntStream.range(0, 2000).mapToObj(at -> "\"" + at + "\":" + value).collect(Collectors.joining(",", "{", "}")));
        }
        for (String text : given) {
            byte[] raw = utf8(text);
            byte[] own = JsonText.ascii(StrictJson.read(raw).value);
            assertThat(takes(own)).as(text.substring(0, 12)).isBetween((long) own.length, takes(raw));
        }
    }

    /** A refusal of 4 KiB would be read. Those that there are have a few hundred bytes, so no create can show this. */
    @Test
    void theRoomIsMoreThanAnyOutcomeTakes() {
        JsonObject outcome = new JsonObject();
        outcome.addProperty("refusal", Bytes.base64(new byte[ApiAnswers.MAX_REFUSAL_BYTES]));
        assertThat(StandInGateway.memoryOf(outcome)).isBetween(5_500L, ROOM - 2_000L);
        assertThat(outcome.toString().length()).isBetween(5_400, ROOM - 2_000);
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
        int length = lasting(sealed[0]);
        long memory = memoryOf(sealed[0]);

        world.time.limits = byLength ? new JobFile.Limits(length + ROOM, FAR) : new JobFile.Limits(FAR, memory + ROOM);
        assertThat(world.create(batch("other.json", text)).getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(world.batches().open(world.file("other.json")).getState()).isEqualTo(SealedBatchState.ACCEPTED);
        refusedForLonger(() -> world.create(batch("third.json", text)));
        assertThat(world.batches().open(world.file("third.json")).getState()).isEqualTo(SealedBatchState.REFUSED);

        world.time.limits = byLength ? new JobFile.Limits(length + ROOM - 1, FAR) : new JobFile.Limits(FAR, memory + ROOM - 1);
        Set<String> before = world.names();
        SealedJobFileException error = (SealedJobFileException) refused(byLength ? "job_file_invalid" : "too_large",
                () -> world.create(batch("fifth.json", text)));
        assertThat(error).hasMessage(byLength ? NO_ROOM
                : "the job file has values that would take more than " + (memory - 1) + " bytes of memory, the limit for a new "
                        + "job file in this process. It was not written, and the batch was not sent. The process needs more "
                        + "memory (-Xmx), the batch fewer requests or shorter custom ids, or its job file none of them "
                        + "(keepCustomIds(false))");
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

    /** The name of a result key can have any length, and each letter of this one takes six bytes. They are only counted. */
    @Test
    void aNewJobFileThatIsTooLongIsNeverMade() throws Exception {
        world.sealed();
        JobFile job = Vectors.jobOf(bytes(world.file()));
        JobFile named = JobFile.sealed(job.view, new JobFile.ResultKey(job.resultKey.suite, job.resultKey.publicHalf, null,
                "\u00e9".repeat(1 << 20)), job.sealNotAfter, job.openNotAfter, job.evidence, job.body, null, null);
        ThreadMXBean thread = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        for (JobFile.Limits limits : List.of(new JobFile.Limits(6 << 20, FAR), new JobFile.Limits(FAR, 6 << 20))) {
            JobFiles files = new JobFiles(Disk.SYSTEM, limits);
            long before = thread.getCurrentThreadAllocatedBytes();
            assertThat(before).as("without the counter, which is -1 then, nothing would be seen").isPositive();
            boolean everywhere = limits.memory() == FAR;
            SealedBatchException error = refused(everywhere ? "job_file_invalid" : "too_large",
                    () -> files.ofNew(JobPlace.of(world.file("new.json")), named));
            assertThat(thread.getCurrentThreadAllocatedBytes() - before).isLessThan(3 << 20);
            assertThat(error).hasMessageStartingWith(everywhere ? NO_ROOM : "the job file has more than " + ((6 << 20) - ROOM)
                    + " bytes, the limit for a new job file in this process. It was not written, and the batch was not sent.");
        }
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
            world = new World(Files.createDirectory(folder.resolve(byLength ? "length" : "memory")));
            one.run(byLength);
        }
    }

    private interface Case {
        void run(boolean byLength) throws Exception;
    }

    private NewSealedBatch.Builder replacement() {
        return world.orders().jobFile(world.file("new.json")).replaces(world.file());
    }

    private SealedBatchState opened() throws IOException {
        return world.batches().open(world.file()).getState();
    }

    /** Each call that opens the file is refused with this message. The file stays as it is, and nothing is sent. */
    private void leftAsItIs(String reason, String message) {
        byte[] file = bytes(world.file());
        int asked = world.gateway.asked.size();
        for (ThrowingCallable call : List.<ThrowingCallable>of(this::opened, world::again, () -> world.create(replacement()))) {
            SealedJobFileException error = (SealedJobFileException) refused(reason, call);
            assertThat(error).hasMessage(message);
            assertThat(error.getPath()).isEqualTo(world.file().toString());
        }
        assertThat(world.file()).hasBinaryContent(file);
        assertThat(world.gateway.asked).hasSize(asked);
    }

    /** Blanks make a file longer, and nothing else about it. Its length is looked at before anything is read. */
    @Test
    void aFileIsReadUpToTheLengthThatItMayHaveAndALongerOneIsNotRead() throws Exception {
        world.sealed();
        byte[] own = bytes(world.file());
        int most = (int) memoryOf(own) + 10_000;
        for (JobFile.Limits limits : List.of(new JobFile.Limits(most, FAR), new JobFile.Limits(FAR, most))) {
            world.time.limits = limits;
            world.time.disk = Disk.SYSTEM;
            Files.write(world.file(), Vectors.filled(own, most));
            assertThat(opened()).isEqualTo(SealedBatchState.SEALED);
            Files.write(world.file(), Vectors.filled(own, most + 1));
            world.time.disk = new Disk() {
                @Override
                byte[] content(Path file, int size) { throw new AssertionError("read"); }
            };
            if (limits.bytes() == most) {
                leftAsItIs("job_file_invalid", "the job file is too large");
            } else {
                leftAsItIs("too_large", "the job file has more than " + most + " bytes" + KEEP);
            }
        }
    }

    /** The file as it is now is opened with the room that an outcome needs, and refused with one byte less. */
    private void needsItsRoom(SealedBatchState state) throws IOException {
        byte[] file = bytes(world.file());
        world.time.limits = length(file, ROOM);
        assertThat(opened()).isEqualTo(state);
        world.time.limits = length(file, ROOM - 1);
        leftAsItIs("job_file_invalid", NO_ROOM);
    }

    /** All states of one job need the same room, or less. So a job that was let in once is let in again. */
    @Test
    void beforeAnythingIsSentAFileHasToFitWithRoomForItsOutcome() throws Exception {
        StandInGateway.Job batch = fromElsewhere("unit", UnaryOperator.identity()).batch();
        JobFile.Limits first = length(bytes(world.file()), ROOM);
        needsItsRoom(SealedBatchState.SEALED);
        world.time.limits = first;
        SealedBatchJob job = world.batches().open(world.file());
        refusedForLonger(world::again);
        assertThat(opened()).isEqualTo(SealedBatchState.REFUSED);
        needsItsRoom(SealedBatchState.REFUSED);
        batch.ended = true;
        world.time.limits = first;
        job.refresh();
        assertThat(world.stored().has("receipt")).isFalse();
        assertThat(opened()).isEqualTo(SealedBatchState.ACCEPTED);
        needsItsRoom(SealedBatchState.ACCEPTED);
        batch.ended = false;
        world.time.limits = first;
        job.refresh();
        assertThat(world.stored().has("receipt")).isTrue();
        assertThat(opened()).isEqualTo(SealedBatchState.ACCEPTED);
        // Nothing more is added to it, so it needs no room.
        world.time.limits = new JobFile.Limits(bytes(world.file()).length, FAR);
        assertThat(opened()).isEqualTo(SealedBatchState.ACCEPTED);
    }

    /** U+007F takes one byte in the file that is given, and six in the library's spelling, by the estimate for as much memory. */
    @Test
    void aFileThatGetsLongerInTheLibrarysOwnSpellingIsMeasuredByThat() throws Exception {
        fromElsewhere("\u007f".repeat(3000), text -> text.replace("\\u007f", "\u007f"));
        byte[] given = bytes(world.file());
        byte[] own = Vectors.jobOf(given).encode();
        assertThat(own).hasSize(given.length + 3 * 3000 * 5);
        assertThat(memoryOf(own)).isEqualTo(memoryOf(given));
        world.time.limits = length(given, ROOM - 1);
        leftAsItIs("job_file_invalid", NO_ROOM);
        world.time.limits = new JobFile.Limits(lasting(given) + ROOM, memoryOf(given));
        assertThat(opened()).isEqualTo(SealedBatchState.SEALED);
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(bytes(world.file())).hasSizeGreaterThan(own.length);
    }

    @Test
    void aFileAtItsLimitTakesItsReceiptAndIsNotReplacedAfterThat() throws Exception {
        forEachLimit(byLength -> {
            fromElsewhere("unit".repeat(1000), UnaryOperator.identity());
            world.time.limits = atLimit(bytes(world.file()), byLength);
            SealedBatchJob job = world.batches().open(world.file());
            assertThat(job.getState()).isEqualTo(SealedBatchState.SEALED);
            assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(world.stored().has("receipt")).isTrue();
            assertThat(world.names()).containsExactly("orders.sealed.json");
            assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
            if (!byLength) {
                // Its values take more than before, so here nobody opens it again, and nobody replaces it.
                refused("too_large", this::opened);
                refused("too_large", () -> world.create(replacement()));
                world.time.limits = JobFile.Limits.OPENED;
            }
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
            world.time.limits = atLimit(first, byLength);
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

    @Test
    void aFileThatTakesTooMuchHereIsNotCalledBroken() throws Exception {
        fromElsewhere("unit".repeat(1000), UnaryOperator.identity());
        long memory = memoryOf(bytes(world.file())) - 1;
        world.time.limits = new JobFile.Limits(FAR, memory);
        leftAsItIs("too_large", "the job file has values that would take more than " + memory + " bytes of memory" + KEEP);
        // What the epochs' document holds counts by itself: the file has it as one text.
        JsonObject stored = world.stored();
        JsonObject evidence = stored.getAsJsonObject("key_evidence");
        JsonObject document = Vectors.parse(string(b64(evidence.get("document").getAsString())));
        JsonArray unknown = new JsonArray();
        for (int at = 0; at < 2000; at++) { unknown.add(0); }
        document.add("unknown", unknown);
        evidence.addProperty("document", Bytes.base64(Holder.json(document)));
        Files.write(world.file(), JsonText.ascii(stored));
        world.time.limits = new JobFile.Limits(FAR, 100_000);
        leftAsItIs("too_large", "key_evidence.document has values that would take more than 100000 bytes of memory" + KEEP);
        world.time.limits = JobFile.Limits.OPENED;
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
    }

    /** No memory helps against these. */
    @Test
    void aFileThatNoProcessReadsIsBroken() throws Exception {
        world.sealed();
        Files.writeString(world.file(), "[".repeat(StrictJson.MAX_DEPTH + 1) + "]".repeat(StrictJson.MAX_DEPTH + 1));
        refused("job_file_invalid", "the job file is not JSON", "", this::opened);
        Files.writeString(world.file(), "[" + "0,".repeat(StrictJson.MAX_VALUES) + "0]");
        world.time.limits = new JobFile.Limits(FAR, FAR);
        refused("job_file_invalid", "the job file is not JSON", "", this::opened);
    }

    // --- the file of a job that was let in ------------------------------------------------------------------------------

    /** Notes how much of the job file each reading would take, and how much was read of it. */
    private static final class Noting extends Disk {
        private final Path file;
        private final List<Integer> asked = new ArrayList<>();
        private final List<Integer> read = new ArrayList<>();

        private Noting(Path file) {
            this.file = file;
        }

        @Override
        Read read(Path name, int limit) {
            if (name.equals(file)) { asked.add(limit); }
            return super.read(name, limit);
        }

        @Override
        byte[] content(Path name, int size) throws IOException {
            if (name.equals(file)) { read.add(size); }
            return super.content(name, size);
        }
    }

    /** What is larger has taken the place of the job's file, and it does not fill the memory: it is not read. */
    @Test
    void afterwardsTheBoundIsOneThatNoJobCanReachThatWasLetIn() throws Exception {
        World.Given given = world.sealed();
        byte[] own = bytes(world.file());
        byte[] saved = Holder.json(world.gateway.finished(given.batch()));
        int memory = (int) memoryOf(own);
        Noting disk = new Noting(world.file());
        world.time.disk = disk;
        world.time.limits = new JobFile.Limits(FAR, memory);
        SealedBatchJob job = world.batches().open(world.file());
        assertThat(disk.asked).containsExactly(memory);
        disk.asked.clear();
        Files.write(world.file(), Vectors.filled(own, memory + ROOM));
        assertThat(job.getState()).isEqualTo(SealedBatchState.SEALED);
        Files.write(world.file(), Vectors.filled(own, memory + ROOM + 1));
        disk.read.clear();
        for (ThrowingCallable call : List.<ThrowingCallable>of(job::getState, job::refresh, () -> job.await(Duration.ZERO),
                job::results, () -> job.verify(saved))) {
            assertThat(refused("job_file_changed", call)).hasMessage(LARGER);
        }
        assertThat(disk.asked).hasSize(6).containsOnly(memory + ROOM);
        assertThat(disk.read).isEmpty();
        assertThat(world.gateway.asked).isEmpty();
        // An array has an end, whatever the memory is.
        disk.asked.clear();
        world.time.limits = new JobFile.Limits(FAR, 1L << 40);
        assertThat(world.batches().open(world.file()).getState()).isEqualTo(SealedBatchState.SEALED);
        assertThat(disk.asked).containsExactly(FAR, Integer.MAX_VALUE - 64);
    }

    /** It is the same batch, but nothing that becomes of a batch adds the names of its requests. */
    @Test
    void afterwardsTheSameBoundGoesForWhatTheValuesTake() throws Exception {
        world.sealed();
        byte[] own = bytes(world.file());
        JsonObject stored = world.stored();
        JsonArray ids = new JsonArray();
        World.ORDERS.forEach(order -> ids.add("\n".repeat(2000)));
        stored.add("custom_ids", ids);
        byte[] grown = JsonText.ascii(stored);
        for (int less : new int[] {0, 1}) {
            Files.write(world.file(), own);
            world.time.limits = new JobFile.Limits(FAR, memoryOf(grown) - ROOM - less);
            assertThat((long) grown.length).isLessThan(world.time.limits.memory());
            SealedBatchJob job = world.batches().open(world.file());
            Files.write(world.file(), grown);
            if (less == 0) {
                assertThat(job.getState()).isEqualTo(SealedBatchState.SEALED);
            } else {
                assertThat(refused("job_file_changed", job::getState)).hasMessage(LARGER);
            }
        }
    }

    /** This process has not opened that file, so it has its limits. Nobody is told to put back a file that is there. */
    @Test
    void theFileOfAReplacedJobThatTakesTooMuchHereIsInItsPlace() throws Exception {
        World.Given first = fromElsewhere("unit".repeat(1000), UnaryOperator.identity());
        SealedBatchJob job = world.sealed("second.json", World.ORDERS, null, null,
                new JobFile.Replaces(first.batch().view, "orders.sealed.json")).job();
        byte[] file = bytes(world.file());
        for (int less : new int[] {0, 1}) {
            world.time.limits = new JobFile.Limits(FAR, memoryOf(file) - less);
            SealedBatchJob here = world.batches().open(job.getJobFile());
            ReplacedBatch replaced = here.refresh().getReplaced();
            assertThat(replaced.isJobFileFound()).isTrue();
            assertThat(replaced.getEvidence()).isEqualTo("receipt");
            // What nobody has looked at is not called that batch's file.
            String where = "was accepted after all, by something its epoch signed; " + (less == 0
                    ? "its job file is orders.sealed.json. This job's own state is still accepted."
                    : "the file at orders.sealed.json, where its job file was, takes too much memory to be looked at in this "
                            + "process. This job's own state is still accepted.");
            refused("timeout", where, "", () -> here.await(Duration.ZERO));
            world.gateway.readAnswers.add(always(refuse(404, "not_found")));
            refused("not_found", where, "", here::refresh);
        }
        assertThat(world.file()).hasBinaryContent(file);
        // Where it can be read, it is another batch's.
        SealedBatchJob other = world.sealed("third.json", World.ORDERS, null, null,
                new JobFile.Replaces(world.sealed("other.json", World.ORDERS, null, null, null).batch().view,
                        "orders.sealed.json")).job();
        for (int less : new int[] {0, 1}) {
            world.time.limits = new JobFile.Limits(FAR, memoryOf(file) - less);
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

    /** The seal block has one limit in every process, so more memory would not help this body. */
    @Test
    void aStoredBodyOverALimitThatIsTheSameEverywhereIsBroken() throws Exception {
        world.sealed();
        String body = string(bytes(world.body()));
        String seal = Vectors.parse(body).get("seal").toString();
        assertThat(body).contains(seal);
        Files.writeString(world.body(), body.replace(seal, "{" + " ".repeat(4097 - seal.length()) + seal.substring(1)));
        SealedJobFileException error = (SealedJobFileException) refused("body_invalid", world::again);
        assertThat(error).hasMessage("the stored body is not a sealed create (too_large); it is not sent");
        assertThat(error.getPath()).isEqualTo(world.body().toString());
        assertThat(world.gateway.asked).isEmpty();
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
