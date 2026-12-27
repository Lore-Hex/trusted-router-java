package com.trustedrouter.batches;

/**
 * This library or this platform cannot do what a suite needs.
 *
 * <p>The reason {@code xwing_unavailable} is about the X-Wing suite, which needs ML-KEM-768: this
 * version of the library does not carry it. The reason {@code crypto_unavailable} is about a platform
 * that lacks one of the algorithms of the JDK that sealed batches need (X25519, Ed25519, AES-256-GCM,
 * HMAC-SHA-256, SHA-256): some versions of Android do.
 */
public final class SealedCryptoUnavailableException extends SealedBatchException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates a SealedCryptoUnavailableException.
     *
     * @param message what is missing, in plain words
     * @param reason the short stable word for it
     */
    public SealedCryptoUnavailableException(String message, String reason) {
        super(message, reason, 0, null);
    }
}
