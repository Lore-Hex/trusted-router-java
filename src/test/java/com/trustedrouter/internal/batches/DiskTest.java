package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.Vectors.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.trustedrouter.batches.SealedJobFileException;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The files of a sealed batch on the disk: what is written, what is read, and what is never replaced. */
class DiskTest {
    private static final boolean WINDOWS = Disk.SYSTEM.isWindows();
    @TempDir
    Path given;
    private Path folder;
    private Path file;

    @BeforeEach
    void resolve() throws IOException {
        folder = given.toRealPath();
        file = folder.resolve("orders.sealed.json");
    }

    private List<String> names() throws IOException {
        try (Stream<Path> all = Files.list(folder)) {
            return all.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    private static void isForItsOwnerOnly(Path file) throws IOException {
        if (WINDOWS) { return; }
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS)))
                .isEqualTo("rw-------");
    }

    private static void write(Disk disk, Path file, String text) throws IOException {
        new JobFiles(disk, JobFile.Limits.OPENED).writeNew(JobPlace.of(file), utf8(text));
    }

    private static void linkTo(Path link, Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (FileSystemException denied) {
            // Windows gives this right to few.
            assumeTrue(!WINDOWS, "this account cannot make symbolic links");
            throw denied;
        }
    }

    @Test
    void aNewFileIsForItsOwnerOnlyAndNeverReplacesAnother() throws Exception {
        write(Disk.SYSTEM, file, "first");
        isForItsOwnerOnly(file);
        SealedJobFileException error = (SealedJobFileException) refused("job_file_exists",
                () -> write(Disk.SYSTEM, file, "second"));
        assertThat(error.getPath()).isEqualTo(file.toString());
        assertThat(file).hasContent("first");
        assertThat(names()).containsExactly("orders.sealed.json");
    }

    @Test
    void aLinkToNothingAtTheNameIsSomethingThatIsThere() throws Exception {
        linkTo(file, folder.resolve("elsewhere"));
        refused("job_file_exists", () -> write(Disk.SYSTEM, file, "first"));
        assertThat(names()).containsExactly("orders.sealed.json");
    }

    /** A file system without hard links. */
    private static class NoLinks extends Disk {
        @Override
        void link(Path name, Path existing) {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    void withoutHardLinksTheNameIsTakenFirstAndNothingIsReplaced() throws Exception {
        write(new NoLinks(), file, "first");
        isForItsOwnerOnly(file);
        refused("job_file_exists", () -> write(new NoLinks(), file, "second"));
        assertThat(file).hasContent("first");
        assertThat(names()).containsExactly("orders.sealed.json");
    }

    @Test
    void aFileThatCannotBePutInPlaceLeavesNothing() throws Exception {
        Disk failing = new NoLinks() {
            @Override
            void move(Path from, Path to) throws IOException {
                throw new FileSystemException("not here");
            }
        };
        assertThatThrownBy(() -> write(failing, file, "first")).isInstanceOf(FileSystemException.class);
        assertThat(names()).isEmpty();
    }

    @Test
    void aFileThatCannotBeSyncedLeavesNothing() throws Exception {
        Disk failing = new Disk() {
            @Override
            void sync(FileChannel channel) throws IOException {
                throw new IOException("No space left on device");
            }
        };
        assertThatThrownBy(() -> write(failing, file, "first")).isInstanceOf(IOException.class);
        assertThat(names()).isEmpty();
    }

    @Test
    void aNewFileHasOnlyAPrivateNameUntilItIsWholeAndSynced() throws Exception {
        List<String> steps = new ArrayList<>();
        Disk seen = new Disk() {
            @Override
            void sync(FileChannel channel) throws IOException {
                steps.add("sync " + channel.size());
                super.sync(channel);
            }

            @Override
            void giveName(Path temporary, Path name) throws IOException {
                steps.add("name");
                super.giveName(temporary, name);
            }
        };
        NewFile created = new NewFile(seen, file, "shown");
        assertThat(names()).hasSize(1);
        isForItsOwnerOnly(folder.resolve(names().get(0)));
        created.write(utf8("whole"));
        assertThat(names()).hasSize(1).allMatch(name -> name.matches("\\.orders\\.sealed\\.json\\.[0-9a-f]{16}\\.tmp"));
        created.publish();
        assertThat(steps).containsExactly("sync 5", "name");
        assertThat(names()).containsExactly("orders.sealed.json");
        NewFile dropped = new NewFile(Disk.SYSTEM, folder.resolve("other"), "shown");
        dropped.write(utf8("part"));
        dropped.discard();
        dropped.discard();
        assertThat(names()).containsExactly("orders.sealed.json");
    }

    /** What takes the private name can be the file of another job, which nothing else holds. */
    @Test
    void whatHasThePrivateNameBeforeTheFirstWriteKeepsItsBytes() throws Exception {
        Path other = Files.write(folder.resolve("other.sealed.json"), utf8("the job file of another batch"));
        NewFile created = new NewFile(Disk.SYSTEM, file, "shown");
        Path own = names().stream().filter(name -> name.endsWith(".tmp")).map(folder::resolve).findFirst().orElseThrow();
        Files.move(own, folder.resolve("own"));
        Files.createLink(own, other);
        created.write(utf8("first"));
        assertThat(other).hasContent("the job file of another batch");
        assertThat(folder.resolve("own")).hasContent("first");
        created.discard();
        assertThat(names()).containsExactly("other.sealed.json", "own");
        assertThat(other).hasContent("the job file of another batch");
    }

    @Test
    void anInterruptedThreadWritesAndReadsWholeFilesAndStaysInterrupted() throws Exception {
        List<Boolean> interrupted = new ArrayList<>();
        List<Path> made = new ArrayList<>();
        Disk again = new Disk() {
            @Override
            FileChannel create(Path name) throws IOException {
                made.add(name);
                return super.create(name);
            }

            @Override
            void sync(FileChannel channel) throws IOException {
                interrupted.add(Thread.currentThread().isInterrupted());
                // The first time the interrupt comes while the file is written.
                if (interrupted.size() == 1) { Thread.currentThread().interrupt(); }
                super.sync(channel);
            }
        };
        Thread.currentThread().interrupt();
        write(again, file, "whole");
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        Disk.Read read = Disk.SYSTEM.read(file, 100);
        assertThat(Disk.SYSTEM.syncFolder(file)).isNull();
        assertThat(Thread.interrupted()).isTrue();
        assertThat(interrupted).containsExactly(false, false);
        // The interrupt closed the first file. The second one is new, under a name of its own.
        assertThat(made).hasSize(2).doesNotHaveDuplicates();
        assertThat(read.data).isEqualTo(utf8("whole"));
        assertThat(names()).containsExactly("orders.sealed.json");
        assertThat(Disk.SYSTEM.read(file, 100).kind).isEqualTo(Disk.Kind.READ);
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    /** The second name is random as well. What has it all the same is not this call's, and is not cleaned up for it. */
    @Test
    void aFileThatHasTheNextPrivateNameAfterAnInterruptStays() throws Exception {
        Path taken = Files.write(folder.resolve("taken"), utf8("of another program"));
        List<Path> asked = new ArrayList<>();
        NewFile created = new NewFile(new Disk() {
            @Override
            Path temporaryName(Path of) {
                asked.add(of);
                return asked.size() == 1 ? super.temporaryName(of) : taken;
            }

            @Override
            void sync(FileChannel channel) throws IOException {
                Thread.currentThread().interrupt();
                super.sync(channel);
            }
        }, file, "shown");
        assertThatThrownBy(() -> created.write(utf8("whole"))).isInstanceOf(FileAlreadyExistsException.class);
        assertThat(Thread.interrupted()).isTrue();
        created.discard();
        assertThat(asked).hasSize(2);
        assertThat(taken).hasContent("of another program");
        assertThat(names()).containsExactly("taken");
    }

    @Test
    void aFolderIsSyncedWhereTheSystemCanAndAnyOtherFailureIsHandedOn() {
        List<Path> synced = new ArrayList<>();
        record Row(IOException failure, boolean isHandedOn) {}
        for (Row row : List.of(new Row(null, false), new Row(new IOException("Invalid argument"), false),
                new Row(new IOException("Operation not supported"), false),
                new Row(new FileSystemException("/a: b", null, "Is a directory"), false),
                new Row(new IOException("Input/output error"), true), new Row(new IOException(), true),
                new Row(new FileSystemException("/a", null, "No space left on device"), true),
                new Row(new AccessDeniedException("/x: Invalid argument"), true),
                new Row(new NoSuchFileException("/x: Is a directory"), true))) {
            Disk disk = new Disk() {
                @Override
                boolean isWindows() {
                    return false;
                }

                @Override
                void syncFolder(FileChannel channel) throws IOException {
                    synced.add(file);
                    if (row.failure() != null) { throw row.failure(); }
                    super.syncFolder(channel);
                }
            };
            if (WINDOWS) { continue; }
            assertThat(disk.syncFolder(file)).isSameAs(row.isHandedOn() ? row.failure() : null);
        }
        assertThat(synced).hasSize(WINDOWS ? 0 : 9);
        assertThat(new Disk() {
            @Override
            boolean isWindows() {
                return true;
            }

            @Override
            void syncFolder(FileChannel channel) {
                throw new AssertionError("Windows opens no folder");
            }
        }.syncFolder(file)).isNull();
        if (!WINDOWS) {
            assertThat(Disk.SYSTEM.syncFolder(folder.resolve("none/orders"))).isInstanceOf(NoSuchFileException.class);
        }
    }

    @Test
    void onlyARegularFileThatStaysInPlaceIsRead() throws Exception {
        assertThat(Disk.SYSTEM.read(file, 100).kind).isEqualTo(Disk.Kind.MISSING);
        Files.write(file, utf8("12345"));
        assertThat(Disk.SYSTEM.read(file, 5).data).isEqualTo(utf8("12345"));
        assertThat(Disk.SYSTEM.read(file, 4).kind).isEqualTo(Disk.Kind.TOO_LARGE);
        // Anything else is not even opened: a pipe, say, would wait for someone who writes to it.
        Disk looking = new Disk() {
            @Override
            byte[] content(Path name, int size) {
                throw new AssertionError(name.getFileName() + " is opened");
            }
        };
        assertThat(looking.read(Files.createDirectory(folder.resolve("folder")), 100).kind).isEqualTo(Disk.Kind.UNFIT);
        if (!WINDOWS) {
            Path pipe = folder.resolve("pipe");
            assertThat(new ProcessBuilder("mkfifo", pipe.toString()).start().waitFor()).isZero();
            assertThat(looking.read(pipe, 100).kind).isEqualTo(Disk.Kind.UNFIT);
        }
        linkTo(folder.resolve("link"), file);
        assertThat(looking.read(folder.resolve("link"), 100).kind).isEqualTo(Disk.Kind.UNFIT);
        refused("job_file_invalid", "regular file", "",
                () -> new JobFiles(Disk.SYSTEM, JobFile.Limits.OPENED).read(JobPlace.of(folder.resolve("link"))));
    }

    /** Runs something once, just before the file is opened. */
    private static Disk before(Step step) {
        return new Disk() {
            private boolean done;

            @Override
            byte[] content(Path name, int size) throws IOException {
                if (!done) { step.run(); }
                done = true;
                return super.content(name, size);
            }
        };
    }

    private interface Step {
        void run() throws IOException;
    }

    /** Where the system numbers its files, {@code asLong} too: another file with as many bytes, made at the same moment. */
    private static List<String> another(String text, String asLong) {
        return WINDOWS ? List.of(text) : List.of(text, asLong);
    }

    @Test
    void aFileIsKnownByItsNumberOrElseByItsSizeAndTime() {
        FileTime time = FileTime.fromMillis(1_000);
        Disk.Info first = new Disk.Info(true, false, 7, "first", time);
        assertThat(first.isUnchanged(new Disk.Info(true, false, 7, "first", time))).isTrue();
        assertThat(first.isUnchanged(new Disk.Info(true, false, 8, "first", time))).isFalse();
        assertThat(first.isUnchanged(new Disk.Info(true, false, 7, "first", FileTime.fromMillis(1_001)))).isFalse();
        assertThat(first.isUnchanged(new Disk.Info(true, false, 7, "second", time))).isFalse();
        assertThat(first.isSameFile(new Disk.Info(true, false, 7, "second", time))).isFalse();
        Disk.Info unnumbered = new Disk.Info(true, false, 7, null, time);
        assertThat(unnumbered.isSameFile(new Disk.Info(true, false, 8, null, time))).isTrue();
        assertThat(unnumbered.isUnchanged(new Disk.Info(true, false, 7, null, time))).isTrue();
        assertThat(unnumbered.isUnchanged(new Disk.Info(true, false, 8, null, time))).isFalse();
        assertThat(unnumbered.isUnchanged(new Disk.Info(true, false, 7, null, FileTime.fromMillis(1_001)))).isFalse();
    }

    @Test
    void aFileThatChangesWhileItIsReadGivesNothing() throws Exception {
        for (String text : another("678901", "67890")) {
            Files.write(file, utf8("12345"));
            Path other = Files.write(folder.resolve("other"), utf8(text));
            Disk swapped = before(() -> Disk.SYSTEM.move(other, file));
            assertThat(swapped.read(file, 100).kind).isEqualTo(Disk.Kind.UNFIT);
            assertThat(swapped.read(file, 100).data).isEqualTo(utf8(text));
        }
        Disk longer = before(() -> Files.write(file, utf8("12345678")));
        assertThat(longer.read(file, 100).kind).isEqualTo(Disk.Kind.UNFIT);
        Disk shorter = before(() -> Files.write(file, utf8("1")));
        assertThat(shorter.read(file, 100).kind).isEqualTo(Disk.Kind.UNFIT);
        Disk gone = before(() -> Files.delete(file));
        assertThat(gone.read(file, 100).kind).isEqualTo(Disk.Kind.MISSING);
        // Less than the whole of a file that has not changed is no content either.
        Files.write(file, utf8("12345"));
        assertThat(new Disk() {
            @Override
            byte[] content(Path name, int size) throws IOException {
                return super.content(name, size - 3);
            }
        }.read(file, 100).kind).isEqualTo(Disk.Kind.UNFIT);
    }

    @Test
    void cleanupRemovesTheCheckedFileAndOnlyThatOne() throws Exception {
        Files.write(file, utf8("checked"));
        assertThat(Disk.SYSTEM.removeChecked(file, Disk.SYSTEM.look(file))).isNull();
        assertThat(names()).isEmpty();

        Files.write(file, utf8("checked"));
        Disk.Info checked = Disk.SYSTEM.look(file);
        Files.write(file, utf8("changed since"));
        Disk still = new Disk() {
            @Override
            void move(Path from, Path to) {
                throw new AssertionError("a file that has changed is not moved");
            }
        };
        assertThat(still.removeChecked(file, checked)).isNull();
        assertThat(file).hasContent("changed since");
    }

    /** Its private name is new, and Windows can give a file the time of creation of one that had the name before. */
    @Test
    void cleanupRemovesAFileThatWasMadeLongAgo() throws Exception {
        Files.write(file, utf8("checked"));
        FileTime then = FileTime.from(Instant.now().minus(Duration.ofHours(1)));
        Files.getFileAttributeView(file, BasicFileAttributeView.class).setTimes(null, null, then);
        assertThat(Disk.SYSTEM.removeChecked(file, Disk.SYSTEM.look(file))).isNull();
        assertThat(names()).isEmpty();
    }

    /** The private name is random. Whatever has it all the same is not replaced, and the checked file stays as well. */
    @Test
    void cleanupReplacesNothingThatHasThePrivateName() throws Exception {
        Files.write(file, utf8("checked"));
        Path taken = Files.write(folder.resolve("taken"), utf8("of another program"));
        Disk unlucky = new Disk() {
            @Override
            boolean isWindows() {
                return false;
            }

            @Override
            Path temporaryName(Path of) {
                return taken;
            }
        };
        Disk.Info checked = unlucky.look(file);
        assertThatThrownBy(() -> unlucky.removeChecked(file, checked)).isInstanceOf(FileAlreadyExistsException.class);
        assertThat(taken).hasContent("of another program");
        assertThat(file).hasContent("checked");
    }

    @Test
    void onWindowsNoFileIsMovedOverAnother() throws Exception {
        Files.write(file, utf8("checked"));
        Disk windows = new Disk() {
            @Override
            boolean isWindows() {
                return true;
            }

            @Override
            FileChannel create(Path name) {
                throw new AssertionError("nothing takes the private name first");
            }
        };
        assertThat(windows.removeChecked(file, windows.look(file))).isNull();
        assertThat(names()).isEmpty();
    }

    /**
     * Another file takes the name just before the move. A symbolic link gets no second name here: on Linux that would be a
     * link again, and on macOS a name of the file that it leads to.
     */
    private Disk arriving(Step arrives, Step after) {
        return new Disk() {
            @Override
            void move(Path from, Path to) throws IOException {
                Files.delete(file);
                arrives.run();
                super.move(from, to);
                after.run();
            }

            @Override
            void link(Path name, Path existing) throws IOException {
                assertThat(Files.isSymbolicLink(existing)).as("a hard link to a symbolic link is asked for").isFalse();
                super.link(name, existing);
            }
        };
    }

    @Test
    void whatArrivesDuringCleanupIsPutBack() throws Exception {
        for (String text : another("arrived first", "arrived")) {
            Files.write(file, utf8("checked"));
            Disk.Info checked = Disk.SYSTEM.look(file);
            // Made while the first one is there: the number of a file that is gone can be given to the next one.
            Path other = Files.write(folder.resolve("other"), utf8(text));
            assertThat(arriving(() -> Disk.SYSTEM.move(other, file), () -> { }).removeChecked(file, checked)).isNull();
            assertThat(file).hasContent(text);
            assertThat(names()).containsExactly("orders.sealed.json");
        }

        // Where it cannot be put back, it stays under its private name, which the caller is told.
        Disk.Info again = Disk.SYSTEM.look(file);
        Path kept = arriving(() -> Files.write(file, utf8("arrived now")), () -> Files.write(file, utf8("later")))
                .removeChecked(file, again);
        assertThat(kept).hasContent("arrived now");
        assertThat(kept.getFileName().toString()).startsWith(".orders.sealed.json.");
        assertThat(file).hasContent("later");
    }

    @Test
    void aLinkThatArrivesDuringCleanupIsPutBackAsALink() throws Exception {
        linkTo(folder.resolve("link"), folder.resolve("elsewhere"));
        Files.write(file, utf8("checked"));
        Disk.Info checked = Disk.SYSTEM.look(file);
        assertThat(arriving(() -> Disk.SYSTEM.move(folder.resolve("link"), file), () -> { }).removeChecked(file, checked)).isNull();
        assertThat(Files.readSymbolicLink(file)).isEqualTo(folder.resolve("elsewhere"));
        assertThat(names()).containsExactly("orders.sealed.json");
    }
}
