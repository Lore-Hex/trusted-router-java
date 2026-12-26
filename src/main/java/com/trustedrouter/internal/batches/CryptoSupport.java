package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedCryptoUnavailableException;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.X509EncodedKeySpec;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;

/** What sealed batches need of the platform's cryptography, and signatures under Ed25519. */
final class CryptoSupport {
    /** What RFC 8410 has before the 32 bytes of a public Ed25519 key. */
    private static final byte[] PUBLIC_PREFIX = Bytes.fromHex("302a300506032b6570032100");

    interface Need {
        Object find() throws GeneralSecurityException;
    }

    private CryptoSupport() {}

    /** Refuses a platform that lacks something. A sealed call begins with it: nothing has been read or sent. */
    static void require() throws SealedCryptoUnavailableException {
        need("X25519", () -> KeyFactory.getInstance("XDH"));
        need("X25519", () -> KeyAgreement.getInstance("XDH"));
        need("Ed25519", () -> KeyFactory.getInstance("Ed25519"));
        need("Ed25519", () -> Signature.getInstance("Ed25519"));
        need("AES-256-GCM", () -> Cipher.getInstance("AES/GCM/NoPadding"));
        need("HMAC-SHA-256", () -> Mac.getInstance("HmacSHA256"));
        need("SHA-256", () -> MessageDigest.getInstance("SHA-256"));
    }

    static void need(String name, Need algorithm) throws SealedCryptoUnavailableException {
        try {
            algorithm.find();
        } catch (GeneralSecurityException missing) {
            throw unavailable(name);
        }
    }

    private static SealedCryptoUnavailableException unavailable(String name) {
        return new SealedCryptoUnavailableException(
                "this Java platform has no " + name + ", which sealed batches need", "crypto_unavailable");
    }

    /** Whether the holder of the raw public key signed the message. Bytes that are no key or no signature did not. */
    static boolean isSigned(byte[] publicKey, byte[] message, byte[] signature)
            throws SealedCryptoUnavailableException {
        if (publicKey.length != 32 || signature.length != 64) { return false; }
        try {
            PublicKey key = KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(Bytes.concat(PUBLIC_PREFIX, publicKey)));
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(message);
            return verifier.verify(signature);
        } catch (SignatureException | InvalidKeyException | InvalidKeySpecException notValid) {
            return false;
        } catch (GeneralSecurityException missing) {
            throw unavailable("Ed25519");
        }
    }
}
