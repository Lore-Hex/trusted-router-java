package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.Batches.ExternalResultKey;
import com.trustedrouter.batches.SealedCryptoUnavailableException;
import com.trustedrouter.batches.SealedFormatException;
import java.io.IOException;
import java.security.GeneralSecurityException;

/** Opens one single-shot message to a result key. Such a message has empty additional data. */
interface Opener {
    byte[] open(byte[] enc, byte[] info, byte[] ciphertext) throws IOException;

    /** Refuses, by name, a suite that this library cannot use. */
    static void requireUsable(Suite suite) throws SealedCryptoUnavailableException {
        if (suite != Suite.X25519) {
            throw new SealedCryptoUnavailableException(
                    "the X-Wing suite needs ML-KEM-768, which this version of the library does not carry; "
                            + "the X25519 suite works here, and the Python and Go clients open an X-Wing job",
                    "xwing_unavailable");
        }
    }

    /** Refuses a public half that the suite cannot seal to, such as a point of small order. */
    static void requireUsable(Suite suite, byte[] publicHalf) throws IOException {
        requireUsable(suite);
        try {
            Hpke.requireUsable(publicHalf);
        } catch (GeneralSecurityException refused) {
            throw new SealedFormatException("public_key_unusable", "the suite cannot seal to this public key", null);
        }
    }

    /** The public half of the key pair that a 32-byte seed gives. */
    static byte[] publicOf(Suite suite, byte[] seed) throws IOException {
        requireUsable(suite);
        try {
            return Hpke.KeyPair.fromSeed(seed).publicHalf;
        } catch (GeneralSecurityException refused) {
            throw new SealedFormatException("public_key_unusable", "the seed gives no usable key", null);
        }
    }

    /** Opens with the key pair that a 32-byte seed gives. */
    static Opener withSeed(Suite suite, byte[] seed) throws IOException {
        requireUsable(suite);
        Hpke.KeyPair pair;
        try {
            pair = Hpke.KeyPair.fromSeed(seed);
        } catch (GeneralSecurityException refused) {
            throw new SealedFormatException("public_key_unusable", "the seed gives no usable key", null);
        }
        return (enc, info, ciphertext) -> {
            byte[] shared;
            try {
                shared = Hpke.decapsulate(pair, enc);
            } catch (GeneralSecurityException refused) {
                throw unopened();
            }
            return opened(shared, info, ciphertext);
        };
    }

    /** Opens with a key that the caller keeps elsewhere. What that key throws goes on as it is. */
    static Opener withExternal(ExternalResultKey key) throws IOException {
        requireUsable(Suite.named(key.getSuite()));
        return (enc, info, ciphertext) -> {
            byte[] shared = key.decapsulate(enc.clone());
            if (shared == null || shared.length != 32) {
                throw new IllegalArgumentException("decapsulate must return the KEM's shared secret, 32 bytes");
            }
            return opened(shared, info, ciphertext);
        };
    }

    private static byte[] opened(byte[] shared, byte[] info, byte[] ciphertext) throws SealedFormatException {
        try {
            return Hpke.open(shared, info, new byte[0], ciphertext);
        } catch (GeneralSecurityException refused) {
            throw unopened();
        }
    }

    /** Why it does not open says nothing that a caller could use. */
    private static SealedFormatException unopened() {
        return new SealedFormatException("hpke_open", "", null);
    }
}
