package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Vectors.hex;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.trustedrouter.batches.SealedCryptoUnavailableException;
import com.trustedrouter.internal.Transport;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.random.RandomGenerator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** HPKE and the platform's cryptography, beside the vectors that {@link SharedVectorsTest} runs. */
class HpkeTest {
    private static final byte[] NONE = new byte[0];
    private static final SecureRandom RANDOM = new SecureRandom();

    private static Hpke.KeyPair pair() throws GeneralSecurityException {
        return Hpke.KeyPair.fromSeed(Hpke.randomBytes(RANDOM, 32));
    }

    private static byte[] open(Hpke.KeyPair recipient, byte[] enc, byte[] info, byte[] aad, byte[] sealed)
            throws GeneralSecurityException {
        return Hpke.open(Hpke.decapsulate(recipient, enc), info, aad, sealed);
    }

    private static JsonObject odd() throws IOException {
        return JsonParser.parseString(Files.readString(Path.of("src/test/resources/odd-encodings.json")))
                .getAsJsonObject();
    }

    @Test
    void contextsAreFreshAndAnswersAuthenticated() throws Exception {
        Hpke.KeyPair recipient = pair();
        byte[] info = new byte[70_000];
        byte[] aad = {4};
        byte[] body = Bytes.ascii("example");
        Hpke.Sender one = Hpke.begin(recipient.publicHalf, info, RANDOM);
        Hpke.Sender two = Hpke.begin(recipient.publicHalf, info, RANDOM);
        assertThat(one.enc).isNotEqualTo(two.enc);
        byte[] first = one.seal(aad, body);
        assertThat(open(recipient, one.enc, info, aad, first)).isEqualTo(body);
        assertThat(open(recipient, two.enc, info, NONE, two.seal(NONE, NONE))).isEmpty();
        byte[] altered = first.clone();
        altered[0] ^= 1;
        byte[] tag = first.clone();
        tag[tag.length - 1] ^= 1;
        for (byte[] bad : List.of(altered, tag, Arrays.copyOf(first, 15), NONE, one.seal(aad, body))) {
            assertThatThrownBy(() -> open(recipient, one.enc, info, aad, bad)).isInstanceOf(GeneralSecurityException.class);
        }
        for (Object[] other : new Object[][] {{recipient, two.enc, info, aad}, {pair(), one.enc, info, aad},
                {recipient, one.enc, new byte[1], aad}, {recipient, one.enc, info, NONE}}) {
            assertThatThrownBy(() -> open((Hpke.KeyPair) other[0], (byte[]) other[1], (byte[]) other[2],
                    (byte[]) other[3], first)).isInstanceOf(GeneralSecurityException.class);
        }
    }

    @Test
    void aSenderIsClosedByAFailure() throws Exception {
        Hpke.Sender sender = Hpke.begin(pair().publicHalf, NONE, RANDOM);
        sender.seal(NONE, NONE);
        assertThatThrownBy(() -> sender.seal(null, NONE)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> sender.seal(NONE, NONE)).isInstanceOf(GeneralSecurityException.class)
                .hasMessage("Closed HPKE sender");
    }

    @Test
    void everyMessageHasItsOwnNonce() throws Exception {
        Hpke.Schedule schedule = new Hpke.Schedule(new byte[32], NONE);
        byte[] base = schedule.baseNonce.clone();
        assertThat(schedule.nonce(0)).isEqualTo(base);
        byte[] next = schedule.nonce(0x0102);
        base[10] ^= 1;
        base[11] ^= 2;
        assertThat(next).isEqualTo(base);
        assertThatThrownBy(() -> schedule.nonce(-1)).isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    void anX25519HalfHas32Bytes() throws Exception {
        Hpke.KeyPair recipient = pair();
        for (byte[] wrong : List.of(new byte[31], new byte[33], NONE)) {
            assertThatThrownBy(() -> Hpke.KeyPair.ofPrivate(wrong)).hasMessage("Invalid X25519 input");
            assertThatThrownBy(() -> Hpke.KeyPair.fromSeed(wrong)).hasMessage("Invalid X25519 input");
            assertThatThrownBy(() -> Hpke.begin(wrong, NONE, RANDOM)).hasMessage("Invalid X25519 input");
            assertThatThrownBy(() -> Hpke.decapsulate(recipient, wrong)).hasMessage("Invalid X25519 input");
            assertThatThrownBy(() -> Hpke.requireUsable(wrong)).hasMessage("Invalid X25519 input");
            assertThatThrownBy(() -> new Hpke.Schedule(wrong, NONE)).hasMessage("Invalid X25519 input");
        }
    }

    @Test
    void oddX25519HalvesAreReadAsTheOtherClientsReadThem() throws Exception {
        byte[] scalar = new byte[32];
        Arrays.fill(scalar, (byte) 1);
        int refused = 0;
        for (Vectors.Case entry : Vectors.cases(odd().get("x25519"))) {
            byte[] half = hex(entry.text("public"));
            if (!entry.value().get("expect").isJsonNull()) {
                assertThat(Bytes.hex(Hpke.exchange(scalar, half))).as(entry.id()).isEqualTo(entry.text("expect"));
                Opener.requireUsable(Suite.X25519, half);
                continue;
            }
            refused++;
            // A result of zeros only is refused in every direction: checking a key, sealing and opening.
            assertThatThrownBy(() -> Hpke.exchange(scalar, half)).as(entry.id()).isInstanceOf(GeneralSecurityException.class);
            Refusals.refused("public_key_unusable", () -> Opener.requireUsable(Suite.X25519, half));
            assertThatThrownBy(() -> Hpke.begin(half, NONE, RANDOM)).isInstanceOf(GeneralSecurityException.class);
            Opener opener = Opener.withSeed(Suite.X25519, new byte[32]);
            Refusals.refused("hpke_open", () -> opener.open(half, NONE, new byte[17]));
        }
        assertThat(refused).isEqualTo(14);
    }

    /**
     * The JDK can be stricter than the others with a public key: it takes none in a spelling that is not the
     * one of RFC 8032 (a number that is not reduced, or a zero with a sign). Only points of small order have
     * another spelling, no gateway makes such a key, and what one signs is then not believed.
     */
    @Test
    void oddEd25519EncodingsAreJudgedAsTheOtherClientsJudgeThem() throws Exception {
        List<String> stricter = new ArrayList<>();
        for (Vectors.Case entry : Vectors.cases(odd().get("ed25519"))) {
            boolean signed = CryptoSupport.isSigned(hex(entry.text("public")), hex(entry.text("message")),
                    hex(entry.text("signature")));
            boolean expected = entry.value().get("expect").getAsBoolean();
            if (expected && !signed) {
                stricter.add(entry.text("name"));
            } else {
                assertThat(signed).as(entry.id()).isEqualTo(expected);
            }
        }
        assertThat(stricter).isSubsetOf("key_is_the_neutral_element_with_y_plus_p", "key_is_the_neutral_element_with_a_sign",
                "key_of_order_two_with_a_sign", "key_of_order_four_with_y_plus_p");
    }

    @Test
    void aSignatureHas64BytesAndAKey32() throws Exception {
        byte[] message = {1};
        byte[] signature = Vectors.sign("epoch", message);
        byte[] signer = Vectors.signing("epoch");
        assertThat(CryptoSupport.isSigned(signer, message, signature)).isTrue();
        assertThat(CryptoSupport.isSigned(signer, message, Arrays.copyOf(signature, 65))).isFalse();
        assertThat(CryptoSupport.isSigned(signer, message, Arrays.copyOf(signature, 63))).isFalse();
        assertThat(CryptoSupport.isSigned(signer, message, NONE)).isFalse();
        assertThat(CryptoSupport.isSigned(Arrays.copyOf(signer, 31), message, signature)).isFalse();
        Random random = new Random(7);
        for (int round = 0; round < 300; round++) {
            byte[] odd = signature.clone();
            odd[random.nextInt(64)] ^= (byte) (1 << random.nextInt(8));
            assertThat(CryptoSupport.isSigned(signer, message, odd)).isFalse();
            byte[] any = new byte[32];
            random.nextBytes(any);
            assertThat(CryptoSupport.isSigned(any, message, signature)).isFalse();
        }
    }

    @Test
    void aPlatformThatLacksOneIsNamed() {
        assertThatCode(CryptoSupport::require).doesNotThrowAnyException();
        assertThatThrownBy(() -> CryptoSupport.need("X25519", () -> { throw new NoSuchAlgorithmException("XDH"); }))
                .isInstanceOfSatisfying(SealedCryptoUnavailableException.class,
                        error -> assertThat(error.getReason()).isEqualTo("crypto_unavailable"))
                .hasMessage("this Java platform has no X25519, which sealed batches need");
    }

    /** Sealing with given randomness is for this package's tests. Nothing that the library publishes leads to it. */
    @Test
    void nothingPublicTakesRandomness() throws Exception {
        List<String> found = new ArrayList<>();
        int looked = 0;
        for (Class<?> type : published()) {
            List<Executable> members = new ArrayList<>(List.<Method>of(type.getDeclaredMethods()));
            members.addAll(List.<Constructor<?>>of(type.getDeclaredConstructors()));
            for (Executable member : members) {
                looked++;
                if (!Modifier.isPublic(member.getModifiers()) && !Modifier.isProtected(member.getModifiers())) { continue; }
                for (Class<?> parameter : member.getParameterTypes()) {
                    if (RandomGenerator.class.isAssignableFrom(parameter)
                            || parameter.getName().contains("internal.batches")) { found.add(member.toString()); }
                }
            }
        }
        assertThat(looked).isGreaterThan(100);
        // The telemetry's jitter has a source of its own, which has nothing to do with sealing. One of the others takes
        // a client's runtime, which is made from the client's transport and nothing else. The last one takes a batch.
        assertThat(found).allMatch(member -> member.contains("TelemetryReporter$Builder.random(")
                || member.endsWith("Batches(" + BatchRuntime.class.getName() + ")")
                || member.contains("BatchRuntime.create(" + NewBatch.class.getName() + ")"));
        assertThat(BatchRuntime.class.getConstructors()).hasSize(1);
        assertThat(BatchRuntime.class.getConstructors()[0].getParameterTypes()).containsExactly(Transport.class);
        assertThat(published().stream().filter(type -> type.getName().contains("internal.batches")))
                .containsExactlyInAnyOrder(BatchRuntime.class, OpenBatch.class, NewBatch.class, RequestItem.class);
        assertThat(OpenBatch.class.getConstructors()).isEmpty();
    }

    /** Every public class of the library that a program can name. */
    private static List<Class<?>> published() throws Exception {
        Path root = Path.of("src/main/java");
        List<Class<?>> types = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")
                    && !path.endsWith("package-info.java")).toList()) {
                String name = root.relativize(file).toString().replaceAll("\\.java$", "").replaceAll("[/\\\\]", ".");
                // Only loaded: one class needs the optional Sigstore library for more than that.
                add(Class.forName(name, false, HpkeTest.class.getClassLoader()), types);
            }
        }
        return types;
    }

    private static void add(Class<?> type, List<Class<?>> types) {
        if (!Modifier.isPublic(type.getModifiers())) { return; }
        types.add(type);
        for (Class<?> nested : type.getDeclaredClasses()) { add(nested, types); }
    }
}
