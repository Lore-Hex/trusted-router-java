package com.trustedrouter.internal.batches;

/** What the client verified before it sealed. The job file keeps it. All of it is public. */
final class SealingEvidence {
    /** The sealing-key document. */
    final byte[] document;
    /** The attestation token over it. */
    final String attestation;
    final byte[] custodyList;
    final byte[] custodyBundle;

    SealingEvidence(byte[] document, String attestation, byte[] custodyList, byte[] custodyBundle) {
        this.document = document.clone();
        this.attestation = attestation;
        this.custodyList = custodyList.clone();
        this.custodyBundle = custodyBundle.clone();
    }
}
