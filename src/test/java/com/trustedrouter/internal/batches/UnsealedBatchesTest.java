package com.trustedrouter.internal.batches;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.trustedrouter.TrustedRouterOptions;
import com.trustedrouter.batches.BatchPool;
import com.trustedrouter.batches.BatchRequest;
import com.trustedrouter.batches.Batches;
import com.trustedrouter.batches.UnsealedBatch;
import com.trustedrouter.errors.BadRequestException;
import com.trustedrouter.errors.InternalException;
import com.trustedrouter.errors.NotFoundException;
import com.trustedrouter.internal.Transport;
import java.io.IOException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Batches that are not sealed: they go as they are given, once, to the client's own host. */
@Timeout(60)
class UnsealedBatchesTest {
    private static final String ID = "batch_" + "0123456789abcdef".repeat(2);
    private static final String PATH = "/api/beta/batches";
    private static final String BATCH = "{\"id\":\"" + ID + "\",\"sealed\":false}";
    private final MockWebServer server = new MockWebServer();

    @BeforeEach
    void start() throws IOException { server.start(); }

    @AfterEach
    void stop() throws IOException { server.shutdown(); }

    private TrustedRouterOptions.Builder options() {
        return TrustedRouterOptions.builder().apiKey("unit-caller").baseUrl(server.url("/v1").toString());
    }

    private static Batches batches(TrustedRouterOptions.Builder options) {
        return new Batches(new BatchRuntime(new Transport(options.build())));
    }

    private static UnsealedBatch.Builder batch(BatchRequest... requests) {
        return UnsealedBatch.builder().endpoint(World.ENDPOINT).model(World.MODEL).requests(Arrays.asList(requests));
    }

    private static UnsealedBatch.Builder orders() {
        return UnsealedBatch.builder().endpoint(World.ENDPOINT).model(World.MODEL).requests(World.requests(World.ORDERS));
    }

    private static String sent(String pool) {
        return "{\"endpoint\":\"" + World.ENDPOINT + "\",\"model\":\"" + World.MODEL + "\"," + pool + "\"requests\":["
                + String.join(",", World.ORDERS) + "]}";
    }

    private String body() throws InterruptedException { return server.takeRequest().getBody().readUtf8(); }

    // --- what goes out --------------------------------------------------------------------------------------------------

    @Test
    void anUnsealedBatchGoesAsItIsGiven() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(202).setBody(BATCH));
        JsonObject made = batches(options().workspaceId("unit-workspace").header("X-Unit", "1")).createUnsealed(orders().build());
        assertThat(made).hasToString(BATCH);
        RecordedRequest request = server.takeRequest();
        assertThat(request.getRequestLine()).isEqualTo("POST " + PATH + " HTTP/1.1");
        assertThat(request.getBody().readUtf8()).isEqualTo(sent(""));
        assertThat(request.getHeaders().values("Authorization")).containsExactly("Bearer unit-caller");
        assertThat(request.getHeaders().values("Content-Type")).containsExactly("application/json");
        assertThat(request.getHeader("X-TrustedRouter-Workspace")).isEqualTo("unit-workspace");
        assertThat(request.getHeader("X-Unit")).isEqualTo("1");
        assertThat(request.getHeader("Idempotency-Key")).isNull();
        assertThat(request.getHeader("x-tr-client")).isNull();
    }

    /** They go to the gateway as they are given, also those that it will not take. */
    @Test
    void thePoolsTermsAreTheGatewaysToJudge() throws Exception {
        BatchPool.Builder terms = BatchPool.builder();
        List<String> expected = new ArrayList<>(List.of("\"pool\":{},"));
        Batches batches = batches(options());
        server.enqueue(new MockResponse().setBody(BATCH));
        batches.createUnsealed(orders().pool(terms.build()).build());
        server.enqueue(new MockResponse().setBody(BATCH));
        batches.createUnsealed(orders().pool(terms.maxPrice("1").finishWithin("24h").parameter("price", new JsonPrimitive(7))
                .parameter("on_deadline", JsonNull.INSTANCE).build()).build());
        expected.add("\"pool\":{\"max_price\":\"1\",\"finish_within\":\"24h\",\"price\":7,\"on_deadline\":null},");
        server.enqueue(new MockResponse().setBody(BATCH));
        batches.createUnsealed(orders().pool(null).build());
        expected.add("");
        for (String pool : expected) { assertThat(body()).isEqualTo(sent(pool)); }
    }

    /** With every member that is null, every number in its spelling, and nothing of what the caller changes later. */
    @Test
    void aRequestIsWrittenWhenItIsMade() throws Exception {
        JsonObject body = new JsonObject();
        body.add("stop", JsonNull.INSTANCE);
        body.add("temperature", new JsonPrimitive(new java.math.BigDecimal("1.50")));
        body.add("input", new JsonPrimitive("<caf\u00e9 & \ud83d\ude00>"));
        BatchRequest made = BatchRequest.of("a \"name\"", body);
        body.addProperty("stop", "changed");
        server.enqueue(new MockResponse().setBody(BATCH));
        batches(options()).createUnsealed(batch(made).build());
        assertThat(body()).endsWith("\"requests\":[{\"custom_id\":\"a \\\"name\\\"\",\"body\":{\"stop\":null,"
                + "\"temperature\":1.50,\"input\":\"<caf\u00e9 & \ud83d\ude00>\"}}]}");
    }

    // --- how often, and where ------------------------------------------------------------------------------------------

    /** Whatever became of it: the batch can have been made. */
    @Test
    void anUnsealedCreateGoesOnce() throws Exception {
        Batches batches = batches(options().maxRetries(3));
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
        assertThat(catchThrowable(() -> batches.createUnsealed(orders().build()))).isInstanceOfSatisfying(
                InternalException.class, error -> assertThat(error.getStatusCode()).isEqualTo(503));
        int sent = 1;
        for (int status : new int[] {408, 429, 500, 503}) {
            server.enqueue(new MockResponse().setResponseCode(status).setHeader("x-should-retry", "true"));
            Throwable thrown = catchThrowable(() -> batches.createUnsealed(orders().build()));
            assertThat(thrown).isInstanceOfSatisfying(com.trustedrouter.errors.TrustedRouterException.class,
                    error -> assertThat(error.getStatusCode()).isEqualTo(status));
            assertThat(server.getRequestCount()).as("status " + status).isEqualTo(++sent);
        }
        server.enqueue(new MockResponse().setResponseCode(400).setBody("{\"error\":{\"message\":\"unit reason\"}}"));
        assertThat(catchThrowable(() -> batches.createUnsealed(orders().build())))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("unit reason");
    }

    @Test
    void anUnsealedBatchIsReadByItsId() throws Exception {
        Batches batches = batches(options());
        String read = "{\"id\":\"" + ID + "\",\"results\":[]}";
        server.enqueue(new MockResponse().setResponseCode(503).setHeader("retry-after-ms", "1"));
        server.enqueue(new MockResponse().setBody(read));
        assertThat(batches.retrieveUnsealed(ID)).hasToString(read);
        String pool = ID.replace("batch_", "batch_pool_");
        server.enqueue(new MockResponse().setBody(read));
        batches.retrieveUnsealed(pool);
        assertThat(server.takeRequest().getRequestLine()).isEqualTo("GET " + PATH + "/" + ID + " HTTP/1.1");
        RecordedRequest again = server.takeRequest();
        assertThat(again.getRequestLine()).isEqualTo("GET " + PATH + "/" + ID + " HTTP/1.1");
        assertThat(again.getHeader("Authorization")).isEqualTo("Bearer unit-caller");
        assertThat(again.getHeader("TR-Sealed-Header")).isNull();
        assertThat(server.takeRequest().getPath()).isEqualTo(PATH + "/" + pool);
        server.enqueue(new MockResponse().setResponseCode(404));
        assertThat(catchThrowable(() -> batches.retrieveUnsealed(ID))).isInstanceOf(NotFoundException.class);
    }

    @Test
    void nothingButABatchIdGoesIntoThePath() {
        Batches batches = batches(options());
        for (String wrong : Arrays.asList("", "batch_1", ID + "/", "../" + ID, ID + "\n", ID.toUpperCase(java.util.Locale.ROOT), null)) {
            assertThat(catchThrowable(() -> batches.retrieveUnsealed(wrong))).as("%s", wrong)
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("not a batch id");
        }
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void noOtherHostIsAsked() {
        List<String> asked = Collections.synchronizedList(new ArrayList<>());
        OkHttpClient offline = new OkHttpClient.Builder().addInterceptor(chain -> {
            asked.add(chain.request().method() + " " + chain.request().url());
            throw new UnknownHostException("unit");
        }).build();
        Batches batches = batches(TrustedRouterOptions.builder().apiKey("unit-caller").httpClient(offline).maxRetries(1));
        assertThat(catchThrowable(() -> batches.createUnsealed(orders().build()))).isInstanceOf(InternalException.class);
        assertThat(catchThrowable(() -> batches.retrieveUnsealed(ID))).isInstanceOf(InternalException.class);
        String own = "https://api.trustedrouter.com" + PATH;
        assertThat(asked).containsExactly("POST " + own, "GET " + own + "/" + ID, "GET " + own + "/" + ID);
    }

    @Test
    void anAnswerThatIsNoObjectIsRefused() {
        server.enqueue(new MockResponse().setBody("[" + BATCH + "]"));
        assertThat(catchThrowable(() -> batches(options()).retrieveUnsealed(ID))).isInstanceOfSatisfying(
                InternalException.class, error -> assertThat(error.getStatusCode()).isEqualTo(502));
    }

    private void ended(Iterable<BatchRequest> requests) {
        Throwable thrown = catchThrowable(() -> batches(options()).createUnsealed(batch().requests(requests).build()));
        assertThat(Thread.interrupted()).isTrue();
        assertThat(thrown).isInstanceOfSatisfying(InternalException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(499));
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void aCallThatIsEndedWhileItsRequestsAreReadTakesNoMoreOfThemAndSendsNothing() {
        AtomicInteger taken = new AtomicInteger();
        ended(CreateTest.endedAtTheThird(taken, () -> Thread.currentThread().interrupt(), null));
        assertThat(taken).hasValue(3);
        Queue<BatchRequest> queue = CreateTest.queue();
        ended(CreateTest.queued(queue, () -> Thread.currentThread().interrupt()));
        assertThat(queue).hasSize(3);
        Thread.currentThread().interrupt();
        ended(() -> { throw new AssertionError("they were asked for"); });
    }

    // --- what is refused before anything is sent ------------------------------------------------------------------------

    private void refused(UnsealedBatch.Builder batch, String message) {
        assertThat(catchThrowable(() -> batches(options()).createUnsealed(batch.build())))
                .isInstanceOf(IllegalArgumentException.class).hasMessage(message);
        assertThat(server.getRequestCount()).isZero();
    }

    /** A request that is as long as it says, without the JSON around it. */
    private static BatchRequest ofLength(int bytes) {
        JsonObject body = new JsonObject();
        body.addProperty("a", "x".repeat(bytes - "{\"custom_id\":\"\",\"body\":{\"a\":\"\"}}".length()));
        return BatchRequest.of("", body);
    }

    @Test
    void whatNoCreateCanHoldOrJsonCannotSayIsNotSent() throws Exception {
        JsonObject odd = new JsonObject();
        odd.addProperty("temperature", Double.NaN);
        BatchRequest fine = BatchRequest.of("a", new JsonObject());
        refused(batch(fine, BatchRequest.of("words of the caller", odd)), "requests[1] has a body that JSON cannot say");
        refused(batch(fine, fine, null), "requests[2] is null");
        String full = "requests[%d] does not fit: a create is at most 10 MiB";
        refused(batch(fine, ofLength(CreateBody.MAX_BYTES + 1)), String.format(full, 1));
        refused(batch(fine).model("\ud83d"), "the endpoint, the model or the pool cannot be sent as JSON");
        for (JsonElement endless : PoolCreateTest.endless()) {
            refused(orders().pool(BatchPool.builder().parameter("unit", endless).build()),
                    "the endpoint, the model or the pool cannot be sent as JSON");
        }
        BatchRequest third = ofLength(CreateBody.MAX_BYTES / 3);
        // An endless source ends at the first request that does not fit.
        refused(batch().requests(() -> new Iterator<BatchRequest>() {
            @Override
            public boolean hasNext() { return true; }

            @Override
            public BatchRequest next() { return third; }
        }), String.format(full, 2));

        int around = sent("").length() - String.join(",", World.ORDERS).length();
        refused(batch(ofLength(CreateBody.MAX_BYTES - around + 1)), String.format(full, 0));
        refused(batch(fine, ofLength(CreateBody.MAX_BYTES - around)), String.format(full, 1));
        server.enqueue(new MockResponse().setBody(BATCH));
        batches(options()).createUnsealed(batch(ofLength(CreateBody.MAX_BYTES - around)).build());
        assertThat(server.takeRequest().getBodySize()).isEqualTo(CreateBody.MAX_BYTES);
        assertThat(catchThrowable(() -> UnsealedBatch.builder().endpoint(World.ENDPOINT).model(World.MODEL).build()))
                .isInstanceOf(IllegalStateException.class).hasMessage("endpoint, model and requests are required");
    }
}
