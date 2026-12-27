package com.trustedrouter.batches;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Every answer of a finished job, in the order of the requests.
 *
 * <p>The signed summary and the whole set of answers have passed their checks before this object exists.
 * Each answer is opened when it is handed out, one at a time. Use it from one thread, and go through it
 * once, with {@link #read()} or in a {@code for} loop:
 *
 * <pre>{@code
 * for (SealedBatchResult result : job.results()) {
 *     System.out.println(result.getCustomId() + " " + result.getResponse());
 * }
 * }</pre>
 *
 * <p>An answer that does not open ends the reading at that answer: {@link #read()} throws {@link
 * SealedCheckException} with check 4. A {@code for} loop cannot throw it as it is, so there it is the
 * cause of an {@link UncheckedIOException}. An unchecked exception of your own result key goes on as it is.
 *
 * <p>The first failure, whatever it was, is the end of these results. A loop has nothing more to go through
 * then, and each further {@link #read()} throws, as is said there, and never gives null. So a reading that broke
 * off does not look like one that came to its end. To try once more, ask the job for its {@code results()} again.
 */
public final class SealedBatchResults implements Iterable<SealedBatchResult> {
    /** Opens one answer of a set that has been checked. */
    public interface Source {
        /**
         * Opens an answer.
         *
         * @param index its position, from 0
         * @return the opened answer
         * @throws IOException when it does not open, or the call was cancelled
         */
        SealedBatchResult open(int index) throws IOException;
    }

    private final int count;
    private final Source source;
    private int position;
    private boolean taken;
    /** What ended the reading before the last answer, or null. */
    private Throwable failure;

    /**
     * Creates a SealedBatchResults.
     *
     * @param count the number of answers
     * @param source what opens each of them
     */
    public SealedBatchResults(int count, Source source) {
        this.count = count;
        this.source = source;
    }

    /**
     * Opens the next answer.
     *
     * @return the answer, or null after the last one
     * @throws SealedCheckException when the answer does not open
     * @throws com.trustedrouter.errors.InternalException with the status 499 when the thread was interrupted
     * @throws IOException when a result key that is kept elsewhere failed. After any failure each further call
     *     throws the same error. Kotlin declares no checked exceptions, so a result key written in it can throw one
     *     that this method does not name: it comes as it is the first time, and after that as the cause of an {@link
     *     IllegalStateException}
     */
    public SealedBatchResult read() throws IOException {
        if (failure != null) { throwAgain(); }
        if (position >= count) { return null; }
        try {
            SealedBatchResult result = source.open(position);
            position++;
            return result;
        } catch (Throwable first) {
            failure = first;
            throw first;
        }
    }

    private void throwAgain() throws IOException {
        if (failure instanceof IOException checked) { throw checked; }
        if (failure instanceof RuntimeException unchecked) { throw unchecked; }
        if (failure instanceof Error error) { throw error; }
        // Kotlin declares no exceptions, so a result key written in it can throw one that this method cannot name.
        throw new IllegalStateException("the reading has ended", failure);
    }

    /**
     * The answers that have not been read yet. It can be asked for once.
     *
     * @return an iterator whose {@code next} throws an {@link UncheckedIOException} where {@link #read()}
     *     throws its cause, and which has nothing more after that
     * @throws IllegalStateException when it was asked for before
     */
    @Override
    public Iterator<SealedBatchResult> iterator() {
        if (taken) { throw new IllegalStateException("the results can be gone through once"); }
        taken = true;
        return new Iterator<SealedBatchResult>() {
            @Override
            public boolean hasNext() {
                return failure == null && position < count;
            }

            @Override
            public SealedBatchResult next() {
                SealedBatchResult result;
                try {
                    result = read();
                } catch (IOException failed) {
                    throw new UncheckedIOException(failed);
                }
                if (result == null) { throw new NoSuchElementException(); }
                return result;
            }
        };
    }
}
