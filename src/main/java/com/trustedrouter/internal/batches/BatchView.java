package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedFormatException;
import java.io.IOException;

/**
 * One batch as the client holds it: what its job file says of the header, the encapsulation, the epoch
 * and the epoch's result-signing key. Every check takes its keys and its statements from here, and never
 * from what it checks.
 */
final class BatchView {
    final String batchId;
    final String headerHash;
    final byte[] header;
    final byte[] enc;
    final String epoch;
    final byte[] signingKey;
    final Header parsed;

    BatchView(byte[] header, byte[] enc, String epoch, byte[] signingKey) throws SealedFormatException {
        this.parsed = Header.parse(header);
        if (enc.length != parsed.suite.encLength) { throw Values.invalid("enc does not have its suite's length"); }
        if (signingKey.length != 32) { throw Values.invalid("the result-signing key is 32 bytes"); }
        this.header = header.clone();
        this.enc = enc.clone();
        this.epoch = Values.hex(epoch, "epoch", 32);
        this.signingKey = signingKey.clone();
        this.batchId = Canonical.batchId(header, enc, parsed.pool != null);
        this.headerHash = Bytes.hex(Bytes.sha256(header));
    }

    /** Whether the epoch signed these bytes. */
    boolean isSigned(byte[] message, byte[] signature) throws IOException {
        return CryptoSupport.isSigned(signingKey, message, signature);
    }
}
