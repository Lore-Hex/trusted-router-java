package com.trustedrouter.internal.batches;

import com.trustedrouter.batches.SealedFormatException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** The header of a sealed batch, which is the {@code info} of the create's HPKE context. */
final class Header {
    static final int MAX_BYTES = 4096;
    /** How many requests a batch can have. */
    static final int MAX_REQUESTS = 50_000;

    final Suite suite;
    /** The id of the sealing key. */
    final String epoch;
    final String endpoint;
    final String model;
    final int count;
    /** The SHA-256 of the API key that created the batch, in hex. */
    final String owner;
    final byte[] sealId;
    final Suite resultSuite;
    final byte[] resultPublic;
    /** Null for a batch that is no Pool order. */
    final PoolTerms pool;

    Header(Suite suite, String epoch, String endpoint, String model, long count, String owner, byte[] sealId,
           Suite resultSuite, byte[] resultPublic, PoolTerms pool) throws SealedFormatException {
        if (count < 1 || count > MAX_REQUESTS) { throw Values.invalid("the number of requests"); }
        if (sealId.length != 16) { throw Values.invalid("the seal id is 16 bytes"); }
        if (resultPublic.length != resultSuite.publicLength) { throw Values.invalid("the result key's length"); }
        this.suite = suite;
        this.epoch = Values.hex(epoch, "epoch", 32);
        this.endpoint = Values.text(endpoint, "endpoint", Values.MAX_ENDPOINT_BYTES);
        this.model = Values.text(model, "model", Values.MAX_MODEL_BYTES);
        this.count = (int) count;
        this.owner = Values.hex(owner, "owner", 64);
        this.sealId = sealId.clone();
        this.resultSuite = resultSuite;
        this.resultPublic = resultPublic.clone();
        this.pool = pool;
    }

    /** The owner of a batch that is created with this API key. */
    static String ownerOf(String bearer) throws SealedFormatException {
        if (bearer == null || bearer.isEmpty() || !bearer.chars().allMatch(c -> c >= '!' && c <= '~')) {
            throw Values.invalid("the API key must be printable ASCII without spaces");
        }
        return Bytes.hex(Bytes.sha256(Bytes.ascii(bearer)));
    }

    byte[] encode() throws SealedFormatException {
        byte[] raw = Canonical.canonical("header", Bytes.u64(1), Bytes.ascii(suite.wire), Bytes.ascii(epoch),
                Bytes.ascii(endpoint), Bytes.ascii(model), Bytes.u64(count), Bytes.ascii(owner), sealId,
                Bytes.ascii(resultSuite.wire), resultPublic, pool == null ? new byte[0] : pool.headerBlock());
        if (raw.length > MAX_BYTES) { throw new SealedFormatException("header_too_large", "", null); }
        return raw;
    }

    /** The header's canonical bytes back to its fields. Any other bytes are refused. */
    static Header parse(byte[] raw) throws SealedFormatException {
        if (raw.length > MAX_BYTES) { throw new SealedFormatException("header_too_large", "", null); }
        byte[][] fields = split(raw, "header", 11);
        byte[][] terms = fields[10].length == 0 ? null : split(fields[10], "header-pool", 4);
        if (integer(fields[0]) != 1) { throw refused("v"); }
        long count = integer(fields[5]);
        try {
            PoolTerms pool = terms == null ? null
                    : new PoolTerms(text(terms[0]), text(terms[1]), text(terms[2]), text(terms[3]));
            return new Header(Suite.named(text(fields[1])), text(fields[2]), text(fields[3]), text(fields[4]), count,
                    text(fields[6]), fields[7], Suite.named(text(fields[8])), fields[9], pool);
        } catch (SealedFormatException broken) {
            throw refused("a field breaks its rule");
        }
    }

    private static SealedFormatException refused(String detail) {
        return new SealedFormatException("invalid_header", detail, null);
    }

    private static byte[][] split(byte[] raw, String label, int count) throws SealedFormatException {
        byte[] prefix = Canonical.canonical(label);
        if (raw.length < prefix.length || !Arrays.equals(raw, 0, prefix.length, prefix, 0, prefix.length)) {
            throw refused("label");
        }
        ByteBuffer in = ByteBuffer.wrap(raw, prefix.length, raw.length - prefix.length);
        byte[][] fields = new byte[count][];
        for (int at = 0; at < count; at++) {
            if (in.remaining() < Integer.BYTES) { throw refused("truncated length"); }
            long length = Integer.toUnsignedLong(in.getInt());
            if (length > in.remaining()) { throw refused("truncated field"); }
            fields[at] = new byte[(int) length];
            in.get(fields[at]);
        }
        if (in.hasRemaining()) { throw refused("trailing bytes"); }
        return fields;
    }

    private static long integer(byte[] field) throws SealedFormatException {
        if (field.length != Long.BYTES) { throw refused("an integer must be 8 bytes"); }
        return ByteBuffer.wrap(field).getLong();
    }

    /** A byte that is not ASCII gives a character that no text may hold. */
    private static String text(byte[] field) {
        return new String(field, StandardCharsets.ISO_8859_1);
    }
}
