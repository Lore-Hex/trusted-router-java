package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedJobFileException;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/**
 * Where a job is. {@code given} is the job file's path as the caller spelled it, for errors and for {@code
 * replaces}. Everything that works with the files takes the two other paths. Their folder is resolved once,
 * by the system, so that a link in it, or a {@code ..} after one, cannot part the two files.
 */
record JobPlace(String given, Path file, Path body) {
    /** The body file's name beside the job file: {@code x.sealed.json} gives {@code x.sealed.body}. */
    static String bodyName(Path jobFile) {
        String name = jobFile.getFileName().toString();
        return (name.endsWith(".json") ? name.substring(0, name.length() - ".json".length()) : name) + ".body";
    }

    /** Why a path with this root and this last name cannot be a job file's, or null. Each can be missing. */
    static String unfit(Path root, Path name) {
        // On Windows the process has a folder on every drive.
        if (root != null && root.toString().endsWith(":")) {
            return "has a drive without its folder: name that too, as in C:\\jobs\\batch.json";
        }
        String last = name == null ? "" : name.toString();
        return (last.isEmpty() || last.equals(".") || last.equals("..")) ? "names a folder, and no file in it" : null;
    }

    /**
     * The path tied to the folder of this process and, on Windows, to that folder's drive. One that cannot be
     * tied is refused, and so is one that names a folder.
     */
    static Path whole(Path given) throws SealedJobFileException {
        String why = given.getFileSystem() == FileSystems.getDefault() ? unfit(given.getRoot(), given.getFileName())
                : "must be one of the system's own files";
        if (why != null) {
            throw new SealedJobFileException("the path of a job file " + why, "job_file_invalid", given.toString());
        }
        return given.toAbsolutePath();
    }

    static JobPlace of(Path given) throws IOException {
        Path whole = whole(given);
        Path folder = whole.getParent().toRealPath();
        Path name = whole.getFileName();
        return new JobPlace(given.toString(), folder.resolve(name), folder.resolve(bodyName(name)));
    }

    /** The place of a job file that should be there: without its folder there is no job file. */
    static JobPlace ofJob(Path given) throws SealedJobFileException {
        try {
            return of(given);
        } catch (SealedJobFileException refused) {
            throw refused;
        } catch (NoSuchFileException missing) {
            throw JobFiles.missing(given.toString());
        } catch (IOException unreadable) {
            throw JobFiles.unfit(given.toString());
        }
    }
}
