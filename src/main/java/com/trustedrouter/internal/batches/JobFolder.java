package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedFormatException;
import com.trustedrouter.batches.SealedJobFileException;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;

/** The two files of a job, which belong together: the job file, and the sealed body that a create sends. */
final class JobFolder {
    final Disk disk;
    final JobFiles files;
    /** How much memory the values of a stored body may take. */
    private final long memory;

    JobFolder(Machine machine) {
        this.disk = machine.disk();
        this.files = new JobFiles(disk, machine.jobFileLimits());
        this.memory = machine.memory();
    }

    /** The stored body, or null when there is none. It is this job's create, or it is refused. */
    Disk.Read body(Path file, JobFile job) throws IOException {
        Disk.Read read = disk.read(file, CreateBody.MAX_BYTES);
        if (read.kind == Disk.Kind.MISSING) { return null; }
        if (read.kind != Disk.Kind.READ) {
            throw new SealedJobFileException("the stored body cannot be read", "body_invalid", file.toString());
        }
        byte[] header;
        byte[] enc;
        try {
            CreateBody create = CreateBody.parse(read.data, memory);
            SealBlock seal = create.seal;
            header = new Header(seal.suite, seal.epoch, create.endpoint, create.model, seal.count,
                    job.view.parsed.owner, seal.sealId, seal.resultSuite, seal.resultPublic, create.pool).encode();
            enc = seal.enc;
        } catch (SealedFormatException broken) {
            if (broken.getReason().equals(ApiAnswers.TOO_LARGE)) {
                throw new SealedJobFileException(broken.getDetail() + ", the limit in this process. That says nothing against "
                        + "the file: keep both files, and send it again from a process with more memory (-Xmx)",
                        broken.getReason(), file.toString());
            }
            throw new SealedJobFileException("the stored body is not a sealed create (" + broken.getReason()
                    + "); it is not sent", "body_invalid", file.toString());
        }
        if (!Arrays.equals(header, job.view.header) || !Arrays.equals(enc, job.view.enc)) {
            throw new SealedJobFileException("the stored body is another batch's create; it is not sent", "body_mismatch",
                    file.toString());
        }
        return read;
    }

    /** What has this name now, or null when nothing can be seen there. */
    Disk.Info look(Path file) {
        try {
            return disk.look(file);
        } catch (IOException notThere) {
            return null;
        }
    }

    /** Removes the stored body while it is still the file that {@code original} was, and leaves anything else alone. */
    void removeBody(Path file, JobFile job, Disk.Info original) throws IOException {
        Path left;
        try {
            Disk.Read held = body(file, job);
            left = held != null && original.isSameFile(held.info) ? disk.removeChecked(file, held.info) : null;
        } catch (SealedJobFileException anotherFile) {
            return;
        } catch (NoSuchFileException gone) {
            return;
        }
        if (left != null) {
            throw new SealedJobFileException("the stored body changed during cleanup. The moved file is "
                    + left.getFileName(), "body_changed", left.toString());
        }
    }

    /**
     * The job is accepted: the job file says so, and the stored body goes. What another program saved
     * meanwhile counts too: a receipt that the file holds already stays. {@code receipt} is null when a
     * signed summary or a signed answer showed the acceptance.
     */
    JobFile accept(JobPlace place, JobFile job, String receipt) throws IOException {
        Disk.Info original = look(place.body());
        JobFiles.Changed changed = files.update(place, job.view.batchId, current ->
                current.isAccepted() && (receipt == null || current.receipt != null) ? null
                        : current.accepted(receipt == null ? current.receipt : receipt));
        if (changed.before().body != null && original != null
                && files.read(place, job.view.batchId).isAccepted()) {
            removeBody(place.body(), job, original);
        }
        return changed.after();
    }
}
