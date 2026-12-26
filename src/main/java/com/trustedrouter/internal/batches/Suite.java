package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedFormatException;

/** The suites that a sealed batch can name. Their sizes do not depend on what this library can use. */
enum Suite {
    X25519("x25519-hkdf-sha256-aes-256-gcm", 32, 32),
    XWING("xwing-hkdf-sha256-aes-256-gcm", 1120, 1216);

    /** The name that the formats use. */
    final String wire;
    /** The length of an encapsulated key. */
    final int encLength;
    /** The length of a public key. */
    final int publicLength;

    Suite(String wire, int encLength, int publicLength) {
        this.wire = wire;
        this.encLength = encLength;
        this.publicLength = publicLength;
    }

    /** The suite of this name, or null. */
    static Suite find(String name) {
        for (Suite suite : values()) {
            if (suite.wire.equals(name)) { return suite; }
        }
        return null;
    }

    static Suite named(String name) throws SealedFormatException {
        Suite suite = find(name);
        if (suite == null) {
            throw new SealedFormatException("unknown_suite", "not a suite of sealed batches", null);
        }
        return suite;
    }
}
