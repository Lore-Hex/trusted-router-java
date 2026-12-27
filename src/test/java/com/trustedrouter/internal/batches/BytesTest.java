package com.trustedrouter.internal.batches;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** The spellings of bytes: exactly one for the same bytes, whatever the JDK would take. */
class BytesTest {
    /** What the text stands for when the JDK takes it and writes the same text again, or null. */
    private static byte[] byTheJdk(String text, Base64.Decoder decoder, Base64.Encoder encoder) {
        try {
            byte[] decoded = decoder.decode(text);
            return !text.isEmpty() && encoder.encodeToString(decoded).equals(text) ? decoded : null;
        } catch (IllegalArgumentException refused) {
            return null;
        }
    }

    @Test
    void base64HasOneSpelling() {
        String letters = "ABQRgwxz089+/-_=\n \u00e9";
        Random random = new Random(1);
        int taken = 0;
        for (int round = 0; round < 200_000; round++) {
            StringBuilder text = new StringBuilder();
            for (int length = random.nextInt(9); length > 0; length--) {
                text.append(letters.charAt(random.nextInt(length < 3 ? letters.length() : 13)));
            }
            byte[] standard = byTheJdk(text.toString(), Base64.getDecoder(), Base64.getEncoder());
            assertThat(Bytes.fromBase64(text.toString())).as("%s", text).isEqualTo(standard);
            assertThat(Bytes.base64Length(text.toString())).as("%s", text).isEqualTo(standard == null ? -1 : standard.length);
            assertThat(Bytes.fromBase64Url(text.toString())).as("%s", text).isEqualTo(
                    byTheJdk(text.toString(), Base64.getUrlDecoder(), Base64.getUrlEncoder().withoutPadding()));
            taken += standard == null ? 0 : 1;
        }
        assertThat(taken).isGreaterThan(1000);
        for (String text : List.of("", "YQ", "YQ=", "YR==", "YWI", "YWJ=", "YQ==\n", " YQ==", "Y Q==", "=", "==", "====",
                "YQ==YQ==", "YWJj=", "YWJj==", "A", "A===")) {
            assertThat(Bytes.fromBase64(text)).as(text).isNull();
        }
        assertThat(Bytes.fromBase64(null)).isNull();
        assertThat(Bytes.fromBase64Url("YQ==")).isNull();
        assertThat(Bytes.fromBase64Url("-_8")).containsExactly(0xfb, 0xff);
    }

    @Test
    void hexIsInLowerCaseAndOfItsLength() {
        assertThat(Bytes.isHex("0123456789abcdef", 16)).isTrue();
        for (String text : new String[] {null, "", "0", "000", "0A", "0g", "0 ", "\uff10\uff10"}) {
            assertThat(Bytes.isHex(text, 2)).as(text).isFalse();
        }
        byte[] every = new byte[256];
        for (int at = 0; at < every.length; at++) { every[at] = (byte) at; }
        assertThat(Bytes.fromHex(Bytes.hex(every))).isEqualTo(every);
        assertThat(Bytes.hex(new byte[] {0, 0x7f, (byte) 0x80, (byte) 0xff})).isEqualTo("007f80ff");
    }

    @Test
    void halfASurrogatePairIsReadAsTheReplacementCharacter() {
        assertThat(Bytes.wellFormed("a\ud83d\ude00b")).isEqualTo("a\ud83d\ude00b");
        assertThat(Bytes.wellFormed("\ud83d")).isEqualTo("\ufffd");
        assertThat(Bytes.wellFormed("\ude00\ud83d\ud83d\ude00\ude00")).isEqualTo("\ufffd\ufffd\ud83d\ude00\ufffd");
    }

    @Test
    void numbersAreEightBytes() {
        assertThat(Bytes.u64(258)).containsExactly(0, 0, 0, 0, 0, 0, 1, 2);
        assertThat(Bytes.concat(new byte[] {1}, new byte[0], new byte[] {2, 3})).containsExactly(1, 2, 3);
        assertThat(Bytes.sha256(new byte[] {1}, new byte[] {2})).isEqualTo(Bytes.sha256(new byte[] {1, 2}));
        assertThat(Bytes.isAscii(new byte[] {0, 127})).isTrue();
        assertThat(Bytes.isAscii(Arrays.copyOf(new byte[] {-1}, 2))).isFalse();
        assertThat(Bytes.isAscii("a\u007f")).isTrue();
        assertThat(Bytes.isAscii("a\u0080")).isFalse();
    }
}
