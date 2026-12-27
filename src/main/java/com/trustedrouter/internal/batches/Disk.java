package com.trustedrouter.internal.batches;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Set;

/**
 * The single steps that sealed batches take on the disk. Only a test gives another one, to see or to fail a
 * step.
 *
 * <p>Files are created for their owner only where the system keeps such modes (Linux, macOS). Windows does
 * not: a file there takes the access rules of its folder.
 *
 * <p>The JDK closes an open file when its thread is interrupted. No step is left half done for that: it is
 * made again from its start, and the thread keeps its interrupt.
 */
class Disk {
    static final Disk SYSTEM = new Disk();
    private static final SecureRandom NAMES = new SecureRandom();
    /**
     * What systems answer that cannot sync a folder. Java gives their words and no numbers, so where a system
     * says it in another language than English a create refuses, and sends nothing.
     */
    private static final Set<String> NO_FOLDER_SYNC = Set.of("Bad file descriptor", "Invalid argument",
            "Is a directory", "Function not implemented", "Not supported", "Operation not supported",
            "Operation not supported on socket", "Inappropriate ioctl for device");

    /** What a file is, by its name: not the target of a link. */
    record Info(boolean isRegular, boolean isLink, long size, Object id, FileTime modified) {
        /**
         * Whether both are one file, where the system numbers its files. Windows gives no number here, so there
         * a file is known by its size and the time of its last change alone, and one with the same bytes is
         * taken for it. The time of creation would not help: Windows hands it on to a file that gets the name
         * soon after.
         */
        boolean isSameFile(Info other) {
            return id == null || id.equals(other.id);
        }

        boolean isUnchanged(Info other) {
            return isSameFile(other) && size == other.size && modified.equals(other.modified);
        }
    }

    /** What came of reading a file. */
    enum Kind { READ, MISSING, TOO_LARGE, UNFIT }

    /** The bytes and the file that they are from, or why there are none. Of a file that is too large it has the size. */
    static final class Read {
        final Kind kind;
        final byte[] data;
        final Info info;

        private Read(Kind kind, byte[] data, Info info) {
            this.kind = kind;
            this.data = data;
            this.info = info;
        }
    }

    interface Step<T> {
        T run() throws IOException;
    }

    Disk() {}

    /** Makes a step whole: again from its start for as long as an interrupt breaks it off. */
    static <T> T whole(Step<T> step) throws IOException {
        boolean interrupted = Thread.interrupted();
        try {
            while (true) {
                try {
                    return step.run();
                } catch (ClosedByInterruptException again) {
                    interrupted = true;
                    Thread.interrupted();
                }
            }
        } finally {
            if (interrupted) { Thread.currentThread().interrupt(); }
        }
    }

    boolean isWindows() {
        return System.getProperty("os.name", "").startsWith("Windows");
    }

    /** A private name beside the file, for one that is not whole yet. */
    Path temporaryName(Path file) {
        byte[] random = new byte[8];
        NAMES.nextBytes(random);
        return file.resolveSibling("." + file.getFileName() + "." + Bytes.hex(random) + ".tmp");
    }

    /**
     * A new file for its owner only, open for writing. It fails when anything has the name. No file is ever opened by
     * its name to be written: what has the name by then can be another one.
     */
    FileChannel create(Path file) throws IOException {
        FileAttribute<?>[] mode = file.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))}
                : new FileAttribute<?>[0];
        return FileChannel.open(file, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), mode);
    }

    /** Takes a name, with an empty file. It fails when anything has the name. */
    private void take(Path file) throws IOException {
        create(file).close();
    }

    /** Writes the whole content of a new file, and syncs it. */
    void write(FileChannel file, byte[] data) throws IOException {
        ByteBuffer left = ByteBuffer.wrap(data);
        while (left.hasRemaining()) { file.write(left); }
        sync(file);
    }

    void sync(FileChannel channel) throws IOException {
        channel.force(true);
    }

    /** A second name for a file. It fails when anything has that name. */
    void link(Path name, Path existing) throws IOException {
        Files.createLink(name, existing);
    }

    /** Moves a file in one step. Whatever has the other name is replaced. */
    void move(Path from, Path to) throws IOException {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
    }

    /** For a file of which nothing is wanted any more. */
    static void closeQuietly(FileChannel file) {
        try {
            file.close();
        } catch (IOException left) {
            return;
        }
    }

    void removeQuietly(Path file) {
        try {
            Files.delete(file);
        } catch (IOException left) {
            // It is gone already, or it stays under its private name.
            return;
        }
    }

    Info look(Path file) throws IOException {
        BasicFileAttributes found = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return new Info(found.isRegularFile(), found.isSymbolicLink(), found.size(), found.fileKey(),
                found.lastModifiedTime());
    }

    /**
     * Syncs the folder of a file, so that the names in it outlast a crash. It gives null once that is done,
     * or where the system has no such thing, and otherwise what went wrong, which is the caller's to weigh.
     */
    IOException syncFolder(Path file) {
        if (isWindows()) { return null; }
        try {
            whole(() -> {
                try (FileChannel folder = FileChannel.open(file.getParent(), StandardOpenOption.READ)) {
                    syncFolder(folder);
                }
                return null;
            });
            return null;
        } catch (IOException failed) {
            return NO_FOLDER_SYNC.contains(words(failed)) ? null : failed;
        }
    }

    void syncFolder(FileChannel folder) throws IOException {
        folder.force(true);
    }

    /** The system's words for a failure, or Java's name for it. No path is in them. */
    static String words(IOException failed) {
        String words = failed instanceof FileSystemException named ? named.getReason() : failed.getMessage();
        return words == null ? failed.getClass().getSimpleName() : words;
    }

    /**
     * Gives a written file its name, which fails if anything is there: a hard link, or, where there can be
     * none, the name taken first and the written file then put in its place. A file that is there, or appears
     * meanwhile, is never replaced. A process that ends between the last two steps leaves an empty file at
     * the name.
     */
    void giveName(Path temporary, Path file) throws IOException {
        try {
            link(file, temporary);
            return;
        } catch (FileAlreadyExistsException taken) {
            throw taken;
        } catch (IOException | UnsupportedOperationException noLinks) {
            // The file system has no hard links, or the next step finds what is wrong.
            take(file);
        }
        try {
            move(temporary, file);
        } catch (IOException failed) {
            removeQuietly(file);
            throw failed;
        }
    }

    /**
     * A regular file of at most {@code limit} bytes. The JDK cannot look at an open file. So the name is looked at
     * before and after, and the content is read twice: another file there, or a change while it is read, gives nothing.
     *
     * <p>That makes the moment smaller in which the bytes of one file could pass for those of another, and no more: a
     * file that has the name for both readings, and at neither look, is taken for the one that was looked at. A program
     * that works on the same job file at the same time is excluded by what the job file asks of its users, not by this.
     */
    Read read(Path file, int limit) {
        try {
            Info named = look(file);
            if (!named.isRegular) { return new Read(Kind.UNFIT, null, null); }
            if (named.size > limit) { return new Read(Kind.TOO_LARGE, null, named); }
            byte[] data = whole(() -> content(file, (int) named.size));
            boolean unchanged = data.length == named.size
                    && Arrays.equals(data, whole(() -> content(file, (int) named.size))) && named.isUnchanged(look(file));
            return unchanged ? new Read(Kind.READ, data, named) : new Read(Kind.UNFIT, null, null);
        } catch (NoSuchFileException missing) {
            return new Read(Kind.MISSING, null, null);
        } catch (IOException failed) {
            return new Read(Kind.UNFIT, null, null);
        }
    }

    /** The content of a file of this size, or some other number of bytes when it has another. */
    byte[] content(Path file, int size) throws IOException {
        ByteBuffer data = ByteBuffer.allocate(size + 1);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            int count = 0;
            while (count >= 0 && data.hasRemaining()) { count = channel.read(data); }
        }
        return Arrays.copyOf(data.array(), data.position());
    }

    /**
     * Removes a file that was checked, and only that one: it is moved to a private name first, and looked at
     * again there. What arrived at its name meanwhile is put back. This counts on other writers leaving
     * private temporary files alone. It gives the private name of a file that could not be put back, or null.
     */
    Path removeChecked(Path file, Info checked) throws IOException {
        if (!checked.isUnchanged(look(file))) { return null; }
        Path temporary = temporaryName(file);
        // The name is taken first, so that the move cannot replace anything. Not on Windows, where a file cannot be
        // moved over one that another program has open. The name is random there too.
        if (!isWindows()) { take(temporary); }
        try {
            move(file, temporary);
        } catch (IOException failed) {
            removeQuietly(temporary);
            throw failed;
        }
        Info moved = look(temporary);
        if (!checked.isUnchanged(moved)) {
            try {
                // A hard link to a symbolic link can follow it, so a link is made anew.
                if (moved.isLink) {
                    Files.createSymbolicLink(file, Files.readSymbolicLink(temporary));
                } else {
                    link(file, temporary);
                }
            } catch (IOException | UnsupportedOperationException inTheWay) {
                return temporary;
            }
        }
        removeQuietly(temporary);
        syncFolder(file);
        return null;
    }
}
