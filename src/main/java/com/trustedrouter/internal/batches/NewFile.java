package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedJobFileException;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;

/** A file under a temporary name in the folder where it belongs, until it is whole. */
final class NewFile {
    private final Disk disk;
    private final Path file;
    /** What an error calls the file. */
    private final String shown;
    private Path temporary;
    /** The file as it was made. Nothing is written but through this, whatever has the temporary name by then. */
    private FileChannel open;

    NewFile(Disk disk, Path file, String shown) throws IOException {
        this.disk = disk;
        this.file = file;
        this.shown = shown;
        begin();
    }

    private void begin() throws IOException {
        Path name = disk.temporaryName(file);
        open = disk.create(name);
        temporary = name; // now that it is ours
    }

    /** Writes, syncs and closes the whole file. It has no name of its own yet. */
    Disk.Info write(byte[] data) throws IOException {
        Disk.whole(() -> {
            if (!open.isOpen()) {
                // An interrupt has closed it, so a new file under a new name takes its place.
                discard();
                begin();
            }
            try (FileChannel closing = open) {
                disk.write(closing, data);
            }
            return null;
        });
        return disk.look(temporary);
    }

    /** Gives the file its name. It fails if anything is there. The folder is not synced yet. */
    void publish() throws IOException {
        try {
            disk.giveName(temporary, file);
        } catch (FileAlreadyExistsException taken) {
            throw new SealedJobFileException(file.getFileName() + " exists already; it is not replaced", "job_file_exists",
                    shown);
        }
        discard();
    }

    /**
     * Puts the file in the place of the one that has its name. After a crash the earlier one may be back,
     * which says less and nothing that is wrong. So a folder that cannot be synced ends nothing here, unlike
     * before a send.
     */
    void replace() throws IOException {
        disk.move(temporary, file);
        disk.syncFolder(file);
    }

    /** Removes the file under the temporary name, if it can. Nothing is ever written to it again. */
    void discard() {
        Disk.closeQuietly(open);
        disk.removeQuietly(temporary);
    }
}
