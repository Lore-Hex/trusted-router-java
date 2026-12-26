package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedJobFileException;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;

/** A file under a temporary name in the folder where it belongs, until it is whole. */
final class NewFile {
    private final Disk disk;
    private final Path file;
    private final Path temporary;
    /** What an error calls the file. */
    private final String shown;

    NewFile(Disk disk, Path file, String shown) throws IOException {
        this.disk = disk;
        this.file = file;
        this.shown = shown;
        this.temporary = disk.temporaryName(file);
        disk.create(temporary);
    }

    /** Writes and syncs the whole file. It has no name of its own yet. */
    Disk.Info write(byte[] data) throws IOException {
        disk.write(temporary, data);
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

    /** Leaves nothing under the temporary name. */
    void discard() {
        disk.removeQuietly(temporary);
    }
}
