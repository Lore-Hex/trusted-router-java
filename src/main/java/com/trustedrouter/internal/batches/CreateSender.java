package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.Batches.ExternalResultKey;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedCreateException;
import com.trustedrouter.batches.SealedFormatException;
import com.trustedrouter.batches.SealedJobFileException;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.time.Duration;

/**
 * Sends the stored body of a job until its outcome is known or the time is over. What it sends is always the same
 * bytes, so the gateway makes one batch of them at most.
 */
final class CreateSender {
    private static final long FIRST_PAUSE = 1_000;
    private static final long LONGEST_PAUSE = 30_000;

    private final Machine machine;
    private final Gateway gateway;
    private final JobFolder folder;
    private final JobReader reader;

    CreateSender(Machine machine, Gateway gateway, JobFolder folder, JobReader reader) {
        this.machine = machine;
        this.gateway = gateway;
        this.folder = folder;
        this.reader = reader;
    }

    /**
     * Sends a job's create. The first attempt is always made, and the time counts from it.
     *
     * @param external the job's result key when it is kept elsewhere, or null
     * @param isNew this call wrote the body, so that nothing is known to have sent it before
     */
    JobFile send(JobPlace place, JobFile job, byte[] body, ExternalResultKey external, Duration allowed, boolean isNew)
            throws IOException {
        CallTime time = new CallTime(machine, allowed);
        long pause = FIRST_PAUSE;
        boolean first = isNew;
        while (true) {
            Reply reply = gateway.create(body);
            CreateAnswer answer = CreateAnswer.of(reply, job.view);
            if (answer.kind() != CreateAnswer.Kind.UNCERTAIN) {
                return settled(answer, reply, place, job, external, first);
            }
            Double hint = CreateAnswer.isBusy(reply.status()) ? reply.retryAfter() : null;
            if (!time.allowsAfter(CallTime.pause(hint, pause))) {
                throw CreateErrors.timeOver(answer, reply.status(), place.given());
            }
            pause = Math.min(pause * 2, LONGEST_PAUSE);
            first = false;
        }
    }

    /** What an answer leads to that ends the sending: the accepted job, or the error that says how things stand. */
    private JobFile settled(CreateAnswer answer, Reply reply, JobPlace place, JobFile job, ExternalResultKey external,
                            boolean first) throws IOException {
        return switch (answer.kind()) {
            case ACCEPTED -> folder.accept(place, job, answer.signed());
            case REFUSED -> afterRefusal(answer, place, job);
            case REJECTED -> throw rejected(reply, place, job, external);
            case NOT_TAKEN, POOL_NOT_TAKEN -> afterNotTaken(answer, place, job, first);
            default -> throw CreateErrors.stopped(answer, reply.status(), job.view, place.given());
        };
    }

    /**
     * One holder of the key refused the body. An earlier sending can have been accepted all the same, so the batch
     * is read by its id once.
     */
    private JobFile afterRefusal(CreateAnswer answer, JobPlace place, JobFile job) throws IOException {
        JobReader.Proof found;
        try {
            found = reader.proofOf(job.view);
        } catch (SealedFormatException tooLarge) {
            throw CreateErrors.notRead("an instance that holds the sealing key refused the batch, under its signature ("
                    + answer.reason() + ")", place.given());
        }
        if (found != null) { return folder.accept(place, job, found.receipt()); }
        JobFile after = folder.files.update(place, job.view.batchId,
                current -> current.isAccepted() ? null : current.refused(answer.signed())).after();
        if (after.isAccepted()) { return after; } // another program holds what the epoch signed
        throw CreateErrors.refused(answer.reason(), place.given());
    }

    /** This sending created nothing. An earlier one, of this call or another, can have been accepted. */
    private JobFile afterNotTaken(CreateAnswer answer, JobPlace place, JobFile job, boolean first) throws IOException {
        JobFile current = folder.files.read(place, job.view.batchId);
        if (current.isAccepted()) { return current; }
        if (answer.kind() == CreateAnswer.Kind.NOT_TAKEN) { throw CreateErrors.notTaken(place.given(), first); }
        // A refusal in the job file is another call's, which had sent this body before.
        throw CreateErrors.poolNotTaken(answer, place.given(), first && current.state == SealedBatchState.SEALED);
    }

    /** Which request is not valid, if the epoch signed that and it opens under the result key. */
    private SealedCreateException rejected(Reply reply, JobPlace place, JobFile job, ExternalResultKey external)
            throws IOException {
        Evidence signed;
        Opener opener;
        try {
            signed = Evidence.ofCreate(job.view, reply.status(), reply.body());
            opener = JobReader.openerOf(job, external);
        } catch (SealedFormatException | SealedJobFileException notChecked) {
            return CreateErrors.unchecked(notChecked.getReason(), place.given());
        }
        byte[] plaintext;
        try {
            plaintext = signed.openDetail(opener);
        } catch (IOException | RuntimeException failed) {
            machine.requireRunning(); // while the caller's own key was asked, whatever came of it
            throw failed;
        }
        machine.requireRunning();
        try {
            return CreateErrors.rejected(signed.readDetail(plaintext), place.given());
        } catch (SealedFormatException notChecked) {
            return CreateErrors.unchecked(notChecked.getReason(), place.given());
        }
    }
}
