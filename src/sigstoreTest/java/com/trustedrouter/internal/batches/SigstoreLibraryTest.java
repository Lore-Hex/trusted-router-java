package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Authority.certificateIn;
import static com.trustedrouter.internal.batches.Authority.entryIn;
import static com.trustedrouter.internal.batches.Authority.materialIn;
import static com.trustedrouter.internal.batches.CustodyHistoryTest.AS_IT_IS;
import static com.trustedrouter.internal.batches.CustodyHistoryTest.NO_DIGEST;
import static com.trustedrouter.internal.batches.CustodyHistoryTest.NULL_DIGEST;
import static com.trustedrouter.internal.batches.CustodyHistoryTest.USUAL;
import static com.trustedrouter.internal.batches.CustodyHistoryTest.digest;
import static com.trustedrouter.internal.batches.CustodyHistoryTest.digestFor;
import static com.trustedrouter.internal.batches.CustodyHistoryTest.digestText;
import static com.trustedrouter.internal.batches.CustodyHistoryTest.followedBySpace;
import static com.trustedrouter.internal.batches.Holder.NOW;
import static com.trustedrouter.internal.batches.Refusals.refusedAt;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.trustedrouter.internal.batches.Authority.Options;
import com.trustedrouter.internal.batches.CustodyHistory.Pair;
import com.trustedrouter.internal.batches.Vectors.Case;
import dev.sigstore.KeylessVerificationException;
import dev.sigstore.TrustedRootProvider;
import dev.sigstore.tuf.RootProvider;
import dev.sigstore.tuf.SigstoreTufClient;
import java.io.IOException;
import java.io.InputStream;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.cert.CertificateException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * The real library behind {@link SigstoreLibrary}: what it verifies, what it refuses, and how its root is updated. Only
 * these tests have that library. All others run without it.
 */
class SigstoreLibraryTest {
    @TempDir
    Path folder;
    private final Authority authority = new Authority();
    private final Authority other = new Authority();
    private final Holder holder = new Holder();
    private final byte[] list = holder.list();

    private Sigstore.Root root(byte[] trusted, String signer) throws Exception {
        Path file = Files.write(Files.createTempFile(folder, "root", ".json"), trusted);
        return new SigstoreLibrary.Trusted(TrustedRootProvider.from(file).get(), SigstoreLibrary.signedBy(signer));
    }

    private Sigstore.Root root(JsonObject trusted) throws Exception {
        return root(Holder.json(trusted), CustodyBundle.SIGNER);
    }

    private static Pair pair(Authority by, byte[] raw, Consumer<Options> options, Consumer<JsonObject> edit) {
        JsonObject bundle = by.bundle(raw, options);
        edit.accept(bundle);
        return new Pair(raw, Holder.json(bundle));
    }

    private Pair pair() {
        return pair(authority, list, USUAL, AS_IT_IS);
    }

    private CheckedRecipient check(Sigstore.Root root, Pair pair) throws Exception {
        CustodyHistory history = new CustodyHistory();
        history.use(root);
        return history.check(SealingAnswer.parse(holder.answer()), holder.keySet(), NOW, List.of(Suite.X25519),
                List.of(pair));
    }

    private void refused(String what, Sigstore.Root root, Pair pair) {
        assertThat(refusedAt(4, "custody_signature_invalid", what, () -> check(root, pair)))
                .hasMessageEndingWith(": the signed list could not be verified");
    }

    // --- bundles ----------------------------------------------------------------------------------------------------------

    @TestFactory
    Stream<DynamicTest> theVectorsOfTheKeyCheck() throws Exception {
        List<Case> cases = Vectors.cases(SealingDocument.FILE, "cases");
        assertThat(cases).hasSize(54);
        Sigstore.Root root = root(SealingDocument.trustedRoot());
        return cases.stream().map(entry -> DynamicTest.dynamicTest(entry.id(),
                () -> SealingDocument.run(entry, root, Files.createTempDirectory(folder, "job"))));
    }

    @Test
    void aSignedListVerifiesAndItsExactBytesAreTheEvidence() throws Exception {
        Sigstore.Root root = root(authority.trustedRoot());
        for (Consumer<Options> options : List.<Consumer<Options>>of(USUAL, v -> v.issuerAsDer = true)) {
            for (Consumer<JsonObject> edit : List.of(AS_IT_IS, NO_DIGEST, NULL_DIGEST,
                    v -> entryIn(v).addProperty("integratedTime", NOW),
                    v -> materialIn(v).add("timestampVerificationData", new JsonObject()))) {
                Pair pair = pair(authority, list, options, edit);
                CheckedRecipient to = check(root, pair);
                assertThat(to.evidence().custodyList).isEqualTo(pair.list);
                assertThat(to.evidence().custodyBundle).isEqualTo(pair.bundle);
                assertThat(to.choice().epoch().id).isEqualTo(holder.id);
            }
        }
        Pair signed = pair();
        Sigstore.Signed verified = root.verify(Vectors.string(signed.bundle), Bytes.sha256(list));
        assertThat(verified.logTime()).isEqualTo(NOW);
        assertThat(verified.certificate()).isEqualTo(StandInSigstore.read(
                certificateIn(Vectors.parse(Vectors.string(signed.bundle))).get("rawBytes").getAsString()));
    }

    /** Another character in the middle of a text in base64, which still is one. */
    private static String changed(String text) {
        return text.substring(0, 5) + (text.charAt(5) == 'A' ? 'B' : 'A') + text.substring(6);
    }

    @Test
    void aBundleThatIsNotTheListsOwnIsRefused() throws Exception {
        record Row(String what, Consumer<Options> options, Consumer<JsonObject> edit) {}
        String signer = CustodyBundle.SIGNER;
        byte[] otherBytes = followedBySpace(list);
        String digest = Bytes.base64(Bytes.sha256(list));
        JsonArray one = new JsonArray();
        one.add(digest);
        Sigstore.Root root = root(authority.trustedRoot());
        for (Row row : List.of(
                new Row("other bytes", v -> v.brokenSignature = true, AS_IT_IS),
                new Row("a certificate that the certificate log did not sign", v -> v.brokenTimestamp = true, AS_IT_IS),
                new Row("a certificate without that log's timestamp", v -> v.withTimestamp = false, AS_IT_IS),
                new Row("a certificate that had ended at the log's time", v -> v.signedAt = NOW - 1000, AS_IT_IS),
                new Row("a certificate that had not begun", v -> v.signedAt = NOW + 1000, AS_IT_IS),
                new Row("another workflow", v -> v.identity = signer.replace("custody-list-gcp", "another"), AS_IT_IS),
                new Row("a name that the signer's matches as a pattern",
                        v -> v.identity = signer.replace("github.com", "githubxcom"), AS_IT_IS),
                new Row("a name that starts with the signer's", v -> v.identity = signer + "-2", AS_IT_IS),
                new Row("another issuer", v -> v.issuer = CustodyBundle.ISSUER + "/", AS_IT_IS),
                new Row("a log entry of another certificate", v -> v.recorded = authority.root, AS_IT_IS),
                new Row("another log time than the log signed", USUAL,
                        v -> entryIn(v).addProperty("integratedTime", Long.toString(NOW + 1))),
                new Row("a changed promise", USUAL, v -> {
                    JsonObject promise = entryIn(v).getAsJsonObject("inclusionPromise");
                    promise.addProperty("signedEntryTimestamp", changed(promise.get("signedEntryTimestamp").getAsString()));
                }),
                new Row("no proof of inclusion", USUAL, v -> entryIn(v).remove("inclusionProof")),
                new Row("a changed checkpoint", USUAL, v -> {
                    JsonObject point = entryIn(v).getAsJsonObject("inclusionProof").getAsJsonObject("checkpoint");
                    point.addProperty("envelope", point.get("envelope").getAsString().replace("\n1\n", "\n2\n"));
                }),
                new Row("a changed top of the tree", USUAL, v -> {
                    JsonObject proof = entryIn(v).getAsJsonObject("inclusionProof");
                    proof.addProperty("rootHash", changed(proof.get("rootHash").getAsString()));
                }),
                new Row("the digest of other bytes", USUAL, digestFor(otherBytes)),
                new Row("an empty digest", USUAL, digestText("")),
                new Row("no value of the digest", USUAL,
                        v -> v.getAsJsonObject("messageSignature").getAsJsonObject("messageDigest").remove("digest")),
                new Row("a digest without padding", USUAL, digestText(digest.replace("=", ""))),
                new Row("a digest that is a list of one", USUAL, digest(one)),
                new Row("another member beside the digest", USUAL, v -> v.getAsJsonObject("messageSignature")
                        .getAsJsonObject("messageDigest").addProperty("unit", 1)),
                new Row("the digest and the log entry of other bytes", v -> v.logged = otherBytes, digestFor(otherBytes)),
                new Row("no digest, over other bytes", v -> v.brokenSignature = true, NO_DIGEST),
                new Row("no digest, and the log entry of other bytes", v -> v.logged = otherBytes, NO_DIGEST),
                // Nobody asks for a timestamp of this kind. One that is there has to verify.
                new Row("a timestamp that is none", USUAL, v -> materialIn(v).add("timestampVerificationData",
                        Vectors.parse("{\"rfc3161Timestamps\":[{\"signedTimestamp\":\"" + digest + "\"}]}"))))) {
            refused(row.what, root, pair(authority, list, row.options, row.edit));
        }
        refused("another authority", root, pair(other, list, USUAL, AS_IT_IS));
        refused("another list's bundle", root, new Pair(otherBytes, pair().bundle));
    }

    /** The names are compared twice: by the library here, and by {@link CustodyBundle} with the certificate it is given. */
    @Test
    void theLibraryRefusesAnotherSignerOrIssuerItself() throws Exception {
        Sigstore.Root root = root(authority.trustedRoot());
        for (Consumer<Options> options : List.<Consumer<Options>>of(
                v -> v.identity = CustodyBundle.SIGNER + "-2",
                v -> v.identity = CustodyBundle.SIGNER.replace("github.com", "githubxcom"),
                v -> v.issuer = CustodyBundle.ISSUER + "/",
                v -> v.alsoNamed = CustodyBundle.SIGNER)) {
            String bundle = Vectors.string(pair(authority, list, options, AS_IT_IS).bundle);
            assertThatThrownBy(() -> root.verify(bundle, Bytes.sha256(list))).isInstanceOf(KeylessVerificationException.class);
        }
    }

    @Test
    void aRootNeedsTheAuthorityAndBothLogs() throws Exception {
        for (String part : List.of("certificateAuthorities", "tlogs", "ctlogs")) {
            JsonObject trusted = authority.trustedRoot();
            JsonArray ours = trusted.getAsJsonArray(part);
            JsonArray others = other.trustedRoot().getAsJsonArray(part);
            trusted.add(part, others);
            refused("another's " + part, root(trusted), pair());
            others.addAll(ours);
            check(root(trusted), pair());
            // With none of a kind it does not matter whether such a root is refused already, or each bundle under it.
            trusted.add(part, new JsonArray());
            assertThatThrownBy(() -> check(root(trusted), pair())).as("no " + part).isInstanceOf(Exception.class);
        }
    }

    /** The library looks at the start of the signer's certificate, which is a minute before the log's time here. */
    @Test
    void theAuthorityHoldsAtTheLogsTimeToo() throws Exception {
        for (long end : new long[] {NOW - 30, NOW + 30}) {
            JsonObject trusted = authority.trustedRoot();
            trusted.getAsJsonArray("certificateAuthorities").get(0).getAsJsonObject().getAsJsonObject("validFor")
                    .addProperty("end", Instant.ofEpochSecond(end).toString());
            Authority ending = new Authority(end);
            Pair signed = pair();
            Pair byEnding = pair(ending, list, USUAL, AS_IT_IS);
            if (end < NOW) {
                refused("an authority that was one until then", root(trusted), signed);
                assertThatThrownBy(() -> root(trusted).verify(Vectors.string(signed.bundle), Bytes.sha256(list)))
                        .isInstanceOf(CertificateException.class).hasMessage("no authority at the log's time");
                refused("an authority whose certificate ended", root(ending.trustedRoot()), byEnding);
            } else {
                check(root(trusted), signed);
                check(root(ending.trustedRoot()), byEnding);
            }
        }
    }

    private static byte[] released(String name) throws IOException {
        try (InputStream in = SigstoreLibraryTest.class.getResourceAsStream("/signed-release/" + name)) {
            return in.readAllBytes();
        }
    }

    @Test
    void aPublicBundleVerifiesUnderThePublicRootAndIsNoCustodyList() throws Exception {
        JsonObject files = Vectors.parse(Vectors.string(released("source.json"))).getAsJsonObject("files");
        assertThat(files.keySet()).hasSize(3);
        for (String name : files.keySet()) {
            assertThat(Bytes.hex(Bytes.sha256(released(name)))).as(name).isEqualTo(files.get(name).getAsString());
        }
        String signer = "https://github.com/Lore-Hex/quill-cloud-proxy/.github/workflows/publish-trust-gcp.yml@refs/heads/main";
        byte[] raw = released("accepted-images.json");
        byte[] bundle = released("accepted-images.json.bundle");
        Sigstore.Signed signed = root(released("trusted_root.json"), signer).verify(Vectors.string(bundle), Bytes.sha256(raw));
        assertThat(signed.certificate().getSubjectAlternativeNames()).containsExactly(List.of(6, signer));
        assertThat(signed.logTime()).isEqualTo(1_795_818_814L);
        refused("a public release", root(released("trusted_root.json"), CustodyBundle.SIGNER), new Pair(raw, bundle));
    }

    // --- the update of the root -------------------------------------------------------------------------------------------

    /** The library's own settings of an update. It notes the folder that each one is given. */
    private static final class Updates extends SigstoreTufClient.Builder {
        final List<Path> folders = new ArrayList<>();
        int started;

        Updates(SignedRepository from, RootProvider root) {
            tufMirror(from.address(), () -> {
                // The library asks only when there is no root in its folder.
                started++;
                Path folder = folders.get(folders.size() - 1);
                assertThat(folder).isDirectory();
                if (!Disk.SYSTEM.isWindows()) {
                    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(folder))).isEqualTo("rwx------");
                }
                return root.get();
            });
        }

        @Override
        public SigstoreTufClient.Builder tufCacheLocation(Path location) {
            folders.add(location);
            return super.tufCacheLocation(location);
        }

        void leftNothing(int times) {
            assertThat(started).isEqualTo(times);
            assertThat(folders).hasSize(times).doesNotHaveDuplicates().allSatisfy(each -> assertThat(each).doesNotExist());
        }
    }

    private static SigstoreLibrary library() throws Exception {
        Sigstore loaded = Sigstore.load();
        assertThat(loaded).isInstanceOf(SigstoreLibrary.class);
        return (SigstoreLibrary) loaded;
    }

    @Test
    void eachUpdateStartsAnewAndLeavesNothing() throws Exception {
        try (SignedRepository repository = new SignedRepository(authority.trustedRoot())) {
            Updates updates = new Updates(repository, () -> repository.root);
            for (int times = 1; times <= 2; times++) {
                Sigstore.Root root = library().updatedRoot(updates);
                updates.leftNothing(times);
                check(root, pair());
                refused("another authority", root, pair(other, list, USUAL, AS_IT_IS));
            }
        }
    }

    @Test
    void anUpdateThatFailsGivesNoRootAndLeavesNothing() throws Exception {
        try (SignedRepository repository = new SignedRepository(authority.trustedRoot());
                SignedRepository another = new SignedRepository(authority.trustedRoot())) {
            Updates updates = new Updates(repository, () -> another.root);
            assertThatThrownBy(() -> library().updatedRoot(updates)).as("signed by another key").isInstanceOf(Exception.class);
            updates.leftNothing(1);
            Updates changing = new Updates(repository, () -> repository.root);
            byte[] trusted = repository.files.put(repository.trusted, Holder.json(other.trustedRoot()));
            assertThatThrownBy(() -> library().updatedRoot(changing)).as("another file").isInstanceOf(Exception.class);
            repository.files.put(repository.trusted, trusted);
            repository.files.remove("/timestamp.json");
            assertThatThrownBy(() -> library().updatedRoot(changing)).as("a file that is missing").isInstanceOf(Exception.class);
            changing.leftNothing(2);
        }
    }

    /** It gets as far as its first request, for which no connection is made here. */
    @Test
    void theProductionRootIsUpdatedFromSigstoresOwnMirror() throws Exception {
        List<String> asked = new ArrayList<>();
        ProxySelector usual = ProxySelector.getDefault();
        ProxySelector.setDefault(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                asked.add(uri.getScheme() + "://" + uri.getHost());
                throw new IllegalStateException("no connection from a unit test");
            }

            @Override
            public void connectFailed(URI uri, SocketAddress address, IOException failure) {}
        });
        try {
            assertThatThrownBy(() -> library().updatedRoot()).hasStackTraceContaining("no connection from a unit test");
        } finally {
            ProxySelector.setDefault(usual);
        }
        assertThat(asked).containsOnly("https://tuf-repo-cdn.sigstore.dev");
    }

    /** A thread of a pool can have a class loader that knows nothing of the application's libraries. */
    @Test
    void theRootThatComesWithTheLibraryIsFoundFromAnyThread() throws Exception {
        RootProvider packaged = RootProvider.fromResource(SigstoreTufClient.PUBLIC_GOOD_ROOT_RESOURCE);
        Thread thread = Thread.currentThread();
        ClassLoader usual = thread.getContextClassLoader();
        thread.setContextClassLoader(ClassLoader.getPlatformClassLoader());
        try (SignedRepository repository = new SignedRepository(authority.trustedRoot())) {
            assertThatThrownBy(packaged::get).isInstanceOf(IllegalArgumentException.class);
            Updates updates = new Updates(repository, () -> {
                assertThat(packaged.get()).contains("\"signatures\"");
                return repository.root;
            });
            library().updatedRoot(updates);
            updates.leftNothing(1);
            assertThat(thread.getContextClassLoader()).isSameAs(ClassLoader.getPlatformClassLoader());
        } finally {
            thread.setContextClassLoader(usual);
        }
    }
}
