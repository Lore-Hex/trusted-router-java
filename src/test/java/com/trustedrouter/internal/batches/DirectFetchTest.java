package com.trustedrouter.internal.batches;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.trustedrouter.errors.InternalException;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.net.SocketFactory;
import javax.net.ssl.X509TrustManager;
import okhttp3.Dns;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import okio.Buffer;
import okio.GzipSink;
import okio.Okio;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** One fetch of the evidence, from a trust host on the loopback address with a certificate made here. */
class DirectFetchTest {
    private static final String URL = "https://unit.invalid/gcp/list.json";
    private static final HeldCertificate AUTHORITY =
            new HeldCertificate.Builder().certificateAuthority(0).commonName("unit").build();
    @TempDir
    Path folder;

    private final MockWebServer server = new MockWebServer();

    @AfterEach
    void stop() throws IOException { server.shutdown(); }

    private void start(String host) throws IOException {
        HeldCertificate own = new HeldCertificate.Builder().signedBy(AUTHORITY).addSubjectAlternativeName(host).build();
        server.useHttps(new HandshakeCertificates.Builder().heldCertificate(own, AUTHORITY.certificate()).build()
                .sslSocketFactory(), false);
        server.start(InetAddress.getByName("127.0.0.1"), 0);
    }

    private static X509TrustManager trusting(HeldCertificate... authorities) {
        HandshakeCertificates.Builder builder = new HandshakeCertificates.Builder();
        for (HeldCertificate one : authorities) { builder.addTrustedCertificate(one.certificate()); }
        return builder.build().trustManager();
    }

    /** The sockets of production, which reach the stand-in whatever the port. */
    private SocketFactory sockets() {
        return new DirectFetch.DirectSockets() {
            @Override
            public Socket createSocket() {
                return new Socket(Proxy.NO_PROXY) {
                    @Override
                    public void connect(SocketAddress address, int timeout) throws IOException {
                        super.connect(new InetSocketAddress("127.0.0.1", server.getPort()), timeout);
                    }
                };
            }
        };
    }

    private static final Dns NAMES = name -> List.of(InetAddress.getLoopbackAddress());

    private DirectFetch fetch(Dns names, Machine machine, long patience) {
        try {
            return new DirectFetch(trusting(AUTHORITY), sockets(), names, machine, patience);
        } catch (GeneralSecurityException missing) {
            throw new AssertionError(missing);
        }
    }

    private DirectFetch fetch() { return fetch(NAMES, Machine.REAL, DirectFetch.PATIENCE_MILLIS); }

    private static MockResponse answer(String body) { return new MockResponse().setBody(body); }

    @Test
    void itSendsNothingButItsRequestAndTakesAWholeAnswerUpToTheLimit() throws Exception {
        start("unit.invalid");
        DirectFetch fetch = fetch();
        for (int at = 0; at < 3; at++) { server.enqueue(answer("12345").setHeader("Set-Cookie", "a=b")); }
        assertThat(fetch.get(URL, 5)).isEqualTo(Vectors.utf8("12345"));
        assertThat(fetch.get(URL, 4)).isNull();
        assertThat(fetch.get(URL, 6)).isEqualTo(Vectors.utf8("12345"));
        for (int at = 0; at < 3; at++) {
            RecordedRequest request = server.takeRequest();
            assertThat(request.getRequestLine()).isEqualTo("GET /gcp/list.json HTTP/1.1");
            assertThat(request.getHeaders().toMultimap()).isEqualTo(Map.of("host", List.of("unit.invalid"),
                    "user-agent", List.of("trustedrouter-java"), "accept", List.of("application/json"),
                    "accept-encoding", List.of("identity"), "connection", List.of("close")));
            // Each on a connection of its own.
            assertThat(request.getSequenceNumber()).isZero();
        }
    }

    private void givesNothing(String what, MockResponse answer) throws Exception {
        int before = server.getRequestCount();
        server.enqueue(answer);
        long begun = System.nanoTime();
        assertThat(fetch().get(URL, 100)).as(what).isNull();
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - begun)).as(what).isLessThan(8);
        assertThat(server.getRequestCount() - before).as(what).isEqualTo(1);
    }

    @Test
    void itGivesNothingForAnyOtherAnswer() throws Exception {
        start("unit.invalid");
        givesNothing("another status", answer("1").setResponseCode(404));
        givesNothing("a part of the file", answer("1").setResponseCode(206));
        givesNothing("a redirect", answer("1").setResponseCode(302).setHeader("Location", "/other"));
        givesNothing("a redirect to another host", answer("1").setResponseCode(308)
                .setHeader("Location", "https://other.invalid/"));
        givesNothing("a question for a name", answer("1").setResponseCode(401)
                .setHeader("WWW-Authenticate", "Basic realm=\"unit\""));
        Buffer packed = new Buffer();
        try (var sink = Okio.buffer(new GzipSink(packed))) { sink.writeUtf8("1"); }
        givesNothing("a compressed body", new MockResponse().setBody(packed).setHeader("Content-Encoding", "gzip"));
        givesNothing("a body that is cut short", answer("1".repeat(50))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));
        givesNothing("a body past the limit that does not end", answer("1".repeat(5000)).setHeader("Content-Length", 1 << 20));
        givesNothing("a chunked body past the limit", new MockResponse().setChunkedBody("1".repeat(101), 10));
        givesNothing("no HTTP", new MockResponse().setStatus("no"));
        givesNothing("no answer", new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
        server.enqueue(answer("1").setHeader("Content-Encoding", "identity"));
        assertThat(fetch().get(URL, 100)).isEqualTo(Vectors.utf8("1"));
    }

    @Test
    void itTakesNoProxyAndNoCredentialFromTheProcess() throws Exception {
        start("unit.invalid");
        ProxySelector selector = ProxySelector.getDefault();
        Map<String, String> settings = Map.of("socksProxyHost", "127.0.0.1", "socksProxyPort", "1",
                "https.proxyHost", "127.0.0.1", "https.proxyPort", "1");
        ProxySelector.setDefault(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                // A socket asks for itself, and takes no other kind.
                Proxy.Type kind = "socket".equals(uri.getScheme()) ? Proxy.Type.SOCKS : Proxy.Type.HTTP;
                return List.of(new Proxy(kind, new InetSocketAddress("127.0.0.1", 1)));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress address, IOException failure) {}
        });
        settings.forEach(System::setProperty);
        try {
            server.enqueue(answer("1"));
            assertThat(fetch().get(URL, 100)).isEqualTo(Vectors.utf8("1"));
            assertThat(new DirectFetch.DirectSockets().createSocket()).satisfies(socket -> {
                socket.connect(new InetSocketAddress("127.0.0.1", server.getPort()), 5000);
                socket.close();
            });
        } finally {
            settings.keySet().forEach(System::clearProperty);
            ProxySelector.setDefault(selector);
        }
    }

    @Test
    void itChecksTheCertificateAgainstItsOwnAuthoritiesAndTheHostsName() throws Exception {
        start("other.invalid");
        assertThat(fetch().get(URL, 100)).as("a certificate for another name").isNull();
        HeldCertificate stranger = new HeldCertificate.Builder().certificateAuthority(0).commonName("unit").build();
        assertThat(new DirectFetch(trusting(stranger), sockets(), NAMES, Machine.REAL, DirectFetch.PATIENCE_MILLIS)
                .get("https://other.invalid/", 100)).as("another authority").isNull();
        // What production takes does not know the authority made here.
        X509TrustManager ofTheRuntime = DirectFetch.authoritiesIn(cacerts());
        assertThat(new DirectFetch(ofTheRuntime, sockets(), NAMES, Machine.REAL, DirectFetch.PATIENCE_MILLIS)
                .get("https://other.invalid/", 100)).as("a certificate of nobody known").isNull();
        assertThat(server.getRequestCount()).isZero();
        server.enqueue(answer("1"));
        assertThat(fetch().get("https://other.invalid/", 100)).isEqualTo(Vectors.utf8("1"));
    }

    private static File cacerts() {
        return new File(System.getProperty("java.home"), "lib/security/cacerts");
    }

    @Test
    void theAuthoritiesAreTheRuntimesOwnWhateverASettingNames() throws Exception {
        KeyStore other = KeyStore.getInstance("PKCS12");
        other.load(null, null);
        other.setCertificateEntry("unit", AUTHORITY.certificate());
        Path store = folder.resolve("other.p12");
        char[] word = "unit".toCharArray();
        try (var out = Files.newOutputStream(store)) { other.store(out, word); }
        String setting = "javax.net.ssl.trustStore";
        String before = System.getProperty(setting);
        System.setProperty(setting, store.toString());
        try {
            X509TrustManager taken = DirectFetch.authoritiesIn(cacerts());
            assertThat(taken.getAcceptedIssuers()).isNotEmpty().doesNotContain(AUTHORITY.certificate());
            assertThat(DirectFetch.ofThisRuntime()).isNotNull();
        } finally {
            if (before == null) { System.clearProperty(setting); } else { System.setProperty(setting, before); }
        }
        KeyStore empty = KeyStore.getInstance("PKCS12");
        empty.load(null, null);
        Path nothing = folder.resolve("empty.p12");
        try (var out = Files.newOutputStream(nothing)) { empty.store(out, word); }
        for (File missing : List.of(folder.resolve("none").toFile(), folder.toFile(), new File("lib/security/cacerts"),
                nothing.toFile())) {
            assertThat(catchThrowable(() -> DirectFetch.authoritiesIn(missing))).as(missing.toString())
                    .isInstanceOfAny(GeneralSecurityException.class, IOException.class);
        }
        // Nor a file that is there, when its path begins at the working directory.
        Path here = Files.createTempFile(Files.createDirectories(Path.of("build")), "unit", ".p12");
        try {
            Files.copy(cacerts().toPath(), here, StandardCopyOption.REPLACE_EXISTING);
            assertThat(DirectFetch.authoritiesIn(here.toAbsolutePath().toFile())).isNotNull();
            assertThat(catchThrowable(() -> DirectFetch.authoritiesIn(here.toFile())))
                    .isInstanceOf(GeneralSecurityException.class);
        } finally {
            Files.delete(here);
        }
    }

    @Test
    void aRuntimeWithoutItsAuthoritiesIsRefused() {
        String home = System.getProperty("java.home");
        System.setProperty("java.home", folder.toString());
        try {
            assertThat(Refusals.refusedAt(2, "trust_client_unavailable", "another home", DirectFetch::ofThisRuntime))
                    .hasMessageNotContaining(folder.toString());
        } finally {
            System.setProperty("java.home", home);
        }
    }

    // --- its time -------------------------------------------------------------------------------------------------------

    private void endsInTime(String what, DirectFetch fetch) throws Exception {
        long begun = System.nanoTime();
        assertThat(fetch.get(URL, 100)).as(what).isNull();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begun)).as(what).isBetween(990L, 8000L);
    }

    @Test
    void itEndsAfterItsTimeWhereverItIs() throws Exception {
        assertThat(DirectFetch.PATIENCE_MILLIS).isEqualTo(10_000);
        start("unit.invalid");
        // The first connection of a process can take long.
        server.enqueue(answer("12345"));
        assertThat(fetch(NAMES, Machine.REAL, DirectFetch.PATIENCE_MILLIS).get(URL, 100)).hasSize(5);
        DirectFetch fetch = fetch(NAMES, Machine.REAL, 1000);
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        endsInTime("no answer", fetch);
        server.enqueue(answer("12345").setBodyDelay(20, TimeUnit.SECONDS));
        endsInTime("no body", fetch);
        server.enqueue(answer("1".repeat(90)).throttleBody(1, 100, TimeUnit.MILLISECONDS));
        endsInTime("a body that comes slowly", fetch);
        assertThat(server.getRequestCount()).isEqualTo(4);
        CountDownLatch over = new CountDownLatch(1);
        endsInTime("a name lookup that does not return in time", fetch(name -> {
            try {
                over.await(12, TimeUnit.SECONDS);
            } catch (InterruptedException ended) {
                Thread.currentThread().interrupt();
            }
            return NAMES.lookup(name);
        }, Machine.REAL, 1000));
        over.countDown();
    }

    @Test
    void anAnswerThatEndsAfterItsTimeIsNoneThoughTheTimerComesLate() throws Exception {
        start("unit.invalid");
        for (long took : new long[] {10_000, 10_001}) {
            server.enqueue(answer("12345"));
            Machine machine = new Machine() {
                private long next;

                @Override
                long elapsed() {
                    long now = next;
                    next += took; // the whole process stood still for so long
                    return now;
                }
            };
            assertThat(fetch(NAMES, machine, DirectFetch.PATIENCE_MILLIS).get(URL, 5))
                    .isEqualTo(took == 10_000 ? Vectors.utf8("12345") : null);
        }
    }

    @Test
    void anInterruptEndsItAndItsConnection() throws Exception {
        start("unit.invalid");
        CountDownLatch closed = new CountDownLatch(1);
        SocketFactory sockets = new DirectFetch.DirectSockets() {
            @Override
            public Socket createSocket() {
                return new Socket(Proxy.NO_PROXY) {
                    @Override
                    public void connect(SocketAddress address, int timeout) throws IOException {
                        super.connect(new InetSocketAddress("127.0.0.1", server.getPort()), timeout);
                    }

                    @Override
                    public synchronized void close() throws IOException {
                        super.close();
                        closed.countDown();
                    }
                };
            }
        };
        DirectFetch fetch = new DirectFetch(trusting(AUTHORITY), sockets, NAMES, Machine.REAL, DirectFetch.PATIENCE_MILLIS);
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread caller = new Thread(() -> thrown.set(catchThrowable(() -> fetch.get(URL, 100))));
        caller.start();
        assertThat(server.takeRequest(20, TimeUnit.SECONDS)).isNotNull();
        assertThat(closed.getCount()).isEqualTo(1);
        caller.interrupt();
        caller.join(8000);
        assertThat(caller.isAlive()).isFalse();
        Consumer<Throwable> cancelled = failure -> assertThat(failure).isInstanceOf(InternalException.class)
                .hasMessage("TrustedRouter request cancelled");
        cancelled.accept(thrown.get());
        assertThat(closed.await(8, TimeUnit.SECONDS)).isTrue();
        // One that was ended before sends nothing, and does not begin to.
        Thread.currentThread().interrupt();
        Throwable before = catchThrowable(() -> fetch.get(URL, 100));
        assertThat(Thread.interrupted()).isTrue();
        cancelled.accept(before);
        Machine ended = new Machine() {
            @Override
            void requireRunning() throws IOException { throw new InternalException(499, "TrustedRouter request cancelled", null); }
        };
        cancelled.accept(catchThrowable(() -> fetch(NAMES, ended, 2000).get(URL, 100)));
        assertThat(server.getRequestCount()).isEqualTo(1);
    }
}
