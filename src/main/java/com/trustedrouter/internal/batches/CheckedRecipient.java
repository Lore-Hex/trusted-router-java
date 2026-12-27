package com.trustedrouter.internal.batches;

import java.util.List;

/**
 * What a create seals to, once every step of the check has passed.
 *
 * @param choice the epoch, its public key and that key's suite
 * @param imageDigest the image that the attestation token names
 * @param evidence what was verified, for the job file
 * @param freshness what of it time can change, for the decision to seal
 */
record CheckedRecipient(EpochDocument.Choice choice, String imageDigest, SealingEvidence evidence, Freshness freshness) {
    @Override
    public String toString() { return "CheckedRecipient"; }

    /**
     * What the decision to seal looks at again.
     *
     * @param by the history that the check was made with
     * @param times the token's times
     * @param list the custody list that was chosen
     * @param root the generation of the Sigstore root that verified it
     * @param standing every list of the check that verified and passed the rules that no clock changes, whatever
     *     its times. The decision chooses among them again.
     */
    record Freshness(CustodyHistory by, Attestation.Times times, CustodyList list, int root,
            List<CustodyList> standing) {}
}
