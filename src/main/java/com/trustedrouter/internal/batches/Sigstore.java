package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import java.security.cert.X509Certificate;

/**
 * What the check of a custody list needs of a library that verifies Sigstore bundles. That library is
 * optional. One class uses it, which {@link #load} names, and which is loaded when a new sealed batch is
 * created and at no other time.
 */
interface Sigstore {
    /** The certificate and the log time that the library verified. */
    record Signed(X509Certificate certificate, long logTime) {
        @Override
        public String toString() { return "Signed"; }
    }

    /** The authorities and logs that bundles are verified against. */
    interface Root {
        /**
         * Verifies that a bundle signs these bytes: the certificate, with its entry in a certificate log, the
         * signature, and the entry in the signature log, with its promise, its proof and its time. The
         * certificate's chain, and the time in which its authority was one, hold at the log's time. It throws,
         * whatever it likes, when one of them does not hold.
         *
         * @param bundle the bundle's JSON
         * @param sha256 the digest of the bytes
         */
        Signed verify(String bundle, byte[] sha256) throws Exception;
    }

    /**
     * The production root as it is now, from Sigstore's own update chain. It throws when it cannot be had. Each
     * update starts at the root that comes with the library, in a new temporary folder, and never at a file that an
     * earlier one left. The folder is removed afterwards if it can be.
     */
    Root updatedRoot() throws Exception;

    /** The library, or a refusal at step 4 where the application does not have it. */
    static Sigstore load() throws SealingKeyException {
        try {
            return Class.forName("com.trustedrouter.internal.batches.SigstoreLibrary").asSubclass(Sigstore.class)
                    .getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | LinkageError missing) {
            throw Check.refuse(4, "sigstore_missing", "a new sealed batch needs the optional library "
                    + "dev.sigstore:sigstore-java; add version 2.4.0 to the application's build");
        }
    }
}
