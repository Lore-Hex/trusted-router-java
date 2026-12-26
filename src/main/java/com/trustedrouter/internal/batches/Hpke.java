package com.trustedrouter.internal.batches;

import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * HPKE of RFC 9180 in base mode, with the suite of sealed batches: X25519 with HKDF-SHA256, HKDF-SHA256
 * and AES-256-GCM. The JDK has the primitives. Only the schedule is here.
 */
final class Hpke {
    private static final byte[] NONE = new byte[0];
    private static final byte[] VERSION = Bytes.ascii("HPKE-v1");
    private static final byte[] KEM = {'K', 'E', 'M', 0, 0x20};
    private static final byte[] SUITE = {'H', 'P', 'K', 'E', 0, 0x20, 0, 1, 0, 2};
    /** What RFC 8410 has before the 32 bytes of a private and of a public X25519 key. */
    private static final byte[] PRIVATE_PREFIX = Bytes.fromHex("302e020100300506032b656e04220420");
    private static final byte[] PUBLIC_PREFIX = Bytes.fromHex("302a300506032b656e032100");
    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BYTES = 16;

    /** What the schedule makes of a shared secret and the {@code info}. */
    static final class Schedule {
        final byte[] key;
        final byte[] baseNonce;
        final byte[] exporter;

        Schedule(byte[] shared, byte[] info) throws GeneralSecurityException {
            byte[] context = Bytes.concat(new byte[1], extract(SUITE, NONE, "psk_id_hash", NONE),
                    extract(SUITE, NONE, "info_hash", info));
            byte[] secret = extract(SUITE, require32(shared), "secret", NONE);
            key = expand(SUITE, secret, "key", context, KEY_BYTES);
            baseNonce = expand(SUITE, secret, "base_nonce", context, NONCE_BYTES);
            exporter = expand(SUITE, secret, "exp", context, KEY_BYTES);
        }

        /** The nonce of a message: the base nonce XOR its number. */
        byte[] nonce(long sequence) throws GeneralSecurityException {
            if (sequence < 0) { throw new GeneralSecurityException("Invalid HPKE sequence"); }
            byte[] nonce = baseNonce.clone();
            byte[] number = Bytes.u64(sequence);
            for (int at = 0; at < number.length; at++) { nonce[NONCE_BYTES - number.length + at] ^= number[at]; }
            return nonce;
        }
    }

    /** One sender context. Message i of a batch is its request i. */
    static final class Sender {
        /** The encapsulated key. */
        final byte[] enc;
        private final Schedule schedule;
        private long sequence;
        private boolean closed;

        private Sender(byte[] enc, Schedule schedule) {
            this.enc = enc;
            this.schedule = schedule;
        }

        byte[] seal(byte[] aad, byte[] plaintext) throws GeneralSecurityException {
            if (closed) { throw new GeneralSecurityException("Closed HPKE sender"); }
            // Never continue a batch after a partial or failed encryption.
            closed = true;
            byte[] sealed = cipher(Cipher.ENCRYPT_MODE, schedule.key, schedule.nonce(sequence), aad).doFinal(plaintext);
            sequence++;
            closed = false;
            return sealed;
        }
    }

    /** An X25519 key pair, as raw bytes. */
    static final class KeyPair {
        final byte[] privateHalf;
        final byte[] publicHalf;

        private KeyPair(byte[] privateHalf, byte[] publicHalf) {
            this.privateHalf = privateHalf;
            this.publicHalf = publicHalf;
        }

        /** {@code DeriveKeyPair} of RFC 9180, 7.1.3, from a 32-byte seed. */
        static KeyPair fromSeed(byte[] seed) throws GeneralSecurityException {
            return ofPrivate(expand(KEM, extract(KEM, NONE, "dkp_prk", require32(seed)), "sk", NONE, KEY_BYTES));
        }

        /** The pair of a raw private half. Its public half is its exchange with the base point, whose u is 9. */
        static KeyPair ofPrivate(byte[] privateHalf) throws GeneralSecurityException {
            byte[] basePoint = new byte[KEY_BYTES];
            basePoint[0] = 9;
            return new KeyPair(privateHalf, exchange(privateHalf, basePoint));
        }
    }

    private Hpke() {}

    /**
     * A context for messages to {@code recipient}, under a key pair that is made here and kept nowhere.
     * {@code random} is the platform's own source. A test of this package can give one that repeats a
     * vector's bytes. Nothing outside the package can.
     */
    static Sender begin(byte[] recipient, byte[] info, SecureRandom random) throws GeneralSecurityException {
        KeyPair ephemeral = KeyPair.fromSeed(randomBytes(random, KEY_BYTES));
        byte[] shared = shared(exchange(ephemeral.privateHalf, recipient), ephemeral.publicHalf, recipient);
        return new Sender(ephemeral.publicHalf, new Schedule(shared, info));
    }

    static byte[] randomBytes(SecureRandom random, int count) {
        byte[] bytes = new byte[count];
        random.nextBytes(bytes);
        return bytes;
    }

    /**
     * Refuses a public half that nothing can be sealed to. It is a trial exchange, for which any scalar
     * serves: X25519 clamps it, and only a point of small order then gives the all-zero result that the
     * exchange refuses.
     */
    static void requireUsable(byte[] publicHalf) throws GeneralSecurityException {
        byte[] scalar = new byte[KEY_BYTES];
        Arrays.fill(scalar, (byte) 1);
        exchange(scalar, publicHalf);
    }

    /** The KEM's shared secret of an encapsulated key, for the holder of the key pair. */
    static byte[] decapsulate(KeyPair recipient, byte[] enc) throws GeneralSecurityException {
        return shared(exchange(recipient.privateHalf, enc), enc, recipient.publicHalf);
    }

    /**
     * The plaintext of the only message of a context. {@code shared} is what {@link #decapsulate} gives,
     * here or where a key is kept. Nothing comes out before the tag has been checked.
     */
    static byte[] open(byte[] shared, byte[] info, byte[] aad, byte[] ciphertext) throws GeneralSecurityException {
        if (ciphertext.length < TAG_BYTES) { throw new AEADBadTagException("Short HPKE answer"); }
        Schedule schedule = new Schedule(shared, info);
        return cipher(Cipher.DECRYPT_MODE, schedule.key, schedule.nonce(0), aad).doFinal(ciphertext);
    }

    private static Cipher cipher(int mode, byte[] key, byte[] nonce, byte[] aad) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BYTES * 8, nonce));
        cipher.updateAAD(aad);
        return cipher;
    }

    private static byte[] require32(byte[] value) throws InvalidKeyException {
        if (value.length != KEY_BYTES) { throw new InvalidKeyException("Invalid X25519 input"); }
        return value;
    }

    /** X25519 of RFC 7748. A result of zeros only, which a point of small order gives, is refused. */
    static byte[] exchange(byte[] privateHalf, byte[] publicHalf) throws GeneralSecurityException {
        // The formula leaves the highest bit of u aside, whatever the platform makes of it.
        byte[] u = require32(publicHalf).clone();
        u[KEY_BYTES - 1] &= 0x7f;
        KeyFactory keys = KeyFactory.getInstance("XDH");
        PrivateKey ours = keys.generatePrivate(
                new PKCS8EncodedKeySpec(Bytes.concat(PRIVATE_PREFIX, require32(privateHalf))));
        PublicKey theirs = keys.generatePublic(new X509EncodedKeySpec(Bytes.concat(PUBLIC_PREFIX, u)));
        KeyAgreement agreement = KeyAgreement.getInstance("XDH");
        agreement.init(ours);
        agreement.doPhase(theirs, true);
        byte[] result = agreement.generateSecret();
        int any = 0;
        for (byte one : result) { any |= one; }
        if (result.length != KEY_BYTES || any == 0) { throw new InvalidKeyException("Invalid X25519 exchange"); }
        return result;
    }

    /** The encapsulated key always comes before the recipient's public bytes, both as they were given. */
    private static byte[] shared(byte[] exchanged, byte[] enc, byte[] recipient) throws GeneralSecurityException {
        return expand(KEM, extract(KEM, NONE, "eae_prk", exchanged), "shared_secret", Bytes.concat(enc, recipient),
                KEY_BYTES);
    }

    private static byte[] extract(byte[] scope, byte[] salt, String label, byte[] input)
            throws GeneralSecurityException {
        return hmac(salt, VERSION, scope, Bytes.ascii(label), input);
    }

    /** The first block of HKDF-Expand, or the start of it. No length here needs a second one. */
    private static byte[] expand(byte[] scope, byte[] secret, String label, byte[] info, int length)
            throws GeneralSecurityException {
        byte[] size = {(byte) (length >>> 8), (byte) length};
        byte[] block = hmac(secret, size, VERSION, scope, Bytes.ascii(label), info, new byte[] {1});
        return Arrays.copyOf(block, length);
    }

    private static byte[] hmac(byte[] key, byte[]... parts) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        // The JDK takes no empty key. HMAC fills a short one up with zeros, so 32 of them are the same.
        mac.init(new SecretKeySpec(key.length == 0 ? new byte[KEY_BYTES] : key, "HmacSHA256"));
        for (byte[] part : parts) { mac.update(part); }
        return mac.doFinal();
    }
}
