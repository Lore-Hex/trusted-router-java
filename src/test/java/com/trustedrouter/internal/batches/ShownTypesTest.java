package com.trustedrouter.internal.batches;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonObject;
import com.trustedrouter.batches.SealedBatchResult;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedBatchStatus;
import com.trustedrouter.internal.SingleSender;
import com.trustedrouter.internal.SingleSender.Reply;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import okhttp3.tls.HeldCertificate;
import org.junit.jupiter.api.Test;

/**
 * What the types of batches show of themselves. A log, a debugger or a careless message writes a value with its {@code
 * toString}, and that of a record shows everything in it, unless the record has another one. So each type that has a
 * {@code toString} is looked at here, by its name, and a new one fails until it is in one of the two lists.
 */
class ShownTypesTest {
    private static final String WORDS = "unit words";
    /** These show what they hold, or a part of it. Each has its reason why nothing in that is of a request or an answer. */
    private static final Map<String, String> SHOWN = Map.ofEntries(
            entry("batches.AsyncSealedBatchJob", "the batch's id, and the path that the caller gave"),
            entry("batches.ReplacedBatch", "the same, and what kind of thing was found"),
            entry("batches.SealedBatchJob", "the batch's id, and the path that the caller gave"),
            entry("batches.SealedBatchSummary", "the counts and dates that the epoch signed"),
            entry("batches.SealedBatchUsage", "counts of tokens and a cost"),
            entry("internal.batches.Attestation$Times", "times"),
            entry("internal.batches.Check", "a step and a reason of this library's own"),
            entry("internal.batches.CheckedRecipient$Freshness", "times and numbers, and parts that show nothing"),
            entry("internal.batches.CustodyHistory$Root", "a number and a flag, and a part that shows nothing"),
            entry("internal.batches.CustodyHistory$Selection", "parts that show nothing"),
            entry("internal.batches.Disk$Info", "what the system says of a file: its kind, size, number and time"),
            entry("internal.batches.EpochDocument$Choice", "the name of a suite, and parts that show nothing"),
            entry("internal.batches.JobCreator$Decided", "parts that show nothing"),
            entry("internal.batches.JobFile$Limits", "two numbers"),
            entry("internal.batches.JobFile$Replaces", "the path that the caller gave, and a part that shows nothing"),
            entry("internal.batches.JobFiles$Changed", "parts that show nothing"),
            entry("internal.batches.JobPlace", "paths that the caller gave"),
            entry("internal.batches.ProductionChecker$Attempt", "a time and a flag"),
            entry("internal.batches.Schema$Field", "names of the format's own"),
            entry("internal.batches.SealingAnswer$Attested", "parts that show nothing"),
            entry("internal.batches.SpelledNumber", "a number of an answer: the JSON library writes one by its toString"));

    /** These hold something of a request, an answer, a document or a key. This is all that each of them shows. */
    private static Map<String, Object> hiding() throws Exception {
        byte[] bytes = Vectors.utf8(WORDS);
        JsonObject json = new JsonObject();
        json.addProperty(WORDS, WORDS);
        Constructor<?> answer = Class.forName(JobReader.class.getName() + "$Answer").getDeclaredConstructors()[0];
        answer.setAccessible(true);
        return Map.ofEntries(
                entry("Answer[]", answer.newInstance(json, 1.0)),
                entry("Detail[1]", new ApiAnswers.Detail(1, WORDS, WORDS)),
                entry("Claims", new Attestation.Claims(new Attestation.Times(1, 2, null), WORDS, WORDS)),
                entry("CheckedRecipient",
                        new CheckedRecipient(null, WORDS, new SealingEvidence(bytes, WORDS, bytes, bytes), null)),
                entry("CreateAnswer[STOPPED]", new CreateAnswer(CreateAnswer.Kind.STOPPED, WORDS, WORDS, WORDS, WORDS)),
                entry("CustodyList", new CustodyList(1, 2, List.of(WORDS), WORDS)),
                entry("Proof[receipt]", new JobReader.Proof("receipt", WORDS)),
                entry("Signed",
                        new Sigstore.Signed(new HeldCertificate.Builder().commonName(WORDS).build().certificate(), 1)),
                entry("SealedBatchResult{index=1, run=9-1}", new SealedBatchResult(1, WORDS, json, json, "9-1", bytes)),
                entry("SealedBatchStatus{id=batch_1, state=accepted, receiptVerified=true, summary=null, replaced=null}",
                        new SealedBatchStatus("batch_1", SealedBatchState.ACCEPTED, WORDS, json, null, true, null, null)));
    }

    private static String name(Class<?> type) {
        return type.getName().substring("com.trustedrouter.".length());
    }

    /** Every class of the two packages, and those in which the bytes of a request and of its answer go through. */
    private static List<Class<?>> types() throws Exception {
        List<Class<?>> types = new ArrayList<>(List.of(SingleSender.Message.class, Reply.class));
        Path compiled = Path.of(Disk.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        for (String part : List.of("com.trustedrouter.batches", "com.trustedrouter.internal.batches")) {
            try (Stream<Path> files = Files.list(compiled.resolve(part.replace('.', '/')))) {
                for (Path file : files.toList()) {
                    String type = file.getFileName().toString().replace(".class", "");
                    // It needs a library that is not here. There is only its text to look at.
                    if (type.startsWith("SigstoreLibrary")) { continue; }
                    types.add(Class.forName(part + "." + type, false, ShownTypesTest.class.getClassLoader()));
                }
            }
        }
        assertThat(Files.readString(Path.of("src/main/java/com/trustedrouter/internal/batches/SigstoreLibrary.java")))
                .contains("final class SigstoreLibrary").doesNotContain("record ", "toString()");
        return types;
    }

    @Test
    void everyTypeThatShowsSomethingIsKnownHere() throws Exception {
        Set<String> found = new TreeSet<>();
        for (Class<?> type : types()) {
            // An enum has words of this library's own, and an interface has no toString.
            if (type.isEnum() || type.isInterface()) { continue; }
            Class<?> shownBy = type.getMethod("toString").getDeclaringClass();
            if (shownBy == type) {
                found.add(name(type));
            } else {
                // Its name and a number, or the message of an exception, which the tests of each error look at.
                assertThat(shownBy).as(type.getName()).isIn(Object.class, Throwable.class);
            }
        }
        Set<String> known = new TreeSet<>(SHOWN.keySet());
        for (Object one : hiding().values()) { assertThat(known.add(name(one.getClass()))).isTrue(); }
        assertThat(found).hasSizeGreaterThan(20).isEqualTo(known);
    }

    @Test
    void whatHoldsSomethingOfARequestOrAnAnswerShowsNoneOfIt() throws Exception {
        for (Map.Entry<String, Object> one : hiding().entrySet()) {
            assertThat(one.getValue()).as(name(one.getValue().getClass())).hasToString(one.getKey());
        }
    }
}
