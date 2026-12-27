package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedJobFileException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Reads, writes and changes the job file at its place. Threads of this process take turns between reading a
 * job file again and replacing it. Nothing locks the file against another process.
 */
final class JobFiles {
    private static final int MAX_WRITES = 10;
    /** The longest file that is read at all: an array cannot be much longer. */
    private static final int LONGEST = Integer.MAX_VALUE - 64;
    private static final String MORE_MEMORY = ", the limit for a job file in this process. That says nothing against the "
            + "file: keep it, and use it in a process with more memory (-Xmx)";
    private static final String NOT_MADE = ", the limit for a new job file in this process. It was not written, and the "
            + "batch was not sent. The process needs more memory (-Xmx), the batch fewer requests or shorter custom ids, or "
            + "its job file none of them (keepCustomIds(false))";
    private static final String LARGER = " is larger now than this batch's job file can be";
    private static final Object[] TURNS = new Object[64];

    static {
        Arrays.setAll(TURNS, at -> new Object());
    }

    /** What a job file is to say after what it says now, or null to leave it as it is. */
    interface Change {
        JobFile after(JobFile current) throws IOException;
    }

    /** The file before and after a change. */
    record Changed(JobFile before, JobFile after) {}

    private final Disk disk;
    private final JobFile.Limits limits;

    JobFiles(Disk disk, JobFile.Limits limits) {
        this.disk = disk;
        this.limits = limits;
    }

    private static boolean isTooLarge(SealedJobFileException error) {
        return error.getReason().equals(ApiAnswers.TOO_LARGE);
    }

    /** The same error for the file at a place, with what helps against the limit of the memory. */
    private static SealedJobFileException at(JobPlace place, SealedJobFileException error, String moreMemory) {
        return new SealedJobFileException(isTooLarge(error) ? error.getMessage() + moreMemory : error.getMessage(),
                error.getReason(), place.given());
    }

    static SealedJobFileException missing(String given) {
        return new SealedJobFileException("no job file at " + Path.of(given).getFileName(), "job_file_missing", given);
    }

    static SealedJobFileException unfit(String given) {
        return new SealedJobFileException("the job file must be a readable regular file that stays in place",
                "job_file_invalid", given);
    }

    /**
     * For an empty file at one of the two names. A create that ended early can leave one (see {@link
     * Disk#giveName}), and then its batch had not been sent. A copy that broke off, or a full disk, can leave
     * one of a job that exists. The file does not say which, so the caller is told both.
     */
    static SealedJobFileException empty(Path empty, JobPlace place) {
        Path file = place.file().getFileName();
        Path body = place.body().getFileName();
        return new SealedJobFileException(empty.getFileName() + " is empty, and nothing in it says why. If a new batch was "
                + "being made at this name when its process ended, and nothing else has touched the file, nothing of that "
                + "batch was sent, and " + file + " and " + body + " can both go. If the file may ever have held a job (a "
                + "copy that broke off, a disk that was full, a name used before), keep both files and look for a copy "
                + "first.", "job_file_empty", place.given());
    }

    /** The bytes of a new batch's job file, which has to leave room in the limits for what becomes of the batch. */
    byte[] ofNew(JobPlace place, JobFile job) throws IOException {
        JobFile.Limits forNew = limits.forNew();
        try {
            job.requireRoom(forNew);
            return job.checkedBytes(forNew.memory());
        } catch (SealedJobFileException refused) {
            throw at(place, refused, NOT_MADE);
        }
    }

    /** Writes a job file that must not exist yet. Its folder is not synced yet. */
    void writeNew(JobPlace place, byte[] data) throws IOException {
        NewFile created = new NewFile(disk, place.file(), place.given());
        try {
            created.write(data);
            created.publish();
        } finally {
            created.discard();
        }
    }

    /**
     * The job file at its place, for a call that has sent nothing yet: the file has to fit with room for its outcome. Its
     * length is looked at before it is read. In the library's own spelling a file whose values fit is never too long here.
     */
    JobFile read(JobPlace place) throws IOException {
        Disk.Read read = disk.read(place.file(), (int) Math.min(limits.bytes(), limits.memory()));
        if (read.kind == Disk.Kind.TOO_LARGE) {
            throw read.info.size() <= limits.bytes() ? at(place, JobFile.tooLong(limits.memory()), MORE_MEMORY)
                    : new SealedJobFileException("the job file is too large", "job_file_invalid", place.given());
        }
        byte[] raw = bytes(read, place);
        if (raw.length == 0) { throw empty(place.file(), place); }
        JobFile job;
        try {
            job = JobFile.decode(raw, limits.memory());
            job.requireRoom(limits);
        } catch (SealedJobFileException refused) {
            throw at(place, refused, MORE_MEMORY);
        }
        return requireCompanion(job, place);
    }

    /**
     * The job file at its place, which must still hold this batch. This process has opened or made it before, and the
     * batch may exist by now. So the bound is one that no job can reach that was let in, whatever became of it: a file
     * that is larger is not this job's any more.
     */
    JobFile read(JobPlace place, String batchId) throws IOException {
        long most = limits.memory() + JobFile.ROOM;
        Disk.Read read = disk.read(place.file(), (int) Math.min(most, LONGEST));
        if (read.kind == Disk.Kind.TOO_LARGE) { throw changed(place, LARGER); }
        byte[] raw = bytes(read, place);
        JobFile job;
        try {
            job = JobFile.decode(raw, most);
        } catch (SealedJobFileException broken) {
            throw isTooLarge(broken) ? changed(place, LARGER) : at(place, broken, "");
        }
        if (!job.view.batchId.equals(batchId)) { throw changed(place, " now holds another batch"); }
        return requireCompanion(job, place);
    }

    private static byte[] bytes(Disk.Read read, JobPlace place) throws SealedJobFileException {
        if (read.kind == Disk.Kind.MISSING) { throw missing(place.given()); }
        if (read.kind != Disk.Kind.READ) { throw unfit(place.given()); }
        return read.data;
    }

    private static SealedJobFileException changed(JobPlace place, String now) {
        return new SealedJobFileException(place.file().getFileName() + now, "job_file_changed", place.given());
    }

    private static JobFile requireCompanion(JobFile job, JobPlace place) throws SealedJobFileException {
        if (job.body != null && !job.body.equals(JobPlace.bodyName(place.file()))) {
            throw new SealedJobFileException("the stored body must have this job file's companion name", "job_file_invalid",
                    place.given());
        }
        return job;
    }

    /**
     * Changes a job file, which must still hold the same batch.
     *
     * <p>Writing a file takes time, and another program may save something meanwhile. So the file is read
     * again, whole, once the new one is written, and {@code change} is asked again. The new file takes the
     * name only if it is still what {@code change} gives, and nothing in this process comes between that
     * reading and the new name.
     */
    Changed update(JobPlace place, String batchId, Change change) throws IOException {
        byte[] data = null;
        NewFile file = null;
        try {
            for (int left = MAX_WRITES; left > 0; left--) {
                synchronized (TURNS[Math.floorMod(place.file().hashCode(), TURNS.length)]) {
                    JobFile before = read(place, batchId);
                    JobFile after = change.after(before);
                    if (after == null) { return new Changed(before, before); }
                    if (data != null && Arrays.equals(data, after.encode())) {
                        file.replace();
                        return new Changed(before, after);
                    }
                    data = after.checkedBytes(Long.MAX_VALUE); // the batch may exist, so nothing is refused for its size
                }
                if (file != null) { file.discard(); }
                file = new NewFile(disk, place.file(), place.given());
                file.write(data);
            }
        } finally {
            if (file != null) { file.discard(); }
        }
        throw new SealedJobFileException("the job file keeps changing while it is written", "job_file_changed", place.given());
    }
}
