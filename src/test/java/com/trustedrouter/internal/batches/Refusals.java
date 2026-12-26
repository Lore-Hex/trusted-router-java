package com.trustedrouter.internal.batches;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.trustedrouter.batches.SealedBatchException;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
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
        return (SealedBatchException) thrown;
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
