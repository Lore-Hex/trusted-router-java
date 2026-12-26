package com.trustedrouter.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.trustedrouter.TrustedRouterOptions;
import com.trustedrouter.errors.InternalException;
import com.trustedrouter.internal.SingleSender.Message;
import com.trustedrouter.internal.SingleSender.Reply;
import java.io.IOException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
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
        SingleSender sender = sender(options().workspaceId("unit-workspace").header("X-Unit", "kept")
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
        server.enqueue(new MockResponse().setBody("slow").setHeadersDelay(600, TimeUnit.MILLISECONDS));
        assertThat(text(sender(options().timeoutMillis(50)).send(create("{}")))).isEqualTo("slow");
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

    @Test
    @Timeout(20)
    void anAnswerThatIsNotReadToItsEndHoldsNothingUp() throws Exception {
        HeldCertificate certificate = new HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build();
        HandshakeCertificates own = new HandshakeCertificates.Builder().heldCertificate(certificate)
                .addTrustedCertificate(certificate.certificate()).build();
        OkHttpClient client = new OkHttpClient.Builder()
                .sslSocketFactory(own.sslSocketFactory(), own.trustManager()).build();
        try (MockWebServer silent = new MockWebServer()) {
            silent.useHttps(own.sslSocketFactory(), false);
            silent.setProtocols(List.of(okhttp3.Protocol.HTTP_1_1));
            silent.start();
            SingleSender sender = sender(options().httpClient(client)
                    .baseUrl("https://127.0.0.1:" + silent.getPort() + "/v1"));
            // More is announced than ever comes, and the connection stays open.
            MockResponse endless = new MockResponse().setBody("x".repeat(5000)).setHeader("Content-Length", 1 << 20);
            silent.enqueue(endless.clone());
            assertThat(sender.send(read(10)).body()).hasSize(11);
            silent.enqueue(endless.clone().setResponseCode(503));
            Reply unread = sender.send(Message.anonymousGet("/sealing-key", 10));
            assertThat(unread.status()).isEqualTo(503);
            assertThat(unread.body()).isEmpty();
            assertThat(silent.getRequestCount()).isEqualTo(2);
        }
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

    // --- ending a call --------------------------------------------------------------------------------------------------------

    private static void cancelled(Throwable thrown) {
        assertThat(thrown).isInstanceOf(InternalException.class).hasMessage("TrustedRouter request cancelled");
        assertThat(((InternalException) thrown).getStatusCode()).isEqualTo(499);
    }

    /** Runs a call on a thread of its own, ends it once the server has its request, and gives what it threw. */
    private Throwable endedBy(Transport.CancellationToken token) throws Exception {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        SingleSender sender = sender(options());
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            if (token != null) { Transport.bindCancellation(token); }
            thrown.set(catchThrowable(() -> sender.send(create("{}"))));
            assertThat(Thread.currentThread().isInterrupted()).isEqualTo(token == null);
        });
        caller.start();
        assertThat(server.takeRequest(20, TimeUnit.SECONDS)).isNotNull();
        if (token == null) { caller.interrupt(); } else { token.cancel(); }
        caller.join(20_000);
        assertThat(caller.isAlive()).isFalse();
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
        SingleSender sender = sender(options());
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
        assertThat(server.getRequestCount()).isZero();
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
