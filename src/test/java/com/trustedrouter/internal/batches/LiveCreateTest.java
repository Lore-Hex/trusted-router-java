package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.Refusals.refused;
import static com.trustedrouter.internal.batches.Refusals.refusedAt;
import static com.trustedrouter.internal.batches.StandInGateway.CREATE;
import static com.trustedrouter.internal.batches.StandInGateway.KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.trustedrouter.TrustedRouterOptions;
import com.trustedrouter.batches.BatchPool;
import com.trustedrouter.batches.Batches;
import com.trustedrouter.batches.NewSealedBatch;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import com.trustedrouter.batches.SealedBatchJob;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.errors.InternalException;
import com.trustedrouter.internal.SingleSender.Reply;
import com.trustedrouter.internal.Transport;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import okio.Buffer;
import okio.GzipSink;
import okio.Okio;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** The whole way of a batch over real connections: what goes to the gateway's host, how often, and what comes of it. */
@Timeout(60)
class LiveCreateTest {
    @TempDir
    Path folder;
    private final MockWebServer server = new MockWebServer();
    private final List<RecordedRequest> requests = new ArrayList<>();
    private World world;
    private StandInGateway gateway;
    /** Answers instead of the gateway where it is set. */
    private Function<RecordedRequest, MockResponse> instead = request -> null;

    @BeforeEach
    void start() throws IOException {
        world = new World(folder);
        gateway = world.gateway;
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                synchronized (requests) { requests.add(request); }
                MockResponse other = instead.apply(request);
                try {
                    return other != null ? other : response(answer(request));
                } catch (IOException impossible) {
                    throw new AssertionError(impossible);
                }
            }
        });
        server.start();
    }

    @AfterEach
    void stop() throws IOException { server.shutdown(); }

    private static String line(RecordedRequest request) { return request.getMethod() + " " + request.getPath(); }

    private Reply answer(RecordedRequest request) throws IOException {
        String line = line(request);
        if (line.equals(KEY)) { return gateway.sealingKey(); }
        if (line.equals(CREATE)) { return gateway.create(request.getBody().clone().readByteArray()); }
        for (StandInGateway.Job job : gateway.jobs.values()) {
            // The gateway keeps no header of its own to go by: a read brings both.
            if (line.equals("GET /api/beta/batches/" + job.view.batchId)
                    && request.getHeaders().values("TR-Sealed-Header").equals(List.of(Bytes.base64(job.view.header)))
                    && request.getHeaders().values("TR-Sealed-Enc").equals(List.of(Bytes.base64(job.view.enc)))) {
                return gateway.read(job.view);
            }
        }
        return StandInGateway.refuse(404, "not_found");
    }

    private static MockResponse response(Reply reply) {
        if (!reply.isAnswer()) { return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST); }
        return new MockResponse().setResponseCode(reply.status()).setBody(new Buffer().write(reply.body()));
    }

    private Transport transport() {
        return new Transport(TrustedRouterOptions.builder().apiKey("unit-caller").workspaceId("unit-workspace")
                .header("X-Unit", "1").baseUrl(server.url("/v1").toString()).build());
    }

    private Batches batches() {
        return new Batches(BatchRuntime.withoutProductionTrust(world.time, new LiveGateway(transport().singleSender()),
                world.checker));
    }

    private List<String> lines() {
        synchronized (requests) { return requests.stream().map(LiveCreateTest::line).toList(); }
    }

    @Test
    void aBatchGoesItsWholeWay() throws Exception {
        BatchPool terms = BatchPool.builder().maxPrice("85%").finishWithin("4h").onDeadline("cancel").build();
        List<NewSealedBatch.Builder> batches = List.of(world.orders(), world.orders().model("professional").pool(terms));
        for (int number = 0; number < batches.size(); number++) {
            synchronized (requests) { requests.clear(); }
            gateway.jobs.clear();
            SealedBatchJob job = batches().create(batches.get(number).jobFile(world.file(number + ".json")).build());
            assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
            assertThat(job.getId()).startsWith(number == 0 ? "batch_" : "batch_pool_");
            assertThat(world.held().requests.stream().map(Vectors::string)).containsExactlyElementsOf(World.ORDERS);
            assertThat(job.refresh().isReceiptVerified()).isTrue();
            world.held().ended = true;
            assertThat(job.await(Duration.ofHours(1)).getSummary().getCount()).isEqualTo(3);
            assertThat(VectorJobs.all(job.results()).stream().map(result -> result.getResponse().get("body").toString()))
                    .containsExactlyElementsOf(World.ORDERS.stream().map(Vectors::parse)
                            .map(order -> "{\"echo\":" + order.get("body") + "}").toList());
            String read = "GET /api/beta/batches/" + job.getId();
            assertThat(lines()).containsExactly(KEY, CREATE, read, read, read);
            whatEachCarries();
        }
    }

    /** The key's request is anyone's. The others are the caller's own, and a read alone names the batch by its header. */
    private void whatEachCarries() {
        RecordedRequest key = requests.get(0);
        for (String name : List.of("Authorization", "X-Unit", "X-TrustedRouter-Workspace")) {
            assertThat(key.getHeader(name)).as(name).isNull();
        }
        for (RecordedRequest request : requests.subList(1, requests.size())) {
            assertThat(request.getHeaders().values("Authorization")).containsExactly("Bearer unit-caller");
            assertThat(request.getHeader("X-Unit")).isEqualTo("1");
            assertThat(request.getHeader("X-TrustedRouter-Workspace")).isEqualTo("unit-workspace");
            assertThat(request.getHeader("Idempotency-Key")).isNull();
            assertThat(request.getHeader("TR-Sealed-Header") == null).isEqualTo(line(request).equals(CREATE));
        }
        assertThat(requests.get(1).getHeaders().values("Content-Type")).containsExactly("application/json");
    }

    /** The connection ends after the create has arrived. Nothing below the engine sends it again. */
    @Test
    void aCreateWhoseAnswerIsLostGoesAgainWhenTheEngineSaysSoAndIsOneBatch() throws Exception {
        for (int count = 0; count < 2; count++) {
            gateway.createAnswers.add((body, view) -> {
                gateway.open(body);
                return Reply.none("lost");
            });
        }
        SealedBatchJob job = batches().create(world.orders().build());
        assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(lines()).containsExactly(KEY, CREATE, CREATE, CREATE);
        assertThat(world.time.pauses).containsExactly(1000L, 2000L);
        assertThat(gateway.bodies).hasSize(3).allSatisfy(sent -> assertThat(sent).isEqualTo(world.sent(0)));
        assertThat(gateway.jobs).hasSize(1);
    }

    private static Buffer gzip(byte[] data) throws IOException {
        Buffer packed = new Buffer();
        try (var sink = Okio.buffer(new GzipSink(packed))) { sink.write(data); }
        return packed;
    }

    @Test
    void aKeyAnswerThatDoesNotDecodeIsToldFromOneThatIsCutOff() throws Exception {
        byte[] answer = gateway.epoch.answer();
        MockResponse cut = new MockResponse().setBody(new Buffer().write(answer))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY);
        record Row(String name, MockResponse answer, String reason) {}
        for (Row row : List.of(
                new Row("gzip that is none", new MockResponse().setHeader("Content-Encoding", "gzip")
                        .setBody(new Buffer().write(answer, 0, 40)), "invalid_envelope"),
                new Row("gzip, which nobody asked for", new MockResponse().setHeader("Content-Encoding", "gzip")
                        .setBody(gzip(answer)), "invalid_envelope"),
                new Row("a coding that nobody knows", new MockResponse().setHeader("Content-Encoding", "unit")
                        .setBody(gzip(answer)), "invalid_envelope"),
                new Row("over 1 MiB", new MockResponse().setBody(" ".repeat(EpochDocument.MAX_BYTES + 1)), "invalid_envelope"),
                new Row("a connection that is cut off", cut, "sealing_key_unavailable"))) {
            instead = request -> line(request).equals(KEY) ? row.answer.clone() : null;
            SealingKeyException refusal = (SealingKeyException) refused(row.reason, "", row.name,
                    () -> batches().create(world.orders().build()));
            assertThat(refusal.getStep()).as(row.name).isEqualTo(1);
        }
        assertThat(lines()).containsOnly(KEY).hasSize(5);
        assertThat(world.names()).isEmpty();
        assertThat(gateway.asked).isEmpty();
    }

    @Test
    void anInterruptEndsTheWaitForAnAnswerAndTheJobStays() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        instead = request -> {
            if (!line(request).equals(CREATE)) { return null; }
            arrived.countDown();
            return new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE);
        };
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Batches batches = batches();
        Thread caller = new Thread(() -> thrown.set(catchThrowable(() -> batches.create(world.orders().build()))));
        caller.start();
        assertThat(arrived.await(20, TimeUnit.SECONDS)).isTrue();
        caller.interrupt();
        caller.join(20_000);
        assertThat(caller.isAlive()).isFalse();
        assertThat(thrown.get()).isInstanceOf(InternalException.class).hasMessage("TrustedRouter request cancelled");
        assertThat(world.names()).containsExactly("orders.sealed.body", "orders.sealed.json");
        instead = request -> null;
        assertThat(batches().create(world.file()).getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(lines()).containsExactly(KEY, CREATE, CREATE);
        assertThat(gateway.jobs).hasSize(1);
    }

    /** A client's own runtime has production's check, whose fourth step needs a library that is not here. */
    @Test
    void aClientsOwnRuntimeRefusesWithoutTheSigstoreLibraryBeforeAnythingIsFetched() throws Exception {
        BatchRuntime runtime = new BatchRuntime(transport());
        assertThat(runtime.creator.checker).isSameAs(ProductionChecker.OF_THIS_PROCESS)
                .isSameAs(new BatchRuntime(transport()).creator.checker);
        refusedAt(4, "sigstore_missing", "a client of its own", () -> new Batches(runtime).create(world.orders().build()));
        assertThat(lines()).isEmpty();
        assertThat(world.names()).isEmpty();
    }
}
