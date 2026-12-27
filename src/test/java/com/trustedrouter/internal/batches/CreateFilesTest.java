package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.createEnded;
import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.Refusals.uncertain;
import static com.trustedrouter.internal.batches.StandInGateway.CREATE;
import static com.trustedrouter.internal.batches.StandInGateway.KEY;
import static com.trustedrouter.internal.batches.StandInGateway.lost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.trustedrouter.batches.SealedBatchException;
import com.trustedrouter.batches.SealedBatchJob;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedCreateException.Outcome;
import com.trustedrouter.batches.SealedCreateUncertainException;
import com.trustedrouter.batches.SealedJobFileException;
import com.trustedrouter.errors.InternalException;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The two files of a create: where they are, what is there already, and what a system cannot do with them. */
class CreateFilesTest {
    private static final Disk SYSTEM = Disk.SYSTEM;
    @TempDir
    Path folder;
    private World world;
    private StandInGateway gateway;
    /** How often another program has changed something, so that no test passes without it. */
    private int changes;

    @BeforeEach
    void begin() throws IOException {
        world = new World(folder);
        gateway = world.gateway;
    }

    private void anotherWorld(String name) throws IOException {
        world = new World(Files.createDirectory(folder.resolve(name)));
        gateway = world.gateway;
    }

    private static SealedJobFileException refusedAt(Path path, String reason, ThrowingCallable call) {
        SealedBatchException error = refused(reason, call);
        assertThat(((SealedJobFileException) error).getPath()).isEqualTo(path.toString());
        return (SealedJobFileException) error;
    }

    // --- names that are taken -------------------------------------------------------------------------------------------

    @Test
    void aFileThatExistsIsNeverWrittenOver() throws Exception {
        for (Path name : List.of(world.file(), world.body())) {
            Files.writeString(name, "mine");
            refusedAt(name, "job_file_exists", world::create);
            assertThat(Files.readString(name)).isEqualTo("mine");
            assertThat(world.names()).hasSize(1);
            Files.delete(name);
        }
        assertThat(gateway.asked).isEmpty();
    }

    @Test
    void aFileThatAppearsWhileTheKeyIsCheckedIsNotWrittenOver() throws Exception {
        for (Path name : List.of(world.file(), world.body())) {
            gateway.keyAnswers.add((body, view) -> {
                Files.writeString(name, "mine");
                return Reply.answer(200, null, gateway.epoch.answer());
            });
            refusedAt(name, "job_file_exists", world::create);
            // At the job file's name, the body went with it.
            assertThat(world.names()).containsExactly(name.getFileName().toString());
            assertThat(Files.readString(name)).isEqualTo("mine");
            Files.delete(name);
        }
        assertThat(gateway.asked).containsExactly(KEY, KEY);
    }

    @Test
    void aLinkThatLeadsNowhereHasItsNameToo() throws Exception {
        assumeFalse(SYSTEM.isWindows(), "links need a right there");
        for (Path name : List.of(world.file(), world.body())) {
            Files.createSymbolicLink(name, world.file("nowhere"));
            refusedAt(name, "job_file_exists", world::create);
            assertThat(world.names()).containsExactly(name.getFileName().toString());
            assertThat(Files.isSymbolicLink(name)).isTrue();
            Files.delete(name);
        }
        assertThat(gateway.asked).isEmpty();
    }

    /** The system reports a failure, and did what it was asked to. */
    @Test
    void aJobFileThatHasItsNameAfterAFailureKeepsItsBody() throws Exception {
        world.time.disk = new Disk() {
            @Override
            void link(Path name, Path existing) throws IOException {
                super.link(name, existing);
                if (name.equals(world.file())) { throw new FileSystemException(name.toString(), null, "Input/output error"); }
            }
        };
        refusedAt(world.file(), "job_file_exists", world::create);
        assertThat(world.names()).containsExactly("orders.sealed.body", "orders.sealed.json");
        assertThat(gateway.asked).containsExactly(KEY);
        world.time.disk = SYSTEM;
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(gateway.jobs).hasSize(1);
    }

    // --- where the files are --------------------------------------------------------------------------------------------

    private void lostAfterItWasStored() {
        gateway.createAnswers.add((body, view) -> {
            gateway.open(body);
            return Reply.none("SocketException");
        });
    }

    private static List<String> in(Path folder) {
        try (Stream<Path> all = Files.list(folder)) {
            return all.map(path -> path.getFileName().toString()).sorted().toList();
        } catch (IOException missing) {
            throw new UncheckedIOException(missing);
        }
    }

    @Test
    void aPathThroughALinkAndDotDotNamesOneFolderForBothFiles() throws Exception {
        assumeFalse(SYSTEM.isWindows(), "links need a right there");
        Path data = world.file("data");
        Files.createDirectories(data.resolve("child"));
        Files.createSymbolicLink(world.file("current"), Path.of("data/child"));
        Path given = Path.of(world.folder + "/current/../j.json"); // in data, for the system
        lostAfterItWasStored();
        assertThat(catchThrowable(() -> world.create(world.orders().jobFile(given).timeout(Duration.ZERO))))
                .isInstanceOfSatisfying(SealedCreateUncertainException.class,
                        error -> assertThat(error.getJobFile()).isEqualTo(given.toString()));
        assertThat(in(world.folder)).containsExactly("current", "data");
        assertThat(in(data)).containsExactly("child", "j.body", "j.json");
        // The stored body is found again by the same path, and by the one that the system has.
        for (Path path : List.of(given, data.resolve("j.json"))) {
            for (int count = 0; count < 2; count++) { gateway.createAnswers.add(lost()); }
            world.time.late = 1_000_000;
            assertThat(catchThrowable(() -> world.batches().create(path)))
                    .isInstanceOfSatisfying(SealedCreateUncertainException.class,
                            error -> assertThat(error.getJobFile()).isEqualTo(path.toString()));
            gateway.createAnswers.clear();
        }
        assertThat(gateway.bodies).hasSize(3).allSatisfy(sent -> assertThat(sent).isEqualTo(world.sent(0)));
        SealedBatchJob job = world.batches().open(given);
        assertThat(job.getJobFile()).isEqualTo(given);
        assertThat(job.getState()).isEqualTo(SealedBatchState.SEALED);
        assertThat(job.refresh().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(in(data)).containsExactly("child", "j.json");
    }

    @Test
    void aJobStaysInTheFolderThatItWasMadeInWhereverALinkGoes() throws Exception {
        assumeFalse(SYSTEM.isWindows(), "links need a right there");
        for (String name : List.of("first", "second")) { Files.createDirectory(world.file(name)); }
        Path link = Files.createSymbolicLink(world.file("current"), Path.of("first"));
        gateway.createAnswers.add((body, view) -> {
            Files.delete(link);
            Files.createSymbolicLink(link, Path.of("second"));
            return gateway.accept(body);
        });
        SealedBatchJob job = world.create(world.orders().jobFile(link.resolve("j.json")));
        assertThat(job.refresh().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(in(world.file("first"))).containsExactly("j.json");
        assertThat(in(world.file("second"))).isEmpty();
    }

    @Test
    void aFolderThatIsNotThereHasTheSystemsOwnErrorAndNothingIsAsked() {
        Path nowhere = world.file("none/orders.json");
        assertThatThrownBy(() -> world.create(world.orders().jobFile(nowhere))).isInstanceOf(NoSuchFileException.class);
        refusedAt(nowhere, "job_file_missing", () -> world.batches().create(nowhere));
        refusedAt(world.file(".."), "job_file_invalid", () -> world.create(world.orders().jobFile(world.file(".."))));
        assertThat(gateway.asked).isEmpty();
        assertThat(world.names()).isEmpty();
    }

    // --- empty files ----------------------------------------------------------------------------------------------------

    /** It promises nothing: whether the batch was sent, and the files can go, hangs on an "if". */
    private void isEmpty(Path given, String named, ThrowingCallable call) {
        String message = refusedAt(given, "job_file_empty", call).getMessage();
        List<String> sentences = List.of(message.split("(?<=\\.) "));
        assertThat(sentences).hasSize(3);
        assertThat(sentences.get(0)).isEqualTo(named + " is empty, and nothing in it says why.");
        assertThat(sentences.get(1)).startsWith("If a new batch was being made at this name when its process ended,");
        assertThat(sentences.get(2)).startsWith("If the file may ever have held a job");
    }

    /** The files that have their names, and whether something is in each. */
    private String sizes() {
        Map<String, Boolean> sizes = new TreeMap<>();
        for (String name : world.names()) {
            try {
                if (!name.endsWith(".tmp")) { sizes.put(name, Files.size(world.file(name)) > 0); }
            } catch (IOException missing) {
                throw new UncheckedIOException(missing);
            }
        }
        return sizes.toString();
    }

    /** The two ways in which Java says that a file system has no hard links. */
    private static final class WithoutLinks extends Disk {
        final boolean supported;
        final List<Runnable> beforeMoves = new ArrayList<>();
        int moves;

        WithoutLinks(boolean supported) { this.supported = supported; }

        @Override
        void link(Path name, Path existing) throws IOException {
            if (supported) { throw new FileSystemException(name.toString(), existing.toString(), "Operation not supported"); }
            throw new UnsupportedOperationException("unit words");
        }

        @Override
        void move(Path from, Path to) throws IOException {
            beforeMoves.forEach(Runnable::run);
            moves++;
            super.move(from, to);
        }
    }

    /** What is there when a file is about to take its name: a process can end here. */
    @Test
    void whereThereAreNoHardLinksWhatAnEndedCreateLeftIsEmptyAndNothingOfItWasSent() throws Exception {
        for (boolean supported : new boolean[] {true, false}) {
            anotherWorld("supported" + supported);
            WithoutLinks disk = new WithoutLinks(supported);
            List<String> steps = new ArrayList<>();
            disk.beforeMoves.add(() -> steps.add(sizes() + " " + gateway.asked));
            world.time.disk = disk;
            world.create();
            assertThat(steps.subList(0, 2)).containsExactly("{orders.sealed.body=false} [" + KEY + "]",
                    "{orders.sealed.body=true, orders.sealed.json=false} [" + KEY + "]");
            assertThat(world.names()).containsExactly("orders.sealed.json");
        }
    }

    @Test
    void anEmptyFileAtEitherNameIsNamedAndNothingIsTouched() throws Exception {
        List<ThrowingCallable> stored = List.of(world::again, () -> world.batches().open(world.file()),
                () -> world.create(world.orders().jobFile(world.file("second.json")).replaces(world.file())));
        // Of an empty body alone only a new batch knows, since a job is found by its job file.
        Files.createFile(world.body());
        isEmpty(world.file(), "orders.sealed.body", world::create);
        for (ThrowingCallable call : stored) { refusedAt(world.file(), "job_file_missing", call); }
        // An empty job file is the same to all, with a body beside it and without one.
        Files.createFile(world.file());
        Files.writeString(world.body(), "{}");
        List<ThrowingCallable> all = new ArrayList<>(stored);
        all.add(world::create);
        for (ThrowingCallable call : all) { isEmpty(world.file(), "orders.sealed.json", call); }
        assertThat(world.names()).containsExactly("orders.sealed.body", "orders.sealed.json");
        Files.delete(world.body());
        for (ThrowingCallable call : all) { isEmpty(world.file(), "orders.sealed.json", call); }
        assertThat(world.names()).containsExactly("orders.sealed.json");
        assertThat(gateway.asked).isEmpty();
        // Here nothing else had touched it, so the name can go, and is free again.
        Files.delete(world.file());
        assertThat(world.create().getState()).isEqualTo(SealedBatchState.ACCEPTED);
    }

    @Test
    void anEmptyFileThatHeldAJobIsNotSaidToBeOfABatchThatWasNeverSent() throws Exception {
        lostAfterItWasStored();
        uncertain(world, "no_answer", 0, "", () -> world.create(world.orders().timeout(Duration.ZERO)));
        // The gateway stored this batch. Something else then cut its job file short.
        SealedBatchJob open = world.batches().open(world.file());
        Files.write(world.file(), new byte[0]);
        assertThat(gateway.jobs).hasSize(1);
        isEmpty(world.file(), "orders.sealed.json", world::again);
        assertThat(world.body()).exists();
        // To a job that was open already the file is no job file any more.
        refused("job_file_invalid", open::refresh);
        // An empty file of someone else's beside a working job that has the name of its body.
        SealedBatchJob job = world.create(world.orders().jobFile(world.file("old.body")));
        Files.createFile(world.file("old.json"));
        isEmpty(world.file("old.json"), "old.json", () -> world.batches().open(world.file("old.json")));
        assertThat(world.names()).containsExactly("old.body", "old.json", "orders.sealed.body", "orders.sealed.json");
        assertThat(job.refresh().getState()).isEqualTo(SealedBatchState.ACCEPTED);
    }

    // --- a folder that cannot be synced -----------------------------------------------------------------------------------

    /** Syncing a folder fails with the system's words while {@code failing} is set. */
    private final class Unsynced extends Disk {
        String failing;
        /** Whether it fails once the job file has its name, or before that. */
        Boolean second;

        Unsynced(String failing, Boolean second) {
            this.failing = failing;
            this.second = second;
        }

        @Override
        void syncFolder(FileChannel folder) throws IOException {
            if (failing != null && (second == null || Files.exists(world.file()) == second)) { throw new IOException(failing); }
            super.syncFolder(folder);
        }

        /** The JDK opens no folder on Windows, so its own sync is not there to fail. */
        @Override
        boolean isWindows() { return false; }
    }

    @Test
    void withoutASyncOfTheFolderTheBatchIsNotSentAndTheJobStays() throws Exception {
        assumeFalse(SYSTEM.isWindows(), "no folder is synced there");
        for (boolean second : new boolean[] {false, true}) {
            anotherWorld("second" + second);
            Unsynced disk = new Unsynced("Input/output error", second);
            world.time.disk = disk;
            createEnded(world, Outcome.STOPPED, "folder_not_synced", 0, "could not be synced (Input/output error), so its files "
                    + "might not outlast a crash. The batch was not sent. The job file and the stored body are kept: once the "
                    + "folder can be synced, create(jobFile) sends the same bytes", world::create);
            assertThat(gateway.asked).containsExactly(KEY);
            assertThat(world.names()).containsExactly("orders.sealed.body", "orders.sealed.json");
            assertThat(world.stored().get("state").getAsString()).isEqualTo("sealed");
            disk.failing = null;
            assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(gateway.asked).containsExactly(KEY, CREATE);
        }
    }

    @Test
    void aStoredBodyIsSentAgainOnlyOnceItsFolderIsSynced() throws Exception {
        assumeFalse(SYSTEM.isWindows(), "no folder is synced there");
        gateway.createAnswers.add(lost());
        uncertain(world, "no_answer", 0, "", () -> world.create(world.orders().timeout(Duration.ZERO)));
        Unsynced disk = new Unsynced("No space left on device", null);
        world.time.disk = disk;
        createEnded(world, Outcome.STOPPED, "folder_not_synced", 0,
                "(No space left on device), so its files might not outlast a crash. This call sent nothing.", world::again);
        assertThat(gateway.asked).hasSize(2);
        disk.failing = null;
        assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
    }

    @Test
    void aCreateGoesOnWhereTheSystemCannotSyncAFolderAndOnceAnAnswerHasCome() throws Exception {
        assumeFalse(SYSTEM.isWindows(), "no folder is synced there");
        world.time.disk = new Unsynced("Invalid argument", null);
        assertThat(world.create().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        anotherWorld("later");
        Unsynced disk = new Unsynced(null, null);
        world.time.disk = disk;
        gateway.onCreate = body -> disk.failing = "Input/output error";
        assertThat(world.create().getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(world.names()).containsExactly("orders.sealed.json");
    }

    // --- what is there when it goes out ---------------------------------------------------------------------------------

    private static final boolean[] WITH_LINKS_AND_WITHOUT = {true, false};

    /** What another program does once both files have their names, by a hard link each or, where there are none, a move. */
    private void onceBothHaveTheirNames(boolean numbered, boolean links, ThrowingCallable change) {
        world.time.disk = new NumberedDisk(numbered) {
            private int names;

            /** The body gets its name first, and then the job file. */
            private void named() {
                if (++names != 2) { return; }
                assertThat(catchThrowable(change)).isNull();
                changes++;
            }

            @Override
            void link(Path name, Path existing) throws IOException {
                if (!links) { throw new UnsupportedOperationException(); }
                super.link(name, existing);
                named();
            }

            @Override
            void move(Path from, Path to) throws IOException {
                super.move(from, to);
                if (!links) { named(); }
            }
        };
    }

    private void aCopyTakesTheBodysName() throws IOException {
        Files.copy(world.body(), world.file("other"));
        Files.move(world.file("other"), world.body(), StandardCopyOption.REPLACE_EXISTING);
    }

    @Test
    void nothingIsSentUnlessBothFilesAreStillWhatWasWritten() throws Exception {
        record Row(String reason, String text, ThrowingCallable change) {}
        List<Row> rows = new ArrayList<>(List.of(
                new Row("body_missing", "the body just sealed is gone", () -> Files.delete(world.body())),
                new Row("body_mismatch", "differs from the bytes just sealed", () -> Files.writeString(world.body(), "{}")),
                new Row("job_file_changed", "changed before the first send", () -> Files.writeString(world.file(), "{}")),
                new Row("job_file_changed", "changed before the first send", () -> Files.delete(world.file()))));
        // Another file with the same bytes: Windows gives a file no number that would tell.
        if (!SYSTEM.isWindows()) {
            rows.add(new Row("body_changed", "the body just sealed was replaced", this::aCopyTakesTheBodysName));
        }
        for (boolean links : WITH_LINKS_AND_WITHOUT) {
            for (Row row : rows) {
                anotherWorld("row" + new HashSet<>(in(folder)).size());
                onceBothHaveTheirNames(!SYSTEM.isWindows(), links, row.change);
                refused(row.reason, row.text, "", world::create);
                assertThat(gateway.asked).containsExactly(KEY);
            }
        }
        assertThat(changes).isEqualTo(2 * rows.size());
    }

    @Test
    void whereFilesHaveNoNumbersACopyOfTheBodyIsTakenForIt() throws Exception {
        for (boolean links : WITH_LINKS_AND_WITHOUT) {
            anotherWorld("links" + links);
            onceBothHaveTheirNames(false, links, this::aCopyTakesTheBodysName);
            assertThat(world.create().getState()).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(gateway.asked).containsExactly(KEY, CREATE);
        }
        assertThat(changes).isEqualTo(2);
    }

    /** A cleanup that fails ends nothing, and leaves the files that the README tells of. */
    @Test
    void whatACleanupLeavesThatFailsHasAPrivateNameAndCanHoldTheSeed() throws Exception {
        for (boolean links : WITH_LINKS_AND_WITHOUT) {
            anotherWorld("links" + links);
            world.time.disk = new Disk() {
                @Override
                void link(Path name, Path existing) throws IOException {
                    if (!links) { throw new UnsupportedOperationException(); }
                    super.link(name, existing);
                }

                @Override
                void removeQuietly(Path file) { super.removeQuietly(file.resolveSibling("not there")); }
            };
            assertThat(world.create().getState()).isEqualTo(SealedBatchState.ACCEPTED);
            // The body has a private name again when it goes. A hard link leaves both files the ones that they began with.
            List<String> left = new ArrayList<>(List.of("orders.sealed.json", ".orders.sealed.body.<hex>.tmp"));
            if (links) { left.addAll(List.of(".orders.sealed.body.<hex>.tmp", ".orders.sealed.json.<hex>.tmp")); }
            assertThat(world.names()).extracting(name -> name.replaceFirst("\\.[0-9a-f]{16}\\.", ".<hex>."))
                    .containsExactlyInAnyOrderElementsOf(left);
            String seed = world.stored().getAsJsonObject("result_key").get("private_seed").getAsString();
            for (String name : world.names()) {
                assertThat(Files.readString(world.file(name)).contains(seed)).as(name).isEqualTo(name.contains("json"));
            }
            assertThat(world.again().getState()).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(gateway.asked).containsExactly(KEY, CREATE);
        }
    }

    /** Every step on the disk in its turn, before one of which something happens. */
    private static final class Steps extends Disk {
        private final int at;
        private final String failure;
        private final boolean windows;
        private final List<String> taken = new ArrayList<>();

        /** The step {@code at} fails with these words, or, without any, the thread is interrupted before it. */
        Steps(int at, String failure, boolean windows) {
            this.at = at;
            this.failure = failure;
            this.windows = windows;
        }

        @Override
        boolean isWindows() { return windows; }

        private void step(String name) throws IOException {
            taken.add(name);
            if (taken.size() != at) { return; }
            if (failure == null) {
                Thread.currentThread().interrupt();
            } else {
                throw new IOException(failure);
            }
        }

        @Override
        FileChannel create(Path file) throws IOException {
            step("create");
            return super.create(file);
        }

        @Override
        void write(FileChannel file, byte[] data) throws IOException {
            step("write");
            super.write(file, data);
        }

        @Override
        void sync(FileChannel channel) throws IOException {
            step("sync");
            super.sync(channel);
        }

        @Override
        void link(Path name, Path existing) throws IOException {
            step("link");
            super.link(name, existing);
        }

        @Override
        void move(Path from, Path to) throws IOException {
            step("move");
            super.move(from, to);
        }

        @Override
        Info look(Path file) throws IOException {
            step("look");
            return super.look(file);
        }

        @Override
        void syncFolder(FileChannel folder) throws IOException {
            step("syncFolder");
            super.syncFolder(folder);
        }

        @Override
        byte[] content(Path file, int size) throws IOException {
            step("content");
            return super.content(file, size);
        }
    }

    private void bothFilesAreThere(byte[] sent) {
        assertThat(Files.isRegularFile(world.file(), LinkOption.NOFOLLOW_LINKS)).isTrue();
        try {
            JobFile job = Vectors.jobOf(Files.readAllBytes(world.file()));
            assertThat(job.state).isEqualTo(SealedBatchState.SEALED);
            assertThat(Files.readAllBytes(world.body())).isEqualTo(sent);
            assertThat(new JobFolder(Machine.REAL).body(world.body(), job)).isNotNull();
        } catch (IOException missing) {
            throw new UncheckedIOException(missing);
        }
    }

    /**
     * What the caller finds after a create that a step ended: nothing, or a job that the stored bytes go on with, or
     * one that is accepted already, whose stored body could not be removed.
     */
    private void goesOnAsOneBatch() throws IOException {
        Set<String> left = world.names();
        SealedBatchJob job;
        if (left.isEmpty()) {
            assertThat(gateway.bodies).isEmpty();
            job = world.create();
        } else {
            boolean accepted = world.stored().get("state").getAsString().equals("accepted");
            if (!accepted) { assertThat(left).containsExactly("orders.sealed.body", "orders.sealed.json"); }
            int asked = gateway.asked.size();
            job = world.again();
            assertThat(gateway.asked).hasSize(accepted ? asked : asked + 1);
            assertThat(world.names()).hasSize(accepted ? left.size() : 1);
        }
        assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(gateway.jobs.keySet()).containsExactly(job.getId());
        assertThat(gateway.bodies).allSatisfy(sent -> assertThat(sent).isEqualTo(world.sent(0)));
    }

    @Test
    void whicheverStepFailsNothingGoesOutBeforeBothFilesAreThereAndThereIsOneBatch() throws Exception {
        // The body is written and named, and the job file after it. Then both are read again, the content twice. A link
        // that fails ends nothing: then the name is taken in another way.
        List<String> steps = List.of("create", "write", "sync", "look", "syncFolder", "create", "write", "sync", "look",
                "syncFolder", "look", "content", "content", "look", "look", "content", "content", "look");
        if (!SYSTEM.isWindows()) { assertThat(failsAtEveryStep(false)).isEqualTo(steps); }
        // Windows syncs no folder: 16 steps there, and 18 elsewhere.
        assertThat(failsAtEveryStep(true)).hasSize(16)
                .isEqualTo(steps.stream().filter(step -> !step.equals("syncFolder")).toList());
    }

    /** Lets a create fail at each of its steps in turn, and gives those at which nothing had gone out. */
    private List<String> failsAtEveryStep(boolean windows) throws IOException {
        List<String> before = new ArrayList<>();
        for (int at = 1; ; at++) {
            anotherWorld("windows" + windows + at);
            Steps disk = new Steps(at, "unit: the disk is full", windows);
            world.time.disk = disk;
            gateway.onCreate = this::bothFilesAreThere;
            Throwable thrown = catchThrowable(world::create);
            world.time.disk = SYSTEM;
            if (disk.taken.size() < at) {
                assertThat(thrown).isNull();
                break;
            }
            String step = at + " " + disk.taken.get(at - 1);
            if (gateway.bodies.isEmpty()) {
                before.add(disk.taken.get(at - 1));
                assertThat(thrown).as(step).isInstanceOf(IOException.class);
            }
            goesOnAsOneBatch();
        }
        return before;
    }

    @Test
    void anInterruptAtAnyStepLeavesFilesThatGoOnAsOneBatch() throws Exception {
        for (int at = 1; ; at++) {
            anotherWorld("interrupted" + at);
            Steps disk = new Steps(at, null, SYSTEM.isWindows());
            world.time.disk = disk;
            gateway.onCreate = this::bothFilesAreThere;
            Throwable thrown = catchThrowable(world::create);
            boolean interrupted = Thread.interrupted();
            world.time.disk = SYSTEM;
            if (disk.taken.size() < at) {
                assertThat(thrown).isNull();
                assertThat(interrupted).isFalse();
                break;
            }
            assertThat(interrupted).as("%d %s", at, disk.taken.get(at - 1)).isTrue();
            if (gateway.bodies.isEmpty()) {
                assertThat(thrown).isInstanceOf(InternalException.class).hasMessage("TrustedRouter request cancelled");
            } else {
                // The answer was there already: what it says is written down, whatever comes after it.
                assertThat(thrown).isNull();
            }
            goesOnAsOneBatch();
        }
    }
}
