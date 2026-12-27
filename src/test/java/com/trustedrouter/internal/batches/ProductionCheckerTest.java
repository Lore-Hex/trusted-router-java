package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Holder.NOW;
import static com.trustedrouter.internal.batches.Holder.json;
import static com.trustedrouter.internal.batches.ProductionChecker.BUNDLE_PATH;
import static com.trustedrouter.internal.batches.ProductionChecker.LIST_PATH;
import static com.trustedrouter.internal.batches.Refusals.refusedAt;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import com.trustedrouter.errors.InternalException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The production check: what it fetches and in what order, and when it updates the Sigstore root. */
class ProductionCheckerTest {
    private static final String GOOGLE = "https://www.googleapis.com/service_accounts/v1/metadata/jwk/"
            + "signer@confidentialspace-sign.iam.gserviceaccount.com";
    private static final String PRIMARY = "https://trust.trustedrouter.com";
    private static final String MIRROR = "https://trust.quill.lorehex.co";

    private final Authority authority = new Authority();
    private final Holder holder = new Holder();
    private final Map<String, byte[]> answers = Collections.synchronizedMap(new HashMap<>());
    private final List<String> fetched = Collections.synchronizedList(new ArrayList<>());
    private final World.Time time = new World.Time();
    private final StandInSigstore library = StandInSigstore.of(authority);
    private final ProductionChecker checker = checker(30_000);

    ProductionCheckerTest() {
        byte[] list = holder.list();
        byte[] bundle = bundle(list);
        answers.put(GOOGLE, json(holder.keySet()));
        for (String host : List.of(PRIMARY, MIRROR)) {
            answers.put(host + LIST_PATH, list);
            answers.put(host + BUNDLE_PATH, bundle);
        }
    }

    private ProductionChecker checker(long patience) {
        TrustFetch table = (url, limit) -> {
            fetched.add(url + " " + limit);
            return answers.get(url);
        };
        return new ProductionChecker(time, () -> table, () -> library, patience);
    }

    private byte[] bundle(byte[] list) { return json(authority.bundle(list)); }

    private byte[] newer() {
        return holder.list(value -> value.addProperty("issued_at", NOW - 3500));
    }

    private CheckedRecipient check(ProductionChecker by) throws IOException {
        return by.check(holder.answer(), NOW, List.of(Suite.X25519));
    }

    private CheckedRecipient check() throws IOException { return check(checker); }

    private static String decided(ProductionChecker by, CheckedRecipient to) throws Exception {
        return by.decide(to, new World.Time(), () -> "made");
    }

    // --- what is fetched ----------------------------------------------------------------------------------------------

    @Test
    void itFetchesGooglesKeySetThenEachHostsListAndBundleWithinTheirLimits() throws Exception {
        CheckedRecipient to = check();
        assertThat(to.choice().epoch().id).isEqualTo(holder.id);
        assertThat(fetched).containsExactly(GOOGLE + " 262144",
                "https://trust.trustedrouter.com/gcp/custody-accepted.json 16384",
                "https://trust.trustedrouter.com/gcp/custody-accepted.json.bundle 65536",
                "https://trust.quill.lorehex.co/gcp/custody-accepted.json 16384",
                "https://trust.quill.lorehex.co/gcp/custody-accepted.json.bundle 65536");
        assertThat(decided(checker, to)).isEqualTo("made");
    }

    @Test
    void withoutTheLibraryItRefusesAtStep4BeforeAnythingIsFetched() {
        ProductionChecker without = new ProductionChecker(time, () -> { throw new AssertionError("it fetched"); },
                () -> { throw Check.refuse(4, "sigstore_missing", "none"); }, 30_000);
        refusedAt(4, "sigstore_missing", "before a create", without::ready);
        refusedAt(4, "sigstore_missing", "at a check",
                () -> without.check(Vectors.utf8("no"), NOW, List.of(Suite.X25519)));
        // The tests of this library run without the optional one.
        refusedAt(4, "sigstore_missing", "in production", ProductionChecker.OF_THIS_PROCESS::ready);
    }

    @Test
    void anAnswerOutOfItsFormIsRefusedBeforeAnythingIsFetched() {
        refusedAt(1, "invalid_envelope", "no JSON",
                () -> checker.check(Vectors.utf8("no"), NOW, List.of(Suite.X25519)));
        assertThat(fetched).isEmpty();
        assertThat(library.updates).isZero();
    }

    @Test
    void aKeySetThatCannotBeUsedRefusesAtStep2() {
        for (String keys : new String[] {null, "no", "[]", "{}", "{\"keys\":{}}", "{\"keys\":[],\"keys\":[]}"}) {
            fetched.clear();
            answers.put(GOOGLE, keys == null ? null : Vectors.utf8(keys));
            refusedAt(2, "attestation_keys_unavailable", String.valueOf(keys), this::check);
            assertThat(fetched).hasSize(1);
        }
    }

    @Test
    void aKeySetIsTakenUpToItsLimit() throws Exception {
        answers.put(GOOGLE, Vectors.filled(json(holder.keySet()), 256 * 1024));
        assertThat(check().choice().epoch().id).isEqualTo(holder.id);
        answers.put(GOOGLE, Vectors.filled(json(holder.keySet()), 256 * 1024 + 1));
        refusedAt(2, "attestation_keys_unavailable", "over 256 KiB", this::check);
    }

    @Test
    void aHostThatFailsEitherFileSuppliesNoPair() throws Exception {
        byte[] list = newer();
        for (String missing : List.of(LIST_PATH, BUNDLE_PATH)) {
            Map<String, byte[]> before = Map.copyOf(answers);
            answers.put(PRIMARY + LIST_PATH, list);
            answers.put(PRIMARY + BUNDLE_PATH, bundle(list));
            answers.remove(PRIMARY + missing);
            assertThat(check().freshness().list().issuedAt()).isEqualTo(NOW - 3600);
            answers.remove(MIRROR + missing);
            refusedAt(4, "custody_list_unavailable", missing, this::check);
            answers.putAll(before);
        }
    }

    @Test
    void pairsAreNeverMixed() {
        byte[] list = newer();
        answers.put(PRIMARY + LIST_PATH, list);
        answers.put(MIRROR + BUNDLE_PATH, bundle(list));
        refusedAt(4, "custody_signature_invalid", "each bundle at the other host", this::check);
        answers.remove(PRIMARY + BUNDLE_PATH);
        answers.remove(MIRROR + LIST_PATH);
        refusedAt(4, "custody_list_unavailable", "a list here and its bundle there", this::check);
    }

    @Test
    void theFetcherIsMadeOnceAndWhatItRefusesGoesOn() throws Exception {
        List<String> made = new ArrayList<>();
        ProductionChecker counting = new ProductionChecker(time, () -> {
            made.add("fetcher");
            return (url, limit) -> answers.get(url);
        }, () -> library, 30_000);
        assertThat(made).isEmpty();
        check(counting);
        check(counting);
        assertThat(made).hasSize(1);
        ProductionChecker without = new ProductionChecker(time,
                () -> { throw Check.refuse(2, "trust_client_unavailable", "none"); }, () -> library, 30_000);
        refusedAt(2, "trust_client_unavailable", "no authorities", () -> check(without));
    }

    /** This is all that the sources read of the platform. No option, variable or property changes a check or skips one. */
    @Test
    void nothingOutsideTheCodeChangesACheck() throws Exception {
        Pattern outside = Pattern.compile("getenv|getProperty\\([^,)]*|TrustedRouterOptions|ServiceLoader|Class\\.forName\\([^)]*");
        List<String> found = new ArrayList<>();
        for (String folder : List.of("batches", "internal/batches")) {
            try (Stream<Path> files = Files.list(Path.of("src/main/java/com/trustedrouter", folder))) {
                for (Path file : files.toList()) {
                    outside.matcher(Files.readString(file)).results()
                            .forEach(use -> found.add(file.getFileName() + " " + use.group()));
                }
            }
        }
        assertThat(found).containsExactlyInAnyOrder("Disk.java getProperty(\"os.name\"", "DirectFetch.java getProperty(\"java.home\"",
                "Sigstore.java Class.forName(\"com.trustedrouter.internal.batches.SigstoreLibrary\"");
    }

    // --- the root's updates --------------------------------------------------------------------------------------------

    private CheckedRecipient at(long now, int updates) throws IOException {
        time.unix = now;
        CheckedRecipient to = check();
        assertThat(library.updates).as("at %d", now - NOW).isEqualTo(updates);
        return to;
    }

    @Test
    void theRootIsUpdatedAtTheFirstCheckThenAfter12HoursOrWhenTheClockHasGoneBack() throws Exception {
        at(NOW, 1);
        CheckedRecipient to = at(NOW + 43_199, 1);
        at(NOW + 43_200, 2);
        refusedAt(4, "sigstore_root_changed", "a key from before", () -> decided(checker, to));
        at(NOW + 43_199, 3);
        at(NOW + 43_199, 3);
    }

    private static final String OUTDATED = "could not be updated: the root in use may be outdated";

    private void unsigned(String what, boolean isFallback) {
        SealingKeyException refusal = refusedAt(4, "custody_signature_invalid", what, this::check);
        assertThat(refusal.getMessage()).as(what)
                .endsWith(isFallback ? OUTDATED : "the signed list could not be verified");
    }

    @Test
    void anUpdateThatFailsKeepsTheRootInUseAndIsTriedAgainAfter10Minutes() throws Exception {
        Callable<Sigstore.Root> working = library.update;
        byte[] signed = answers.get(MIRROR + BUNDLE_PATH);
        check();
        CheckedRecipient to = check();
        time.unix += 43_200;
        library.update = () -> { throw new IOException("no network"); };
        answers.remove(PRIMARY + BUNDLE_PATH);
        answers.put(MIRROR + BUNDLE_PATH, json(authority.bundle(holder.list(), options -> options.issuer = "x")));
        unsigned("the first failure", true);
        assertThat(library.updates).isEqualTo(2);
        time.unix += 599;
        unsigned("a moment too early", true);
        assertThat(library.updates).isEqualTo(2);
        time.unix += 1;
        unsigned("the second failure", true);
        assertThat(library.updates).isEqualTo(3);
        // A failed update changes no root, so a key checked before it can be decided on.
        assertThat(decided(checker, to)).isEqualTo("made");
        time.unix += 600;
        library.update = working;
        unsigned("a new root", false);
        assertThat(library.updates).isEqualTo(4);
        answers.put(MIRROR + BUNDLE_PATH, signed);
        assertThat(decided(checker, check())).isEqualTo("made");
        refusedAt(4, "sigstore_root_changed", "a key from before", () -> decided(checker, to));
    }

    @Test
    void withoutAnyRootTheCheckRefusesAndTheNextOneTriesAgainAtOnce() throws Exception {
        Callable<Sigstore.Root> working = library.update;
        for (Callable<Sigstore.Root> failing : List.<Callable<Sigstore.Root>>of(
                () -> { throw new IOException("no network"); }, () -> { throw new NoClassDefFoundError("a part"); },
                () -> null)) {
            library.update = failing;
            int before = library.updates;
            assertThat(refusedAt(4, "sigstore_root_unavailable", "no root", this::check))
                    .hasMessageContaining("trust root could not be updated");
            assertThat(library.updates).isEqualTo(before + 1);
        }
        library.update = working;
        assertThat(decided(checker, check())).isEqualTo("made");
        assertThat(library.updates).isEqualTo(4);
        check();
        assertThat(library.updates).isEqualTo(4);
    }

    @Test
    void anUpdateThatEndsWithAnErrorHasFailedLikeAnyOther() throws Exception {
        Callable<Sigstore.Root> working = library.update;
        Callable<Sigstore.Root> failing = () -> { throw new StackOverflowError("unit"); };
        library.update = failing;
        assertThat(catchThrowable(this::check)).isInstanceOf(StackOverflowError.class);
        library.update = working;
        assertThat(decided(checker, check())).isEqualTo("made");
        assertThat(library.updates).isEqualTo(2);
        // With a root in use the next one is due 10 minutes later, and the root serves until then.
        time.unix += 43_200;
        library.update = failing;
        assertThat(catchThrowable(this::check)).isInstanceOf(StackOverflowError.class);
        assertThat(decided(checker, check())).isEqualTo("made");
        assertThat(library.updates).isEqualTo(3);
        time.unix += 600;
        library.update = working;
        assertThat(decided(checker, check())).isEqualTo("made");
        assertThat(library.updates).isEqualTo(4);
    }

    @Test
    void anUpdateIsCountedFromItsEnd() throws Exception {
        library.update = () -> {
            time.unix += 100;
            return StandInSigstore.rootOf(authority);
        };
        check();
        time.unix += 43_199;
        check();
        assertThat(library.updates).isEqualTo(1);
        time.unix += 1;
        check();
        assertThat(library.updates).isEqualTo(2);
    }

    /** Checks on a thread of its own, and gives the key or what was thrown. */
    private final class Checking {
        final AtomicReference<CheckedRecipient> key = new AtomicReference<>();
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final Thread thread;

        Checking(ProductionChecker by) {
            thread = new Thread(() -> thrown.set(catchThrowable(() -> key.set(check(by)))));
            thread.start();
        }

        void ended() throws InterruptedException {
            thread.join(20_000);
            assertThat(thread.isAlive()).isFalse();
        }
    }

    private static void waits(Checking one) throws InterruptedException {
        while (one.thread.getState() != Thread.State.TIMED_WAITING) { Thread.sleep(1); }
    }

    @Test
    void checksAtTheSameTimeShareOneUpdateWhichGoesOnWhenOneIsEnded() throws Exception {
        CountDownLatch begun = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        library.update = () -> {
            begun.countDown();
            release.await();
            return StandInSigstore.rootOf(authority);
        };
        List<Checking> all = List.of(new Checking(checker), new Checking(checker), new Checking(checker));
        assertThat(begun.await(20, TimeUnit.SECONDS)).isTrue();
        for (Checking one : all) { waits(one); }
        Checking ended = all.get(0);
        ended.thread.interrupt();
        ended.ended();
        assertThat(ended.thrown.get()).isInstanceOf(InternalException.class).hasMessage("TrustedRouter request cancelled");
        assertThat(all.get(1).thread.isAlive()).isTrue();
        release.countDown();
        for (Checking one : all.subList(1, 3)) {
            one.ended();
            assertThat(one.thrown.get()).isNull();
            assertThat(decided(checker, one.key.get())).isEqualTo("made");
        }
        assertThat(library.updates).isEqualTo(1);
    }

    @Test
    void anUpdateThatRunsOutOfItsTimeHasFailedWhateverItGivesLater() throws Exception {
        ProductionChecker impatient = checker(50);
        CountDownLatch ignored = new CountDownLatch(1);
        CountDownLatch over = new CountDownLatch(1);
        Sigstore.Root late = (bundle, sha256) -> { throw new AssertionError("a root that came too late was used"); };
        library.update = () -> {
            try {
                ignored.await();
                return null;
            } catch (InterruptedException givenUp) {
                over.countDown();
                return late;
            }
        };
        refusedAt(4, "sigstore_root_unavailable", "too slow", () -> check(impatient));
        assertThat(over.await(20, TimeUnit.SECONDS)).isTrue();
        library.update = () -> StandInSigstore.rootOf(authority);
        assertThat(decided(impatient, check(impatient))).isEqualTo("made");
        assertThat(ProductionChecker.UPDATE_PATIENCE_MILLIS).isEqualTo(30_000);
    }

    @Test
    void aCheckThatWasEndedStartsNoUpdate() {
        Consumer<ProductionChecker> ended = by -> {
            Thread.currentThread().interrupt();
            Throwable thrown = catchThrowable(() -> check(by));
            assertThat(Thread.interrupted()).isTrue();
            assertThat(thrown).isInstanceOf(InternalException.class).hasMessage("TrustedRouter request cancelled");
        };
        ended.accept(checker);
        assertThat(library.updates).isZero();
    }
}
