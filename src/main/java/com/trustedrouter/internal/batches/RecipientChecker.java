package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.List;

/** Makes every step of the check of the sealing key, or refuses. {@link Check} lists the steps. */
interface RecipientChecker {
    /** Refuses when a step cannot be made in this installation, before anything is fetched. */
    void ready() throws SealingKeyException;

    /**
     * All six steps on an answer to {@code GET /sealing-key}, at {@code now} in Unix seconds, for the first of
     * {@code suites} that the preferred epoch has a key of.
     */
    CheckedRecipient check(byte[] answer, long now, List<Suite> suites) throws IOException;

    /** The one final decision to seal. See {@link CustodyHistory#decide}. */
    <T> T decide(CheckedRecipient to, Machine machine, CustodyHistory.Start<T> start)
            throws SealingKeyException, GeneralSecurityException;
}
