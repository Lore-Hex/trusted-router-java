package com.trustedrouter.internal.batches;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** The system's disk, or the same without numbers for its files, which is how Windows looks from Java. */
class NumberedDisk extends Disk {
    /** What can be tried here: with numbers and without, or on Windows only without. */
    static final List<Boolean> KINDS = SYSTEM.isWindows() ? List.of(false) : List.of(true, false);
    private final boolean numbered;

    NumberedDisk(boolean numbered) { this.numbered = numbered; }

    @Override
    Info look(Path file) throws IOException {
        Info found = super.look(file);
        return numbered ? found : new Info(found.isRegular(), found.isLink(), found.size(), null, found.modified());
    }
}
