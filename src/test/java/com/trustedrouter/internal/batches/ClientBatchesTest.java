package com.trustedrouter.internal.batches;

import static com.trustedrouter.internal.batches.StandInGateway.CREATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.google.gson.JsonObject;
import com.trustedrouter.CallOptions;
import com.trustedrouter.TrustedRouterClient;
import com.trustedrouter.TrustedRouterOptions;
import com.trustedrouter.batches.AsyncBatches;
import com.trustedrouter.batches.AsyncSealedBatchJob;
import com.trustedrouter.batches.BatchRequest;
import com.trustedrouter.batches.Batches;
import com.trustedrouter.batches.SealedBatchException.SealingKeyException;
import com.trustedrouter.batches.SealedBatchJob;
import com.trustedrouter.batches.SealedBatchState;
import com.trustedrouter.batches.SealedJobFileException;
import com.trustedrouter.batches.StoredSealedBatch;
import com.trustedrouter.batches.UnsealedBatch;
import com.trustedrouter.internal.AsyncRunner;
import com.trustedrouter.internal.SingleSender;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** What the two public clients give for batches: one engine, on the client's own connections, API key and executor. */
@Timeout(60)
class ClientBatchesTest {
    private static final String ID = "batch_" + "0123456789abcdef".repeat(2);
    @TempDir
    Path folder;
    private World world;
    private StandInServer server;

    @BeforeEach
    void start() throws IOException {
        world = new World(folder);
        server = new StandInServer(world);
    }

    @AfterEach
    void stop() throws IOException { server.close(); }

    private TrustedRouterClient client(Executor executor) {
        return new TrustedRouterClient(TrustedRouterOptions.builder().apiKey("unit-caller").baseUrl(server.url())
                .asyncExecutor(executor).build());
    }

    private static <T> T got(CompletableFuture<T> future) throws Exception { return future.get(30, TimeUnit.SECONDS); }

    private static Throwable failure(CompletableFuture<?> future) {
        Throwable thrown = catchThrowable(() -> got(future));
        assertThat(thrown).isInstanceOf(ExecutionException.class);
        return thrown.getCause();
    }

    private byte[] ended() throws IOException {
        world.held().ended = true;
        return Vectors.utf8(world.gateway.finished(world.held()).toString());
    }

    // --- the two clients ------------------------------------------------------------------------------------------------

    @Test
    void theBlockingClientFollowsAJobFile() throws Exception {
        world.sealed();
        Batches batches = client(null).batches();
        assertThat(batches.open(world.file()).getState()).isEqualTo(SealedBatchState.SEALED);
        SealedBatchJob job = batches.create(world.file());
        assertThat(job.getState()).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(job.refresh().isReceiptVerified()).isTrue();
        byte[] saved = ended();
        assertThat(job.await(Duration.ofMinutes(1)).getSummary().getCount()).isEqualTo(3);
        assertThat(VectorJobs.all(job.results())).hasSize(3);
        assertThat(job.verify(saved).getCount()).isEqualTo(3);
    }

    @Test
    void theAsynchronousClientDoesTheSame() throws Exception {
        SealedBatchJob blocking = world.sealed().job();
        AsyncBatches batches = client(null).async().batches();
        assertThat(got(got(batches.open(world.file())).getState())).isEqualTo(SealedBatchState.SEALED);
        AsyncSealedBatchJob job = got(batches.create(world.file()));
        assertThat(got(job.getState())).isEqualTo(SealedBatchState.ACCEPTED);
        assertThat(got(batches.create(StoredSealedBatch.builder().jobFile(world.file()).build())).getId()).isEqualTo(job.getId());
        assertThat(List.of(job.getId(), job.getJobFile(), job.getSuite(), job.getResultSuite())).isEqualTo(
                List.of(blocking.getId(), world.file(), blocking.getSuite(), blocking.getResultSuite()));
        assertThat(job).hasToString("AsyncSealedBatchJob{id=" + job.getId() + ", jobFile=" + world.file() + "}");
        assertThat(got(job.refresh()).isReceiptVerified()).isTrue();
        byte[] saved = ended();
        assertThat(got(job.await(Duration.ofMinutes(1))).getSummary().getCount()).isEqualTo(3);
        assertThat(VectorJobs.all(got(job.results()))).hasSize(3);
        assertThat(got(job.verify(saved)).getCount()).isEqualTo(3);
        assertThat(server.lines().stream().filter(CREATE::equals)).hasSize(1);
    }

    @Test
    void bothMakeAndReadBatchesThatAreNotSealed() throws Exception {
        String made = "{\"id\":\"" + ID + "\",\"sealed\":false}";
        server.instead = request -> new MockResponse().setBody(made);
        UnsealedBatch batch = UnsealedBatch.builder().endpoint(World.ENDPOINT).model(World.MODEL)
                .requests(World.requests(World.ORDERS)).build();
        TrustedRouterClient client = client(null);
        assertThat(client.batches().createUnsealed(batch)).hasToString(made);
        assertThat(client.batches().retrieveUnsealed(ID)).hasToString(made);
        assertThat(got(client.async().batches().createUnsealed(batch))).hasToString(made);
        assertThat(got(client.async().batches().retrieveUnsealed(ID))).hasToString(made);
        assertThat(server.lines()).containsExactly(CREATE, "GET /api/beta/batches/" + ID, CREATE, "GET /api/beta/batches/" + ID);
        assertThat(world.names()).isEmpty();
    }

    /** A client's telemetry covers its inference calls. Of a batch it has neither a header nor an event. */
    @Test
    void theClientsTelemetryKnowsNothingOfABatch() throws Exception {
        world.sealed();
        List<String> said = Collections.synchronizedList(new ArrayList<>());
        HttpUrl here = HttpUrl.get(server.url());
        OkHttpClient connections = new OkHttpClient.Builder().addInterceptor(chain -> {
            Request request = chain.request();
            said.add(request.header("x-tr-client"));
            HttpUrl url = request.url().newBuilder().scheme("http").host(here.host()).port(here.port()).build();
            return chain.proceed(request.newBuilder().url(url).build());
        }).build();
        // The library's own host, which its telemetry is for. Only the connections lead elsewhere.
        TrustedRouterOptions options = TrustedRouterOptions.builder().apiKey("unit-caller").controlBaseUrl(server.url())
                .httpClient(connections).telemetry(true).telemetrySampleRate(1).build();
        TrustedRouterClient client = new TrustedRouterClient(options);
        SealedBatchJob job = client.batches().create(world.file());
        world.held().ended = true;
        VectorJobs.all(job.results());
        String read = "GET /api/beta/batches/";
        server.instead = request -> new MockResponse().setBody("{}");
        client.batches().retrieveUnsealed(ID);
        client.close();
        assertThat(said).containsExactly(null, null, null);
        assertThat(server.lines()).containsExactly(CREATE, read + job.getId(), read + ID);

        TrustedRouterClient other = new TrustedRouterClient(options);
        other.request("POST", "/chat/completions", new JsonObject(), CallOptions.NONE);
        other.close();
        assertThat(said.get(3)).startsWith("v=1;");
        assertThat(server.lines().subList(3, server.lines().size())).contains("POST /v1/client-events");
    }

    // --- failures and cancelled futures -----------------------------------------------------------------------------------

    @Test
    void aFutureFailsWithTheErrorOfTheCall() throws Exception {
        AsyncBatches batches = client(null).async().batches();
        assertThat(failure(batches.open(world.file()))).isInstanceOf(SealedJobFileException.class);
        assertThat(failure(batches.create(world.orders().build()))).isInstanceOfSatisfying(SealingKeyException.class,
                refusal -> assertThat(refusal.getReason()).isEqualTo("sigstore_missing"));
        assertThat(server.lines()).isEmpty();
        // An Error of the caller's own code ends the future too. Nobody waits for ever.
        Error own = new StackOverflowError("unit");
        assertThat(failure(batches.createUnsealed(UnsealedBatch.builder().endpoint(World.ENDPOINT).model(World.MODEL)
                .requests(() -> { throw own; }).build()))).isSameAs(own);
    }

    @Test
    void aFutureThatIsCancelledBeforeItsCallBeginsSendsNothing() throws Exception {
        world.sealed();
        byte[] before = Files.readAllBytes(world.file());
        List<Runnable> waiting = new ArrayList<>();
        CompletableFuture<AsyncSealedBatchJob> future = client(waiting::add).async().batches().create(world.file());
        assertThat(waiting).hasSize(1);
        assertThat(future.cancel(false)).isTrue();
        waiting.get(0).run();
        assertThat(catchThrowable(() -> got(future))).isInstanceOf(CancellationException.class);
        assertThat(server.lines()).isEmpty();
        assertThat(world.file()).hasBinaryContent(before);
    }

    /** Code of the caller's that a call runs: it says that it has begun, and waits until it may go on. */
    private static final class Waiting implements Runnable {
        final CountDownLatch begun = new CountDownLatch(1);
        final CountDownLatch goOn = new CountDownLatch(1);

        @Override
        public void run() {
            begun.countDown();
            try {
                assertThat(goOn.await(20, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException impossible) {
                throw new AssertionError(impossible);
            }
        }
    }

    private static UnsealedBatch unsealed(Iterable<BatchRequest> requests) {
        return UnsealedBatch.builder().endpoint(World.ENDPOINT).model(World.MODEL).requests(requests).build();
    }

    /** The client's calls with the world's check of the sealing key, since the one of the client needs a library. */
    private AsyncBatches sealing(AsyncBatches batches) throws ReflectiveOperationException {
        Field runner = AsyncBatches.class.getDeclaredField("runner");
        runner.setAccessible(true);
        return new AsyncBatches(world.batches(), (AsyncRunner) runner.get(batches));
    }

    /** A handler of the future runs while it is being cancelled. It lets the call go on, and waits for its end. */
    @Test
    void whoeverSeesTheFutureCancelledCanCountOnNothingMoreBeingSent() throws Exception {
        for (boolean sealed : new boolean[] {true, false}) {
            for (boolean waitsForTheNext : new boolean[] {true, false}) {
                Waiting code = new Waiting();
                AtomicInteger taken = new AtomicInteger();
                Queue<BatchRequest> queue = CreateTest.queue();
                Iterable<BatchRequest> requests = waitsForTheNext ? CreateTest.queued(queue, code)
                        : CreateTest.endedAtTheThird(taken, code, World.requests(World.ORDERS).get(2));
                CompletableFuture<Void> left = new CompletableFuture<>();
                AsyncBatches batches = client(call -> new Thread(() -> {
                    call.run();
                    left.complete(null);
                }).start()).async().batches();
                CompletableFuture<?> future = sealed ? sealing(batches).create(world.orders().requests(requests).build())
                        : batches.createUnsealed(unsealed(requests));
                assertThat(code.begun.await(20, TimeUnit.SECONDS)).isTrue();
                future.whenComplete((made, error) -> {
                    code.goOn.countDown();
                    left.join();
                });
                assertThat(future.cancel(false)).isTrue();
                assertThat(left).isDone();
                assertThat(queue).as("requests that were left").hasSize(3);
                assertThat(taken).as("requests that were taken").hasValue(waitsForTheNext ? 0 : 3);
                assertThat(server.lines()).isEmpty();
                assertThat(world.gateway.asked).isEmpty();
                assertThat(world.names()).isEmpty();
            }
        }
    }

    /** The code that gives the requests waits for another call, which the executor runs on the very same thread. */
    @Test
    void aCallCanBeCancelledAfterAnotherOneHasEndedOnItsThread() throws Exception {
        Path earlier = world.sealed("earlier.json", World.ORDERS, null, null, null).job().getJobFile();
        Set<String> names = world.names();
        for (boolean sealed : new boolean[] {true, false}) {
            ThreadPoolExecutor one = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new SynchronousQueue<>(),
                    new ThreadPoolExecutor.CallerRunsPolicy());
            AsyncBatches batches = client(one).async().batches();
            Waiting code = new Waiting();
            Queue<BatchRequest> queue = CreateTest.queue();
            Iterable<BatchRequest> requests = CreateTest.queued(queue, () -> {
                CompletableFuture<AsyncSealedBatchJob> other = batches.open(earlier);
                assertThat(other).as("it ran here").isDone();
                assertThat(other.join().getJobFile()).isEqualTo(earlier);
                code.run();
            });
            CompletableFuture<?> future = sealed ? sealing(batches).create(world.orders().requests(requests).build())
                    : batches.createUnsealed(unsealed(requests));
            assertThat(code.begun.await(20, TimeUnit.SECONDS)).isTrue();
            assertThat(future.cancel(false)).isTrue();
            code.goOn.countDown();
            one.shutdown();
            assertThat(one.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
            assertThat(queue).as("requests that were left").hasSize(3);
            assertThat(server.lines()).isEmpty();
            assertThat(world.gateway.asked).isEmpty();
            assertThat(world.names()).isEqualTo(names);
        }
    }

    @Test
    void aCancelledFutureSendsNothingMoreAndItsThreadGoesOnAsItWas() throws Exception {
        for (boolean interrupt : new boolean[] {false, true}) {
            world.sealed(interrupt + ".json", World.ORDERS, null, null, null);
            Path file = world.file(interrupt + ".json");
            byte[] before = Files.readAllBytes(file);
            CountDownLatch arrived = new CountDownLatch(1);
            CompletableFuture<Throwable> left = new CompletableFuture<>();
            server.instead = request -> {
                arrived.countDown();
                return new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE);
            };
            int sent = server.requests().size();
            AsyncBatches batches = client(call -> new Thread(() -> {
                call.run();
                left.complete(catchThrowable(SingleSender::requireRunning));
            }).start()).async().batches();
            CompletableFuture<AsyncSealedBatchJob> future = batches.create(file);
            assertThat(arrived.await(20, TimeUnit.SECONDS)).isTrue();
            assertThat(future.cancel(interrupt)).isTrue();
            assertThat(got(left)).as("the end of the call is left on its thread").isNull();
            assertThat(server.requests()).hasSize(sent + 1);
            assertThat(file).hasBinaryContent(before);
            server.instead = request -> null;
            AsyncSealedBatchJob job = got(client(ForkJoinPool.commonPool()).async().batches().create(file));
            assertThat(got(job.getState())).isEqualTo(SealedBatchState.ACCEPTED);
        }
    }

    /**
     * A cancel ends the call first and interrupts its thread after that, so a call can be over before the interrupt comes.
     * This one is in code of the caller's until the cancel has returned, and nothing in it takes the interrupt.
     */
    @Test
    void theInterruptOfACancelEndsWithItsCall() throws Exception {
        CountDownLatch begun = new CountDownLatch(1);
        AtomicBoolean returned = new AtomicBoolean();
        AtomicBoolean inTheCall = new AtomicBoolean();
        CompletableFuture<Boolean> left = new CompletableFuture<>();
        AsyncBatches batches = client(call -> new Thread(() -> {
            call.run();
            left.complete(Thread.currentThread().isInterrupted());
        }).start()).async().batches();
        CompletableFuture<JsonObject> future = batches.createUnsealed(UnsealedBatch.builder().endpoint(World.ENDPOINT)
                .model(World.MODEL).requests(() -> {
                    begun.countDown();
                    while (!returned.get()) { Thread.onSpinWait(); }
                    inTheCall.set(Thread.currentThread().isInterrupted());
                    throw new IllegalStateException("no requests");
                }).build());
        try {
            assertThat(begun.await(20, TimeUnit.SECONDS)).isTrue();
            assertThat(future.cancel(true)).isTrue();
        } finally {
            returned.set(true);
        }
        assertThat(got(left)).as("the interrupt is left on the thread of the call").isFalse();
        assertThat(inTheCall).as("the interrupt was there during the call").isTrue();
        assertThat(server.requests()).isEmpty();
    }
}
