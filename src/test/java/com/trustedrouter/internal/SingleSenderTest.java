package com.trustedrouter.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.trustedrouter.TrustedRouterOptions;
import com.trustedrouter.errors.InternalException;
import com.trustedrouter.internal.SingleSender.Message;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Call;
import okhttp3.Cookie;
import okhttp3.CookieJar;
import okhttp3.EventListener;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import okio.Buffer;
import okio.BufferedSource;
import okio.GzipSink;
import okio.Okio;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/** What goes out for a sealed batch, over a real connection: each request once, whatever becomes of it. */
class SingleSenderTest {
    private static final String CREATE = "/api/beta/batches";
    private final MockWebServer server = new MockWebServer();

    @BeforeEach
    void start() throws IOException { server.start(); }

    @AfterEach
    void stop() throws IOException { server.shutdown(); }

    private TrustedRouterOptions.Builder options() {
        return TrustedRouterOptions.builder().apiKey("unit-caller").baseUrl(server.url("/v1").toString());
    }

    private static SingleSender sender(TrustedRouterOptions.Builder options) {
        return new Transport(options.build()).singleSender();
    }

    private static byte[] utf8(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private static String text(Reply reply) { return new String(reply.body(), StandardCharsets.UTF_8); }

    private static Message create(String body) { return Message.post(CREATE, utf8(body), 1000); }

    private static Message read(int limit) {
        return Message.get(CREATE + "/batch_1", Map.of("TR-Sealed-Header", "aGVhZGVy"), limit, 10);
    }

    // --- what goes out --------------------------------------------------------------------------------------------------

    @Test
    void aCreateGoesByteForByteWithTheClientsOwnKey() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(202).setBody("taken"));
        List<String> built = Collections.synchronizedList(new ArrayList<>());
        SingleSender sender = sender(options().httpClient(new OkHttpClient.Builder().addInterceptor(chain -> {
            built.add(chain.request().headers().names().toString());
            return chain.proceed(chain.request());
        }).build()).workspaceId("unit-workspace").header("X-Unit", "kept")
                .header("authorization", "Bearer another").header("X-Api-Key", "another")
                .header("X-Tr-Client", "unit").header("Accept-Encoding", "br").header("Content-Type", "text/plain"));
        String body = "{\"b\": 1, \"a\":\"caf\u00e9\"}";
        Reply reply = sender.send(create(body));
        assertThat(reply.isAnswer()).isTrue();
        assertThat(reply.failure()).isNull();
        assertThat(reply.status()).isEqualTo(202);
        assertThat(text(reply)).isEqualTo("taken");
        assertThat(sender.apiKey()).isEqualTo("unit-caller");
        RecordedRequest request = server.takeRequest();
        assertThat(request.getRequestLine()).isEqualTo("POST /api/beta/batches HTTP/1.1");
        assertThat(request.getBody().readByteArray()).isEqualTo(utf8(body));
        assertThat(request.getHeaders().values("Authorization")).containsExactly("Bearer unit-caller");
        assertThat(request.getHeader("X-Api-Key")).isNull();
        assertThat(request.getHeader("x-tr-client")).isNull();
        // Not even an interceptor of the caller's sees one. It sees the client's own headers.
        assertThat(built).hasSize(1).allMatch(names -> names.contains("X-Unit") && !names.contains("X-Tr-Client"));
        assertThat(request.getHeader("X-Unit")).isEqualTo("kept");
        assertThat(request.getHeader("X-TrustedRouter-Workspace")).isEqualTo("unit-workspace");
        assertThat(request.getHeader("Accept-Encoding")).isEqualTo("gzip");
        assertThat(request.getHeaders().values("Content-Type")).containsExactly("application/json");
        assertThat(request.getHeader("User-Agent")).startsWith("trusted-router-java/");
    }

    @Test
    void aReadCarriesTheHeadersThatItIsGiven() throws Exception {
        server.enqueue(new MockResponse().setBody("{}"));
        // One of the client's own headers cannot take the place of the batch's.
        assertThat(sender(options().header("tr-sealed-header", "another")).send(read(10)).status()).isEqualTo(200);
        RecordedRequest request = server.takeRequest();
        assertThat(request.getRequestLine()).isEqualTo("GET /api/beta/batches/batch_1 HTTP/1.1");
        assertThat(request.getHeaders().values("TR-Sealed-Header")).containsExactly("aGVhZGVy");
        assertThat(request.getHeader("Authorization")).isEqualTo("Bearer unit-caller");
    }

    @Test
    void theAnonymousRequestHasNothingOfTheClientsButItsVersion() throws Exception {
        server.enqueue(new MockResponse().setBody("{}"));
        SingleSender sender = sender(options().workspaceId("unit-workspace").header("X-Unit", "kept").header("Cookie", "a=b"));
        assertThat(sender.send(Message.anonymousGet("/sealing-key", 10)).status()).isEqualTo(200);
        RecordedRequest request = server.takeRequest();
        assertThat(request.getRequestLine()).isEqualTo("GET /sealing-key HTTP/1.1");
        assertThat(request.getHeaders().names()).containsExactlyInAnyOrder(
                "User-Agent", "Accept", "Accept-Encoding", "Host", "Connection");
        assertThat(request.getHeader("Accept-Encoding")).isEqualTo("identity");
    }

    @Test
    void theCookieJarOfACallersClientGivesNothingAndKeepsNothing() throws Exception {
        List<String> asked = Collections.synchronizedList(new ArrayList<>());
        CookieJar jar = new CookieJar() {
            @Override
            public List<Cookie> loadForRequest(HttpUrl url) {
                asked.add("gives for " + url.encodedPath());
                return List.of(new Cookie.Builder().name("a").value("b").domain(url.host()).build());
            }

            @Override
            public void saveFromResponse(HttpUrl url, List<Cookie> cookies) { asked.add("keeps of " + url.encodedPath()); }
        };
        SingleSender sender = sender(options().httpClient(new OkHttpClient.Builder().cookieJar(jar).build()));
        for (Message message : List.of(Message.anonymousGet("/sealing-key", 10), create("{}"), read(10))) {
            server.enqueue(new MockResponse().setHeader("Set-Cookie", "c=d"));
            assertThat(sender.send(message).status()).isEqualTo(200);
            assertThat(server.takeRequest().getHeader("Cookie")).isNull();
        }
        assertThat(asked).isEmpty();
    }

    @Test
    void thePathIsUnderTheHostsRootWithWhateverIsInFrontOfV1() throws Exception {
        for (String[] base : new String[][] {{"/v1", ""}, {"/v1/", ""}, {"/proxy/v1", "/proxy"}, {"/proxy", "/proxy"}}) {
            server.enqueue(new MockResponse());
            sender(options().baseUrl(server.url(base[0]).toString())).send(create("{}"));
            assertThat(server.takeRequest().getPath()).isEqualTo(base[1] + CREATE);
        }
    }

    @Test
    void aUrlThatNamesAnotherUserIsNotAsked() throws Exception {
        String base = "http://unit:" + "word@" + server.getHostName() + ":" + server.getPort() + "/v1";
        server.enqueue(new MockResponse());
        Reply reply = sender(options().baseUrl(base)).send(create("{}"));
        assertThat(reply.isAnswer()).isFalse();
        assertThat(reply.failure()).isEqualTo("a URL with user information");
        assertThat(sender(options().baseUrl("https://unit host/v1")).send(create("{}")).failure())
                .isEqualTo("a URL that is not valid");
        assertThat(server.getRequestCount()).isZero();
    }

    // --- once -------------------------------------------------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({"200", "202", "301", "302", "307", "308", "400", "401", "404", "408", "409", "421", "425", "429", "500",
        "502", "503", "504"})
    void whateverTheAnswerIsTheRequestGoesOnce(int status) throws Exception {
        for (int count = 0; count < 3; count++) {
            server.enqueue(new MockResponse().setResponseCode(status).setBody("said")
                    .setHeader("Location", "/elsewhere").setHeader("Retry-After", "0")
                    .setHeader("WWW-Authenticate", "Basic realm=\"unit\"").setHeader("X-Should-Retry", "true"));
        }
        SingleSender sender = sender(options().maxRetries(5).httpClient(new OkHttpClient.Builder()
                .authenticator((route, response) -> response.request().newBuilder().header("Authorization", "Basic YTpi").build())
                .build()));
        Reply reply = sender.send(create("{}"));
        assertThat(reply.status()).isEqualTo(status);
        assertThat(text(reply)).isEqualTo("said");
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(value = SocketPolicy.class, names = {"DISCONNECT_AFTER_REQUEST", "DISCONNECT_DURING_RESPONSE_BODY",
        "DISCONNECT_DURING_REQUEST_BODY"})
    void aConnectionThatIsLostIsNoAnswerAndTheRequestGoesOnce(SocketPolicy lost) throws Exception {
        String large = "x".repeat(200_000);
        server.enqueue(new MockResponse().setBody(large).setSocketPolicy(lost));
        server.enqueue(new MockResponse().setBody("a second answer"));
        Reply reply = sender(options().maxRetries(5)).send(Message.post(CREATE, utf8(large), 1_000_000));
        assertThat(reply.isAnswer()).isFalse();
        assertThat(reply.status()).isZero();
        assertThat(reply.retryAfter()).isNull();
        assertThat(reply.body()).isEmpty();
        assertThat(reply.failure()).matches("[A-Za-z]{1,60}Exception");
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    /** What OkHttp, or a caller's own client, would do about an answer or a lost connection by itself. */
    @Test
    void nothingIsAskedAgainUnseen() throws Exception {
        SingleSender sender = sender(options().maxRetries(5).httpClient(new OkHttpClient.Builder()
                .authenticator((route, response) -> response.request().newBuilder().header("Authorization", "Basic YTpi").build())
                .build()));
        for (Message message : List.of(create("{}"), read(10))) {
            for (int status : new int[] {302, 307, 401, 408, 503}) {
                server.enqueue(new MockResponse().setResponseCode(status).setHeader("Location", "/elsewhere")
                        .setHeader("Retry-After", "0").setHeader("WWW-Authenticate", "Basic realm=\"unit\""));
                server.enqueue(new MockResponse().setBody("the next"));
                assertThat(sender.send(message).status()).isEqualTo(status);
                assertThat(text(sender.send(message))).isEqualTo("the next");
            }
            // The connection has served already, so OkHttp would take a new one for the same request.
            server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
            server.enqueue(new MockResponse().setBody("the next"));
            assertThat(sender.send(message).isAnswer()).isFalse();
            assertThat(text(sender.send(message))).isEqualTo("the next");
        }
    }

    @Test
    void noOtherHostIsAskedWhenTheClientsOwnHasNoAnswer() throws Exception {
        List<String> asked = Collections.synchronizedList(new ArrayList<>());
        OkHttpClient client = new OkHttpClient.Builder().dns(name -> {
            asked.add(name);
            throw new UnknownHostException(name);
        }).build();
        Reply reply = sender(TrustedRouterOptions.builder().apiKey("unit-caller").httpClient(client).maxRetries(5))
                .send(create("{}"));
        assertThat(reply.failure()).isEqualTo("UnknownHostException");
        assertThat(asked).containsExactly("api.trustedrouter.com");
    }

    @Test
    void aServerWhoseCertificateIsNotTrustedGetsNothing() throws Exception {
        // By its number, so that there is one address to try.
        HeldCertificate certificate = new HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build();
        try (MockWebServer strange = new MockWebServer()) {
            strange.useHttps(new HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false);
            strange.enqueue(new MockResponse().setBody("{}"));
            strange.start();
            Reply reply = sender(options().baseUrl("https://127.0.0.1:" + strange.getPort() + "/v1")).send(create("{}"));
            assertThat(reply.failure()).isEqualTo("SSLHandshakeException");
            assertThat(strange.getRequestCount()).isZero();
        }
    }

    @Test
    void theClientsOwnTimeForACallDoesNotCutAnExchangeShort() throws Exception {
        OkHttpClient own = new OkHttpClient.Builder().callTimeout(50, TimeUnit.MILLISECONDS).build();
        OkHttpClient impatient = new OkHttpClient.Builder().readTimeout(50, TimeUnit.MILLISECONDS).build();
        for (OkHttpClient client : List.of(own, impatient)) {
            server.enqueue(new MockResponse().setBody("slow").setHeadersDelay(600, TimeUnit.MILLISECONDS));
            assertThat(text(sender(options().timeoutMillis(50).httpClient(client)).send(create("{}")))).isEqualTo("slow");
        }
    }

    // --- the answer ---------------------------------------------------------------------------------------------------------

    @Test
    void aBodyIsReadToOneByteAfterItsLimit() throws Exception {
        for (int size : new int[] {0, 9, 10, 11, 100_000}) {
            server.enqueue(new MockResponse().setBody("x".repeat(size)));
            assertThat(sender(options()).send(read(10)).body()).hasSize(Math.min(size, 11));
        }
        // The limit is for the bytes that are held, not for those that come.
        Buffer packed = new Buffer();
        try (var sink = Okio.buffer(new GzipSink(packed))) { sink.writeUtf8("x".repeat(5_000_000)); }
        assertThat(packed.size()).isLessThan(10_000);
        server.enqueue(new MockResponse().setBody(packed).setHeader("Content-Encoding", "gzip"));
        assertThat(text(sender(options()).send(read(1000)))).isEqualTo("x".repeat(1001));
    }

    /**
     * The host announces more than it ever sends, or that its answer ends with the connection, and says nothing more:
     * not even that it saw the end of the connection.
     */
    @Test
    @Timeout(20)
    void anAnswerThatIsNotReadToItsEndHoldsNothingUp() throws Exception {
        HeldCertificate certificate = new HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build();
        HandshakeCertificates own = new HandshakeCertificates.Builder().heldCertificate(certificate)
                .addTrustedCertificate(certificate.certificate()).build();
        OkHttpClient client = new OkHttpClient.Builder()
                .sslSocketFactory(own.sslSocketFactory(), own.trustManager()).build();
        List<Socket> held = Collections.synchronizedList(new ArrayList<>());
        try (ServerSocket silent = own.sslContext().getServerSocketFactory()
                .createServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            Thread host = new Thread(() -> {
                try {
                    for (String head : List.of("200 OK\r\nContent-Length: 1048576",
                            "503 Unavailable\r\nContent-Length: 1048576", "200 OK", "503 Unavailable")) {
                        Socket socket = silent.accept();
                        held.add(socket);
                        BufferedSource request = Okio.buffer(Okio.source(socket));
                        while (!request.readUtf8LineStrict().isEmpty()) { Thread.onSpinWait(); }
                        socket.getOutputStream().write(utf8("HTTP/1.1 " + head + "\r\n\r\n" + "x".repeat(5000)));
                    }
                } catch (IOException over) {
                    held.clear();
                }
            });
            host.start();
            SingleSender sender = sender(options().httpClient(client)
                    .baseUrl("https://127.0.0.1:" + silent.getLocalPort() + "/v1"));
            for (int kind = 0; kind < 2; kind++) {
                assertThat(sender.send(read(10)).body()).hasSize(11);
                Reply unread = sender.send(Message.anonymousGet("/sealing-key", 10));
                assertThat(unread.status()).isEqualTo(503);
                assertThat(unread.body()).isEmpty();
            }
            host.join();
            assertThat(held).hasSize(4);
        } finally {
            for (Socket socket : held) { socket.close(); }
        }
    }

    @Test
    void anAnswerSaysWhetherItsBodyIsStillInACoding() throws Exception {
        record Row(List<String> codings, boolean coded) {}
        for (Row row : List.of(new Row(List.of(), false), new Row(List.of("identity"), false), new Row(List.of("Identity"), false),
                new Row(List.of("gzip"), true), new Row(List.of("unit"), true), new Row(List.of("identity, gzip"), true),
                new Row(List.of("identity", "identity"), true))) {
            MockResponse answer = new MockResponse().setBody("{}");
            row.codings.forEach(coding -> answer.addHeader("Content-Encoding", coding));
            server.enqueue(answer);
            Reply reply = sender(options()).send(Message.anonymousGet("/sealing-key", 10));
            assertThat(reply.isCoded()).as("%s", row.codings).isEqualTo(row.coded);
            assertThat(text(reply)).isEqualTo("{}");
        }
        // Where OkHttp asked for gzip by itself, it has decoded it.
        Buffer packed = new Buffer();
        try (var sink = Okio.buffer(new GzipSink(packed))) { sink.writeUtf8("{}"); }
        server.enqueue(new MockResponse().setBody(packed).setHeader("Content-Encoding", "gzip"));
        Reply decoded = sender(options()).send(read(10));
        assertThat(text(decoded)).isEqualTo("{}");
        assertThat(decoded.isCoded()).isFalse();
        assertThat(Reply.none("unit").isCoded()).isFalse();
    }

    @Test
    void anAnswerOtherThan200HasALimitOfItsOwn() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(404).setBody("x".repeat(100)));
        assertThat(sender(options()).send(read(1000)).body()).hasSize(11);
        server.enqueue(new MockResponse().setResponseCode(503).setBody("x".repeat(100)).setHeader("Retry-After", "7"));
        Reply unread = sender(options()).send(Message.anonymousGet("/sealing-key", 1000));
        assertThat(unread.status()).isEqualTo(503);
        assertThat(unread.body()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"7,7.0", "0,0.0", "-,-", "soon,-", "-5,-"})
    void theServersHintIsReadAsForAnyOtherCall(String header, Double expected) throws Exception {
        MockResponse response = new MockResponse().setResponseCode(503);
        server.enqueue(header == null ? response : response.setHeader("Retry-After", header));
        assertThat(sender(options()).send(read(10)).retryAfter()).isEqualTo(expected);
    }

    /** A server can lengthen a pause, and by no more than that. */
    @Test
    void aHintIsCutToAMinute() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}").setHeader("Retry-After", "90"));
        assertThat(sender(options()).send(read(10)).retryAfter()).isEqualTo(60.0);
    }

    // --- ending a call --------------------------------------------------------------------------------------------------------

    private static void cancelled(Throwable thrown) {
        assertThat(thrown).isInstanceOf(InternalException.class).hasMessage("TrustedRouter request cancelled");
        assertThat(((InternalException) thrown).getStatusCode()).isEqualTo(499);
    }

    /** Runs a call on a thread of its own, ends it once the server has its request, and gives what it threw. */
    private Throwable endedBy(Transport.CancellationToken token) throws Exception {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        AtomicInteger given = new AtomicInteger();
        SingleSender sender = sender(options().httpClient(new OkHttpClient.Builder().eventListener(new EventListener() {
            @Override
            public void canceled(Call call) { given.incrementAndGet(); }
        }).build()));
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread caller = new Thread(() -> {
            if (token != null) { Transport.bindCancellation(token); }
            thrown.set(catchThrowable(() -> sender.send(create("{}"))));
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        caller.start();
        assertThat(server.takeRequest(20, TimeUnit.SECONDS)).isNotNull();
        if (token == null) { caller.interrupt(); } else { token.cancel(); }
        caller.join(20_000);
        assertThat(caller.isAlive()).isFalse();
        assertThat(interrupted.get()).isEqualTo(token == null);
        // Its connection is closed, and does not wait for an answer that is for nobody.
        assertThat(given).hasValue(1);
        return thrown.get();
    }

    @Test
    void anInterruptOrACancelledFutureEndsAnExchangeAtOnce() throws Exception {
        cancelled(endedBy(null));
        cancelled(endedBy(new Transport.CancellationToken()));
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void nothingGoesOutAfterTheCallWasEnded() throws Exception {
        AtomicInteger begun = new AtomicInteger();
        SingleSender sender = sender(options().httpClient(new OkHttpClient.Builder().addInterceptor(chain -> {
            begun.incrementAndGet();
            return chain.proceed(chain.request());
        }).build()));
        Thread.currentThread().interrupt();
        Throwable interrupted = catchThrowable(() -> sender.send(create("{}")));
        assertThat(Thread.interrupted()).isTrue();
        cancelled(interrupted);
        Transport.CancellationToken token = new Transport.CancellationToken();
        token.cancel();
        Transport.bindCancellation(token);
        try {
            cancelled(catchThrowable(() -> sender.send(create("{}"))));
        } finally {
            Transport.clearCancellation();
        }
        // No exchange has even begun: none is on its way, and none was.
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().equals("trustedrouter-sealed-batch")) { thread.join(20_000); }
        }
        assertThat(begun).hasValue(0);
        assertThat(server.getRequestCount()).isZero();
    }

    /** The thread that waits for the exchange gets no turn until the cancel is over. */
    @Test
    void aCancelEndsTheExchangeItself() throws Exception {
        Thread waiting = Thread.currentThread();
        CountDownLatch over = new CountDownLatch(1);
        AtomicBoolean ended = new AtomicBoolean();
        Call call = (Call) Proxy.newProxyInstance(Call.class.getClassLoader(), new Class<?>[] {Call.class}, (proxy, method, given) -> {
            assertThat(method.getName()).isEqualTo("cancel");
            if (Thread.currentThread() == waiting) { over.await(20, TimeUnit.SECONDS); }
            ended.set(true);
            return null;
        });
        CompletableFuture<Boolean> endedByTheCancel = new CompletableFuture<>();
        Transport.CancellationToken token = new Transport.CancellationToken();
        Transport.bindCancellation(token);
        try {
            cancelled(catchThrowable(() -> SingleSender.exchanged(call, "unit", () -> {
                token.cancel();
                endedByTheCancel.complete(ended.get());
                over.countDown();
                return null;
            }, 20_000)));
            assertThat(endedByTheCancel.get(20, TimeUnit.SECONDS)).isTrue();

            // An exchange that is over has nothing to end.
            ended.set(false);
            Transport.CancellationToken later = new Transport.CancellationToken();
            Transport.bindCancellation(later);
            assertThat(SingleSender.exchanged(call, "unit", () -> "made", 20_000)).isEqualTo("made");
            later.cancel();
            assertThat(ended).isFalse();
        } finally {
            Transport.clearCancellation();
        }
    }

    @Test
    void aPauseEndsWithTheCall() throws Exception {
        long begin = System.nanoTime();
        SingleSender.pause(20);
        assertThat(System.nanoTime() - begin).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(20));
        for (Transport.CancellationToken token : new Transport.CancellationToken[] {null, new Transport.CancellationToken()}) {
            CountDownLatch begun = new CountDownLatch(1);
            AtomicReference<Throwable> thrown = new AtomicReference<>();
            Thread caller = new Thread(() -> {
                if (token != null) { Transport.bindCancellation(token); }
                begun.countDown();
                thrown.set(catchThrowable(() -> SingleSender.pause(600_000)));
            });
            caller.start();
            assertThat(begun.await(20, TimeUnit.SECONDS)).isTrue();
            if (token == null) { caller.interrupt(); } else { token.cancel(); }
            caller.join(20_000);
            assertThat(caller.isAlive()).isFalse();
            cancelled(thrown.get());
        }
        Transport.bindCancellation(new Transport.CancellationToken());
        try {
            SingleSender.pause(1);
        } finally {
            Transport.clearCancellation();
        }
    }
}
