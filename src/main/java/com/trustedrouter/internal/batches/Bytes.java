package com.trustedrouter.internal.batches;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/** Bytes, and the spellings of them that the formats of sealed batches use. */
final class Bytes {
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private Bytes() {}

    static byte[] concat(byte[]... parts) {
        long size = 0;
        for (byte[] part : parts) { size += part.length; }
        if (size > Integer.MAX_VALUE - 8) { throw new IllegalArgumentException("too many bytes"); }
        byte[] all = new byte[(int) size];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, all, at, part.length);
            at += part.length;
        }
        return all;
    }

    /** The bytes of a text in which every character is one of ASCII. */
    static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] u64(long value) {
        return ByteBuffer.allocate(Long.BYTES).putLong(value).array();
    }

    static byte[] sha256(byte[]... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (byte[] part : parts) { digest.update(part); }
            return digest.digest();
        } catch (NoSuchAlgorithmException missing) {
            // Every Java platform has it, and CryptoSupport has looked before a sealed call.
            throw new IllegalStateException("SHA-256 is missing", missing);
        }
    }

    static String hex(byte[] data) {
        char[] text = new char[data.length * 2];
        for (int at = 0; at < data.length; at++) {
            text[at * 2] = HEX[(data[at] >>> 4) & 15];
            text[at * 2 + 1] = HEX[data[at] & 15];
        }
        return new String(text);
    }

    /** The bytes of a text that {@link #isHex} has accepted. */
    static byte[] fromHex(String text) {
        byte[] data = new byte[text.length() / 2];
        for (int at = 0; at < data.length; at++) {
            data[at] = (byte) (Character.digit(text.charAt(at * 2), 16) << 4
                    | Character.digit(text.charAt(at * 2 + 1), 16));
        }
        return data;
    }

    /** Exactly {@code digits} of {@code 0-9a-f}. */
    static boolean isHex(String text, int digits) {
        if (text == null || text.length() != digits) { return false; }
        for (int at = 0; at < digits; at++) {
            char c = text.charAt(at);
            if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) { return false; }
        }
        return true;
    }

    static String base64(byte[] data) {
        return Base64.getEncoder().encodeToString(data);
    }

    /** The bytes of standard base64 with its padding, or null for a text that is not their one spelling. */
    static byte[] fromBase64(String text) {
        return base64Length(text) < 0 ? null : Base64.getDecoder().decode(text);
    }

    /** The bytes of base64url without padding, or null for a text that is not their one spelling. */
    static byte[] fromBase64Url(String text) {
        return spelledLength(text, '-', '_', false) < 0 ? null : Base64.getUrlDecoder().decode(text);
    }

    /**
     * How many bytes a text of standard base64 stands for, or -1 for a text that is empty or not the one
     * spelling of its bytes. The JDK's decoder takes more: a text without its padding, and one whose last
     * letter holds bits that are not zero.
     */
    static int base64Length(String text) {
        return spelledLength(text, '+', '/', true);
    }

    private static int spelledLength(String text, char letter62, char letter63, boolean padded) {
        if (text == null || text.isEmpty()) { return -1; }
        int letters = text.length();
        while (padded && letters > 0 && text.length() - letters < 2 && text.charAt(letters - 1) == '=') { letters--; }
        int over = letters % 4;
        if (over == 1 || letters == 0 || (padded && text.length() % 4 != 0)) { return -1; }
        int last = 0;
        for (int at = 0; at < letters; at++) {
            char c = text.charAt(at);
            if (c >= 'A' && c <= 'Z') {
                last = c - 'A';
            } else if (c >= 'a' && c <= 'z') {
                last = c - 'a' + 26;
            } else if (c >= '0' && c <= '9') {
                last = c - '0' + 52;
            } else if (c == letter62) {
                last = 62;
            } else if (c == letter63) {
                last = 63;
            } else {
                return -1;
            }
        }
        // Of the last letter, four bits are left over after one byte and two after two.
        if ((over == 2 && (last & 15) != 0) || (over == 3 && (last & 3) != 0)) { return -1; }
        return letters / 4 * 3 + (over == 0 ? 0 : over - 1);
    }

    static boolean isAscii(String text) {
        for (int at = 0; at < text.length(); at++) {
            if (text.charAt(at) > 0x7f) { return false; }
        }
        return true;
    }

    static boolean isAscii(byte[] data) {
        for (byte one : data) {
            if (one < 0) { return false; }
        }
        return true;
    }

    /** Whether the bytes are valid UTF-8: no byte too few or too many, no surrogate, nothing over U+10FFFF. */
    static boolean isUtf8(byte[] data) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer in = ByteBuffer.wrap(data);
        CharBuffer out = CharBuffer.allocate(4096);
        while (true) {
            CoderResult result = decoder.decode(in, out, true);
            if (result.isError()) { return false; }
            if (result.isUnderflow()) { return true; }
            out.clear();
        }
    }

    /** The text with U+FFFD for each half of a surrogate pair that stands alone. */
    static String wellFormed(String text) {
        StringBuilder out = null;
        for (int at = 0; at < text.length(); at++) {
            if (!isHalf(text, at)) { continue; }
            if (out == null) { out = new StringBuilder(text); }
            out.setCharAt(at, '\ufffd');
        }
        return out == null ? text : out.toString();
    }

    /** Whether the character is half a surrogate pair without the other half beside it. */
    static boolean isHalf(String text, int at) {
        char c = text.charAt(at);
        if (Character.isHighSurrogate(c)) {
            return at + 1 == text.length() || !Character.isLowSurrogate(text.charAt(at + 1));
        }
        return Character.isLowSurrogate(c) && (at == 0 || !Character.isHighSurrogate(text.charAt(at - 1)));
    }
}
