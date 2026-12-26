package com.trustedrouter.internal.batches;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** The accumulated values of the RFC 9180 vectors: inputs out of SHAKE-128, results into it. */
final class Accumulation {
    interface Next {
        byte[] get();
    }

    interface Operation {
        byte[] run(Next next, int index) throws GeneralSecurityException;
    }

    private Accumulation() {}

    static String of(int count, Operation operation) throws GeneralSecurityException {
        byte[] input = shake128(new byte[0], 256 * 2 * count);
        int[] at = {0};
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        for (int index = 0; index < count; index++) {
            sink.writeBytes(operation.run(() -> {
                int length = input[at[0]++] & 255;
                at[0] += length;
                return Arrays.copyOfRange(input, at[0] - length, at[0]);
            }, index));
        }
        return Bytes.hex(shake128(sink.toByteArray(), 16));
    }

    /** RFC 9180's exporter, which is needed only to check the accumulated test values. */
    static byte[] exported(byte[] exporter, byte[] context, int size) throws GeneralSecurityException {
        byte[] label = Bytes.concat(ByteBuffer.allocate(2).putShort((short) size).array(), Bytes.ascii("HPKE-v1HPKE"),
                new byte[] {0, 0x20, 0, 1, 0, 2}, Bytes.ascii("sec"), context);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] block = new byte[0];
        for (int number = 1; out.size() < size; number++) {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(exporter, "HmacSHA256"));
            mac.update(block);
            mac.update(label);
            block = mac.doFinal(new byte[] {(byte) number});
            out.writeBytes(block);
        }
        return Arrays.copyOf(out.toByteArray(), size);
    }

    /** SHAKE-128 of FIPS 202. The JDK has the permutation but not the function that gives any length. */
    static byte[] shake128(byte[] input, int size) {
        int rate = 168;
        long[] state = new long[25];
        byte[] padded = Arrays.copyOf(input, (input.length / rate + 1) * rate);
        padded[input.length] = 0x1f;
        padded[padded.length - 1] |= (byte) 0x80;
        for (int at = 0; at < padded.length; at += rate) {
            for (int lane = 0; lane < rate / 8; lane++) {
                state[lane] ^= Long.reverseBytes(ByteBuffer.wrap(padded).getLong(at + lane * 8));
            }
            permute(state);
        }
        ByteBuffer out = ByteBuffer.allocate((size + rate - 1) / rate * rate);
        while (out.hasRemaining()) {
            for (int lane = 0; lane < rate / 8; lane++) { out.putLong(Long.reverseBytes(state[lane])); }
            permute(state);
        }
        return Arrays.copyOf(out.array(), size);
    }

    private static void permute(long[] a) {
        int register = 1;
        for (int round = 0; round < 24; round++) {
            long[] column = new long[5];
            for (int at = 0; at < 25; at++) { column[at % 5] ^= a[at]; }
            for (int at = 0; at < 25; at++) {
                a[at] ^= column[(at + 4) % 5] ^ Long.rotateLeft(column[(at + 1) % 5], 1);
            }
            long carried = a[1];
            int x = 1;
            int y = 0;
            for (int step = 0; step < 24; step++) {
                int next = (2 * x + 3 * y) % 5;
                x = y;
                y = next;
                long kept = a[x + 5 * y];
                a[x + 5 * y] = Long.rotateLeft(carried, (step + 1) * (step + 2) / 2 % 64);
                carried = kept;
            }
            for (int row = 0; row < 25; row += 5) {
                long[] line = Arrays.copyOfRange(a, row, row + 5);
                for (int at = 0; at < 5; at++) { a[row + at] = line[at] ^ (~line[(at + 1) % 5] & line[(at + 2) % 5]); }
            }
            for (int bit = 0; bit < 7; bit++) {
                if ((register & 1) != 0) { a[0] ^= 1L << ((1 << bit) - 1); }
                register = (register << 1) ^ ((register >> 7) * 0x171);
            }
        }
    }
}
