package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.Vectors.string;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.trustedrouter.batches.SealedBatchException;
import com.trustedrouter.batches.SealedJobFileException;
import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** The job file at its place: where that is, and how the file is changed. */
class JobFilesTest {
    private static final JobFiles FILES = new JobFiles(Disk.SYSTEM, JobFile.Limits.OPENED);
    @TempDir
    Path given;
    private Path folder;
    private Path file;
    private JobFile job;

    @BeforeEach
    void make() throws Exception {
        folder = given.toRealPath();
        file = folder.resolve("orders.sealed.json");
        job = JobFileTest.sealed();
    }

    private List<String> names() throws IOException {
        try (Stream<Path> all = Files.list(folder)) {
            return all.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    private static void same(JobFile found, JobFile expected) {
        assertThat(string(found.encode())).isEqualTo(string(expected.encode()));
    }

    private static SealedJobFileException refusedAt(Path path, String reason, String detail,
                                                    ThrowingCallable call) {
        SealedBatchException error = refused(reason, detail, detail, call);
        assertThat(((SealedJobFileException) error).getPath()).isEqualTo(path.toString());
        return (SealedJobFileException) error;
    }

    /** The blanks after it are for its length alone. This is a process with much memory, and JobSizeTest has one with less. */
    @Test
    void aJobFileMayBe64MebibytesLong() throws Exception {
        JobFiles files = new JobFiles(Disk.SYSTEM, new JobFile.Limits(JobFile.Limits.OPENED.bytes(), 1 << 28));
        Files.write(file, Vectors.filled(job.encode(), 64 << 20));
        same(files.read(JobPlace.of(file)), job);
        Files.write(file, new byte[] {' '}, StandardOpenOption.APPEND);
        refusedAt(file, "job_file_invalid", "too large", () -> files.read(JobPlace.of(file)));
    }

    @Test
    void theBodySitsBesideTheJobFile() throws Exception {
        assertThat(JobPlace.bodyName(Path.of("x", "orders.sealed.json"))).isEqualTo("orders.sealed.body");
        assertThat(JobPlace.bodyName(Path.of("orders"))).isEqualTo("orders.body");
        assertThat(JobPlace.of(file)).isEqualTo(new JobPlace(file.toString(), file, folder.resolve("orders.sealed.body")));
        // A relative path is tied to the folder of the process, and shown as it was given.
        JobPlace relative = JobPlace.of(Path.of("orders.json"));
        assertThat(relative.given()).isEqualTo("orders.json");
        assertThat(relative.file()).isEqualTo(Path.of("").toRealPath().resolve("orders.json"));
    }

    @Test
    void theSystemSaysWhereAJobFileIs() throws Exception {
        assumeFalse(Disk.SYSTEM.isWindows(), "links need a right there");
        Files.createDirectories(folder.resolve("data/child"));
        Files.createSymbolicLink(folder.resolve("current"), Path.of("data/child"));
        // It is in data, as every system call has it.
        Path spelled = Path.of(folder + "/current/../orders.json");
        assertThat(JobPlace.of(spelled)).isEqualTo(new JobPlace(folder + "/current/../orders.json",
                folder.resolve("data/orders.json"), folder.resolve("data/orders.body")));
        assertThat(JobPlace.ofJob(spelled)).isEqualTo(JobPlace.of(spelled));
    }

    @Test
    void aPathWithoutAFileIsRefused() throws Exception {
        for (String name : List.of("", ".", "..", "a/..", "/")) {
            Path path = Path.of(name);
            refusedAt(path, "job_file_invalid", "names a folder", () -> JobPlace.of(path));
            refusedAt(path, "job_file_invalid", "names a folder", () -> JobPlace.ofJob(path));
        }
        // What a path of Windows has for a drive alone. The other rows need that system.
        assertThat(JobPlace.unfit(Path.of("C:"), Path.of("orders.json"))).contains("a drive without its folder");
        assertThat(JobPlace.unfit(null, Path.of("orders.json"))).isNull();
        Path zip = folder.resolve("other.zip");
        try (FileSystem other = FileSystems.newFileSystem(URI.create("jar:" + zip.toUri()), Map.of("create", "true"))) {
            Path inside = other.getPath("/orders.json");
            refusedAt(inside, "job_file_invalid", "the system's own files", () -> JobPlace.of(inside));
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void onWindowsADriveNeedsItsFolder() throws Exception {
        for (String name : List.of("C:orders.json", "c:data\\orders.json", "C:")) {
            Path path = Path.of(name);
            refusedAt(path, "job_file_invalid", "a drive without its folder", () -> JobPlace.of(path));
        }
        for (String name : List.of("C:\\", "\\\\server\\share\\")) {
            Path path = Path.of(name);
            refusedAt(path, "job_file_invalid", "names a folder", () -> JobPlace.of(path));
        }
        assertThat(JobPlace.whole(Path.of("\\orders.json"))).isEqualTo(Path.of("").toAbsolutePath().getRoot().resolve("orders.json"));
    }

    @Test
    void withoutItsFolderAJobFileIsMissingAndANewOneHasTheSystemsOwnError() {
        Path nowhere = folder.resolve("none/orders.json");
        refusedAt(nowhere, "job_file_missing", "no job file at orders.json", () -> JobPlace.ofJob(nowhere));
        assertThatThrownBy(() -> JobPlace.of(nowhere)).isInstanceOf(NoSuchFileException.class);
        refusedAt(file, "job_file_missing", "no job file at orders.sealed.json", () -> FILES.read(JobPlace.of(file)));
    }

    @Test
    void aJobFileIsChangedWholeAndOnlyWhileItHoldsItsOwnJob() throws Exception {
        JobPlace place = JobPlace.of(file);
        FILES.writeNew(place, job.checkedBytes(Long.MAX_VALUE));
        same(FILES.read(place, job.view.batchId), job);
        String receipt = JobFileTest.accepted().receipt;
        JobFiles.Changed changed = FILES.update(place, job.view.batchId, current -> current.accepted(receipt));
        same(changed.before(), job);
        same(changed.after(), job.accepted(receipt));
        same(FILES.read(place), job.accepted(receipt));
        Disk.Info info = Disk.SYSTEM.look(file);
        JobFiles.Changed left = FILES.update(place, job.view.batchId, current -> null);
        same(left.after(), job.accepted(receipt));
        // There was nothing to change, so nothing was written.
        assertThat(Disk.SYSTEM.look(file)).isEqualTo(info);

        byte[] enc = job.view.enc.clone();
        enc[0] ^= 1;
        String other = Canonical.batchId(job.view.header, enc, false);
        refusedAt(file, "job_file_changed", "now holds another batch", () -> FILES.read(place, other));
        refusedAt(file, "job_file_changed", "now holds another batch", () -> FILES.update(place, other, current -> current));
        refused("job_file_invalid", "would not reopen", "",
                () -> FILES.update(place, job.view.batchId, current -> current.refused(null)));
        assertThat(names()).containsExactly("orders.sealed.json");
    }

    @Test
    void aJobFileIsSyncedBeforeItTakesTheOldOnesPlaceAndItsFolderAfterwards() throws Exception {
        JobPlace place = JobPlace.of(file);
        FILES.writeNew(place, job.checkedBytes(Long.MAX_VALUE));
        List<String> steps = new ArrayList<>();
        JobFiles files = new JobFiles(new Disk() {
            @Override
            void sync(FileChannel channel) throws IOException {
                steps.add("the file is synced");
                super.sync(channel);
            }

            @Override
            void move(Path from, Path to) throws IOException {
                steps.add("it takes its place");
                super.move(from, to);
            }

            @Override
            IOException syncFolder(Path changed) {
                steps.add("the folder of " + changed.getFileName() + " is synced");
                return super.syncFolder(changed);
            }
        }, JobFile.Limits.OPENED);
        files.update(place, job.view.batchId, current -> current.accepted(null));
        assertThat(steps).containsExactly("the file is synced", "it takes its place",
                "the folder of orders.sealed.json is synced");
    }

    @Test
    void theBodyHasTheNameThatBelongsToTheJobFile() throws Exception {
        Path elsewhere = Files.write(folder.resolve("renamed.json"), job.encode());
        refusedAt(elsewhere, "job_file_invalid", "companion name", () -> FILES.read(JobPlace.of(elsewhere)));
        refusedAt(elsewhere, "job_file_invalid", "companion name",
                () -> FILES.read(JobPlace.of(elsewhere), job.view.batchId));
    }

    /** While this process writes a file, another program saves one, so many times. */
    private JobFiles meanwhile(int times, IoStep save) {
        AtomicInteger left = new AtomicInteger(times);
        return new JobFiles(new Disk() {
            @Override
            void sync(FileChannel channel) throws IOException {
                if (left.getAndDecrement() > 0) { save.run(); }
                super.sync(channel);
            }
        }, JobFile.Limits.OPENED);
    }

    private interface IoStep {
        void run() throws IOException;
    }

    private JobFile withoutIds(JobFile from) {
        return JobFile.sealed(from.view, from.resultKey, from.sealNotAfter, from.openNotAfter, from.evidence, from.body,
                from.replaces, null);
    }

    @Test
    void whatAnotherProgramSavesMeanwhileCountsInTheChange() throws Exception {
        JobPlace place = JobPlace.of(file);
        JobFiles.Change accept = current -> current.isAccepted() ? null : current.accepted(null);
        // It saves that the job is accepted: then nothing is left to change.
        FILES.writeNew(place, job.checkedBytes(Long.MAX_VALUE));
        JobFile theirs = withoutIds(job).accepted(null);
        JobFiles.Changed changed = meanwhile(1, () -> Files.write(file, theirs.encode())).update(place, job.view.batchId, accept);
        same(changed.before(), theirs);
        same(changed.after(), theirs);
        same(FILES.read(place), theirs);
        assertThat(names()).containsExactly("orders.sealed.json");
        // It saves something else: then the change is made to that.
        Files.write(file, job.encode());
        assertThat(job.customIds).isNotNull();
        changed = meanwhile(1, () -> Files.write(file, withoutIds(job).encode())).update(place, job.view.batchId, accept);
        same(changed.before(), withoutIds(job));
        same(changed.after(), theirs);
        same(FILES.read(place), theirs);
        assertThat(names()).containsExactly("orders.sealed.json");
    }

    /** Another job's file has the name at each look at it, and this job's own file has it when it is first opened. */
    @Test
    void aJobFileThatHasTheNameOnlyWhileItIsReadTakesNoOthersPlace() throws Exception {
        JobPlace place = JobPlace.of(file);
        byte[] enc = job.view.enc.clone();
        enc[0] ^= 1;
        JobFile other = JobFile.sealed(new BatchView(job.view.header, enc, job.view.epoch, job.view.signingKey), job.resultKey,
                job.sealNotAfter, job.openNotAfter, job.evidence, job.body, null, job.customIds);
        assertThat(other.view.batchId).isNotEqualTo(job.view.batchId);
        assertThat(other.encode()).hasSameSizeAs(job.encode());
        FILES.writeNew(place, job.checkedBytes(Long.MAX_VALUE));
        Path own = folder.resolve("own");
        Path others = Files.write(folder.resolve("others"), other.encode());
        JobFiles files = new JobFiles(new Disk() {
            private boolean written;
            private boolean opened;

            @Override
            void sync(FileChannel channel) throws IOException {
                super.sync(channel);
                Files.move(file, own);
                Files.move(others, file);
                written = true;
            }

            @Override
            byte[] content(Path name, int size) throws IOException {
                if (!written || opened) { return super.content(name, size); }
                opened = true;
                Files.move(file, others);
                Files.move(own, file);
                byte[] data = super.content(name, size);
                Files.move(file, own);
                Files.move(others, file);
                return data;
            }
        }, JobFile.Limits.OPENED);
        refusedAt(file, "job_file_invalid", "stays in place",
                () -> files.update(place, job.view.batchId, current -> current.accepted(null)));
        assertThat(file).hasBinaryContent(other.encode());
        assertThat(names()).containsExactly("orders.sealed.json", "own");
    }

    @Test
    void aJobFileThatKeepsChangingIsLeftToTheOtherProgram() throws Exception {
        JobPlace place = JobPlace.of(file);
        FILES.writeNew(place, job.checkedBytes(Long.MAX_VALUE));
        AtomicInteger saved = new AtomicInteger();
        JobFiles files = meanwhile(100, () -> Files.write(file,
                (saved.incrementAndGet() % 2 == 0 ? job : withoutIds(job)).encode()));
        refusedAt(file, "job_file_changed", "keeps changing",
                () -> files.update(place, job.view.batchId, current -> current.accepted(null)));
        assertThat(saved).hasValue(10);
        same(FILES.read(place), job);
        assertThat(names()).containsExactly("orders.sealed.json");
    }

    @Test
    void twoThreadsLoseNoChangeOfTheOther() throws Exception {
        JobPlace place = JobPlace.of(file);
        for (int round = 0; round < 20; round++) {
            Files.write(file, job.encode());
            Thread accepting = new Thread(() -> change(place, current -> current.accepted(null)));
            Thread refusing = new Thread(() -> change(place, current -> current.isAccepted() ? null : current));
            accepting.start();
            refusing.start();
            accepting.join();
            refusing.join();
            assertThat(FILES.read(place).isAccepted()).isTrue();
        }
    }

    /** A file takes the name right after the last look at the one that has it: another thread's change waits for that. */
    @Test
    void theChangeOfAnotherThreadWaitsUntilTheFirstHasItsName() throws Exception {
        JobPlace place = JobPlace.of(file);
        FILES.writeNew(place, job.checkedBytes(Long.MAX_VALUE));
        Thread accepting = new Thread(() -> change(place, current -> current.accepted(null)));
        JobFiles first = new JobFiles(new Disk() {
            @Override
            void move(Path from, Path to) throws IOException {
                accepting.start();
                while (accepting.isAlive() && accepting.getState() != Thread.State.BLOCKED) { Thread.onSpinWait(); }
                super.move(from, to);
            }
        }, JobFile.Limits.OPENED);
        first.update(place, job.view.batchId, current -> current.isAccepted() ? null : withoutIds(current));
        accepting.join();
        same(FILES.read(place), withoutIds(job).accepted(null));
    }

    private void change(JobPlace place, JobFiles.Change change) {
        try {
            FILES.update(place, job.view.batchId, change);
        } catch (IOException failed) {
            throw new AssertionError(failed);
        }
    }

    @Test
    void anEmptyJobFileIsNamedAsOneExceptForAJobThatWasOpen() throws Exception {
        Files.createFile(file);
        // The whole text: that nothing was sent, and that the files can go, is said on one condition only.
        String message = "orders.sealed.json is empty, and nothing in it says why. If a new batch was being made at this name "
                + "when its process ended, and nothing else has touched the file, nothing of that batch was sent, and "
                + "orders.sealed.json and orders.sealed.body can both go. If the file may ever have held a job (a copy that "
                + "broke off, a disk that was full, a name used before), keep both files and look for a copy first.";
        SealedJobFileException error = refusedAt(file, "job_file_empty", "is empty", () -> FILES.read(JobPlace.of(file)));
        assertThat(error).hasMessage(message);
        refusedAt(file, "job_file_invalid", "not JSON", () -> FILES.read(JobPlace.of(file), job.view.batchId));
    }
}
