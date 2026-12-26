package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedFormatException;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * The bytes that sealed batches sign, hash or bind: a label and a zero byte, then each field as its
 * length in 32 bits and its bytes.
 */
final class Canonical {
    static final List<String> REFUSAL_REASONS = List.of("seal_window_closed", "hard_end_beyond_epoch");
    private static final String PROTOCOL = "trustedrouter-sealed-v1/";
    private static final byte[] SIGNATURE_MEMBER = Bytes.ascii(",\"sig\":");

    private Canonical() {}

    static byte[] labelled(String label, byte[]... fields) {
        byte[][] parts = new byte[1 + fields.length * 2][];
        parts[0] = Bytes.ascii(PROTOCOL + label + "\0");
        for (int at = 0; at < fields.length; at++) {
            parts[1 + at * 2] = ByteBuffer.allocate(Integer.BYTES).putInt(fields[at].length).array();
            parts[2 + at * 2] = fields[at];
        }
        return Bytes.concat(parts);
    }

    static byte[] canonical(String label, byte[]... fields) {
        return labelled("batch-" + label, fields);
    }

    /** The id of a managed or Pool batch, from its header and encapsulation. */
    static String batchId(byte[] header, byte[] enc, boolean pool) {
        String digest = Bytes.hex(Bytes.sha256(canonical("id", header, enc)));
        return (pool ? "batch_pool_" : "batch_") + digest.substring(0, 32);
    }

    /** The id of a sealing key: the first 16 bytes of the hash of its suite and public half. */
    static String sealingKeyId(Suite suite, byte[] publicHalf) {
        return Bytes.hex(Bytes.sha256(labelled("key-id", Bytes.ascii(suite.wire), publicHalf))).substring(0, 32);
    }

    /** The additional data of one request, of which a batch has 50,000 at most. */
    static byte[] itemData(int index) throws SealedFormatException {
        if (index < 0 || index >= Header.MAX_REQUESTS) { throw Values.invalid("the index of a request"); }
        return canonical("item", Bytes.u64(index));
    }

    static byte[] receipt(String batchId, String headerHash) throws SealedFormatException {
        return canonical("receipt", id(batchId), hash(headerHash));
    }

    static byte[] refusal(String batchId, String headerHash, String reason) throws SealedFormatException {
        if (!REFUSAL_REASONS.contains(reason)) { throw Values.invalid("refusal reason"); }
        return canonical("refusal", id(batchId), hash(headerHash), Bytes.ascii(reason));
    }

    /** The HPKE {@code info} of a validation error's detail. */
    static byte[] detailInfo(String batchId, String headerHash) throws SealedFormatException {
        return canonical("create-error", id(batchId), hash(headerHash));
    }

    static byte[] detail(String batchId, String headerHash, byte[] enc, byte[] ciphertext)
            throws SealedFormatException {
        return canonical("create-error-sig", id(batchId), hash(headerHash), Bytes.sha256(enc),
                Bytes.sha256(ciphertext));
    }

    /** The HPKE {@code info} of an answer. */
    static byte[] answerInfo(String batchId, String headerHash, long index, long count, String run)
            throws SealedFormatException {
        return canonical("answer", id(batchId), hash(headerHash), Bytes.u64(index), Bytes.u64(count),
                Bytes.ascii(run));
    }

    static byte[] answer(String batchId, String headerHash, long index, long count, String run, byte[] enc,
                         byte[] ciphertext) throws SealedFormatException {
        return canonical("answer-sig", id(batchId), hash(headerHash), Bytes.u64(index), Bytes.u64(count),
                Bytes.ascii(run), Bytes.sha256(enc), Bytes.sha256(ciphertext));
    }

    /** The signature of a summary covers its stored bytes without the {@code sig} member. */
    static byte[] summary(String batchId, byte[] summary) throws SealedFormatException {
        int at = find(summary, SIGNATURE_MEMBER, 0);
        if (at < 0 || find(summary, SIGNATURE_MEMBER, at + 1) >= 0) { throw Values.invalid("the summary's sig field"); }
        byte[] unsigned = new byte[at + 1];
        System.arraycopy(summary, 0, unsigned, 0, at);
        unsigned[at] = '}';
        return canonical("final", id(batchId), Bytes.sha256(unsigned));
    }

    private static byte[] id(String batchId) throws SealedFormatException {
        return Bytes.ascii(Values.batchId(batchId, "batch_id"));
    }

    private static byte[] hash(String headerHash) throws SealedFormatException {
        return Bytes.fromHex(Values.hex(headerHash, "header hash", 64));
    }

    private static int find(byte[] data, byte[] wanted, int from) {
        for (int at = from; at <= data.length - wanted.length; at++) {
            int same = 0;
            while (same < wanted.length && data[at + same] == wanted[same]) { same++; }
            if (same == wanted.length) { return at; }
        }
        return -1;
    }
}
