package com.trustedrouter.internal.batches;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.trustedrouter.batches.SealedBatchException;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import com.trustedrouter.batches.SealedCreateException;
import com.trustedrouter.batches.SealedCreateException.Outcome;
import com.trustedrouter.batches.SealedCreateUncertainException;
import java.io.PrintWriter;
import java.io.StringWriter;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

/** Asserts that a call is refused by the rule that the case is about, and by no other. */
final class Refusals {
    private Refusals() {}

    static SealedBatchException refused(String reason, ThrowingCallable call) {
        return refused(reason, "", "", call);
    }

    /** {@code detail} is a part of the message, for a reason that several rules share. */
    static SealedBatchException refused(String reason, String detail, String what, ThrowingCallable call) {
        Throwable thrown = catchThrowable(call);
        assertThat(thrown).as("%s: must be refused as %s", what, reason).isInstanceOf(SealedBatchException.class);
        assertThat(((SealedBatchException) thrown).getReason()).as("%s: %s", what, thrown.getMessage()).isEqualTo(reason);
        assertThat(thrown.getMessage()).as(what).contains(detail);
        assertThat(shown(thrown)).as(what).doesNotContain(QUIET);
        return (SealedBatchException) thrown;
    }

    /** What is in no error: the stand-in gateway's own words, its caller's API key, and the tests' requests. */
    private static final String[] QUIET = {"words of the gateway", "unit-caller", "Hello.", "Bonjour", "unit words"};

    /** All that a program shows which prints the error: its causes and what was suppressed too. */
    static String shown(Throwable thrown) {
        StringWriter shown = new StringWriter();
        thrown.printStackTrace(new PrintWriter(shown, true));
        return shown.toString();
    }

    /** By the outcome of a create, whose files are at {@code world}'s usual names. */
    static SealedCreateException createEnded(World world, Outcome outcome, String reason, int status, String detail,
                                             ThrowingCallable call) {
        SealedBatchException thrown = refused(reason, detail, reason, call);
        assertThat(thrown).isInstanceOf(SealedCreateException.class);
        SealedCreateException ended = (SealedCreateException) thrown;
        assertThat(ended.getOutcome()).as(ended.getMessage()).isEqualTo(outcome);
        assertThat(ended.getStatusCode()).as(ended.getMessage()).isEqualTo(status);
        assertThat(ended.getJobFile()).isEqualTo(world.file().toString());
        assertThat(ended.getCause()).isNull();
        assertThat(ended instanceof SealedCreateUncertainException).isEqualTo(outcome == Outcome.UNCERTAIN);
        return ended;
    }

    static SealedCreateException uncertain(World world, String reason, int status, String detail, ThrowingCallable call) {
        return createEnded(world, Outcome.UNCERTAIN, reason, status, detail, call);
    }

    /** By one step of the check of the sealing key, with nothing of what caused it. */
    static SealingKeyException refusedAt(int step, String reason, String what, ThrowingCallable call) {
        Throwable thrown = catchThrowable(call);
        assertThat(thrown).as("%s: must be refused as %s", what, reason).isInstanceOf(SealingKeyException.class);
        SealingKeyException refusal = (SealingKeyException) thrown;
        assertThat(refusal.getReason()).as("%s: %s", what, thrown.getMessage()).isEqualTo(reason);
        assertThat(refusal.getStep()).as(what).isEqualTo(step);
        assertThat(thrown.getMessage()).as(what).startsWith("sealing key check " + step + " refused (" + reason + "): ");
        assertThat(thrown.getCause()).as(what).isNull();
        return refusal;
    }
}
